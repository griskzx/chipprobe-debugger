package com.probers.debug.model

import com.probers.debug.i18n.ChipProbeBundle.message
enum class DebugSessionMode {
    LAUNCH,
    ATTACH
}

internal val ProbeRsLaunchSettings.reflashesOnStart: Boolean
    get() = mode == DebugSessionMode.LAUNCH && flashingEnabled

enum class FlashEraseMode(private val labelKey: String) {
    SECTOR_ERASE("flash.mode.sector"),
    RESTORE_UNWRITTEN("flash.mode.restore"),
    FULL_CHIP_ERASE("flash.mode.all");

    val displayName: String get() = message(labelKey)

    override fun toString(): String = displayName

    companion object {
        fun fromNameOrDefault(name: String?): FlashEraseMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: SECTOR_ERASE
    }
}

enum class ProbeRsToolchainMode(private val labelKey: String) {
    AUTO_OR_MANAGED("tool.mode.auto"),
    IDE_MANAGED("tool.mode.managed"),
    CUSTOM_PATH("tool.mode.custom");

    val displayName: String get() = message(labelKey)

    override fun toString(): String = displayName

    companion object {
        fun fromNameOrDefault(name: String?): ProbeRsToolchainMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO_OR_MANAGED
    }
}

enum class WireProtocol(val dapValue: String, val displayName: String) {
    SWD("Swd", "SWD"),
    JTAG("Jtag", "JTAG");

    companion object {
        fun fromDapValue(value: String?): WireProtocol =
            entries.firstOrNull { it.dapValue.equals(value, ignoreCase = true) } ?: SWD
    }
}

enum class RttDataFormat(val dapValue: String, private val labelKey: String) {
    DEFMT("Defmt", "format.defmt"),
    STRING("String", "format.text"),
    BINARY_LE("BinaryLE", "format.hex");

    val displayName: String get() = message(labelKey)

    companion object {
        fun fromDapValue(value: String?): RttDataFormat =
            entries.firstOrNull { it.dapValue.equals(value, ignoreCase = true) } ?: DEFMT
    }
}

data class RttChannelConfig(
    val channelNumber: Int = 0,
    val channelName: String = "",
    val dataFormat: RttDataFormat = RttDataFormat.DEFMT,
    val showTimestamps: Boolean = true
)

data class ProbeInfo(
    val identifier: String,
    val vendorId: String,
    val productId: String,
    val serialNumber: String?,
    val probeSelector: String,
    val rawLine: String
) {
    val displayLabel: String
        get() = buildString {
            append(identifier)
            append(" [")
            append(probeSelector)
            append("]")
        }
}

data class ProbeChipTarget(
    val name: String,
    val series: String
)

data class ChipMemoryRegion(
    val kind: String, // "NVM" or "RAM"
    val startAddress: Long,
    val endAddress: Long,
    val sizeBytes: Long,
    val displaySize: String
) {
    val formattedRange: String
        get() = "0x%08X..0x%08X (%s)".format(startAddress, endAddress, displaySize)

    fun slice(start: Long, end: Long): ChipMemoryRegion =
        copy(startAddress = start, endAddress = end, sizeBytes = end - start, displaySize = formatSize(end - start))

    companion object {
        fun formatSize(bytes: Long): String = when {
            bytes >= 1_048_576 -> "%.1f MiB".format(java.util.Locale.ROOT, bytes / 1_048_576.0)
            bytes >= 1024 && bytes % 1024 == 0L -> "${bytes / 1024} KiB"
            bytes >= 1024 -> "%.1f KiB".format(java.util.Locale.ROOT, bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}

data class ChipTargetMemoryInfo(
    val chipName: String,
    val cores: List<String>,
    val nvmRegions: List<ChipMemoryRegion>,
    val ramRegions: List<ChipMemoryRegion>
) {
    val programFlashExtents = identifyProgramFlash()
    val mappedRamRegions = mergeRegions(ramRegions, joinAdjacent = false)

    val totalFlashBytes: Long
        get() = programFlashExtents.sumOf { it.sizeBytes }

    val totalRamBytes: Long
        get() = mappedRamRegions.sumOf { it.sizeBytes }

    val primaryFlashRegion: ChipMemoryRegion?
        get() = programFlashExtents.firstOrNull()

    /** Split by programmable bytes; an address hole is never part of either half. */
    fun flashHalf(second: Boolean): List<ChipMemoryRegion> {
        val midpoint = totalFlashBytes / 2
        val start = if (second) midpoint else 0
        val end = if (second) totalFlashBytes else midpoint
        var offset = 0L
        return buildList {
            for (bank in programFlashExtents) {
                val lo = maxOf(0L, start - offset)
                val hi = minOf(bank.sizeBytes, end - offset)
                if (lo < hi) add(bank.slice(bank.startAddress + lo, bank.startAddress + hi))
                offset += bank.sizeBytes
            }
        }
    }

    private fun identifyProgramFlash(): List<ChipMemoryRegion> {
        // probe-rs 0.32 labels program Flash, OTP, aliases and external memory alike as NVM.
        val family = chipName.uppercase(java.util.Locale.ROOT)
        val base = 0x0800_0000L
        val bank1 = nvmRegions.firstOrNull { it.startAddress == base }
        if (!family.startsWith("STM32") || bank1 == null) {
            return listOfNotNull(mergeRegions(nvmRegions, joinAdjacent = true).maxByOrNull { it.sizeBytes })
        }
        // STM32L1 EEPROM can touch the final program bank, so classify raw slots before merging.
        // Smaller-density H7 and U5 variants retain the Bank 2 address of the full-density part.
        val fixedBank2 = when {
            family.startsWith("STM32H7") -> 0x0810_0000L
            family.startsWith("STM32U5") -> 0x0820_0000L
            else -> null
        }
        val banks = nvmRegions.filter { region ->
            when {
                region == bank1 -> true
                region.startAddress > base && region.startAddress <= bank1.endAddress ->
                    region.sizeBytes == bank1.sizeBytes ||
                        (family.startsWith("STM32F1") && region.sizeBytes == bank1.sizeBytes / 2)
                fixedBank2 != null && region.startAddress == fixedBank2 ->
                    region.sizeBytes in bank1.sizeBytes..(fixedBank2 - base)
                else -> false
            }
        }
        return mergeRegions(banks, joinAdjacent = true)
    }

    private fun mergeRegions(regions: List<ChipMemoryRegion>, joinAdjacent: Boolean): List<ChipMemoryRegion> {
        val merged = mutableListOf<ChipMemoryRegion>()
        for (region in regions.sortedBy { it.startAddress }) {
            val previous = merged.lastOrNull()
            if (previous == null || region.startAddress > previous.endAddress ||
                (!joinAdjacent && region.startAddress == previous.endAddress)) {
                merged += region
            } else if (region.endAddress > previous.endAddress) {
                merged[merged.lastIndex] = previous.slice(previous.startAddress, region.endAddress)
            }
        }
        return merged
    }
}

data class ProbeTargetSniffResult(
    val probeFound: Boolean,
    val mcuConnected: Boolean,
    val connectedProbes: List<ProbeInfo>,
    val selectedProbeLabel: String,
    val detectedDetails: List<String>,
    val chipMemoryInfo: ChipTargetMemoryInfo?,
    val summaryTitle: String,
    val diagnosticAdvice: String,
    val rawOutput: String
)

data class ProbeRsLaunchSettings(
    val mode: DebugSessionMode = DebugSessionMode.LAUNCH,
    val probeRsExecutable: String = "probe-rs",
    val workingDirectory: String = "",
    val buildBeforeLaunch: Boolean = true,
    val cargoTargetTriple: String = "",
    val cargoBinaryName: String = "",
    val cargoReleaseBuild: Boolean = false,
    val cargoProfile: String = "",
    val cargoExtraArgs: String = "",
    val programBinary: String = "",
    val chip: String = "",
    val probeSelector: String = "",
    val wireProtocol: WireProtocol = WireProtocol.SWD,
    val speedKhz: Int = 4000,
    val connectUnderReset: Boolean = false,
    val flashingEnabled: Boolean = true,
    val flashEraseMode: FlashEraseMode = FlashEraseMode.SECTOR_ERASE,
    val preverifyBeforeFlashing: Boolean = false,
    val allowEraseAll: Boolean = false,
    val resetAfterFlashing: Boolean = true,
    val haltAfterReset: Boolean = true,
    val verifyAfterFlashing: Boolean = false,
    val catchHardfault: Boolean = true,
    val catchReset: Boolean = false,
    val coreIndex: Int = 0,
    val svdFilePath: String = "",
    val rttEnabled: Boolean = true,
    val rttChannels: List<RttChannelConfig> = listOf(RttChannelConfig(0, "defmt", RttDataFormat.DEFMT, true)),
    val consoleLogLevel: String = "Info",
    val envVars: Map<String, String> = emptyMap(),
    val passParentEnvs: Boolean = true,
    val chipDescriptionPath: String = "",
    val probeRsExtraArgs: String = ""
)

/**
 * Parsed `probe-rs` runner options extracted from `.cargo/config.toml` (`[target.<triple>] runner = ...`).
 * Structured fields drive both CLI and DAP defaults, while unrecognized flags are preserved in `extraArgs`.
 */
data class CargoProbeRsRunnerConfig(
    val sourceFile: String = "",
    val rawCommand: String = "",
    val chip: String? = null,
    val probeSelector: String? = null,
    val wireProtocol: WireProtocol? = null,
    val speedKhz: Int? = null,
    val connectUnderReset: Boolean? = null,
    val allowEraseAll: Boolean? = null,
    val flashEraseMode: FlashEraseMode? = null,
    val preverifyBeforeFlashing: Boolean? = null,
    val verifyAfterFlashing: Boolean? = null,
    val catchHardfault: Boolean? = null,
    val catchReset: Boolean? = null,
    val chipDescriptionPath: String? = null,
    val extraArgs: String = ""
)

data class EmbeddedCargoProject(
    val name: String,
    val projectDir: String,
    val manifestPath: String,
    val chip: String?,
    val targetTriple: String?,
    val binaryTargets: List<String>,
    val defaultElfPath: String?,
    val usesDefmt: Boolean,
    val svdCandidatePath: String? = null,
    val defaultBinary: String? = binaryTargets.firstOrNull(),
    val targetDirectory: String? = null,
    val workspaceRoot: String? = null,
    val cargoEnv: Map<String, String> = emptyMap(),
    val binaryRequiredFeatures: Map<String, List<String>> = emptyMap(),
    val runnerConfig: CargoProbeRsRunnerConfig? = null
)

enum class DefmtLogLevel {
    ERROR,
    WARN,
    INFO,
    DEBUG,
    TRACE,
    UNKNOWN
}

data class ParsedLogLine(
    val rawText: String,
    val level: DefmtLogLevel,
    val timestamp: String?,
    val message: String,
    val modulePath: String?,
    val sourceFile: String?,
    val sourceLine: Int?
)
