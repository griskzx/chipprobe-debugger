package com.probers.debug.model

enum class DebugSessionMode {
    LAUNCH,
    ATTACH
}

enum class FlashEraseMode(val displayName: String) {
    SECTOR_ERASE("按固件扇区擦除 (Sector Erase)"),
    RESTORE_UNWRITTEN("保留扇区内未写字节 (Restore Unwritten)"),
    FULL_CHIP_ERASE("全片擦除 (Full Chip Erase)");

    override fun toString(): String = displayName

    companion object {
        fun fromNameOrDefault(name: String?): FlashEraseMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: SECTOR_ERASE
    }
}

enum class ProbeRsToolchainMode(val displayName: String) {
    AUTO_OR_MANAGED("自动检测 / IDE 受管"),
    IDE_MANAGED("使用 IDE 下载的 probe-rs"),
    CUSTOM_PATH("自定义独立安装路径");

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

enum class RttDataFormat(val dapValue: String, val displayName: String) {
    DEFMT("Defmt", "defmt (结构化日志)"),
    STRING("String", "String (纯文本)"),
    BINARY_LE("BinaryLE", "BinaryLE (十六进制字节)");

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
    val passParentEnvs: Boolean = true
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
    val cargoEnv: Map<String, String> = emptyMap()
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
