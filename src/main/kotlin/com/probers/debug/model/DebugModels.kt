package com.probers.debug.model

enum class DebugSessionMode {
    LAUNCH,
    ATTACH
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

data class ProbeRsLaunchSettings(
    val mode: DebugSessionMode = DebugSessionMode.LAUNCH,
    val probeRsExecutable: String = "probe-rs",
    val workingDirectory: String = "",
    val buildBeforeLaunch: Boolean = true,
    val cargoTargetTriple: String = "",
    val cargoBinaryName: String = "",
    val cargoReleaseBuild: Boolean = false,
    val cargoExtraArgs: String = "",
    val programBinary: String = "",
    val chip: String = "",
    val probeSelector: String = "",
    val wireProtocol: WireProtocol = WireProtocol.SWD,
    val speedKhz: Int = 4000,
    val connectUnderReset: Boolean = false,
    val flashingEnabled: Boolean = true,
    val resetAfterFlashing: Boolean = true,
    val haltAfterReset: Boolean = true,
    val verifyAfterFlashing: Boolean = false,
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
