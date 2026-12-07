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
}

data class ChipTargetMemoryInfo(
    val chipName: String,
    val cores: List<String>,
    val nvmRegions: List<ChipMemoryRegion>,
    val ramRegions: List<ChipMemoryRegion>
) {
    val totalFlashBytes: Long
        get() = nvmRegions.firstOrNull()?.sizeBytes ?: nvmRegions.sumOf { it.sizeBytes }

    val totalRamBytes: Long
        get() = ramRegions.sumOf { it.sizeBytes }

    val primaryFlashRegion: ChipMemoryRegion?
        get() = nvmRegions.maxByOrNull { it.sizeBytes }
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
