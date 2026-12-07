package com.probers.debug.run

import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.ExecutionTarget
import com.intellij.execution.Executor
import com.intellij.execution.RunManagerEx
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.TargetAwareRunProfile
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.model.RttChannelConfig
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import org.jdom.Element
import java.io.File
import java.nio.charset.StandardCharsets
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
        cfg.haltAfterReset = false
        cfg.beforeRunTaskMigrated = true
        return cfg
    }

    override fun getOptionsClass(): Class<out LocatableRunConfigurationOptions> = ProbeRsRunConfigurationOptions::class.java
}

class ProbeRsRunConfigurationOptions : LocatableRunConfigurationOptions() {
    var sessionMode by string("LAUNCH")
    var probeRsExecutable by string("probe-rs")
    var workingDirectory by string("")
    var buildBeforeLaunch by property(true)
    var beforeRunTaskMigrated by property(false)
    var cargoTargetTriple by string("")
    var cargoBinaryName by string("")
    var cargoReleaseBuild by property(false)
    var cargoProfile by string("")
    var cargoExtraArgs by string("")
    var programBinary by string("")
    var chip by string("")
    var probeSelector by string("")
    var wireProtocol by string("Swd")
    var speedKhz by property(4000)
    var connectUnderReset by property(false)
    var flashingEnabled by property(true)
    var flashEraseMode by string("SECTOR_ERASE")
    var preverifyBeforeFlashing by property(false)
    var allowEraseAll by property(false)
    var resetAfterFlashing by property(true)
    var haltAfterReset by property(false)
    var verifyAfterFlashing by property(false)
    var catchHardfault by property(true)
    var catchReset by property(false)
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
) : LocatableConfigurationBase<ProbeRsRunConfigurationOptions>(project, factory, name), TargetAwareRunProfile {

    override fun canRunOn(target: ExecutionTarget): Boolean =
        target is ProbeRsBuildProfileExecutionTarget

    var envData: EnvironmentVariablesData = EnvironmentVariablesData.DEFAULT
    var envFilePaths: List<String> = emptyList()

    public override fun getOptions(): ProbeRsRunConfigurationOptions =
        super.getOptions() as ProbeRsRunConfigurationOptions

    override fun readExternal(element: Element) {
        super.readExternal(element)
        envData = EnvironmentVariablesData.readExternal(element)
        val filesEl = element.getChild(ENV_FILES_TAG)
        envFilePaths = filesEl?.getChildren(ENV_FILE_ITEM_TAG)
            ?.mapNotNull { it.getAttributeValue(PATH_ATTR)?.takeIf { p -> p.isNotBlank() } }
            .orEmpty()
    }

    override fun writeExternal(element: Element) {
        super.writeExternal(element)
        envData.writeExternal(element)
        if (envFilePaths.isNotEmpty()) {
            val filesEl = Element(ENV_FILES_TAG)
            for (p in envFilePaths) {
                if (p.isNotBlank()) {
                    filesEl.addContent(Element(ENV_FILE_ITEM_TAG).setAttribute(PATH_ATTR, p))
                }
            }
            element.addContent(filesEl)
        }
    }

    override fun clone(): RunConfiguration {
        val cloned = super.clone() as ProbeRsRunConfiguration
        cloned.envData = envData
        cloned.envFilePaths = ArrayList(envFilePaths)
        return cloned
    }

    override fun onNewConfigurationCreated() {
        super.onNewConfigurationCreated()
        beforeRunTaskMigrated = true
        if (chip.isBlank() && cargoBinaryName.isBlank() && programBinary.isBlank()) {
            val base = workingDirectory.ifBlank { project.basePath.orEmpty() }
            if (base.isNotBlank()) {
                val detected = runCatching { CargoEmbeddedDetector.detectProjects(Paths.get(base)) }
                    .getOrNull()?.firstOrNull()
                if (detected != null) {
                    applyDetectedProject(detected)
                    if (name.isBlank() || name == "Unnamed" || name == "未命名" || name == "probe-rs Debug") {
                        val bin = cargoBinaryName.ifBlank { detected.name }
                        name = if (!detected.chip.isNullOrBlank()) "$bin (${detected.chip})" else "${detected.name}: $bin"
                    }
                }
            }
        }
    }

    /**
     * One-time migration for v0.1.0 configurations whose `<method v="2"/>` had no
     * `ChipProbe.CargoBuildBeforeRunTask` entry yet. Returns true if a missing build task was added.
     */
    fun ensureLegacyBeforeRunTaskMigrated(): Boolean {
        if (beforeRunTaskMigrated) return false
        beforeRunTaskMigrated = true
        if (!buildBeforeLaunch || sessionMode == DebugSessionMode.ATTACH) return false
        return runCatching {
            val runManagerEx = RunManagerEx.getInstanceEx(project)
            val currentTasks = runManagerEx.getBeforeRunTasks(this).toMutableList()
            val existing = currentTasks.filter { it.providerId == ProbeRsCargoBuildBeforeRunTaskProvider.ID }
            if (existing.isEmpty()) {
                val provider = BeforeRunTaskProvider.getProvider(project, ProbeRsCargoBuildBeforeRunTaskProvider.ID)
                val created = provider?.createTask(this)?.apply { isEnabled = true }
                if (created != null) {
                    currentTasks.add(0, created)
                    runManagerEx.setBeforeRunTasks(this, currentTasks)
                    return true
                }
            }
            false
        }.getOrDefault(false)
    }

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

    var beforeRunTaskMigrated: Boolean
        get() = options.beforeRunTaskMigrated
        set(value) { options.beforeRunTaskMigrated = value }

    var cargoTargetTriple: String
        get() = options.cargoTargetTriple ?: ""
        set(value) { options.cargoTargetTriple = value }

    var cargoBinaryName: String
        get() = options.cargoBinaryName ?: ""
        set(value) { options.cargoBinaryName = value }

    var cargoReleaseBuild: Boolean
        get() = options.cargoReleaseBuild || options.cargoProfile == "release"
        set(value) {
            options.cargoReleaseBuild = value
            val current = options.cargoProfile.orEmpty().trim()
            if (value && (current.isEmpty() || current == "dev")) {
                options.cargoProfile = "release"
            } else if (!value && current == "release") {
                options.cargoProfile = "dev"
            }
        }

    var cargoProfile: String
        get() = options.cargoProfile ?: ""
        set(value) {
            val trimmed = value.trim()
            options.cargoProfile = trimmed
            if (trimmed.isNotEmpty()) {
                options.cargoReleaseBuild = (trimmed == "release")
            }
        }

    fun effectiveCargoProfileName(): String {
        val explicit = cargoProfile.trim()
        if (explicit.isNotEmpty()) return explicit
        return if (options.cargoReleaseBuild) "release" else "dev"
    }

    fun setActiveCargoProfile(profileName: String) {
        val normalized = profileName.trim().ifEmpty { "dev" }
        cargoProfile = normalized
        options.cargoReleaseBuild = (normalized == "release")
    }

    fun detectAvailableCustomProfiles(): List<String> {
        val base = workingDirectory.trim().ifBlank { runCatching { project.basePath.orEmpty() }.getOrDefault("") }
        if (base.isBlank()) return emptyList()
        return runCatching { CargoEmbeddedDetector.detectCustomProfiles(Paths.get(base)) }.getOrDefault(emptyList())
    }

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

    var flashEraseMode: FlashEraseMode
        get() = FlashEraseMode.fromNameOrDefault(options.flashEraseMode)
        set(value) { options.flashEraseMode = value.name }

    var preverifyBeforeFlashing: Boolean
        get() = options.preverifyBeforeFlashing
        set(value) { options.preverifyBeforeFlashing = value }

    var allowEraseAll: Boolean
        get() = options.allowEraseAll
        set(value) { options.allowEraseAll = value }

    var resetAfterFlashing: Boolean
        get() = options.resetAfterFlashing
        set(value) { options.resetAfterFlashing = value }

    var haltAfterReset: Boolean
        get() = options.haltAfterReset
        set(value) { options.haltAfterReset = value }

    var verifyAfterFlashing: Boolean
        get() = options.verifyAfterFlashing
        set(value) { options.verifyAfterFlashing = value }

    var catchHardfault: Boolean
        get() = options.catchHardfault
        set(value) { options.catchHardfault = value }

    var catchReset: Boolean
        get() = options.catchReset
        set(value) { options.catchReset = value }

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
        chip = detected.chip.orEmpty()
        cargoTargetTriple = detected.targetTriple.orEmpty()
        val bin = selectedBin ?: detected.defaultBinary ?: detected.binaryTargets.firstOrNull() ?: detected.name
        cargoBinaryName = bin
        // Leave explicit programBinary blank so switching --release or Cargo Bin always derives the fresh artifact!
        programBinary = ""
        rttDataFormat = if (detected.usesDefmt) RttDataFormat.DEFMT else RttDataFormat.STRING
        svdFilePath = detected.svdCandidatePath.orEmpty()
    }

    fun resolveEffectiveEnvironment(): Map<String, String> {
        val allEnvFiles = buildList {
            addAll(envFilePaths)
            envData.environmentFile?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct()
        val workDir = workingDirectory.trim().takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = runCatching { project.basePath?.let(::File) }.getOrNull()
        val packageDir = if (workDir != null && cargoBinaryName.isNotBlank()) {
            runCatching { CargoEmbeddedDetector.findPackageDirectoryForBinary(workDir.toPath(), cargoBinaryName)?.toFile() }
                .getOrNull() ?: workDir
        } else {
            workDir
        }
        val globalEnvService = runCatching { project.getService(ChipProbeProjectEnvService::class.java) }.getOrNull()
        val ignoreDotEnv = globalEnvService?.isIgnoringDotEnv() == true
        val globalOverlay = globalEnvService?.resolveIdeOverlay(projectDir, packageDir).orEmpty()
        return ProbeRsCliService.resolveProjectEnvironment(
            baseDir = workDir,
            projectDir = projectDir,
            binaryName = cargoBinaryName,
            envFilePaths = allEnvFiles,
            userEnvs = envData.envs,
            passParentEnvs = envData.isPassParentEnvs,
            ignoreDotEnvDiscovery = ignoreDotEnv,
            globalIdeOverlay = globalOverlay
        )
    }

    fun resolveEffectiveBinaryPath(builtExecutableOverride: String? = null): String {
        if (programBinary.isNotBlank()) return programBinary
        if (!builtExecutableOverride.isNullOrBlank()) return builtExecutableOverride
        if (workingDirectory.isNotBlank() && cargoBinaryName.isNotBlank()) {
            val workPath = runCatching { Paths.get(workingDirectory).toAbsolutePath().normalize() }.getOrNull()
                ?: return ""
            val env = resolveEffectiveEnvironment()
            val customTargetDir = env["CARGO_TARGET_DIR"]?.takeIf { it.isNotBlank() }?.let { raw ->
                val p = Paths.get(raw)
                if (p.isAbsolute) p.normalize() else workPath.resolve(p).normalize()
            }
            val activeProfile = effectiveCargoProfileName()
            val profile = when (activeProfile) {
                "", "dev", "test", "bench" -> "debug"
                else -> activeProfile
            }
            val targetDir = customTargetDir
                ?: runCatching { CargoEmbeddedDetector.resolveTargetDirectory(workPath) }
                    .getOrElse { workPath.resolve("target") }
            val effectiveTriple = cargoTargetTriple.ifBlank {
                runCatching {
                    val pkgDir = CargoEmbeddedDetector.findPackageDirectoryForBinary(workPath, cargoBinaryName) ?: workPath
                    CargoEmbeddedDetector.detectProjects(pkgDir).firstOrNull()?.targetTriple.orEmpty()
                }.getOrDefault("")
            }
            val binFileName = if (File.separatorChar == '\\' &&
                !cargoBinaryName.endsWith(".exe", true) &&
                effectiveTriple.contains("windows", true)
            ) {
                "$cargoBinaryName.exe"
            } else {
                cargoBinaryName
            }
            return if (effectiveTriple.isNotBlank()) {
                targetDir.resolve(effectiveTriple).resolve(profile).resolve(binFileName).toString()
            } else {
                targetDir.resolve(profile).resolve(binFileName).toString()
            }
        }
        return ""
    }

    fun toLaunchSettings(builtExecutableOverride: String? = null): ProbeRsLaunchSettings {
        val effectiveEnv = resolveEffectiveEnvironment()
        return ProbeRsLaunchSettings(
            mode = sessionMode,
            probeRsExecutable = probeRsExecutable.ifBlank { "probe-rs" },
            workingDirectory = workingDirectory,
            buildBeforeLaunch = buildBeforeLaunch,
            cargoTargetTriple = cargoTargetTriple,
            cargoBinaryName = cargoBinaryName,
            cargoReleaseBuild = cargoReleaseBuild,
            cargoProfile = effectiveCargoProfileName(),
            cargoExtraArgs = cargoExtraArgs,
            programBinary = resolveEffectiveBinaryPath(builtExecutableOverride),
            chip = chip,
            probeSelector = probeSelector,
            wireProtocol = wireProtocol,
            speedKhz = speedKhz,
            connectUnderReset = connectUnderReset,
            flashingEnabled = flashingEnabled,
            flashEraseMode = flashEraseMode,
            preverifyBeforeFlashing = preverifyBeforeFlashing,
            allowEraseAll = allowEraseAll,
            resetAfterFlashing = resetAfterFlashing,
            haltAfterReset = haltAfterReset,
            verifyAfterFlashing = verifyAfterFlashing,
            catchHardfault = catchHardfault,
            catchReset = catchReset,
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
            ),
            envVars = effectiveEnv,
            passParentEnvs = envData.isPassParentEnvs
        )
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> =
        ProbeRsSettingsEditor(project)

    override fun checkConfiguration() {
        if (chip.isBlank()) {
            throw RuntimeConfigurationError("请填写目标芯片型号 (Chip)，例如 STM32G071GB 或 STM32F439ZI")
        }
        if (resolveEffectiveBinaryPath().isBlank()) {
            throw RuntimeConfigurationError("请指定固件 ELF 路径，或填写工程目录与 Cargo Binary 名称")
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                val builtExe = environment.getUserData(ProbeRsCargoBuildBeforeRunTaskProvider.BUILT_EXECUTABLE_PATH_KEY)
                val settings = toLaunchSettings(builtExe)
                val workDir = settings.workingDirectory.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
                val resolvedProbeExe = ProbeRsCliService.resolveExecutable(
                    settings.probeRsExecutable.ifBlank { "probe-rs" },
                    settings.envVars,
                    settings.passParentEnvs,
                    workDir
                )
                if (File(resolvedProbeExe).parent == null && !File(resolvedProbeExe).isAbsolute) {
                    throw com.intellij.execution.ExecutionException(
                        "未在当前环境变量 PATH 或 ~/.cargo/bin 中找到可执行文件 '$resolvedProbeExe'"
                    )
                }
                val args = buildRunExecutorCommandArgs(settings.copy(probeRsExecutable = resolvedProbeExe))
                val cmd = GeneralCommandLine(args)
                    .withCharset(StandardCharsets.UTF_8)
                    .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
                cmd.environment.putAll(settings.envVars)
                cmd.withEnvironment("CLICOLOR_FORCE", "1")
                cmd.withEnvironment("CARGO_TERM_COLOR", "always")
                if (workDir != null) {
                    cmd.withWorkDirectory(workDir)
                }
                val handler = KillableColoredProcessHandler(cmd)
                handler.setShouldKillProcessSoftly(true)
                ProcessTerminatedListener.attach(handler)
                return handler
            }
        }
    }

    companion object {
        private const val ENV_FILES_TAG = "chipprobe-env-files"
        private const val ENV_FILE_ITEM_TAG = "env-file"
        private const val PATH_ATTR = "path"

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
                if (settings.allowEraseAll) {
                    add("--allow-erase-all")
                }
                if (settings.catchHardfault) {
                    add("--catch-hardfault")
                }
                if (settings.catchReset) {
                    add("--catch-reset")
                }
                if (subcommand == "run") {
                    when (settings.flashEraseMode) {
                        FlashEraseMode.FULL_CHIP_ERASE -> add("--chip-erase")
                        FlashEraseMode.RESTORE_UNWRITTEN -> add("--restore-unwritten")
                        FlashEraseMode.SECTOR_ERASE -> Unit
                    }
                    if (settings.preverifyBeforeFlashing) {
                        add("--preverify")
                    }
                    if (settings.verifyAfterFlashing) {
                        add("--verify")
                    }
                }
                add(settings.programBinary)
            }
        }
    }
}
