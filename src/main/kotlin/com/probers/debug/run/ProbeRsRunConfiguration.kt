package com.probers.debug.run

import com.intellij.execution.ExecutionTarget
import com.intellij.execution.Executor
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
import com.probers.debug.console.ProbeRsColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.reflashesOnStart
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.CargoProbeRsRunnerConfig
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
import javax.swing.SwingUtilities

class ProbeRsConfigurationType : ConfigurationTypeBase(
    ID,
    "ChipProbe (probe-rs)",
    message("cmd.run.description"),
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
    var cargoCommand by string(null)
    var programBinary by string("")
    var chip by string("")
    var probeSelector by string("")
    var wireProtocol by string("Swd")
    var speedKhz by property(4000)
    var connectUnderReset by property(false)
    var flashingEnabled by property(true)
    var flashEraseMode by string("SECTOR_ERASE")
    // Default on so Debug/Run compares on-chip Flash against the compiled ELF via probe-rs preverify,
    // skipping flash writes whenever the firmware is unchanged while still resetting from entry.
    var preverifyBeforeFlashing by property(true)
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
    var chipDescriptionPath by string("")
    var probeRsExtraArgs by string("")
    var syncedCargoRunner by string("")
}

class ProbeRsRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String
) : LocatableConfigurationBase<ProbeRsRunConfigurationOptions>(project, factory, name), TargetAwareRunProfile {

    override fun canRunOn(target: ExecutionTarget): Boolean =
        target is ProbeRsBuildProfileExecutionTarget && target.canRun(this)

    var envData: EnvironmentVariablesData = EnvironmentVariablesData.DEFAULT
    var envFilePaths: List<String> = emptyList()

    public override fun getOptions(): ProbeRsRunConfigurationOptions =
        super.getOptions() as ProbeRsRunConfigurationOptions

    override fun readExternal(element: Element) {
        super.readExternal(element)
        if (options.cargoCommand == null && cargoCommand.isNotEmpty()) cargoCommand = cargoCommand
        // An explicit IDE task list (including an empty or disabled one) belongs to the user.
        // Migrate only records that still explicitly requested the old buildBeforeLaunch switch.
        val method = element.getChild("method")
        val legacyBuild = element.getChildren("option").any {
            it.getAttributeValue("name") == "buildBeforeLaunch" && it.getAttributeValue("value") == "true"
        }
        if (method != null && (!legacyBuild || method.children.isNotEmpty())) beforeRunTaskMigrated = true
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
    }

    /**
     * One-time migration for v0.1.0 configurations whose `<method v="2"/>` had no
     * `ChipProbe.CargoBuildBeforeRunTask` entry yet. Returns true if a missing build task was added.
     */
    fun ensureLegacyBeforeRunTaskMigrated(): Boolean {
        if (beforeRunTaskMigrated) return false
        beforeRunTaskMigrated = true
        if (!buildBeforeLaunch || sessionMode == DebugSessionMode.ATTACH || programBinary.isNotBlank()) return false
        if (beforeRunTasks.isNotEmpty()) return false
        beforeRunTasks = listOf(ProbeRsCargoBuildBeforeRunTask())
        return true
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

    fun effectiveWorkingDirectory(): File {
        val base = project.basePath?.let(::File) ?: File(".")
        return base.resolve(workingDirectory.trim()).absoluteFile.normalize()
    }

    var buildBeforeLaunch: Boolean
        get() = options.buildBeforeLaunch
        set(value) { options.buildBeforeLaunch = value }

    var beforeRunTaskMigrated: Boolean
        get() = options.beforeRunTaskMigrated
        set(value) { options.beforeRunTaskMigrated = value }

    var cargoTargetTriple: String
        get() = options.cargoTargetTriple ?: ""
        set(value) { options.cargoCommand = null; options.cargoTargetTriple = value }

    var cargoBinaryName: String
        get() = options.cargoBinaryName ?: ""
        set(value) { options.cargoCommand = null; options.cargoBinaryName = value }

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

    internal fun commandCargoProfile(): String? {
        // Persisted commands can be incomplete (e.g. an imported or manually edited configuration).
        val args = try {
            FirmwareCargoCommand.arguments(cargoCommand)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return CargoBuildSelection(File("."), args).explicitProfile
    }

    internal fun fallbackCargoProfileName(): String =
        cargoProfile.trim().ifEmpty { if (options.cargoReleaseBuild) "release" else "dev" }

    fun effectiveCargoProfileName(): String = commandCargoProfile() ?: fallbackCargoProfileName()

    fun setActiveCargoProfile(profileName: String) {
        if (commandCargoProfile() != null) return
        val normalized = profileName.trim().ifEmpty { "dev" }
        cargoProfile = normalized
        options.cargoReleaseBuild = (normalized == "release")
    }

    fun detectAvailableCustomProfiles(): List<String> {
        if (programBinary.isNotBlank() && beforeRunTasks.none { it.isEnabled && it.providerId == ProbeRsCargoBuildBeforeRunTaskProvider.ID }) {
            return emptyList()
        }
        return runCatching { CargoEmbeddedDetector.detectCustomProfiles(effectiveWorkingDirectory().toPath()) }.getOrDefault(emptyList())
    }

    var cargoExtraArgs: String
        get() = options.cargoExtraArgs ?: ""
        set(value) { options.cargoCommand = null; options.cargoExtraArgs = value }

    var cargoCommand: String
        get() = options.cargoCommand ?: FirmwareCargoCommand.fromLegacy(cargoBinaryName, cargoTargetTriple, cargoExtraArgs)
        set(value) {
            val args = FirmwareCargoCommand.arguments(value)
            val selectors = CargoBuildSelection(File("."), args)
            // Keep the old fields as projections for sidebar summaries and configurations opened by older versions.
            options.cargoBinaryName = selectors.bins.singleOrNull().orEmpty()
            options.cargoTargetTriple = selectors.targets.singleOrNull().orEmpty()
            options.cargoExtraArgs = ParametersListUtil.join(FirmwareCargoCommand.withoutOptions(args, "--bin", "--target"))
            options.cargoCommand = value.trim()
        }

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

    var chipDescriptionPath: String
        get() = options.chipDescriptionPath ?: ""
        set(value) { options.chipDescriptionPath = value }

    var probeRsExtraArgs: String
        get() = options.probeRsExtraArgs ?: ""
        set(value) { options.probeRsExtraArgs = value }

    var syncedCargoRunner: String
        get() = options.syncedCargoRunner ?: ""
        set(value) { options.syncedCargoRunner = value }

    /**
     * Resolves [chipDescriptionPath] against [effectiveWorkingDirectory] when relative, returning
     * an empty string if no custom chip YAML is configured.
     */
    fun resolvedChipDescriptionPath(): String =
        chipDescriptionPath.trim().takeIf(String::isNotEmpty)
            ?.let { effectiveWorkingDirectory().resolve(it).normalize().path }
            .orEmpty()

    /**
     * Reads the active `[target.<...>] runner` from `.cargo/config.toml` for this configuration's
     * package/working directory and target triple. Strictly read-only.
     */
    fun detectCargoRunnerConfig(): CargoProbeRsRunnerConfig? {
        val workDir = effectiveWorkingDirectory()
        if (!workDir.isDirectory) return null
        val args = runCatching { FirmwareCargoCommand.arguments(cargoCommand) }.getOrDefault(emptyList())
        val selection = CargoBuildSelection(workDir, args)
        val packageDir = selection.selectedPackageDir(cargoBinaryName) ?: selection.manifestDir
        val triple = selection.targets.singleOrNull() ?: cargoTargetTriple.takeIf(String::isNotBlank)
        return runCatching { CargoEmbeddedDetector.detectProbeRsRunner(packageDir, triple) }.getOrNull()
    }

    /**
     * Synchronizes unoverridden GUI fields one-way from `.cargo/config.toml` (`runner`).
     * Never writes back to `.cargo/config.toml`. Pass `force = true` to overwrite manual GUI edits.
     */
    fun syncFromCargoRunner(
        force: Boolean = false,
        detected: CargoProbeRsRunnerConfig? = null
    ): CargoProbeRsRunnerConfig? {
        val runner = detected ?: detectCargoRunnerConfig()
        ProbeRsRunnerSync.applySync(this, runner, force = force)
        return runner
    }

    /**
     * Populates this run configuration from a discovered Cargo embedded firmware target and forces
     * initial one-way synchronization of any `.cargo/config.toml` `probe-rs` runner options.
     */
    fun applyDetectedProject(detected: EmbeddedCargoProject, selectedBin: String? = null) {
        workingDirectory = detected.projectDir
        chip = detected.chip.orEmpty()
        val bin = selectedBin ?: detected.defaultBinary ?: detected.binaryTargets.firstOrNull() ?: detected.name
        cargoCommand = FirmwareCargoCommand.discovered(detected.name, bin, detected.targetTriple,
            detected.binaryRequiredFeatures[bin].orEmpty())
        // Leave explicit programBinary blank so switching --release or Cargo Bin always derives the fresh artifact!
        programBinary = ""
        rttDataFormat = if (detected.usesDefmt) RttDataFormat.DEFMT else RttDataFormat.STRING
        svdFilePath = detected.svdCandidatePath.orEmpty()
        syncFromCargoRunner(force = true, detected = detected.runnerConfig)
    }

    fun resolveEffectiveEnvironment(): Map<String, String> = resolveEffectiveEnvironment(forCargoBuild = programBinary.isBlank())

    internal fun resolveEffectiveEnvironment(forCargoBuild: Boolean): Map<String, String> {
        val allEnvFiles = buildList {
            addAll(envFilePaths)
            envData.environmentFile?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct()
        val workDir = effectiveWorkingDirectory()
        val projectDir = project.basePath?.let(::File)
        val cargo = if (forCargoBuild && envData.isPassParentEnvs) {
            val selection = CargoBuildSelection(workDir, FirmwareCargoCommand.arguments(cargoCommand))
            val packageDir = selection.selectedPackageDir(cargoBinaryName) ?: selection.manifestDir
            CargoEmbeddedDetector.environmentForBinary(packageDir, "")
        } else null
        val globalEnvService = runCatching { project.getService(ChipProbeProjectEnvService::class.java) }.getOrNull()
        val ignoreDotEnv = globalEnvService?.isIgnoringDotEnv() == true
        val globalOverlay = when {
            !envData.isPassParentEnvs -> emptyMap()
            cargo == null -> globalEnvService?.resolvePrebuiltOverlay(workDir).orEmpty()
            else -> globalEnvService?.resolveIdeOverlay(projectDir, cargo.packageDir.toFile()).orEmpty()
        }
        return ProbeRsCliService.mergeConfiguredEnvironment(
            cargoDefaults = cargo?.defaults.orEmpty(),
            baseDir = workDir,
            workspaceRoot = cargo?.workspaceRoot?.toFile() ?: projectDir,
            packageDir = cargo?.packageDir?.toFile() ?: workDir,
            envFilePaths = allEnvFiles,
            userEnvs = envData.envs,
            passParentEnvs = envData.isPassParentEnvs,
            ignoreDotEnvDiscovery = ignoreDotEnv,
            globalIdeOverlay = globalOverlay
        )
    }

    fun resolveEffectiveBinaryPath(builtExecutableOverride: String? = null): String {
        val workDir = effectiveWorkingDirectory()
        if (programBinary.isNotBlank()) return workDir.resolve(programBinary.trim()).normalize().path
        if (!builtExecutableOverride.isNullOrBlank()) return workDir.resolve(builtExecutableOverride).normalize().path
        val selection = CargoBuildSelection(workDir, FirmwareCargoCommand.arguments(cargoCommand))
        val bin = selection.bins.singleOrNull() ?: cargoBinaryName
        if (bin.isNotBlank()) {
            val workPath = workDir.toPath()
            val env = resolveEffectiveEnvironment()
            val customTargetDir = (selection.targetDir ?: env["CARGO_TARGET_DIR"])
                ?.takeIf(String::isNotBlank)?.let { workPath.resolve(it).normalize() }
            val activeProfile = effectiveCargoProfileName()
            val profile = when (activeProfile) {
                "", "dev", "test" -> "debug"
                "bench" -> "release"
                else -> activeProfile
            }
            val targetDir = customTargetDir
                ?: runCatching { CargoEmbeddedDetector.resolveTargetDirectory(selection.manifestDir) }
                    .getOrElse { workPath.resolve("target") }
            val target = selection.targets.singleOrNull() ?: cargoTargetTriple.ifBlank {
                selection.expectedTargets(env).singleOrNull().orEmpty()
            }
            val effectiveTriple = File(target).name.removeSuffix(".json")
            val binFileName = if (File.separatorChar == '\\' &&
                !bin.endsWith(".exe", true) &&
                effectiveTriple.contains("windows", true)
            ) {
                "$bin.exe"
            } else {
                bin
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
        syncFromCargoRunner(force = false)
        val effectiveEnv = resolveEffectiveEnvironment(forCargoBuild = programBinary.isBlank() || builtExecutableOverride != null)
        val workDir = effectiveWorkingDirectory()
        val effectiveTargetTriple = cargoTargetTriple.ifBlank {
            runCatching {
                CargoBuildSelection(workDir, FirmwareCargoCommand.arguments(cargoCommand))
                    .expectedTargets(effectiveEnv)
                    .singleOrNull()
                    .orEmpty()
            }.getOrDefault("")
        }
        return ProbeRsLaunchSettings(
            mode = sessionMode,
            probeRsExecutable = probeRsExecutable.ifBlank { "probe-rs" },
            workingDirectory = workDir.path,
            buildBeforeLaunch = buildBeforeLaunch,
            cargoTargetTriple = effectiveTargetTriple,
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
            svdFilePath = svdFilePath.trim().takeIf(String::isNotEmpty)?.let { effectiveWorkingDirectory().resolve(it).normalize().path }.orEmpty(),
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
            passParentEnvs = envData.isPassParentEnvs,
            chipDescriptionPath = resolvedChipDescriptionPath(),
            probeRsExtraArgs = probeRsExtraArgs.trim()
        )
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> =
        ProbeRsSettingsEditor(project)

    override fun checkConfiguration() {
        if (chip.isBlank()) {
            throw RuntimeConfigurationError(message("chip.required"))
        }
        if (programBinary.isBlank() && cargoCommand.isBlank()) {
            throw RuntimeConfigurationError(message("cargo.command.required"))
        }
        try {
            FirmwareCargoCommand.arguments(cargoCommand)
        } catch (e: IllegalArgumentException) {
            throw RuntimeConfigurationError(e.message?.takeIf(String::isNotBlank) ?: message("cargo.command.invalid"))
        }
        val canonical = validatedChip()
        if (canonical != chip) chip = canonical
    }

    internal fun resolvedEffectiveChipDescriptionPath(env: Map<String, String> = resolveEffectiveEnvironment()): String {
        val explicit = resolvedChipDescriptionPath()
        if (explicit.isNotEmpty()) return explicit
        val fromEnv = env["PROBE_RS_CHIP_DESCRIPTION_PATH"]?.trim().orEmpty()
        if (fromEnv.isEmpty()) return ""
        val candidate = File(fromEnv)
        return if (candidate.isAbsolute) candidate.path else effectiveWorkingDirectory().resolve(fromEnv).normalize().path
    }

    internal fun validatedChip(env: Map<String, String> = resolveEffectiveEnvironment()): String {
        if (chip.isBlank()) throw RuntimeConfigurationError(message("chip.required"))
        val customYaml = resolvedEffectiveChipDescriptionPath(env)
        if (customYaml.isNotEmpty()) {
            if (!File(customYaml).isFile) {
                throw RuntimeConfigurationError(message("chip.yaml.missing", customYaml))
            }
            // Built-in `probe-rs chip list` does not accept --chip-description-path, so custom targets bypass it.
            return chip.trim()
        }
        val executable = ProbeRsCliService.resolveExecutable(probeRsExecutable, env, envData.isPassParentEnvs, effectiveWorkingDirectory())
        if (!File(executable).isFile) return chip.trim()
        // Editor snapshots run on the EDT. The editor loads missing catalogs asynchronously,
        // and the program runner performs full validation on its background thread.
        val catalog = ProbeRsCliService.cachedChips(executable)
            ?: if (SwingUtilities.isEventDispatchThread()) return chip.trim()
            else ProbeRsCliService.listChips(executable, env, envData.isPassParentEnvs)
        return ProbeRsCliService.canonicalChip(chip, catalog)
            ?: throw RuntimeConfigurationError(message("chip.unsupported", chip))
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
        ensureLegacyBeforeRunTaskMigrated()
        ProbeRsCargoBuildBeforeRunTaskProvider.prepareBuildResult(environment)
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                val settings = checkNotNull(environment.getUserData(ProbeRsProgramRunner.GUARDED_SETTINGS))
                val workDir = settings.workingDirectory.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
                val resolvedProbeExe = ProbeRsCliService.resolveExecutable(
                    settings.probeRsExecutable.ifBlank { "probe-rs" },
                    settings.envVars,
                    settings.passParentEnvs,
                    workDir
                )
                if (File(resolvedProbeExe).parent == null && !File(resolvedProbeExe).isAbsolute) {
                    throw com.intellij.execution.ExecutionException(
                        message("cmd.run.tool.missing", resolvedProbeExe)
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
                val handler = ProbeRsColoredProcessHandler(cmd)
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
            val subcommand = if (settings.reflashesOnStart) "run" else "attach"
            return buildList {
                add(settings.probeRsExecutable.ifBlank { "probe-rs" })
                add(subcommand)
                add("--chip")
                add(settings.chip)
                if (settings.chipDescriptionPath.isNotBlank()) {
                    add("--chip-description-path")
                    add(settings.chipDescriptionPath)
                }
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
                if (settings.reflashesOnStart && settings.connectUnderReset) {
                    add("--connect-under-reset")
                }
                if (settings.reflashesOnStart && settings.allowEraseAll) {
                    add("--allow-erase-all")
                }
                // probe-rs >= 0.28 enables hardfault and reset catch by default on both `run` and `attach`;
                // pass `--no-catch-*` explicitly to disable them instead of emitting deprecated `--catch-*` flags.
                if (!settings.catchHardfault) {
                    add("--no-catch-hardfault")
                }
                if (!settings.catchReset) {
                    add("--no-catch-reset")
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
                val trailingArgs = ProbeRsRunnerSync.appendFilteredExtraArgs(
                    dest = this,
                    subcommand = subcommand,
                    rawExtraArgs = settings.probeRsExtraArgs,
                    hasChipDescriptionPath = settings.chipDescriptionPath.isNotBlank(),
                    emittedNoCatchHardfault = !settings.catchHardfault,
                    emittedNoCatchReset = !settings.catchReset
                )
                add(settings.programBinary)
                addAll(trailingArgs)
            }
        }
    }
}
