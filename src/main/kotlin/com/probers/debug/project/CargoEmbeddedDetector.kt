package com.probers.debug.project

import com.probers.debug.model.EmbeddedCargoProject
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.regex.PatternSyntaxException

object CargoEmbeddedDetector {
    private val ignoredDirectories = setOf("target", ".git", ".gradle", ".intellijPlatform", "build")
    private val quoted = Regex(""""(?:\\.|[^"\\])*"|'[^']*'""")
    private val runnerWord = Regex(""""[^"]*"|'[^']*'|[^\s"']+""")
    private val dependencyTable = Regex("""(?:(?:target\..+|workspace)\.)?(?:dependencies|dev-dependencies|build-dependencies)""")
    private val bareMetal = Regex("""(?:(?:thumbv|riscv|xtensa)[\w.-]*-none(?:-[\w.-]+)?|avr-[\w.-]+)""")
    private val runtimes = setOf("cortex-m-rt", "riscv-rt", "esp-hal")
    private val espChips = setOf("esp32", "esp32c3", "esp32s3", "esp32c6", "esp32h2")
    private val builtInProfiles = setOf("dev", "release", "test", "bench")

    fun detectProjects(workspaceRoot: Path): List<EmbeddedCargoProject> {
        val root = workspaceRoot.toAbsolutePath().normalize()
        if (!Files.isDirectory(root)) return emptyList()
        return buildList {
            fun scan(dir: Path, depth: Int) {
                val manifest = tables(dir.resolve("Cargo.toml"))
                val workspace = workspaceAt(dir, manifest)
                if (workspace != null) {
                    for (member in workspace.members) {
                        val memberManifest = if (member == dir) manifest else tables(member.resolve("Cargo.toml"))
                        readProject(member, memberManifest, workspace)?.let(::add)
                    }
                    return
                }
                if (manifest.any { it.name == "package" }) {
                    readProject(dir, manifest, owningWorkspace(dir))?.let(::add)
                }
                if (depth < 3) children(dir).filter(::isProjectDirectory).forEach { scan(it, depth + 1) }
            }
            scan(root, 0)
        }
    }

    fun resolveTargetDirectory(projectOrWorkspaceDir: Path): Path {
        val dir = projectOrWorkspaceDir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(dir)
        return targetDirectory(dir, workspace, cargoConfig(configDirectories(dir, workspace)))
    }

    fun detectCustomProfiles(baseDir: Path): List<String> {
        val dir = baseDir.toAbsolutePath().normalize()
        val manifests = listOfNotNull(owningWorkspace(dir)?.root, dir).distinct()
        return buildSet {
            for (manifestDir in manifests) {
                for (table in tables(manifestDir.resolve("Cargo.toml"))) {
                    val keys = table.keys
                    if (keys.size == 2 && keys[0] == "profile" &&
                        keys[1].isNotEmpty() && keys[1] !in builtInProfiles) {
                        add(keys[1])
                    }
                }
            }
        }.toList()
    }

    fun findPackageDirectoryForBinary(baseDir: Path, binaryName: String): Path? {
        val base = baseDir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(base)
        val candidates = if (workspace != null && base == workspace.root) workspace.members
            else listOf(base) + workspace?.members.orEmpty()
        return binaryOwner(candidates.distinct(), binaryName)
    }

    private fun binaryOwner(candidates: List<Path>, binaryName: String): Path? =
        candidates.firstOrNull { dir ->
            binaryName in binaries(dir, tables(dir.resolve("Cargo.toml"))).keys
        }

    internal data class CargoEnvironment(val workspaceRoot: Path?, val packageDir: Path, val defaults: Map<String, String>)

    internal fun environmentForBinary(baseDir: Path, binaryName: String): CargoEnvironment {
        val base = baseDir.toAbsolutePath().normalize()
        val workspace = owningWorkspace(base)
        val member = if (workspace != null && base == workspace.root && binaryName.isNotBlank()) {
            binaryOwner(workspace.members, binaryName) ?: base
        } else base
        val defaults = cargoEnvironment(cargoConfig(configDirectories(member, workspace)))
        return CargoEnvironment(workspace?.root, member, defaults)
    }

    internal fun isPackageDirectory(dir: Path): Boolean =
        tables(dir.resolve("Cargo.toml")).value("package", "name") != null

    internal fun workspaceRootFor(dir: Path): Path? =
        owningWorkspace(dir.toAbsolutePath().normalize())?.root

    internal fun binaryForSource(dir: Path, source: Path): String? {
        val base = dir.toAbsolutePath().normalize()
        val file = base.resolve(source).normalize()
        val manifest = tables(base.resolve("Cargo.toml"))
        val bins = binaries(base, manifest)
        if (file == base.resolve("Cargo.toml")) return defaultBinary(manifest, bins.keys)
        return bins.entries.firstOrNull { it.value == file }?.key
    }

    private data class Workspace(val root: Path, val members: List<Path>)

    private fun owningWorkspace(dir: Path): Workspace? =
        generateSequence(dir) { it.parent }.take(5).mapNotNull { ancestor ->
            workspaceAt(ancestor, tables(ancestor.resolve("Cargo.toml")))
        }.firstOrNull { it.root == dir || dir in it.members }

    private fun workspaceAt(dir: Path, manifest: List<Table>): Workspace? {
        val workspace = manifest.firstOrNull { it.name == "workspace" } ?: return null
        fun paths(key: String) = strings(workspace.fields[key]).flatMap { expandMember(dir, it) }
        val members = paths("members").toMutableSet()
        val rootPackage = manifest.any { it.name == "package" }
        if (rootPackage) members.add(dir)
        members.removeAll(paths("exclude").toSet())
        val defaults = if (rootPackage && "default-members" !in workspace.fields) listOf(dir) else paths("default-members")
        return Workspace(dir, (defaults.filter { it in members } + members).distinct())
    }

    // Expand only the requested path components to avoid traversing generated build trees.
    private fun expandMember(root: Path, pattern: String): List<Path> {
        // Glob characters are invalid in Windows Paths. Resolve a component only after expanding its glob.
        val relative = pattern.replace(root.fileSystem.separator, "/")
        if (relative.startsWith('/') || relative.getOrNull(1) == ':') return emptyList()
        var dirs = listOf(root)
        for (text in relative.split('/').filter { it.isNotEmpty() }) {
            dirs = if (text.any { it in "*?[{" }) {
                val matcher = try {
                    root.fileSystem.getPathMatcher("glob:$text")
                } catch (_: PatternSyntaxException) {
                    return emptyList()
                }
                dirs.flatMap(::children).filter { isProjectDirectory(it) && matcher.matches(it.fileName) }
            } else {
                dirs.mapNotNull { resolvePath(it, text) }.filter { Files.isDirectory(it) }
            }
        }
        return dirs.filter { Files.isRegularFile(it.resolve("Cargo.toml")) }
    }

    private fun configDirectories(dir: Path, workspace: Workspace?): List<Path> {
        val root = workspace?.root
        val ancestors = generateSequence(dir) { if (it == root) null else it.parent }
        return if (root != null && dir.startsWith(root)) ancestors.toList() else ancestors.take(5).toList()
    }

    private data class Setting(val table: String, val key: String, val raw: String, val baseDir: Path)

    private fun cargoConfig(dirs: List<Path>): List<Setting> = dirs.flatMap { dir ->
        val file = listOf(".cargo/config.toml", ".cargo/config").map(dir::resolve).firstOrNull(Files::isRegularFile)
        settings(dir, file)
    }.distinctBy { it.table to it.key }

    private fun settings(dir: Path, file: Path?): List<Setting> =
        file?.let(::tables).orEmpty().flatMap { table ->
            table.fields.map { (key, raw) -> Setting(table.name, key, raw, dir) }
        }

    private fun targetDirectory(dir: Path, workspace: Workspace?, config: List<Setting>): Path {
        val setting = config.firstOrNull { it.table == "build" && it.key == "target-dir" }
        return setting?.raw?.let(::string)?.let { resolvePath(setting.baseDir, it) }
            ?: (workspace?.root ?: dir).resolve("target")
    }

    private fun readProject(dir: Path, manifest: List<Table>, workspace: Workspace?): EmbeddedCargoProject? {
        val name = manifest.value("package", "name") ?: return null
        val dirs = configDirectories(dir, workspace)
        val config = cargoConfig(dirs)
        val embedFiles = dirs.map { it.resolve("Embed.toml") }.filter(Files::isRegularFile)
        val embed = embedFiles.flatMap { settings(it.parent, it) }.distinctBy { it.table to it.key }
        val triple = config.firstOrNull { it.table == "build" && it.key == "target" }?.raw?.let(::string)
            ?: manifest.value("build", "target")
        val runners = config.filter { it.key == "runner" && it.table.startsWith("target.") }
        val deps = dependencies(manifest, workspace)
        val chip = runners.sortedBy {
            val selector = it.table.removePrefix("target.")
            when {
                selector == triple -> 0
                selector.startsWith("cfg(") -> 1
                else -> 2
            }
        }.firstNotNullOfOrNull { runnerChip(it.raw) }
            ?: embed.firstOrNull { it.table == "default.general" && it.key == "chip" }?.raw?.let(::string)
            ?: embed.firstNotNullOfOrNull { if (it.key == "chip") string(it.raw) else null }
            ?: deps.firstNotNullOfOrNull(::featureChip)
        val env = cargoEnvironment(config)
        val defmtConfig = "DEFMT_LOG" in env || config.any { it.key == "rustflags" && "-Tdefmt.x" in it.raw }
        if (chip == null && embedFiles.isEmpty() && triple?.matches(bareMetal) != true && !defmtConfig &&
            runners.none { "probe-rs" in it.raw || "probe-run" in it.raw } &&
            !(deps.any { it.name in runtimes } && dirs.any { Files.isRegularFile(it.resolve("memory.x")) })
        ) return null

        val bins = binaries(dir, manifest).keys.toList()
        val defaultBin = defaultBinary(manifest, bins)
        val targetDir = targetDirectory(dir, workspace, config)
        val elf = resolvePath(targetDir, triple.orEmpty())?.resolve("debug")?.let { debug ->
            defaultBin?.let { resolvePath(debug, it) }
        }
        return EmbeddedCargoProject(
            name = name,
            projectDir = dir.toString(),
            manifestPath = dir.resolve("Cargo.toml").toString(),
            chip = chip,
            targetTriple = triple,
            binaryTargets = bins,
            defaultElfPath = elf?.toString(),
            usesDefmt = defmtConfig || deps.any { it.name == "defmt" || it.name == "defmt-rtt" },
            svdCandidatePath = findSvd(dir, targetDir)?.toString(),
            defaultBinary = defaultBin,
            targetDirectory = targetDir.toString(),
            workspaceRoot = workspace?.root?.toString(),
            cargoEnv = env
        )
    }

    private fun cargoEnvironment(config: List<Setting>): Map<String, String> =
        config.filter { it.table == "env" }.mapNotNull { setting ->
            environmentValue(setting)?.let { setting.key to it }
        }.toMap()

    private fun environmentValue(setting: Setting): String? {
        string(setting.raw)?.let { return it }
        val fields = inlineFields(setting.raw)
        val value = fields["value"]?.let(::string) ?: return null
        return if (fields["relative"] == "true") resolvePath(setting.baseDir, value)?.toString() else value
    }

    private fun resolvePath(base: Path, value: String): Path? = try {
        base.resolve(value).normalize()
    } catch (_: InvalidPathException) {
        null
    }

    private fun binaries(dir: Path, manifest: List<Table>): Map<String, Path?> {
        val pkg = manifest.firstOrNull { it.name == "package" } ?: return emptyMap()
        val packageName = pkg.fields["name"]?.let(::string) ?: return emptyMap()
        val implicit = buildMap<String, Path> {
            val main = dir.resolve("src/main.rs")
            if (Files.isRegularFile(main)) put(packageName, main)
            for (file in children(dir.resolve("src/bin"))) {
                val name = file.fileName.toString()
                if (name.endsWith(".rs") && Files.isRegularFile(file)) put(name.removeSuffix(".rs"), file)
                val nestedMain = file.resolve("main.rs")
                if (Files.isRegularFile(nestedMain)) put(name, nestedMain)
            }
        }
        return buildMap {
            for (bin in manifest.filter { it.name == "[bin]" }) {
                val name = bin.fields["name"]?.let(::string) ?: continue
                val path = bin.fields["path"]?.let(::string)?.let { resolvePath(dir, it) } ?: implicit[name]
                put(name, path)
            }
            if (pkg.fields["autobins"] != "false") {
                for ((name, path) in implicit) if (name !in keys && path !in values) put(name, path)
            }
        }
    }

    private fun defaultBinary(manifest: List<Table>, bins: Collection<String>): String? =
        manifest.value("package", "default-run")?.takeIf { it in bins } ?: bins.firstOrNull()

    private fun runnerChip(raw: String): String? {
        val words = if (raw.startsWith("[")) strings(raw)
            else runnerWord.findAll(string(raw) ?: return null).map { unquote(it.value) }.toList()
        val index = words.indexOfFirst { it == "--chip" || it.startsWith("--chip=") }
        if (index < 0) return null
        val chip = if (words[index] == "--chip") words.getOrNull(index + 1) else words[index].substringAfter('=')
        return chip?.takeIf { it.isNotBlank() && !it.startsWith('-') }
    }

    private data class Dependency(val name: String, val features: List<String>)

    private fun dependencies(manifest: List<Table>, workspace: Workspace?): List<Dependency> {
        val inherited by lazy {
            val rootManifest = workspace?.root?.resolve("Cargo.toml")?.let(::tables).orEmpty()
            dependencyFields(rootManifest.filter { it.name.startsWith("workspace.") }).toMap()
        }
        return dependencyFields(manifest.filterNot { it.name.startsWith("workspace.") }).map { (key, fields) ->
            val defaults = if (fields["workspace"] == "true") inherited[key].orEmpty() else emptyMap()
            Dependency((fields["package"] ?: defaults["package"])?.let(::string) ?: key,
                strings(fields["features"]) + strings(defaults["features"]))
        }
    }

    private fun dependencyFields(tables: List<Table>): List<Pair<String, Map<String, String>>> = buildList {
        for (table in tables) {
            val section = table.name
            if (dependencyTable.matches(section)) {
                table.fields.forEach { (key, raw) -> add(key to inlineFields(raw)) }
            } else if (dependencyTable.matches(section.substringBeforeLast('.', ""))) {
                add(section.substringAfterLast('.') to table.fields)
            }
        }
    }

    private fun featureChip(dep: Dependency): String? = when (dep.name) {
        "stm32-metapac", "embassy-stm32" -> dep.features.firstOrNull { it.matches(Regex("stm32[a-z][a-z0-9]+")) }?.uppercase()
        "embassy-nrf" -> "nRF52840_xxAA".takeIf { "nrf52840" in dep.features }
        "esp-hal", "esp-backtrace" -> dep.features.firstOrNull { it in espChips }
        "rp2040-hal" -> "RP2040"
        "embassy-rp" -> "RP2040".takeIf { "rp2040" in dep.features }
        else -> null
    }

    private fun findSvd(dir: Path, targetDir: Path): Path? {
        val entries = children(dir)
        entries.firstOrNull { it.fileName.toString().endsWith(".svd", true) && Files.isRegularFile(it) }
            ?.let { return it }
        return entries.firstNotNullOfOrNull {
            if (it != targetDir && isProjectDirectory(it) && !Files.isRegularFile(it.resolve("Cargo.toml"))) {
                findSvd(it, targetDir)
            } else null
        }
    }

    private fun children(dir: Path): List<Path> = try {
        Files.newDirectoryStream(dir).use { it.sorted() }
    } catch (_: IOException) {
        emptyList()
    } catch (_: DirectoryIteratorException) {
        emptyList()
    }

    private fun isProjectDirectory(path: Path): Boolean =
        path.fileName.toString() !in ignoredDirectories && Files.isDirectory(path, NOFOLLOW_LINKS)

    private class Table(val keys: List<String> = emptyList()) {
        val name = keys.joinToString(".")
        val fields = linkedMapOf<String, String>()
    }

    private fun List<Table>.value(table: String, key: String): String? =
        firstOrNull { it.name == table }?.fields?.get(key)?.let(::string)

    private fun string(raw: String): String? = raw.takeIf(quoted::matches)?.let(::unquote)

    private fun strings(raw: String?): List<String> =
        if (raw?.startsWith('[') == true) quoted.findAll(raw).map { unquote(it.value) }.toList() else emptyList()

    private fun unquote(text: String): String = when {
        text.startsWith('"') && text.endsWith('"') -> text.removeSurrounding("\"")
            .replace("\\\"", "\"").replace("\\\\", "\\")
        else -> text.removeSurrounding("'")
    }

    private fun inlineFields(raw: String): Map<String, String> {
        if (!raw.startsWith('{') || !raw.endsWith('}')) return emptyMap()
        return split(raw.substring(1, raw.lastIndex), ',').mapNotNull { field ->
            if ('=' !in field) null else unquote(field.substringBefore('=').trim()) to field.substringAfter('=').trim()
        }.toMap()
    }

    // Split only at top level, keeping quoted selectors, commas in env values and arrays of features intact.
    private fun split(text: String, separator: Char): List<String> = buildList {
        var quote = ' '
        var escaped = false
        var nesting = 0
        var start = 0
        for ((index, ch) in text.withIndex()) {
            when {
                escaped -> escaped = false
                quote == '"' && ch == '\\' -> escaped = true
                quote != ' ' && ch == quote -> quote = ' '
                quote != ' ' -> Unit
                ch in "\"'" -> quote = ch
                ch == '[' || ch == '{' -> nesting++
                ch == ']' || ch == '}' -> nesting--
                ch == separator && nesting == 0 -> {
                    add(text.substring(start, index))
                    start = index + 1
                }
            }
        }
        add(text.substring(start))
    }

    // Retain each [[bin]] table separately so explicit names can be associated with their source paths.
    private fun tables(path: Path): List<Table> {
        if (!Files.isRegularFile(path)) return emptyList()
        val lines = try {
            Files.readAllLines(path)
        } catch (_: IOException) {
            return emptyList()
        }
        return buildList {
            var table = Table().also(::add)
            var index = 0
            while (index < lines.size) {
                val line = uncomment(lines[index++]).trim()
                if (line.startsWith('[') && line.endsWith(']')) {
                    val keys = split(line.substring(1, line.lastIndex), '.').map { unquote(it.trim()) }
                    table = Table(keys).also(::add)
                } else if ('=' in line) {
                    val key = unquote(line.substringBefore('=').trim())
                    val value = line.substringAfter('=').trim()
                    val raw = buildString {
                        append(value)
                        // A multiline description or metadata string may itself contain apparent table headers.
                        val delimiter = when {
                            value.startsWith("\"\"\"") -> "\"\"\""
                            value.startsWith("'''") -> "'''"
                            else -> null
                        }
                        if (delimiter != null) {
                            var part = value.substring(delimiter.length)
                            while (!part.contains(delimiter) && index < lines.size) {
                                part = lines[index++]
                                append('\n').append(part)
                            }
                            return@buildString
                        }
                        val closing = when (firstOrNull()) {
                            '[' -> ']'
                            '{' -> '}'
                            else -> null
                        }
                        if (closing != null) {
                            while (!endsWith(closing) && index < lines.size) append(' ').append(uncomment(lines[index++]).trim())
                        }
                    }
                    table.fields[key] = raw
                }
            }
        }
    }

    private fun uncomment(line: String): String {
        var delimiter = ' '
        var escaped = false
        for ((index, ch) in line.withIndex()) {
            when {
                escaped -> escaped = false
                delimiter == '"' && ch == '\\' -> escaped = true
                delimiter != ' ' && ch == delimiter -> delimiter = ' '
                delimiter == ' ' && ch in "\"'" -> delimiter = ch
                delimiter == ' ' && ch == '#' -> return line.substring(0, index)
            }
        }
        return line
    }
}
