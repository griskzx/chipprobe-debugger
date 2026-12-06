package com.probers.debug.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import java.nio.charset.StandardCharsets
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.model.RttChannelConfig
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import java.io.File
import java.nio.file.Paths

class ProbeRsConfigurationType : ConfigurationTypeBase(
    ID,
    "ChipProbe (probe-rs)",
    "独立嵌入式 Rust 可视化调试配置（支持固件烧录、硬件断点、SVD 寄存器位域与 RTT/defmt 实时流）",
    ProbeIcons.Mcu
) {
    init {
        addFactory(ProbeRsConfigurationFactory(this))
    }

    companion object {
        const val ID = "ProbeRsEmbeddedDebugConfiguration"
    }
}

class ProbeRsConfigurationFactory(type: ConfigurationType) : ConfigurationFactory(type) {
    override fun getId(): String = ProbeRsConfigurationType.ID

    override fun createTemplateConfiguration(project: Project): RunConfiguration {
        val cfg = ProbeRsRunConfiguration(project, this, "probe-rs Debug")
        cfg.workingDirectory = project.basePath ?: ""
        return cfg
    }

    override fun getOptionsClass(): Class<out LocatableRunConfigurationOptions> = ProbeRsRunConfigurationOptions::class.java
}

class ProbeRsRunConfigurationOptions : LocatableRunConfigurationOptions() {
    var sessionMode by string("LAUNCH")
    var probeRsExecutable by string("probe-rs")
    var workingDirectory by string("")
    var buildBeforeLaunch by property(true)
    var cargoTargetTriple by string("")
    var cargoBinaryName by string("")
    var cargoReleaseBuild by property(false)
    var cargoExtraArgs by string("")
    var programBinary by string("")
    var chip by string("")
    var probeSelector by string("")
    var wireProtocol by string("Swd")
    var speedKhz by property(4000)
    var connectUnderReset by property(false)
    var flashingEnabled by property(true)
    var resetAfterFlashing by property(true)
    var haltAfterReset by property(true)
    var verifyAfterFlashing by property(false)
    var coreIndex by property(0)
    var svdFilePath by string("")
    var rttEnabled by property(true)
    var rttDataFormat by string("Defmt")
    var rttShowTimestamps by property(true)
}

class ProbeRsRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String
) : LocatableConfigurationBase<ProbeRsRunConfigurationOptions>(project, factory, name) {

    public override fun getOptions(): ProbeRsRunConfigurationOptions =
        super.getOptions() as ProbeRsRunConfigurationOptions

    var sessionMode: DebugSessionMode
        get() = runCatching { DebugSessionMode.valueOf(options.sessionMode ?: "LAUNCH") }.getOrDefault(DebugSessionMode.LAUNCH)
        set(value) { options.sessionMode = value.name }

    var probeRsExecutable: String
        get() = options.probeRsExecutable ?: "probe-rs"
        set(value) { options.probeRsExecutable = value }

    var workingDirectory: String
        get() = options.workingDirectory ?: (project.basePath ?: "")
        set(value) { options.workingDirectory = value }

    var buildBeforeLaunch: Boolean
        get() = options.buildBeforeLaunch
        set(value) { options.buildBeforeLaunch = value }

    var cargoTargetTriple: String
        get() = options.cargoTargetTriple ?: ""
        set(value) { options.cargoTargetTriple = value }

    var cargoBinaryName: String
        get() = options.cargoBinaryName ?: ""
        set(value) { options.cargoBinaryName = value }

    var cargoReleaseBuild: Boolean
        get() = options.cargoReleaseBuild
        set(value) { options.cargoReleaseBuild = value }

    var cargoExtraArgs: String
        get() = options.cargoExtraArgs ?: ""
        set(value) { options.cargoExtraArgs = value }

    var programBinary: String
        get() = options.programBinary ?: ""
        set(value) { options.programBinary = value }

    var chip: String
        get() = options.chip ?: ""
        set(value) { options.chip = value }

    var probeSelector: String
        get() = options.probeSelector ?: ""
        set(value) { options.probeSelector = value }

    var wireProtocol: WireProtocol
        get() = WireProtocol.fromDapValue(options.wireProtocol)
        set(value) { options.wireProtocol = value.dapValue }

    var speedKhz: Int
        get() = options.speedKhz
        set(value) { options.speedKhz = value }

    var connectUnderReset: Boolean
        get() = options.connectUnderReset
        set(value) { options.connectUnderReset = value }

    var flashingEnabled: Boolean
        get() = options.flashingEnabled
        set(value) { options.flashingEnabled = value }

    var resetAfterFlashing: Boolean
        get() = options.resetAfterFlashing
        set(value) { options.resetAfterFlashing = value }

    var haltAfterReset: Boolean
        get() = options.haltAfterReset
        set(value) { options.haltAfterReset = value }

    var verifyAfterFlashing: Boolean
        get() = options.verifyAfterFlashing
        set(value) { options.verifyAfterFlashing = value }

    var coreIndex: Int
        get() = options.coreIndex
        set(value) { options.coreIndex = value }

    var svdFilePath: String
        get() = options.svdFilePath ?: ""
        set(value) { options.svdFilePath = value }

    var rttEnabled: Boolean
        get() = options.rttEnabled
        set(value) { options.rttEnabled = value }

    var rttDataFormat: RttDataFormat
        get() = RttDataFormat.fromDapValue(options.rttDataFormat)
        set(value) { options.rttDataFormat = value.dapValue }

    var rttShowTimestamps: Boolean
        get() = options.rttShowTimestamps
        set(value) { options.rttShowTimestamps = value }

    fun applyDetectedProject(detected: EmbeddedCargoProject, selectedBin: String? = null) {
        workingDirectory = detected.projectDir
        detected.chip?.let { chip = it }
        cargoTargetTriple = detected.targetTriple ?: ""
        val bin = selectedBin ?: detected.binaryTargets.firstOrNull() ?: detected.name
        cargoBinaryName = bin
        // Leave explicit programBinary blank so switching --release or Cargo Bin always derives the fresh artifact!
        programBinary = ""
        rttDataFormat = if (detected.usesDefmt) RttDataFormat.DEFMT else RttDataFormat.STRING
        detected.svdCandidatePath?.let { svdFilePath = it }
    }

    fun resolveEffectiveBinaryPath(): String {
        if (programBinary.isNotBlank()) return programBinary
        if (workingDirectory.isNotBlank() && cargoBinaryName.isNotBlank()) {
            val profile = if (cargoReleaseBuild) "release" else "debug"
            return if (cargoTargetTriple.isNotBlank()) {
                Paths.get(workingDirectory, "target", cargoTargetTriple, profile, cargoBinaryName).toString()
            } else {
                Paths.get(workingDirectory, "target", profile, cargoBinaryName).toString()
            }
        }
        return ""
    }

    fun toLaunchSettings(): ProbeRsLaunchSettings = ProbeRsLaunchSettings(
        mode = sessionMode,
        probeRsExecutable = probeRsExecutable.ifBlank { "probe-rs" },
        workingDirectory = workingDirectory,
        buildBeforeLaunch = buildBeforeLaunch,
        cargoTargetTriple = cargoTargetTriple,
        cargoBinaryName = cargoBinaryName,
        cargoReleaseBuild = cargoReleaseBuild,
        cargoExtraArgs = cargoExtraArgs,
        programBinary = resolveEffectiveBinaryPath(),
        chip = chip,
        probeSelector = probeSelector,
        wireProtocol = wireProtocol,
        speedKhz = speedKhz,
        connectUnderReset = connectUnderReset,
        flashingEnabled = flashingEnabled,
        resetAfterFlashing = resetAfterFlashing,
        haltAfterReset = haltAfterReset,
        verifyAfterFlashing = verifyAfterFlashing,
        coreIndex = coreIndex,
        svdFilePath = svdFilePath,
        rttEnabled = rttEnabled,
        rttChannels = listOf(
            RttChannelConfig(
                channelNumber = 0,
                channelName = if (rttDataFormat == RttDataFormat.DEFMT) "defmt" else "rtt0",
                dataFormat = rttDataFormat,
                showTimestamps = rttShowTimestamps
            )
        )
    )

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> =
        ProbeRsSettingsEditor(project)

    override fun checkConfiguration() {
        if (chip.isBlank()) {
            throw RuntimeConfigurationError("请填写目标芯片型号 (Chip)，例如 STM32F439ZI")
        }
        if (resolveEffectiveBinaryPath().isBlank()) {
            throw RuntimeConfigurationError("请指定固件 ELF 路径，或填写工作目录与 Cargo Binary 名称")
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                val settings = toLaunchSettings()
                val args = buildRunExecutorCommandArgs(settings)
                val cmd = GeneralCommandLine(args)
                    .withCharset(StandardCharsets.UTF_8)
                    .withEnvironment("CLICOLOR_FORCE", "1")
                    .withEnvironment("CARGO_TERM_COLOR", "always")
                if (settings.workingDirectory.isNotBlank() && File(settings.workingDirectory).isDirectory) {
                    cmd.withWorkDirectory(settings.workingDirectory)
                }
                // KillableColoredProcessHandler decodes 16/256/TrueColor ANSI escape codes cleanly in JetBrains Run Console!
                val handler = KillableColoredProcessHandler(cmd)
                handler.setShouldKillProcessSoftly(true)
                ProcessTerminatedListener.attach(handler)
                return handler
            }
        }
    }

    companion object {
        /**
         * Builds CLI arguments for the non-Debug Run executor.
         * Never invokes `probe-rs run` (which flashes & resets!) when mode == ATTACH or flashingEnabled == false;
         * instead routes safely to `probe-rs attach` so target Flash and running state are preserved.
         */
        fun buildRunExecutorCommandArgs(settings: ProbeRsLaunchSettings): List<String> {
            val subcommand = if (settings.mode == DebugSessionMode.ATTACH || !settings.flashingEnabled) {
                "attach"
            } else {
                "run"
            }
            return buildList {
                add(settings.probeRsExecutable.ifBlank { "probe-rs" })
                add(subcommand)
                add("--chip")
                add(settings.chip)
                if (settings.probeSelector.isNotBlank()) {
                    add("--probe")
                    add(settings.probeSelector)
                }
                add("--protocol")
                add(settings.wireProtocol.dapValue.lowercase())
                if (settings.speedKhz > 0) {
                    add("--speed")
                    add(settings.speedKhz.toString())
                }
                if (settings.connectUnderReset) {
                    add("--connect-under-reset")
                }
                if (subcommand == "run" && settings.verifyAfterFlashing) {
                    add("--verify")
                }
                add(settings.programBinary)
            }
        }
    }
}
