package com.probers.debug.project

import com.probers.debug.model.ChipMemoryRegion
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale

data class LinkerMemoryRegion(
    val name: String,
    val attributes: String,
    val startAddress: Long,
    val sizeBytes: Long
) {
    val endAddress: Long get() = startAddress + sizeBytes
    val displaySize: String get() = ChipMemoryRegion.formatSize(sizeBytes)
}

data class LinkerScriptLayout(
    val sourceLabel: String,
    val regions: List<LinkerMemoryRegion>
)

/**
 * Lightweight parser for GNU ld `MEMORY { ... }` blocks and Cargo `build.rs` recorded link arguments.
 * Never executes `build.rs` or parses Rust source code; reads only small linker script files (<= 256 KiB)
 * from the exact linker search directories emitted by Cargo for the compiled firmware binary.
 */
object LinkerScriptMemoryParser {
    private const val MAX_SCRIPT_BYTES = 256 * 1024L
    private const val MAX_INCLUDE_DEPTH = 4
    private val STANDARD_NON_MEMORY_SCRIPTS = setOf(
        "link.x", "defmt.x", "embedded-test.x", "device.x", "memory-sections.x", "linkall.x"
    )

    internal data class BuildScriptLinkInfo(
        val searchDirs: List<File>,
        val scriptNames: List<String>
    )

    /**
     * Resolves candidate `LinkerScriptLayout`s in exact linker search order for a built binary.
     * Callers should validate candidates against the compiled ELF's actual section addresses
     * so stale or mismatched linker scripts are never applied.
     */
    fun discoverCandidateLayouts(
        binaryName: String?,
        outDir: File?,
        linkedPaths: List<String>,
        packageDir: File?,
        workDir: File?
    ): List<LinkerScriptLayout> {
        val searchDirs = LinkedHashSet<File>()
        val scriptNames = LinkedHashSet<String>()

        if (outDir != null) {
            val stdoutFile = findRecordedBuildScriptOutput(outDir)
            if (stdoutFile != null) {
                val parsed = parseBuildScriptDirectives(stdoutFile, binaryName)
                parsed.searchDirs.forEach { dir ->
                    resolveDir(dir, packageDir ?: workDir)?.let(searchDirs::add)
                }
                parsed.scriptNames.forEach(scriptNames::add)
            }
        }

        for (rawPath in linkedPaths) {
            val cleaned = stripLinkSearchKind(rawPath)
            if (cleaned.isNotEmpty()) {
                resolveDir(File(cleaned), packageDir ?: workDir)?.let(searchDirs::add)
            }
        }

        if (outDir != null && outDir.isDirectory) {
            searchDirs.add(outDir.absoluteFile.normalize())
        }
        if (packageDir != null && packageDir.isDirectory) {
            searchDirs.add(packageDir.absoluteFile.normalize())
        }
        if (workDir != null && workDir.isDirectory) {
            searchDirs.add(workDir.absoluteFile.normalize())
        }

        // Standard cortex-m-rt / riscv-rt memory layout script is always `memory.x`.
        scriptNames.add("memory.x")

        val searchList = searchDirs.toList()
        val seenFiles = HashSet<File>()
        val layouts = mutableListOf<LinkerScriptLayout>()

        for (scriptName in scriptNames) {
            val direct = File(scriptName)
            if (direct.isAbsolute && direct.isFile) {
                val canonical = direct.absoluteFile.normalize()
                if (seenFiles.add(canonical)) {
                    val regions = parseFile(canonical, searchList)
                    if (regions.isNotEmpty()) {
                        layouts.add(LinkerScriptLayout(formatSourceLabel(canonical, outDir, packageDir, workDir), regions))
                    }
                }
                continue
            }
            for (dir in searchList) {
                val candidate = File(dir, scriptName).absoluteFile.normalize()
                if (!candidate.isFile || !seenFiles.add(candidate)) continue
                val regions = parseFile(candidate, searchList)
                if (regions.isNotEmpty()) {
                    layouts.add(LinkerScriptLayout(formatSourceLabel(candidate, outDir, packageDir, workDir), regions))
                }
            }
        }
        return layouts
    }

    internal fun findRecordedBuildScriptOutput(outDir: File): File? {
        val parent = outDir.parentFile ?: return null
        // Cargo 1.9x+ stores build script output under `<hash>/run/stdout`; older Cargo uses `<hash>/output`.
        return listOf(File(parent, "run/stdout"), File(parent, "output"))
            .firstOrNull { it.isFile && it.length() in 1..MAX_SCRIPT_BYTES }
    }

    internal fun parseBuildScriptDirectives(stdoutFile: File, binaryName: String?): BuildScriptLinkInfo {
        val text = readSmallText(stdoutFile) ?: return BuildScriptLinkInfo(emptyList(), emptyList())
        return parseBuildScriptDirectivesText(text, binaryName)
    }

    internal fun parseBuildScriptDirectivesText(text: String, binaryName: String?): BuildScriptLinkInfo {
        val binArgs = mutableListOf<String>()
        val binsArgs = mutableListOf<String>()
        val genericArgs = mutableListOf<String>()
        val linkSearchDirs = mutableListOf<File>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            val directive = when {
                line.startsWith("cargo::") -> line.removePrefix("cargo::")
                line.startsWith("cargo:") -> line.removePrefix("cargo:")
                else -> continue
            }
            when {
                directive.startsWith("rustc-link-arg-bin=") -> {
                    val body = directive.removePrefix("rustc-link-arg-bin=")
                    val eq = body.indexOf('=')
                    if (eq > 0) {
                        val bin = body.substring(0, eq)
                        val arg = body.substring(eq + 1)
                        if (binaryName != null && bin == binaryName) {
                            binArgs.add(arg)
                        }
                    }
                }
                directive.startsWith("rustc-link-arg-bins=") -> {
                    binsArgs.add(directive.removePrefix("rustc-link-arg-bins="))
                }
                directive.startsWith("rustc-link-arg=") -> {
                    genericArgs.add(directive.removePrefix("rustc-link-arg="))
                }
                directive.startsWith("rustc-link-search=") -> {
                    val cleaned = stripLinkSearchKind(directive.removePrefix("rustc-link-search="))
                    if (cleaned.isNotEmpty()) linkSearchDirs.add(File(cleaned))
                }
            }
        }

        val searchDirs = mutableListOf<File>()
        val scriptNames = mutableListOf<String>()

        fun extractLinkFlags(args: List<String>) {
            var i = 0
            while (i < args.size) {
                val arg = args[i].trim()
                when {
                    arg == "-L" || arg == "--library-path" -> {
                        val next = args.getOrNull(i + 1)?.trim()
                        if (!next.isNullOrEmpty()) {
                            searchDirs.add(File(next))
                            i += 2
                            continue
                        }
                    }
                    arg.startsWith("-L") && arg.length > 2 -> {
                        val path = arg.removePrefix("-L").removePrefix("=").trim()
                        if (path.isNotEmpty()) searchDirs.add(File(path))
                    }
                    arg.startsWith("--library-path=") -> {
                        val path = arg.removePrefix("--library-path=").trim()
                        if (path.isNotEmpty()) searchDirs.add(File(path))
                    }
                    arg == "-T" || arg == "--script" -> {
                        val next = args.getOrNull(i + 1)?.trim()
                        if (!next.isNullOrEmpty() && isCandidateMemoryScript(next)) {
                            scriptNames.add(next)
                            i += 2
                            continue
                        }
                    }
                    arg.startsWith("-T") && arg.length > 2 -> {
                        val script = arg.removePrefix("-T").removePrefix("=").trim()
                        if (script.isNotEmpty() && isCandidateMemoryScript(script)) scriptNames.add(script)
                    }
                    arg.startsWith("--script=") -> {
                        val script = arg.removePrefix("--script=").trim()
                        if (script.isNotEmpty() && isCandidateMemoryScript(script)) scriptNames.add(script)
                    }
                }
                i++
            }
        }

        // Preserve linker precedence: bin-specific args first, then bins, then package-wide, then link-search.
        extractLinkFlags(binArgs)
        extractLinkFlags(binsArgs)
        extractLinkFlags(genericArgs)
        searchDirs.addAll(linkSearchDirs)
        return BuildScriptLinkInfo(searchDirs, scriptNames)
    }

    fun parseFile(scriptFile: File, searchDirs: List<File> = emptyList()): List<LinkerMemoryRegion> {
        val visited = HashSet<File>()
        val symbols = LinkedHashMap<String, Long>()
        return parseFileInternal(scriptFile.absoluteFile.normalize(), searchDirs, visited, symbols, 0)
    }

    fun parseText(content: String): List<LinkerMemoryRegion> =
        parseTextInternal(content, null, emptyList(), HashSet(), LinkedHashMap(), 0)

    private fun parseFileInternal(
        scriptFile: File,
        searchDirs: List<File>,
        visited: MutableSet<File>,
        symbols: MutableMap<String, Long>,
        depth: Int
    ): List<LinkerMemoryRegion> {
        if (depth > MAX_INCLUDE_DEPTH || !scriptFile.isFile || !visited.add(scriptFile)) return emptyList()
        val text = readSmallText(scriptFile) ?: return emptyList()
        return parseTextInternal(text, scriptFile.parentFile, searchDirs, visited, symbols, depth)
    }

    private fun parseTextInternal(
        rawText: String,
        currentDir: File?,
        searchDirs: List<File>,
        visited: MutableSet<File>,
        symbols: MutableMap<String, Long>,
        depth: Int
    ): List<LinkerMemoryRegion> {
        val clean = stripComments(rawText)
        val regions = mutableListOf<LinkerMemoryRegion>()

        // Collect simple top-level symbol definitions outside blocks (e.g. `_FLASH_LEN = 84K;`).
        collectTopLevelSymbols(clean, symbols)

        // Follow `INCLUDE <filename>` directives (bounded depth & cycle-safe).
        if (depth < MAX_INCLUDE_DEPTH && (currentDir != null || searchDirs.isNotEmpty())) {
            val includeRegex = Regex("""(?im)^\s*INCLUDE\s+["']?([^"'\s;]+)["']?\s*;?""")
            for (match in includeRegex.findAll(clean)) {
                val targetName = match.groupValues[1].trim()
                val candidates = buildList {
                    val direct = File(targetName)
                    if (direct.isAbsolute) add(direct)
                    if (currentDir != null) add(File(currentDir, targetName))
                    searchDirs.forEach { add(File(it, targetName)) }
                }
                val resolved = candidates.firstOrNull { it.isFile }?.absoluteFile?.normalize()
                if (resolved != null) {
                    regions.addAll(parseFileInternal(resolved, searchDirs, visited, symbols, depth + 1))
                }
            }
        }

        // Find all `MEMORY { ... }` blocks.
        val memoryHeader = Regex("""\bMEMORY\b\s*\{""", RegexOption.IGNORE_CASE)
        for (match in memoryHeader.findAll(clean)) {
            val bodyStart = match.range.last + 1
            val bodyEnd = findMatchingBrace(clean, bodyStart - 1) ?: continue
            val body = clean.substring(bodyStart, bodyEnd)
            regions.addAll(parseMemoryBlock(body, symbols))
        }

        return regions
    }

    private fun parseMemoryBlock(body: String, symbols: Map<String, Long>): List<LinkerMemoryRegion> {
        val result = mutableListOf<LinkerMemoryRegion>()
        // Each entry: NAME [(attrs)] : ORIGIN|org|o = <expr> , LENGTH|len|l = <expr>
        val entryRegex = Regex(
            """([A-Za-z_][A-Za-z0-9_.\-]*)\s*(?:\(([^)]*)\))?\s*:\s*(?:ORIGIN|org|o)\s*=\s*([^,\n}]+?)\s*,\s*(?:LENGTH|len|l)\s*=\s*([^;\n}]+)""",
            RegexOption.IGNORE_CASE
        )
        for (match in entryRegex.findAll(body)) {
            val name = match.groupValues[1].trim()
            val attrs = match.groupValues[2].trim()
            val origin = evaluateExpression(match.groupValues[3], symbols) ?: continue
            val length = evaluateExpression(match.groupValues[4], symbols) ?: continue
            if (origin < 0L || length <= 0L) continue
            try {
                Math.addExact(origin, length)
            } catch (_: ArithmeticException) {
                continue
            }
            result.add(LinkerMemoryRegion(name, attrs, origin, length))
        }
        return result
    }

    private fun collectTopLevelSymbols(text: String, symbols: MutableMap<String, Long>) {
        // Strip brace blocks so we only scan top-level assignments.
        val topLevel = StringBuilder(text.length)
        var braceDepth = 0
        for (ch in text) {
            when (ch) {
                '{' -> braceDepth++
                '}' -> if (braceDepth > 0) braceDepth--
                else -> if (braceDepth == 0) topLevel.append(ch)
            }
        }
        val assignRegex = Regex("""(?m)^\s*(?:PROVIDE\s*\(\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;)\n]+)\s*\)?\s*;""")
        for (match in assignRegex.findAll(topLevel)) {
            val name = match.groupValues[1].trim()
            val value = evaluateExpression(match.groupValues[2], symbols) ?: continue
            symbols[name] = value
        }
    }

    internal fun evaluateExpression(raw: String, symbols: Map<String, Long> = emptyMap()): Long? {
        val parser = ExprParser(raw.trim(), symbols)
        val value = parser.parseExpression() ?: return null
        parser.skipWhitespace()
        return if (parser.isAtEnd) value else null
    }

    private class ExprParser(private val s: String, private val symbols: Map<String, Long>) {
        private var pos = 0
        val isAtEnd: Boolean get() = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseExpression(): Long? {
            var left = parseTerm() ?: return null
            while (true) {
                skipWhitespace()
                if (pos >= s.length) break
                val op = s[pos]
                if (op != '+' && op != '-') break
                pos++
                val right = parseTerm() ?: return null
                left = try {
                    if (op == '+') Math.addExact(left, right) else Math.subtractExact(left, right)
                } catch (_: ArithmeticException) {
                    return null
                }
            }
            return left
        }

        private fun parseTerm(): Long? {
            var left = parseUnary() ?: return null
            while (true) {
                skipWhitespace()
                if (pos >= s.length) break
                val op = s[pos]
                if (op != '*' && op != '/') break
                pos++
                val right = parseUnary() ?: return null
                left = try {
                    if (op == '*') Math.multiplyExact(left, right)
                    else if (right == 0L) return null else left / right
                } catch (_: ArithmeticException) {
                    return null
                }
            }
            return left
        }

        private fun parseUnary(): Long? {
            skipWhitespace()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '+' -> {
                    pos++
                    parseUnary()
                }
                '-' -> {
                    pos++
                    val v = parseUnary() ?: return null
                    try {
                        Math.negateExact(v)
                    } catch (_: ArithmeticException) {
                        null
                    }
                }
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): Long? {
            skipWhitespace()
            if (pos >= s.length) return null
            if (s[pos] == '(') {
                pos++
                val inner = parseExpression() ?: return null
                skipWhitespace()
                if (pos >= s.length || s[pos] != ')') return null
                pos++
                return inner
            }
            if (s[pos].isDigit()) {
                return parseNumber()
            }
            if (s[pos].isLetter() || s[pos] == '_') {
                val start = pos
                while (pos < s.length && (s[pos].isLetterOrDigit() || s[pos] == '_')) pos++
                val ident = s.substring(start, pos)
                return symbols[ident]
            }
            return null
        }

        private fun parseNumber(): Long? {
            val start = pos
            val radix: Int
            if (s.startsWith("0x", pos, ignoreCase = true)) {
                pos += 2
                radix = 16
                while (pos < s.length && (s[pos].isHexDigit() || s[pos] == '_')) pos++
            } else if (s.startsWith("0b", pos, ignoreCase = true)) {
                pos += 2
                radix = 2
                while (pos < s.length && (s[pos] == '0' || s[pos] == '1' || s[pos] == '_')) pos++
            } else {
                radix = 10
                while (pos < s.length && (s[pos].isDigit() || s[pos] == '_')) pos++
            }
            val digits = s.substring(if (radix == 10) start else start + 2, pos).replace("_", "")
            if (digits.isEmpty()) return null
            val baseValue = try {
                java.lang.Long.parseUnsignedLong(digits, radix)
            } catch (_: NumberFormatException) {
                return null
            }
            if (baseValue < 0L) return null
            // Optional GNU ld size suffix (K / KiB / KB / M / MiB / MB / G / GiB / B).
            val suffixStart = pos
            while (pos < s.length && s[pos].isLetter()) pos++
            val suffix = s.substring(suffixStart, pos).lowercase(Locale.ROOT)
            val mult = when (suffix) {
                "", "b" -> 1L
                "k", "kb", "kib" -> 1024L
                "m", "mb", "mib" -> 1024L * 1024L
                "g", "gb", "gib" -> 1024L * 1024L * 1024L
                else -> return null
            }
            return try {
                Math.multiplyExact(baseValue, mult)
            } catch (_: ArithmeticException) {
                null
            }
        }

        private fun Char.isHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }

    private fun stripComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text[i] == '/' && i + 1 < text.length && text[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < text.length && !(text[i] == '*' && text[i + 1] == '/')) i++
                    i = minOf(text.length, i + 2)
                    out.append(' ')
                }
                text[i] == '/' && i + 1 < text.length && text[i + 1] == '/' -> {
                    while (i < text.length && text[i] != '\n') i++
                }
                text[i] == '#' -> {
                    while (i < text.length && text[i] != '\n') i++
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun findMatchingBrace(text: String, openIndex: Int): Int? {
        var depth = 0
        for (i in openIndex until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return null
    }

    private fun stripLinkSearchKind(raw: String): String {
        val trimmed = raw.trim()
        val eq = trimmed.indexOf('=')
        if (eq > 0) {
            val prefix = trimmed.substring(0, eq).lowercase(Locale.ROOT)
            if (prefix in setOf("dependency", "crate", "native", "framework", "all")) {
                return trimmed.substring(eq + 1).trim()
            }
        }
        return trimmed
    }

    private fun isCandidateMemoryScript(name: String): Boolean {
        val base = File(name).name.lowercase(Locale.ROOT)
        if (base in STANDARD_NON_MEMORY_SCRIPTS) return false
        return base.endsWith(".x") || base.endsWith(".ld")
    }

    private fun resolveDir(dir: File, base: File?): File? {
        val resolved = if (dir.isAbsolute || base == null) dir else File(base, dir.path)
        val norm = resolved.absoluteFile.normalize()
        return if (norm.isDirectory) norm else null
    }

    private fun formatSourceLabel(file: File, outDir: File?, packageDir: File?, workDir: File?): String {
        val norm = file.absoluteFile.normalize()
        if (outDir != null) {
            val normOut = outDir.absoluteFile.normalize()
            if (norm.toPath().startsWith(normOut.toPath())) {
                return "build.rs -> ${norm.name}"
            }
        }
        for (root in listOfNotNull(packageDir, workDir)) {
            val normRoot = root.absoluteFile.normalize().toPath()
            if (norm.toPath().startsWith(normRoot)) {
                val rel = normRoot.relativize(norm.toPath()).toString().replace('\\', '/')
                if (rel.isNotEmpty() && !rel.startsWith("target/")) return rel
            }
        }
        return norm.name
    }

    private fun readSmallText(file: File): String? = try {
        if (!file.isFile || file.length() > MAX_SCRIPT_BYTES) null
        else file.readText(StandardCharsets.UTF_8)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
