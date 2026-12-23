package com.probers.debug.project

import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.ProbeChipTarget
import java.io.File
import java.util.Locale

/**
 * Lightweight, zero-dependency parser and synthesizer for `probe-rs` target description YAML files
 * (`probe-rs-target` `ChipFamily` schema passed via `--chip-description-path` and DAP
 * `chipDescriptionPath`).
 *
 * Responsibilities:
 * - Parse family name, chip variants, core architectures, `!Nvm`/`!Ram` memory regions, and
 *   `flash_algorithms` definitions from existing or `target-gen`-produced YAML files.
 * - Convert parsed variants into [ChipTargetMemoryInfo] so pre-launch ELF compatibility checks,
 *   build memory usage tables, Flash erase layouts, and target sniffing work seamlessly for
 *   non-built-in chips even though `probe-rs chip info` does not accept `--chip-description-path`.
 * - Produce non-blocking diagnostic warnings when a YAML lacks sections typically needed for
 *   flashing or debugging (such as `cores`, `!Ram`, or `flash_algorithms`).
 * - Synthesize complete `ChipFamily` YAML documents from standalone `target-gen elf` flash
 *   algorithm fragments plus user-supplied chip metadata.
 */
object ProbeRsTargetYamlParser {

    /** Architecture choices supported when generating a custom target YAML from a standalone `.FLM`. */
    enum class CustomCoreArchitecture(
        val yamlCoreType: String,
        val displayName: String,
        val isArm: Boolean
    ) {
        ARMV6M("armv6m", "ARM Cortex-M0 / M0+ (armv6m)", true),
        ARMV7M("armv7m", "ARM Cortex-M3 (armv7m)", true),
        ARMV7EM("armv7em", "ARM Cortex-M4 / M7 (armv7em)", true),
        ARMV8M("armv8m", "ARM Cortex-M23 / M33 (armv8m)", true),
        RISCV("riscv", "RISC-V 32-bit (riscv)", false);

        override fun toString(): String = displayName
    }

    /** Non-blocking completeness warning categories reported for a custom target YAML. */
    enum class WarningKind {
        NO_VARIANTS,
        MISSING_CORES,
        MISSING_RAM,
        MISSING_NVM,
        MISSING_FLASH_ALGORITHM
    }

    data class CustomTargetCore(
        val name: String,
        val coreType: String
    ) {
        /** Formats the core descriptor to match `probe-rs chip info` output used by [ElfChipCompatibilityChecker]. */
        fun toChipInfoLabel(): String = "$name (${normalizeCoreType(coreType)})"
    }

    data class CustomTargetVariant(
        val name: String,
        val cores: List<CustomTargetCore> = emptyList(),
        val nvmRegions: List<ChipMemoryRegion> = emptyList(),
        val ramRegions: List<ChipMemoryRegion> = emptyList(),
        val flashAlgorithmNames: List<String> = emptyList()
    )

    data class CustomTargetFlashAlgorithm(
        val name: String,
        val startAddress: Long? = null,
        val endAddress: Long? = null,
        val pageSize: Long? = null,
        val hasInstructions: Boolean = false
    )

    data class ParsedCustomTargetYaml(
        val file: File,
        val familyName: String,
        val variants: List<CustomTargetVariant>,
        val flashAlgorithms: List<CustomTargetFlashAlgorithm>
    ) {
        /** Resolves a chip variant by exact or case-insensitive name, or the lone variant when blank. */
        fun findVariant(chipName: String): CustomTargetVariant? {
            val trimmed = chipName.trim()
            if (trimmed.isEmpty()) return variants.firstOrNull()
            return variants.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
                ?: variants.singleOrNull()?.takeIf { familyName.equals(trimmed, ignoreCase = true) }
        }

        /** Converts the matching variant into [ChipTargetMemoryInfo], or returns null if no usable metadata exists. */
        fun toChipMemoryInfo(chipName: String): ChipTargetMemoryInfo? {
            val variant = findVariant(chipName) ?: return null
            if (variant.cores.isEmpty() && variant.nvmRegions.isEmpty() && variant.ramRegions.isEmpty()) {
                return null
            }
            return ChipTargetMemoryInfo(
                chipName = variant.name,
                cores = variant.cores.map(CustomTargetCore::toChipInfoLabel),
                nvmRegions = variant.nvmRegions,
                ramRegions = variant.ramRegions
            )
        }

        /** Converts all variants in this YAML into searchable [ProbeChipTarget] entries. */
        fun toChipTargets(seriesTag: String): List<ProbeChipTarget> {
            val suffix = familyName.ifBlank { file.nameWithoutExtension }
            val label = if (seriesTag.isBlank()) suffix else "$seriesTag · $suffix"
            return variants.map { ProbeChipTarget(name = it.name, series = label) }
        }

        /**
         * Returns non-blocking completeness warnings for the selected [variant] (or the whole file
         * when no variants are declared). Warnings guide users in the UI without blocking execution.
         */
        fun warningsFor(variant: CustomTargetVariant? = variants.firstOrNull()): List<WarningKind> {
            if (variants.isEmpty() || variant == null) return listOf(WarningKind.NO_VARIANTS)
            return buildList {
                if (variant.cores.isEmpty()) add(WarningKind.MISSING_CORES)
                if (variant.ramRegions.isEmpty()) add(WarningKind.MISSING_RAM)
                if (variant.nvmRegions.isEmpty()) add(WarningKind.MISSING_NVM)
                val algoMap = flashAlgorithms.associateBy { it.name.lowercase(Locale.ROOT) }
                val linkedValid = variant.flashAlgorithmNames.any { ref ->
                    val algo = algoMap[ref.lowercase(Locale.ROOT)]
                    algo != null && algo.hasInstructions
                }
                val anyTopValid = flashAlgorithms.any { it.hasInstructions }
                if (!linkedValid && !(variant.flashAlgorithmNames.isEmpty() && anyTopValid)) {
                    add(WarningKind.MISSING_FLASH_ALGORITHM)
                }
            }
        }
    }

    /** Extracted metadata and YAML body produced by `target-gen elf <file.FLM>`. */
    data class ExtractedFlmAlgorithm(
        val name: String,
        val startAddress: Long?,
        val endAddress: Long?,
        val pageSize: Long?,
        val rawYamlBlock: String
    ) {
        val sizeBytes: Long?
            get() = if (startAddress != null && endAddress != null && endAddress > startAddress) {
                endAddress - startAddress
            } else null
    }

    private data class YamlLine(
        val indent: Int,
        val text: String
    )

    private val rangeDotPattern = Regex("""^(0x[0-9a-fA-F_]+|\d+)\s*\.\.(=)?\s*(0x[0-9a-fA-F_]+|\d+)$""")
    private val inlineMapStartPattern = Regex("""start\s*:\s*(0x[0-9a-fA-F_]+|\d+)""")
    private val inlineMapEndPattern = Regex("""end\s*:\s*(0x[0-9a-fA-F_]+|\d+)""")
    private val ansiEscapePattern = Regex("""\u001B\[[0-9;?]*[A-Za-z]""")
    private val cliStatusNoisePattern = Regex("""^(?:Finished|WARN|ERROR|INFO|DEBUG|TRACE)\b.*""")

    /** Parses a `probe-rs` target description YAML file from disk; returns null on read failure. */
    fun parseFile(file: File): ParsedCustomTargetYaml? {
        if (!file.isFile) return null
        val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        return parse(content, file)
    }

    /** Parses `probe-rs` `ChipFamily` YAML text into structured variants, cores, memory regions, and algorithms. */
    fun parse(yamlText: String, sourceFile: File = File("custom-target.yaml")): ParsedCustomTargetYaml {
        val lines = yamlText.lineSequence()
            .mapNotNull(::cleanLine)
            .toList()

        var familyName = ""
        val variants = mutableListOf<CustomTargetVariant>()
        val flashAlgorithms = mutableListOf<CustomTargetFlashAlgorithm>()
        val familyMemoryNvm = mutableListOf<ChipMemoryRegion>()
        val familyMemoryRam = mutableListOf<ChipMemoryRegion>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.indent == 0) {
                val (key, value) = splitKeyValue(line.text) ?: run { i++; continue }
                when (key) {
                    "name" -> {
                        familyName = unquote(value)
                        i++
                    }
                    "variants" -> {
                        val blockEnd = findSequenceBlockEnd(lines, i + 1, line.indent)
                        variants.addAll(parseVariants(lines.subList(i + 1, blockEnd)))
                        i = blockEnd
                    }
                    "memory_map" -> {
                        val blockEnd = findSequenceBlockEnd(lines, i + 1, line.indent)
                        val (nvm, ram) = parseMemoryMap(lines.subList(i + 1, blockEnd))
                        familyMemoryNvm.addAll(nvm)
                        familyMemoryRam.addAll(ram)
                        i = blockEnd
                    }
                    "flash_algorithms" -> {
                        val blockEnd = findSequenceBlockEnd(lines, i + 1, line.indent)
                        flashAlgorithms.addAll(parseFlashAlgorithms(lines.subList(i + 1, blockEnd)))
                        i = blockEnd
                    }
                    else -> i++
                }
            } else {
                i++
            }
        }

        // Some hand-crafted YAMLs place memory_map at the top level instead of per-variant; inherit when empty.
        val normalizedVariants = variants.map { v ->
            if (v.nvmRegions.isEmpty() && v.ramRegions.isEmpty() && (familyMemoryNvm.isNotEmpty() || familyMemoryRam.isNotEmpty())) {
                v.copy(nvmRegions = familyMemoryNvm.toList(), ramRegions = familyMemoryRam.toList())
            } else {
                v
            }
        }

        return ParsedCustomTargetYaml(
            file = sourceFile,
            familyName = familyName,
            variants = normalizedVariants,
            flashAlgorithms = flashAlgorithms
        )
    }

    /**
     * Extracts the `RawFlashAlgorithm` YAML object emitted on stdout by `target-gen elf <flm>`,
     * supporting both modern `target-gen` `ChipFamily` skeleton YAML output (containing a top-level
     * `flash_algorithms:` section plus trailing `Finished in ...` status lines) and bare
     * `RawFlashAlgorithm` YAML fragments.
     */
    fun extractFlashAlgorithmFromTargetGenElf(rawOutput: String): ExtractedFlmAlgorithm? {
        val rawLines = rawOutput
            .replace(ansiEscapePattern, "")
            .replace("\r\n", "\n")
            .lines()
        val block = extractFirstFlashAlgorithmFromFamilySkeleton(rawLines)
            ?: extractBareFlashAlgorithmBlock(rawLines)
            ?: return null
        val wrapped = "flash_algorithms:\n  - " + block.lines().joinToString("\n    ")
        val algo = parse(wrapped).flashAlgorithms.firstOrNull() ?: return null
        if (algo.name.isBlank()) return null
        return ExtractedFlmAlgorithm(
            name = algo.name,
            startAddress = algo.startAddress,
            endAddress = algo.endAddress,
            pageSize = algo.pageSize,
            rawYamlBlock = block
        )
    }

    /**
     * Extracts the first mapping item from a top-level `flash_algorithms:` sequence in a
     * `target-gen elf` skeleton `ChipFamily` document, ignoring any variant-level reference list
     * (`flash_algorithms: [name]`) and trailing CLI status lines (`Finished in 583.5µs`).
     */
    private fun extractFirstFlashAlgorithmFromFamilySkeleton(rawLines: List<String>): String? {
        val sectionIdx = rawLines.indices.firstOrNull { idx ->
            val line = rawLines[idx]
            val indent = leadingSpaces(line)
            val trimmed = line.trim()
            if (trimmed != "flash_algorithms:") return@firstOrNull false
            // Confirm the next non-blank line begins a mapping item (not a bare algorithm-name reference).
            val nextIdx = ((idx + 1) until rawLines.size).firstOrNull { rawLines[it].isNotBlank() } ?: return@firstOrNull false
            val nextLine = rawLines[nextIdx]
            val nextIndent = leadingSpaces(nextLine)
            val nextTrimmed = nextLine.trim()
            val validSequenceIndent = nextIndent >= indent && isSequenceItem(nextTrimmed)
            if (!validSequenceIndent) return@firstOrNull false
            val afterDash = nextTrimmed.removePrefix("-").trimStart()
            afterDash.isEmpty() || splitKeyValue(afterDash) != null
        } ?: return null

        val sectionIndent = leadingSpaces(rawLines[sectionIdx])
        val firstItemIdx = ((sectionIdx + 1) until rawLines.size).firstOrNull { rawLines[it].isNotBlank() } ?: return null
        val itemIndent = leadingSpaces(rawLines[firstItemIdx])
        if (itemIndent < sectionIndent || !isSequenceItem(rawLines[firstItemIdx].trim())) return null

        val itemLines = mutableListOf<String>()
        val firstAfterDash = rawLines[firstItemIdx].substring(itemIndent).removePrefix("-").let {
            if (it.startsWith(" ")) it.substring(1) else it
        }
        val childBaseIndent = if (firstAfterDash.isNotBlank()) {
            itemLines.add(firstAfterDash.trimEnd())
            itemIndent + 2
        } else {
            val secondIdx = ((firstItemIdx + 1) until rawLines.size).firstOrNull { rawLines[it].isNotBlank() }
            secondIdx?.let { leadingSpaces(rawLines[it]) } ?: (itemIndent + 2)
        }

        for (idx in (firstItemIdx + 1) until rawLines.size) {
            val line = rawLines[idx]
            if (line.isBlank()) {
                // Stop if the next non-blank line is CLI status noise or leaves the item block.
                val lookahead = ((idx + 1) until rawLines.size).firstOrNull { rawLines[it].isNotBlank() } ?: break
                val nextLine = rawLines[lookahead]
                val nextIndent = leadingSpaces(nextLine)
                val nextTrimmed = nextLine.trim()
                if (nextIndent <= itemIndent || isCliStatusNoise(nextTrimmed)) break
                itemLines.add("")
                continue
            }
            val indent = leadingSpaces(line)
            val trimmed = line.trim()
            if (indent <= itemIndent || isCliStatusNoise(trimmed)) break
            val stripCount = indent.coerceAtMost(childBaseIndent)
            itemLines.add(line.substring(stripCount).trimEnd())
        }

        val cleaned = itemLines.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        return cleaned.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun extractBareFlashAlgorithmBlock(rawLines: List<String>): String? {
        val startIdx = rawLines.indexOfFirst { line ->
            val trimmed = line.trimStart()
            trimmed.startsWith("name:") && !trimmed.startsWith("name: #")
        }
        if (startIdx < 0) return null
        val baseIndent = leadingSpaces(rawLines[startIdx])
        val yamlLines = mutableListOf<String>()
        for (idx in startIdx until rawLines.size) {
            val line = rawLines[idx]
            if (line.isBlank()) {
                val lookahead = ((idx + 1) until rawLines.size).firstOrNull { rawLines[it].isNotBlank() } ?: break
                val nextTrimmed = rawLines[lookahead].trim()
                if (leadingSpaces(rawLines[lookahead]) < baseIndent || isCliStatusNoise(nextTrimmed)) break
                yamlLines.add("")
                continue
            }
            val indent = leadingSpaces(line)
            val trimmed = line.trim()
            if (indent < baseIndent || isCliStatusNoise(trimmed)) break
            yamlLines.add(if (baseIndent > 0 && line.length >= baseIndent) line.substring(baseIndent).trimEnd() else line.trimEnd())
        }
        val cleaned = yamlLines.dropLastWhile { it.isBlank() }
        return cleaned.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun leadingSpaces(line: String): Int {
        val idx = line.indexOfFirst { !it.isWhitespace() }
        return if (idx < 0) line.length else idx
    }

    private fun isCliStatusNoise(trimmed: String): Boolean =
        trimmed.isNotEmpty() &&
            !isSequenceItem(trimmed) &&
            splitKeyValue(trimmed) == null &&
            cliStatusNoisePattern.matches(trimmed)

    /**
     * Synthesizes a complete `probe-rs` `ChipFamily` YAML document combining user-specified chip
     * parameters with a `target-gen elf` flash algorithm block (or empty algorithm list when null).
     */
    fun synthesizeTargetYaml(
        chipName: String,
        familyName: String,
        coreArch: CustomCoreArchitecture,
        flashStart: Long,
        flashSizeBytes: Long,
        ramStart: Long,
        ramSizeBytes: Long,
        algorithm: ExtractedFlmAlgorithm?
    ): String {
        val trimmedChip = chipName.trim()
        val trimmedFamily = familyName.trim().ifEmpty { trimmedChip }
        require(trimmedChip.isNotEmpty()) { "Chip name must not be blank" }
        require(flashSizeBytes > 0L) { "Flash size must be positive" }
        require(ramSizeBytes > 0L) { "RAM size must be positive" }

        val flashEnd = Math.addExact(flashStart, flashSizeBytes)
        val ramEnd = Math.addExact(ramStart, ramSizeBytes)
        val sb = StringBuilder()
        sb.appendLine("name: ${yamlScalar(trimmedFamily)}")
        sb.appendLine("variants:")
        sb.appendLine("  - name: ${yamlScalar(trimmedChip)}")
        sb.appendLine("    cores:")
        sb.appendLine("      - name: main")
        sb.appendLine("        type: ${coreArch.yamlCoreType}")
        if (coreArch.isArm) {
            sb.appendLine("        core_access_options: !Arm")
            sb.appendLine("          ap: !v1 0")
        } else {
            sb.appendLine("        core_access_options: !Riscv {}")
        }
        sb.appendLine("    memory_map:")
        sb.appendLine("      - !Nvm")
        sb.appendLine("        name: FLASH")
        sb.appendLine("        range:")
        sb.appendLine("          start: ${formatHex(flashStart)}")
        sb.appendLine("          end: ${formatHex(flashEnd)}")
        sb.appendLine("        cores:")
        sb.appendLine("          - main")
        sb.appendLine("      - !Ram")
        sb.appendLine("        name: RAM")
        sb.appendLine("        range:")
        sb.appendLine("          start: ${formatHex(ramStart)}")
        sb.appendLine("          end: ${formatHex(ramEnd)}")
        sb.appendLine("        cores:")
        sb.appendLine("          - main")

        if (algorithm != null) {
            sb.appendLine("    flash_algorithms:")
            sb.appendLine("      - ${yamlScalar(algorithm.name)}")
            sb.appendLine("flash_algorithms:")
            val algoLines = normalizeAlgorithmDefaultFlag(algorithm.rawYamlBlock).lines()
            algoLines.forEachIndexed { idx, line ->
                if (idx == 0) sb.appendLine("  - $line")
                else if (line.isBlank()) sb.appendLine()
                else sb.appendLine("    $line")
            }
        } else {
            sb.appendLine("    flash_algorithms: []")
            sb.appendLine("flash_algorithms: []")
        }
        return sb.toString()
    }

    /** Ensures `default: true` is present so `probe-rs` picks the sole generated algorithm automatically. */
    private fun normalizeAlgorithmDefaultFlag(rawBlock: String): String {
        val lines = rawBlock.lines()
        val hasDefault = lines.any { it.trimStart().startsWith("default:") && !it.startsWith("  ") }
        return if (hasDefault) {
            lines.joinToString("\n") { line ->
                if (!line.startsWith(" ") && line.trimStart().startsWith("default:")) "default: true" else line
            }
        } else {
            buildString {
                appendLine(lines.first())
                appendLine("default: true")
                lines.drop(1).forEach { appendLine(it) }
            }.trimEnd()
        }
    }

    private fun parseVariants(lines: List<YamlLine>): List<CustomTargetVariant> {
        val items = splitSequenceItems(lines)
        return items.mapNotNull { item ->
            var name = ""
            val cores = mutableListOf<CustomTargetCore>()
            val nvmRegions = mutableListOf<ChipMemoryRegion>()
            val ramRegions = mutableListOf<ChipMemoryRegion>()
            val algoNames = mutableListOf<String>()

            var idx = 0
            while (idx < item.size) {
                val line = item[idx]
                val kv = splitKeyValue(line.text)
                if (kv == null) {
                    idx++
                    continue
                }
                val (key, value) = kv
                when (key) {
                    "name" -> {
                        if (name.isEmpty()) name = unquote(value)
                        idx++
                    }
                    "cores" -> {
                        val end = findSequenceBlockEnd(item, idx + 1, line.indent)
                        cores.addAll(parseCores(item.subList(idx + 1, end)))
                        idx = end
                    }
                    "memory_map" -> {
                        val end = findSequenceBlockEnd(item, idx + 1, line.indent)
                        val (nvm, ram) = parseMemoryMap(item.subList(idx + 1, end))
                        nvmRegions.addAll(nvm)
                        ramRegions.addAll(ram)
                        idx = end
                    }
                    "flash_algorithms" -> {
                        val end = findSequenceBlockEnd(item, idx + 1, line.indent)
                        if (value.startsWith("[") && value.endsWith("]")) {
                            value.removePrefix("[").removeSuffix("]").split(",")
                                .map { unquote(it.trim()) }
                                .filter { it.isNotEmpty() }
                                .forEach(algoNames::add)
                        }
                        for (j in (idx + 1) until end) {
                            val t = item[j].text.trim()
                            if (t.startsWith("- ")) {
                                val entry = unquote(t.removePrefix("- ").trim())
                                if (entry.isNotEmpty() && !entry.contains(':')) algoNames.add(entry)
                            }
                        }
                        idx = end
                    }
                    else -> idx++
                }
            }
            name.takeIf { it.isNotEmpty() }?.let {
                CustomTargetVariant(it, cores, nvmRegions, ramRegions, algoNames)
            }
        }
    }

    private fun parseCores(lines: List<YamlLine>): List<CustomTargetCore> {
        return splitSequenceItems(lines).mapNotNull { item ->
            val topIndent = item.firstOrNull()?.indent ?: return@mapNotNull null
            var name = "main"
            var type = ""
            for (line in item) {
                if (line.indent != topIndent) continue
                val (key, value) = splitKeyValue(line.text) ?: continue
                when (key) {
                    "name" -> name = unquote(value).ifEmpty { name }
                    "type" -> type = unquote(value)
                }
            }
            type.takeIf { it.isNotEmpty() }?.let { CustomTargetCore(name, it) }
        }
    }

    private fun parseMemoryMap(lines: List<YamlLine>): Pair<List<ChipMemoryRegion>, List<ChipMemoryRegion>> {
        val nvm = mutableListOf<ChipMemoryRegion>()
        val ram = mutableListOf<ChipMemoryRegion>()
        val items = splitSequenceItems(lines)
        for (item in items) {
            if (item.isEmpty()) continue
            val first = item.first().text.trim()
            val isGeneric = first.startsWith("!Generic", ignoreCase = true)
            val kind = when {
                first.startsWith("!Nvm", ignoreCase = true) -> "NVM"
                first.startsWith("!Ram", ignoreCase = true) -> "RAM"
                isGeneric -> "RAM"
                else -> null
            } ?: continue

            var rangeStart: Long? = null
            var rangeEnd: Long? = null
            var writeDisabled = false
            var idx = 0
            while (idx < item.size) {
                val line = item[idx]
                val (key, value) = splitKeyValue(line.text) ?: run { idx++; continue }
                when (key) {
                    "range" -> {
                        val inlineRange = parseInlineRange(value)
                        if (inlineRange != null) {
                            rangeStart = inlineRange.first
                            rangeEnd = inlineRange.second
                            idx++
                        } else {
                            val end = findBlockEnd(item, idx + 1, line.indent)
                            val nested = parseStartEndBlock(item.subList(idx + 1, end))
                            if (nested != null) {
                                rangeStart = nested.first
                                rangeEnd = nested.second
                            }
                            idx = end
                        }
                    }
                    "access" -> {
                        val end = findBlockEnd(item, idx + 1, line.indent)
                        if (value.isNotEmpty() && Regex("""\bwrite\s*:\s*false\b""", RegexOption.IGNORE_CASE).containsMatchIn(value)) {
                            writeDisabled = true
                        }
                        for (j in (idx + 1) until end) {
                            val accessKv = splitKeyValue(item[j].text) ?: continue
                            if (accessKv.first == "write" && accessKv.second.equals("false", ignoreCase = true)) {
                                writeDisabled = true
                            }
                        }
                        idx = end
                    }
                    else -> idx++
                }
            }
            // target-gen pack emits non-executable SRAM (e.g. CCMRAM / DTCM / IRAM2 with access="rw")
            // as !Generic without write: false; treat writable !Generic as RAM while skipping read-only ROM.
            if (isGeneric && writeDisabled) continue
            val start = rangeStart
            val end = rangeEnd
            if (start != null && end != null && end > start) {
                val size = end - start
                val region = ChipMemoryRegion(
                    kind = kind,
                    startAddress = start,
                    endAddress = end,
                    sizeBytes = size,
                    displaySize = ChipMemoryRegion.formatSize(size)
                )
                if (kind == "NVM") nvm.add(region) else ram.add(region)
            }
        }
        return nvm to ram
    }

    private fun parseFlashAlgorithms(lines: List<YamlLine>): List<CustomTargetFlashAlgorithm> {
        return splitSequenceItems(lines).mapNotNull { item ->
            var name = ""
            var startAddr: Long? = null
            var endAddr: Long? = null
            var pageSize: Long? = null
            var hasInstructions = false

            var idx = 0
            while (idx < item.size) {
                val line = item[idx]
                val (key, value) = splitKeyValue(line.text) ?: run { idx++; continue }
                when (key) {
                    "name" -> {
                        if (name.isEmpty()) name = unquote(value)
                        idx++
                    }
                    "instructions" -> {
                        val end = findBlockEnd(item, idx + 1, line.indent)
                        val body = value.trim()
                        hasInstructions = (body.isNotEmpty() && body != "[]" && body != "\"\"") || end > idx + 1
                        idx = end
                    }
                    "page_size" -> {
                        pageSize = parseYamlNumber(value)
                        idx++
                    }
                    "address_range" -> {
                        val inline = parseInlineRange(value)
                        if (inline != null) {
                            startAddr = inline.first
                            endAddr = inline.second
                            idx++
                        } else {
                            val end = findBlockEnd(item, idx + 1, line.indent)
                            val nested = parseStartEndBlock(item.subList(idx + 1, end))
                            if (nested != null) {
                                startAddr = nested.first
                                endAddr = nested.second
                            }
                            idx = end
                        }
                    }
                    else -> idx++
                }
            }
            name.takeIf { it.isNotEmpty() }?.let {
                CustomTargetFlashAlgorithm(it, startAddr, endAddr, pageSize, hasInstructions)
            }
        }
    }

    /** Splits a YAML sequence block into normalized per-item line lists with `- ` markers stripped. */
    private fun splitSequenceItems(lines: List<YamlLine>): List<List<YamlLine>> {
        if (lines.isEmpty()) return emptyList()
        val seqIndent = lines.firstOrNull { it.text.startsWith("- ") || it.text == "-" }?.indent ?: return emptyList()
        val result = mutableListOf<MutableList<YamlLine>>()
        var current: MutableList<YamlLine>? = null
        for (line in lines) {
            if (line.indent == seqIndent && (line.text.startsWith("- ") || line.text == "-")) {
                current = mutableListOf()
                result.add(current)
                val remainder = if (line.text.length > 2) line.text.substring(2).trimStart() else ""
                if (remainder.isNotEmpty()) {
                    current.add(YamlLine(seqIndent + 2, remainder))
                }
            } else if (current != null && line.indent > seqIndent) {
                current.add(line)
            }
        }
        return result
    }

    private fun findBlockEnd(lines: List<YamlLine>, startIndex: Int, parentIndent: Int): Int {
        var i = startIndex
        while (i < lines.size && lines[i].indent > parentIndent) {
            i++
        }
        return i
    }

    /**
     * Finds the end of a YAML sequence block belonging to a mapping key at [parentIndent].
     * Supports both indented sequences (`indent > parentIndent`) and `serde_yaml` / `target-gen`
     * zero-offset sequences where `- ` items share `indent == parentIndent`.
     */
    private fun findSequenceBlockEnd(lines: List<YamlLine>, startIndex: Int, parentIndent: Int): Int {
        if (startIndex >= lines.size) return startIndex
        val first = lines[startIndex]
        val sameIndentItems = first.indent == parentIndent && isSequenceItem(first.text)
        if (!sameIndentItems && first.indent <= parentIndent) return startIndex
        var i = startIndex
        while (i < lines.size) {
            val line = lines[i]
            val continues = line.indent > parentIndent ||
                (sameIndentItems && line.indent == parentIndent && isSequenceItem(line.text))
            if (!continues) break
            i++
        }
        return i
    }

    private fun isSequenceItem(text: String): Boolean = text == "-" || text.startsWith("- ")

    private fun parseStartEndBlock(lines: List<YamlLine>): Pair<Long, Long>? {
        var start: Long? = null
        var end: Long? = null
        for (line in lines) {
            val (key, value) = splitKeyValue(line.text) ?: continue
            when (key) {
                "start" -> start = parseYamlNumber(value)
                "end" -> end = parseYamlNumber(value)
            }
        }
        return if (start != null && end != null) start to end else null
    }

    private fun parseInlineRange(raw: String): Pair<Long, Long>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        rangeDotPattern.matchEntire(trimmed)?.let { m ->
            val start = parseYamlNumber(m.groupValues[1]) ?: return null
            val inclusive = m.groupValues[2] == "="
            val rawEnd = parseYamlNumber(m.groupValues[3]) ?: return null
            return start to (if (inclusive) rawEnd + 1L else rawEnd)
        }
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            val s = inlineMapStartPattern.find(trimmed)?.groupValues?.get(1)?.let(::parseYamlNumber)
            val e = inlineMapEndPattern.find(trimmed)?.groupValues?.get(1)?.let(::parseYamlNumber)
            if (s != null && e != null) return s to e
        }
        return null
    }

    private fun parseYamlNumber(raw: String): Long? {
        val cleaned = unquote(raw).replace("_", "").trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.startsWith("0x", ignoreCase = true)) {
            cleaned.substring(2).toLongOrNull(16)
        } else {
            cleaned.toLongOrNull()
        }
    }

    private fun cleanLine(raw: String): YamlLine? {
        val stripped = stripYamlComment(raw).trimEnd()
        if (stripped.isBlank()) return null
        val indent = stripped.indexOfFirst { it != ' ' }.coerceAtLeast(0)
        val text = stripped.substring(indent)
        if (text == "---" || text == "...") return null
        return YamlLine(indent, text)
    }

    private fun stripYamlComment(line: String): String {
        var inSingle = false
        var inDouble = false
        var escaped = false
        for (i in line.indices) {
            val ch = line[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inDouble) {
                escaped = true
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
            } else if (ch == '"' && !inSingle) {
                inDouble = !inDouble
            } else if (ch == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace())) {
                return line.substring(0, i)
            }
        }
        return line
    }

    private fun splitKeyValue(text: String): Pair<String, String>? {
        val colon = text.indexOf(':')
        if (colon <= 0) return null
        if (colon + 1 < text.length && !text[colon + 1].isWhitespace()) return null
        val key = text.substring(0, colon).trim()
        val value = text.substring(colon + 1).trim()
        return key to value
    }

    private fun unquote(raw: String): String {
        val t = raw.trim()
        return when {
            t.length >= 2 && t.startsWith('"') && t.endsWith('"') -> t.substring(1, t.length - 1)
            t.length >= 2 && t.startsWith('\'') && t.endsWith('\'') -> t.substring(1, t.length - 1)
            else -> t
        }
    }

    private fun normalizeCoreType(rawType: String): String = when (rawType.trim().lowercase(Locale.ROOT)) {
        "armv6m", "cortex-m0", "cortex-m0plus", "cortex-m0+" -> "Armv6m"
        "armv7m", "cortex-m3" -> "Armv7m"
        "armv7em", "cortex-m4", "cortex-m7" -> "Armv7em"
        "armv8m", "cortex-m23", "cortex-m33", "cortex-m55", "cortex-m85" -> "Armv8m"
        "armv7a", "armv8a" -> rawType.trim().replaceFirstChar { it.uppercaseChar() }
        "riscv", "riscv32", "riscv64" -> "Riscv"
        "xtensa" -> "Xtensa"
        else -> rawType.trim().replaceFirstChar { it.uppercaseChar() }
    }

    private fun yamlScalar(value: String): String {
        val safe = value.all { it.isLetterOrDigit() || it in setOf('_', '-', '.') }
        return if (safe && value.isNotEmpty()) value else "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
    }

    private fun formatHex(value: Long): String = "0x" + value.toString(16).padStart(8, '0')
}
