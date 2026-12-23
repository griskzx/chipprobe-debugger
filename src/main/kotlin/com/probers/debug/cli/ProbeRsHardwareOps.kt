package com.probers.debug.cli

import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeTargetSniffResult
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.ProbeRsFlashManifest
import com.probers.debug.project.ProbeRsFlashManifest.FlashImageEntry
import com.probers.debug.project.ProbeRsFlashManifest.FlashImageFormat
import com.probers.debug.project.ProbeRsTargetYamlParser
import com.probers.debug.run.ProbeRsRunnerSync
import com.intellij.util.execution.ParametersListUtil
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Hardware operations backed by `probe-rs` CLI:
 * - Chip NVM/RAM memory map inspection (`probe-rs chip info <CHIP>`)
 * - Two-stage MCU target connection sniffer (USB probe check + SWD/JTAG bus & target memory read)
 * - Multi-mode Flash Erase (Full Chip, First/Second Half 50%, Custom Address Range `[start, start+len)`, Sector/Restore)
 * - Non-destructive Flash Readback / Firmware Dump (`probe-rs read --output ...`)
 */
object ProbeRsHardwareOps {

    enum class StandaloneEraseKind(private val labelKey: String) {
        FULL_CHIP("erase.mode.full"),
        FIRST_HALF("erase.mode.first"),
        SECOND_HALF("erase.mode.second"),
        CUSTOM_RANGE("erase.mode.range");

        val displayName: String get() = message(labelKey)

        override fun toString(): String = displayName
    }

    enum class ReadbackDumpFormat(val cliFormat: String, val extension: String, private val labelKey: String) {
        BINARY("binary", "bin", "readback.format.bin"),
        INTEL_HEX("ihex", "hex", "readback.format.hex");

        val displayName: String get() = message(labelKey)

        override fun toString(): String = displayName
    }

    data class EraseExecutionPlan(
        val title: String,
        val commandArgs: List<String>,
        val tempPayloadFile: File? = null,
        val description: String
    )

    data class CustomFlashStep(
        val label: String,
        val imageFile: File,
        val format: FlashImageFormat,
        val baseAddress: Long?,
        val commandArgs: List<String>
    )

    private val OVERRIDDEN_CUSTOM_FLASH_NO_VAL_FLAGS = setOf(
        "--chip-erase", "--restore-unwritten", "--preverify", "--verify",
        "--reset", "--allow-erase-all", "--connect-under-reset"
    )
    private val OVERRIDDEN_CUSTOM_IMAGE_VAL_FLAGS = setOf(
        "--binary-format", "--base-address", "--skip"
    )

    private data class CliExecOutcome(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false
    )

    private val chipMemoryCache = ConcurrentHashMap<String, ChipTargetMemoryInfo>()
    private val MEMORY_REGION_REGEX = Regex(
        """^\s*(NVM|RAM)\s*:\s*0x([0-9a-fA-F_]+)\.\.0x([0-9a-fA-F_]+)\s*\(([^)]+)\)"""
    )
    private val CORE_LINE_REGEX = Regex("""^\s*-\s*(.+)$""")
    private val READ_WORD_REGEX = Regex("""(?:(?:0x)?[0-9a-f]+:\s*)?(?:0x)?([0-9a-f]{1,8})""", RegexOption.IGNORE_CASE)
    private val BUS_TOPOLOGY = Regex(
        """^(?:Debug Port:\s*(?:DPv\d+|Version\s+\d+)|(?:(?:0x[0-9a-f]+|\d+)\s+)?(?:MemoryAP|Memory Access Port|ROM Table)\b)""",
        RegexOption.IGNORE_CASE
    )
    private val BUS_IDENTIFIER = Regex(
        """\b(?:DPIDR|idcode)\s*[:=]\s*0x[0-9a-f]+|^Memory Map:|^(?:ARM Chip|RISC-V Chip|Xtensa)\b|\bComponent\s+0x[0-9a-f]+|\bDesigner:\s*(?!None\b)[a-z0-9]""",
        RegexOption.IGNORE_CASE
    )

    fun parseHexOrSizeNumber(raw: String): Long? {
        val text = raw.trim().replace("_", "").replace(",", "")
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        if (lower.startsWith("0x")) {
            return lower.removePrefix("0x").toLongOrNull(16)
        }
        val unitMatch = Regex("""^(\d+(?:\.\d+)?)\s*(kib|kb|k|mib|mb|m|b)?$""").matchEntire(lower)
        if (unitMatch != null) {
            val number = unitMatch.groupValues[1].toDoubleOrNull() ?: return null
            val mult = when (unitMatch.groupValues[2]) {
                "kib", "kb", "k" -> 1024.0
                "mib", "mb", "m" -> 1024.0 * 1024.0
                else -> 1.0
            }
            return (number * mult).toLong()
        }
        return lower.toLongOrNull()
    }

    fun formatByteSize(bytes: Long): String = ChipMemoryRegion.formatSize(bytes)

    fun parseChipMemoryInfo(fallbackChipName: String, rawOutput: String): ChipTargetMemoryInfo? {
        val lines = rawOutput.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        var chipTitle = fallbackChipName.trim()
        val cores = mutableListOf<String>()
        val nvmRegions = mutableListOf<ChipMemoryRegion>()
        val ramRegions = mutableListOf<ChipMemoryRegion>()
        var inCores = false

        for ((idx, line) in lines.withIndex()) {
            if (idx == 0 && !line.contains(':') && !line.startsWith("-")) {
                chipTitle = line.trim()
                continue
            }
            if (line.trim().startsWith("Cores")) {
                inCores = true
                continue
            }
            val regionMatch = MEMORY_REGION_REGEX.find(line)
            if (regionMatch != null) {
                inCores = false
                val kind = regionMatch.groupValues[1].uppercase(Locale.ROOT)
                val start = regionMatch.groupValues[2].replace("_", "").toLongOrNull(16) ?: continue
                val end = regionMatch.groupValues[3].replace("_", "").toLongOrNull(16) ?: continue
                if (end <= start) continue
                val displaySize = regionMatch.groupValues[4].trim()
                val region = ChipMemoryRegion(
                    kind = kind,
                    startAddress = start,
                    endAddress = end,
                    sizeBytes = end - start,
                    displaySize = displaySize
                )
                if (kind == "NVM") nvmRegions.add(region) else ramRegions.add(region)
                continue
            }
            if (inCores) {
                val coreMatch = CORE_LINE_REGEX.find(line)
                if (coreMatch != null) {
                    cores.add(coreMatch.groupValues[1].trim())
                } else if (!line.startsWith(" ")) {
                    inCores = false
                }
            }
        }

        if (nvmRegions.isEmpty() && ramRegions.isEmpty() && cores.isEmpty()) return null
        return ChipTargetMemoryInfo(
            chipName = chipTitle.ifBlank { fallbackChipName },
            cores = cores,
            nvmRegions = nvmRegions,
            ramRegions = ramRegions
        )
    }

    /**
     * Resolves chip cores and Flash/RAM memory regions.
     *
     * When [chipDescriptionPath] (or `PROBE_RS_CHIP_DESCRIPTION_PATH` in [customEnv]) points to an
     * existing custom target YAML file, parses that YAML directly because `probe-rs chip info`
     * only inspects the built-in chip registry and does not accept `--chip-description-path`.
     */
    fun getChipMemoryInfo(
        chipName: String,
        probeRsExecutable: String = "probe-rs",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null,
        chipDescriptionPath: String? = null
    ): ChipTargetMemoryInfo? {
        val trimmedChip = chipName.trim()
        if (trimmedChip.isEmpty()) return null

        val effectiveYaml = resolveCustomYamlFile(chipDescriptionPath, customEnv, baseDir)
        if (effectiveYaml != null) {
            val yamlCacheKey = "yaml::${effectiveYaml.absolutePath}::${effectiveYaml.lastModified()}::${trimmedChip.lowercase(Locale.ROOT)}"
            chipMemoryCache[yamlCacheKey]?.let { return it }
            val parsed = ProbeRsTargetYamlParser.parseFile(effectiveYaml)?.toChipMemoryInfo(trimmedChip)
            if (parsed != null) {
                chipMemoryCache[yamlCacheKey] = parsed
            }
            return parsed
        }

        val resolvedExe = ProbeRsCliService.resolveExecutable(probeRsExecutable, customEnv, passParentEnvs, baseDir)
        val exeFile = File(resolvedExe)
        if (!exeFile.isAbsolute && exeFile.parent == null) return null

        val cacheKey = "$resolvedExe::${trimmedChip.lowercase(Locale.ROOT)}"
        chipMemoryCache[cacheKey]?.let { return it }

        val outcome = runCli(
            args = listOf(resolvedExe, "chip", "info", trimmedChip),
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workDir = baseDir,
            timeoutSeconds = 6
        )
        if (outcome.exitCode != 0) return null
        val parsed = parseChipMemoryInfo(trimmedChip, outcome.output) ?: return null
        chipMemoryCache[cacheKey] = parsed
        return parsed
    }

    internal fun resolveCustomYamlFile(
        chipDescriptionPath: String?,
        customEnv: Map<String, String>,
        baseDir: File?
    ): File? {
        val raw = chipDescriptionPath?.trim()?.takeIf(String::isNotEmpty)
            ?: customEnv["PROBE_RS_CHIP_DESCRIPTION_PATH"]?.trim()?.takeIf(String::isNotEmpty)
            ?: return null
        val candidate = File(raw)
        val resolved = if (candidate.isAbsolute || baseDir == null) candidate else baseDir.resolve(raw).normalize()
        return resolved.takeIf(File::isFile)
    }

    /**
     * Two-stage MCU connection sniffer:
     * 1. Verifies USB Debug Probe detection (`probe-rs list`).
     * 2. Probes SWD/JTAG bus (`probe-rs info`) and, when a target chip is selected, performs
     *    a non-destructive 32-bit word read (`probe-rs read`) to confirm actual MCU attachment.
     */
    fun sniffTargetConnection(
        chipName: String,
        probeSelector: String,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        probeRsExecutable: String = "probe-rs",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null,
        chipDescriptionPath: String? = null
    ): ProbeTargetSniffResult {
        val scan = ProbeRsCliService.scanProbes(
            probeRsExecutable = probeRsExecutable,
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workingDir = baseDir
        )
        if (scan.errorMessage != null) {
            return ProbeTargetSniffResult(
                probeFound = false,
                mcuConnected = false,
                connectedProbes = emptyList(),
                selectedProbeLabel = message("probe.unavailable"),
                detectedDetails = emptyList(),
                chipMemoryInfo = null,
                summaryTitle = message("probe.start.failed"),
                diagnosticAdvice = scan.errorMessage,
                rawOutput = scan.errorMessage
            )
        }

        if (scan.probes.isEmpty()) {
            return ProbeTargetSniffResult(
                probeFound = false,
                mcuConnected = false,
                connectedProbes = emptyList(),
                selectedProbeLabel = message("probe.none.usb"),
                detectedDetails = emptyList(),
                chipMemoryInfo = null,
                summaryTitle = message("probe.none"),
                diagnosticAdvice = message("probe.none.advice"),
                rawOutput = message("probe.none.raw")
            )
        }

        val resolvedExe = scan.resolvedExecutable
        val matchedProbe = if (probeSelector.isNotBlank()) {
            scan.probes.firstOrNull { it.probeSelector == probeSelector.trim() }
        } else {
            scan.probes.firstOrNull()
        }
        val activeSelector = probeSelector.trim().ifBlank { matchedProbe?.probeSelector.orEmpty() }
        val selectedLabel = matchedProbe?.displayLabel
            ?: if (probeSelector.isNotBlank()) message("probe.offline", probeSelector) else scan.probes.first().displayLabel

        if (probeSelector.isNotBlank() && matchedProbe == null) {
            return ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = false,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = scan.probes.map { message("probe.online", it.displayLabel) },
                chipMemoryInfo = null,
                summaryTitle = message("probe.offline.title"),
                diagnosticAdvice = message("probe.mismatch", scan.probes.size, probeSelector),
                rawOutput = scan.probes.joinToString("\n") { it.rawLine }
            )
        }

        val trimmedChip = chipName.trim()
        val memInfo = if (trimmedChip.isNotEmpty()) {
            getChipMemoryInfo(trimmedChip, resolvedExe, customEnv, passParentEnvs, baseDir, chipDescriptionPath)
        } else null

        val commonProbeFlags = buildList {
            if (!chipDescriptionPath.isNullOrBlank()) {
                add("--chip-description-path")
                add(chipDescriptionPath.trim())
            }
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (activeSelector.isNotBlank()) {
                add("--probe")
                add(activeSelector)
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
        }

        // Verbose info enumerates the bus directly, including chips without automatic YAML identification.
        val infoArgs = listOf(resolvedExe, "info", "--verbose") + commonProbeFlags
        val infoOutcome = runCli(infoArgs, customEnv, passParentEnvs, baseDir, timeoutSeconds = 10)
        val busDetected = hasDetectedBusTarget(infoOutcome.output)
        val details = mutableListOf<String>()

        // Stage 2B: Exact chip attach + non-destructive 4-byte memory read when chip is configured
        var chipReadSucceeded = false
        var chipReadOutput = ""
        if (trimmedChip.isNotEmpty()) {
            val probeAddr = memInfo?.ramRegions?.firstOrNull()?.startAddress
                ?: memInfo?.primaryFlashRegion?.startAddress
                ?: 0xE000ED00L
            val addrHex = "0x%08X".format(probeAddr)
            val readArgs = buildList {
                add(resolvedExe)
                add("read")
                add("--chip")
                add(trimmedChip)
                addAll(commonProbeFlags)
                add("--format")
                add("simple-hex")
                add("b32")
                add(addrHex)
                add("1")
            }
            val readOutcome = runCli(readArgs, customEnv, passParentEnvs, baseDir, timeoutSeconds = 8)
            chipReadOutput = readOutcome.output
            if (readOutcome.exitCode == 0) {
                chipReadSucceeded = true
                val word = chipReadOutput.lineSequence().mapNotNull {
                    READ_WORD_REGEX.matchEntire(it.trim())?.groupValues?.get(1)
                }.firstOrNull()
                val sample = word?.let { " @ $addrHex = 0x${it.uppercase(Locale.ROOT).padStart(8, '0')}" }.orEmpty()
                details.add(message("probe.handshake", trimmedChip, sample))
            }
        }

        val showBusInfo = infoOutcome.exitCode == 0 || !chipReadSucceeded
        if (showBusInfo) details.addAll(extractBusDetails(infoOutcome.output))
        if (memInfo != null) {
            if (memInfo.cores.isNotEmpty()) {
                details.add(message("probe.cores", memInfo.cores.joinToString(", ")))
            }
            if (memInfo.programFlashExtents.isNotEmpty()) {
                details.add(message("probe.flash", memInfo.programFlashExtents.joinToString { it.formattedRange }))
            }
            if (memInfo.totalRamBytes > 0) {
                details.add(message("probe.ram", formatByteSize(memInfo.totalRamBytes)))
            }
        }

        val combinedRaw = buildString {
            if (showBusInfo) {
                appendLine("=== probe-rs info --verbose (${protocol.displayName}, ${speedKhz} kHz) ===")
                appendLine(infoOutcome.output.trim().ifEmpty { message("probe.empty.output") })
            }
            if (trimmedChip.isNotEmpty()) {
                if (showBusInfo) appendLine()
                appendLine("=== probe-rs read ($trimmedChip) ===")
                appendLine(chipReadOutput.trim().ifEmpty { message("probe.empty.output") })
            }
        }.trim()

        return when {
            chipReadSucceeded -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = true,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = memInfo,
                summaryTitle = message("probe.ready", trimmedChip),
                diagnosticAdvice = message("probe.ready.details", trimmedChip),
                rawOutput = combinedRaw
            )
            busDetected && trimmedChip.isNotEmpty() -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = true,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = memInfo,
                summaryTitle = message("probe.partial", trimmedChip),
                diagnosticAdvice = message("probe.partial.details", trimmedChip),
                rawOutput = combinedRaw
            )
            busDetected -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = true,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = null,
                summaryTitle = message("probe.bus.ready"),
                diagnosticAdvice = message("probe.bus.advice"),
                rawOutput = combinedRaw
            )
            else -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = false,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = memInfo,
                summaryTitle = message("probe.no.target"),
                diagnosticAdvice = message("probe.no.target.details", selectedLabel, protocol.displayName) +
                    message("probe.diagnostics") +
                    message("probe.check.power") +
                    message("probe.check.wiring") +
                    message("probe.check.reset") +
                    message("probe.check.speed", speedKhz),
                rawOutput = combinedRaw
            )
        }
    }

    private fun busLines(output: String): Sequence<String> = output.lineSequence().map { line ->
        line.trimEnd().trimStart { it.isWhitespace() || it in "│├└─" }
    }

    internal fun hasDetectedBusTarget(infoOutput: String): Boolean = busLines(infoOutput).any {
        BUS_TOPOLOGY.containsMatchIn(it) || BUS_IDENTIFIER.containsMatchIn(it)
    }

    internal fun extractBusDetails(infoOutput: String): List<String> {
        val (topology, other) = busLines(infoOutput).distinct().partition(BUS_TOPOLOGY::containsMatchIn)
        val details = other.filter { line ->
            BUS_IDENTIFIER.containsMatchIn(line) || line.startsWith("RISC-V", ignoreCase = true) ||
                line.contains("Part:", ignoreCase = true) || line.contains("ROM Table", ignoreCase = true) ||
                line.contains("Cortex-", ignoreCase = true)
        }
        return (topology + details).take(6)
    }

    /**
     * Builds CLI arguments for `probe-rs download` incorporating the configured `FlashEraseMode`,
     * `preverify`, `verify`, `connectUnderReset`, and `allowEraseAll`.
     */
    fun buildFlashDownloadArgs(
        chip: String,
        elfPath: String,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        eraseMode: FlashEraseMode = FlashEraseMode.SECTOR_ERASE,
        preverify: Boolean = false,
        verify: Boolean = true,
        allowEraseAll: Boolean = false,
        chipDescriptionPath: String? = null,
        extraArgs: String = ""
    ): List<String> = buildList {
        add("download")
        add("--chip")
        add(chip)
        if (!chipDescriptionPath.isNullOrBlank()) {
            add("--chip-description-path")
            add(chipDescriptionPath.trim())
        }
        add("--protocol")
        add(protocol.dapValue.lowercase(Locale.ROOT))
        if (speedKhz > 0) {
            add("--speed")
            add(speedKhz.toString())
        }
        if (!probeSelector.isNullOrBlank()) {
            add("--probe")
            add(probeSelector.trim())
        }
        if (connectUnderReset) {
            add("--connect-under-reset")
        }
        if (allowEraseAll) {
            add("--allow-erase-all")
        }
        when (eraseMode) {
            FlashEraseMode.FULL_CHIP_ERASE -> add("--chip-erase")
            FlashEraseMode.RESTORE_UNWRITTEN -> add("--restore-unwritten")
            FlashEraseMode.SECTOR_ERASE -> Unit
        }
        if (preverify) {
            add("--preverify")
        }
        if (verify) {
            add("--verify")
        }
        ProbeRsRunnerSync.appendFilteredExtraArgs(
            dest = this,
            subcommand = "download",
            rawExtraArgs = extraArgs,
            hasChipDescriptionPath = !chipDescriptionPath.isNullOrBlank()
        )
        add(elfPath)
    }

    /**
     * Builds CLI arguments for `probe-rs download` for a custom firmware/data image (`.bin`, `.hex`,
     * `.elf`, or `.uf2`). Automatically emits `--binary-format`, `--base-address`, and `--skip` for
     * raw binary images and strips conflicting image/erase flags from `extraArgs`.
     */
    fun buildCustomImageDownloadArgs(
        chip: String,
        imagePath: String,
        format: FlashImageFormat = FlashImageFormat.AUTO,
        baseAddress: Long? = null,
        skipBytes: Long = 0L,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        eraseMode: FlashEraseMode = FlashEraseMode.RESTORE_UNWRITTEN,
        preverify: Boolean = false,
        verify: Boolean = true,
        allowEraseAll: Boolean = false,
        resetAfter: Boolean = false,
        chipDescriptionPath: String? = null,
        extraArgs: String = ""
    ): List<String> {
        val trimmedChip = chip.trim()
        require(trimmedChip.isNotEmpty()) { message("chip.required") }
        val trimmedPath = imagePath.trim()
        require(trimmedPath.isNotEmpty()) { message("hw.flash.choose.file") }

        val effectiveFormat = FlashImageFormat.resolveEffective(format, trimmedPath)
        if (effectiveFormat == FlashImageFormat.BIN) {
            require(baseAddress != null && baseAddress >= 0L) {
                message("hw.flash.bin.address.required", File(trimmedPath).name.ifEmpty { trimmedPath })
            }
            require(skipBytes >= 0L) {
                message("hw.flash.skip.negative")
            }
        }

        val sanitizedExtra = stripFlags(
            extraArgs,
            noValFlags = OVERRIDDEN_CUSTOM_FLASH_NO_VAL_FLAGS,
            withValFlags = OVERRIDDEN_CUSTOM_IMAGE_VAL_FLAGS
        )

        return buildList {
            add("download")
            add("--chip")
            add(trimmedChip)
            if (!chipDescriptionPath.isNullOrBlank()) {
                add("--chip-description-path")
                add(chipDescriptionPath.trim())
            }
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (!probeSelector.isNullOrBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
            if (allowEraseAll) {
                add("--allow-erase-all")
            }
            when (eraseMode) {
                FlashEraseMode.FULL_CHIP_ERASE -> add("--chip-erase")
                FlashEraseMode.RESTORE_UNWRITTEN -> add("--restore-unwritten")
                FlashEraseMode.SECTOR_ERASE -> Unit
            }
            if (preverify) {
                add("--preverify")
            }
            if (verify) {
                add("--verify")
            }
            if (resetAfter) {
                add("--reset")
            }
            when (effectiveFormat) {
                FlashImageFormat.BIN -> {
                    add("--binary-format")
                    add("bin")
                    add("--base-address")
                    add("0x%08X".format(baseAddress!!))
                    if (skipBytes > 0L) {
                        add("--skip")
                        add(skipBytes.toString())
                    }
                }
                FlashImageFormat.HEX -> {
                    add("--binary-format")
                    add("hex")
                }
                FlashImageFormat.UF2 -> {
                    add("--binary-format")
                    add("uf2")
                }
                FlashImageFormat.ELF -> {
                    if (format == FlashImageFormat.ELF) {
                        add("--binary-format")
                        add("elf")
                    }
                }
                FlashImageFormat.AUTO -> Unit
            }
            ProbeRsRunnerSync.appendFilteredExtraArgs(
                dest = this,
                subcommand = "download",
                rawExtraArgs = sanitizedExtra,
                hasChipDescriptionPath = !chipDescriptionPath.isNullOrBlank()
            )
            add(trimmedPath)
        }
    }

    /**
     * Builds an ordered sequence of `probe-rs download` steps for one or more custom images.
     *
     * Safety invariants across multi-image batches:
     * - When [eraseMode] is [FlashEraseMode.FULL_CHIP_ERASE], only the first step receives
     *   `--chip-erase`; subsequent steps fall back to `--restore-unwritten` so earlier images are
     *   never wiped.
     * - When [resetAfter] is true, only the final step receives `--reset`.
     */
    fun buildCustomFlashBatchPlan(
        chip: String,
        entries: List<FlashImageEntry>,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        eraseMode: FlashEraseMode = FlashEraseMode.RESTORE_UNWRITTEN,
        preverify: Boolean = false,
        verify: Boolean = true,
        allowEraseAll: Boolean = false,
        resetAfter: Boolean = true,
        chipDescriptionPath: String? = null,
        extraArgs: String = ""
    ): List<CustomFlashStep> {
        val enabled = entries.filter { it.enabled }
        require(enabled.isNotEmpty()) { message("hw.flash.none.selected") }
        return enabled.mapIndexed { index, entry ->
            val stepErase = if (eraseMode == FlashEraseMode.FULL_CHIP_ERASE && index > 0) {
                FlashEraseMode.RESTORE_UNWRITTEN
            } else {
                eraseMode
            }
            val stepReset = resetAfter && index == enabled.lastIndex
            val effectiveFormat = entry.effectiveFormat
            val label = if (effectiveFormat == FlashImageFormat.BIN && entry.baseAddress != null) {
                "${entry.displayName} @ 0x%08X".format(entry.baseAddress)
            } else {
                entry.displayName
            }
            val args = buildCustomImageDownloadArgs(
                chip = chip,
                imagePath = entry.resolvedFile.absolutePath,
                format = entry.format,
                baseAddress = entry.baseAddress,
                skipBytes = entry.skipBytes,
                probeSelector = probeSelector,
                protocol = protocol,
                speedKhz = speedKhz,
                connectUnderReset = connectUnderReset,
                eraseMode = stepErase,
                preverify = preverify,
                verify = verify,
                allowEraseAll = allowEraseAll,
                resetAfter = stepReset,
                chipDescriptionPath = chipDescriptionPath,
                extraArgs = extraArgs
            )
            CustomFlashStep(
                label = label,
                imageFile = entry.resolvedFile,
                format = effectiveFormat,
                baseAddress = if (effectiveFormat == FlashImageFormat.BIN) entry.baseAddress else null,
                commandArgs = args
            )
        }
    }

    /**
     * Builds CLI arguments for `probe-rs verify` to compare a firmware image against on-chip Flash
     * without erasing or writing target memory. Supports ELF, Intel HEX, UF2, and raw `.bin`
     * images (with `--base-address` and optional `--skip`). Incompatible flash-write and run-only
     * flags in `extraArgs` are filtered out automatically.
     */
    fun buildFlashVerifyArgs(
        chip: String,
        firmwarePath: String,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        chipDescriptionPath: String? = null,
        extraArgs: String = "",
        binaryFormat: FlashImageFormat = FlashImageFormat.AUTO,
        baseAddress: Long? = null,
        skipBytes: Long = 0L
    ): List<String> {
        val trimmedChip = chip.trim()
        require(trimmedChip.isNotEmpty()) { message("chip.required") }
        val trimmedPath = firmwarePath.trim()
        require(trimmedPath.isNotEmpty()) { message("hw.verify.choose") }
        val effectiveFormat = FlashImageFormat.resolveEffective(binaryFormat, trimmedPath)
        if (effectiveFormat == FlashImageFormat.BIN) {
            require(baseAddress != null && baseAddress >= 0L) {
                message("hw.flash.bin.address.required", File(trimmedPath).name.ifEmpty { trimmedPath })
            }
            require(skipBytes >= 0L) {
                message("hw.flash.skip.negative")
            }
        }
        val sanitizedExtra = stripFlags(
            extraArgs,
            noValFlags = emptySet(),
            withValFlags = OVERRIDDEN_CUSTOM_IMAGE_VAL_FLAGS
        )
        return buildList {
            add("verify")
            add("--chip")
            add(trimmedChip)
            if (!chipDescriptionPath.isNullOrBlank()) {
                add("--chip-description-path")
                add(chipDescriptionPath.trim())
            }
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (!probeSelector.isNullOrBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
            when (effectiveFormat) {
                FlashImageFormat.BIN -> {
                    add("--binary-format")
                    add("bin")
                    add("--base-address")
                    add("0x%08X".format(baseAddress!!))
                    if (skipBytes > 0L) {
                        add("--skip")
                        add(skipBytes.toString())
                    }
                }
                FlashImageFormat.HEX -> {
                    add("--binary-format")
                    add("hex")
                }
                FlashImageFormat.UF2 -> {
                    add("--binary-format")
                    add("uf2")
                }
                FlashImageFormat.ELF -> {
                    if (binaryFormat == FlashImageFormat.ELF) {
                        add("--binary-format")
                        add("elf")
                    }
                }
                FlashImageFormat.AUTO -> Unit
            }
            ProbeRsRunnerSync.appendFilteredExtraArgs(
                dest = this,
                subcommand = "verify",
                rawExtraArgs = sanitizedExtra,
                hasChipDescriptionPath = !chipDescriptionPath.isNullOrBlank()
            )
            add(trimmedPath)
        }
    }

    private fun stripFlags(rawArgs: String, noValFlags: Set<String>, withValFlags: Set<String>): String {
        val tokens = ParametersListUtil.parse(rawArgs.trim())
        if (tokens.isEmpty()) return ""
        val out = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            val eq = token.indexOf('=')
            val flag = if (eq > 0 && token.startsWith("--")) token.substring(0, eq) else token
            when {
                flag in noValFlags -> i++
                flag in withValFlags -> i += if (eq > 0) 1 else 2
                else -> {
                    out.add(token)
                    i++
                }
            }
        }
        return ParametersListUtil.join(out)
    }

    /**
     * Injects `--probe <probeSelector>` immediately after the `probe-rs` subcommand when no
     * `--probe` flag is already present and [probeSelector] is non-blank.
     */
    fun withProbeSelector(args: List<String>, probeSelector: String): List<String> {
        val selector = probeSelector.trim()
        if (selector.isEmpty() || args.isEmpty()) return args
        if (args.any { it == "--probe" || it.startsWith("--probe=") }) return args
        return buildList(args.size + 2) {
            add(args.first())
            add("--probe")
            add(selector)
            addAll(args.drop(1))
        }
    }

    /**
     * Prepares an execution plan for Full Chip, First-Half 50%, Second-Half 50%, or Custom Address Range erase.
     * For partial/range erases, creates a `0xFF`-filled binary payload and uses
     * `probe-rs download --binary-format bin --base-address <start> --restore-unwritten`
     * so untouched bytes in partially-overlapping edge sectors are preserved!
     */
    fun createStandaloneErasePlan(
        chip: String,
        kind: StandaloneEraseKind,
        primaryFlashRegion: ChipMemoryRegion? = null,
        customStartAddress: Long? = null,
        customSizeBytes: Long? = null,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        allowEraseAll: Boolean = false,
        verifyAfterErase: Boolean = false,
        memoryInfo: ChipTargetMemoryInfo? = null,
        chipDescriptionPath: String? = null
    ): EraseExecutionPlan {
        val trimmedChip = chip.trim()
        require(trimmedChip.isNotEmpty()) { message("chip.required") }

        val commonFlags = buildList {
            add("--chip")
            add(trimmedChip)
            if (!chipDescriptionPath.isNullOrBlank()) {
                add("--chip-description-path")
                add(chipDescriptionPath.trim())
            }
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (!probeSelector.isNullOrBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
            if (allowEraseAll) {
                add("--allow-erase-all")
            }
        }

        if (kind == StandaloneEraseKind.FULL_CHIP) {
            return EraseExecutionPlan(
                title = message("erase.title.all", trimmedChip),
                commandArgs = listOf("erase") + commonFlags,
                tempPayloadFile = null,
                description = message("erase.full.details", trimmedChip)
            )
        }

        val ranges = if (kind == StandaloneEraseKind.CUSTOM_RANGE) {
            val start = requireNotNull(customStartAddress) { message("range.start.required") }
            val size = requireNotNull(customSizeBytes) { message("range.length.required") }
            require(start >= 0 && size in 1..(Long.MAX_VALUE - start)) { message("range.invalid") }
            listOf(ChipMemoryRegion("NVM", start, start + size, size, formatByteSize(size)))
        } else {
            val info = memoryInfo ?: ChipTargetMemoryInfo(trimmedChip, emptyList(), listOfNotNull(primaryFlashRegion), emptyList())
            info.flashHalf(second = kind == StandaloneEraseKind.SECOND_HALF).also {
                require(it.isNotEmpty()) { message("erase.no.extent", trimmedChip) }
            }
        }
        val rangeSize = ranges.sumOf { it.sizeBytes }
        require(rangeSize in 1L..(64L * 1024L * 1024L)) {
            message("erase.size.limit", rangeSize)
        }

        val contiguous = ranges.size == 1
        val payloadFile = File.createTempFile("chipprobe-erase-0xff-", if (contiguous) ".bin" else ".hex")
        payloadFile.deleteOnExit()
        if (contiguous) payloadFile.outputStream().buffered().use { out ->
            val chunk = ByteArray(minOf(rangeSize, 64L * 1024L).toInt()) { 0xFF.toByte() }
            var remaining = rangeSize
            while (remaining > 0L) {
                val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                out.write(chunk, 0, toWrite)
                remaining -= toWrite
            }
        } else writeSparseEraseHex(payloadFile, ranges)
        val rangeText = ranges.joinToString { it.formattedRange }
        val args = buildList {
            add("download")
            addAll(commonFlags)
            add("--binary-format")
            add(if (contiguous) "bin" else "hex")
            if (contiguous) {
                add("--base-address")
                add("0x%08X".format(ranges.first().startAddress))
            }
            add("--restore-unwritten")
            if (verifyAfterErase) {
                add("--verify")
            }
            add(payloadFile.absolutePath)
        }
        return EraseExecutionPlan(
            title = message("erase.title.range", trimmedChip, rangeText),
            commandArgs = args,
            tempPayloadFile = payloadFile,
            description = message("erase.range.details", trimmedChip, rangeText)
        )
    }

    // Intel HEX can describe separate banks in one download without filling an address hole.
    private fun writeSparseEraseHex(file: File, ranges: List<ChipMemoryRegion>) {
        file.bufferedWriter(Charsets.US_ASCII).use { out ->
            var upper = -1L
            for (range in ranges) {
                require(range.endAddress <= 0x1_0000_0000L) { message("ihex.overflow") }
                var address = range.startAddress
                while (address < range.endAddress) {
                    val high = address ushr 16
                    if (high != upper) {
                        upper = high
                        val checksum = -(2 + 4 + (high ushr 8).toInt() + high.toInt()) and 255
                        out.appendLine(":02000004%04X%02X".format(high, checksum))
                    }
                    val low = (address and 0xffff).toInt()
                    val length = minOf(range.endAddress - address, 64L, (65536 - low).toLong()).toInt()
                    val checksum = -(length + (low ushr 8) + low + 255 * length) and 255
                    out.appendLine(":%02X%04X00%s%02X".format(length, low, "FF".repeat(length), checksum))
                    address += length
                }
            }
            out.appendLine(":00000001FF")
        }
    }

    /**
     * Builds CLI arguments to read back / backup on-chip Flash memory to a `.bin` or `.hex` file.
     */
    fun buildFlashReadbackArgs(
        chip: String,
        startAddress: Long,
        sizeBytes: Long,
        outputFile: File,
        format: ReadbackDumpFormat = ReadbackDumpFormat.BINARY,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        chipDescriptionPath: String? = null
    ): List<String> {
        require(chip.isNotBlank()) { message("chip.required") }
        require(sizeBytes in 1L..(64L * 1024L * 1024L)) { message("readback.size.limit") }
        return buildList {
            add("read")
            add("--chip")
            add(chip.trim())
            if (!chipDescriptionPath.isNullOrBlank()) {
                add("--chip-description-path")
                add(chipDescriptionPath.trim())
            }
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (!probeSelector.isNullOrBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
            add("--format")
            add(format.cliFormat)
            add("--output")
            add(outputFile.absolutePath)
            add("b8")
            add("0x%08X".format(startAddress))
            add(sizeBytes.toString())
        }
    }

    private fun runCli(
        args: List<String>,
        customEnv: Map<String, String>,
        passParentEnvs: Boolean,
        workDir: File?,
        timeoutSeconds: Long
    ): CliExecOutcome {
        return try {
            val pb = ProcessBuilder(args)
            if (workDir != null && workDir.isDirectory) {
                pb.directory(workDir)
            }
            val env = ProbeRsCliService.buildEffectiveEnvironment(customEnv, passParentEnvs)
            pb.environment().clear()
            pb.environment().putAll(env)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val outBuf = StringBuilder()
            val reader = Thread({
                runCatching {
                    proc.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                        outBuf.append(line).append('\n')
                    }
                }
            }, "chipprobe-cli-reader").apply { isDaemon = true; start() }
            val done = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                reader.join(300)
                CliExecOutcome(-1, outBuf.toString(), timedOut = true)
            } else {
                reader.join(500)
                CliExecOutcome(proc.exitValue(), outBuf.toString())
            }
        } catch (t: Throwable) {
            CliExecOutcome(-1, t.message ?: t.javaClass.simpleName)
        }
    }
}
