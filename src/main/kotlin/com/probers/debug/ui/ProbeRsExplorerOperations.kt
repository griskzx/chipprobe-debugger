package com.probers.debug.ui

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.execution.ExecutionManager
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.project.ElfSizeAnalyzer
import com.probers.debug.project.LinkerScriptLayout
import com.probers.debug.project.LinkerScriptMemoryParser
import com.probers.debug.run.ProbeRsBuildProfileExecutionTarget
import com.probers.debug.run.ProbeRsCargoBuildBeforeRunTaskProvider
import com.probers.debug.run.ProbeRsCargoBuildRunner
import com.probers.debug.run.ProbeRsCommandRun
import com.probers.debug.run.ProbeRsProgramRunner
import com.probers.debug.run.ProbeRsRunConfiguration
import com.probers.debug.run.ChipProbeProjectProbeService
import com.probers.debug.run.ProbeLaunchGuard
import java.awt.BorderLayout
import java.awt.Font
import java.io.File
import java.nio.charset.StandardCharsets
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel

internal enum class ProbeRsExplorerAction { RUN, DEBUG, ATTACH, ATTACH_LOGS, BUILD, FLASH, SIZE, RESET, FLASH_IMAGE, FLASH_MANAGER, SNIFF, INFO }

internal class ProbeRsExplorerOperations(private val project: Project) {
    private val app get() = ApplicationManager.getApplication()

    fun perform(action: ProbeRsExplorerAction, settings: RunnerAndConfigurationSettings?, probeOverride: String?) {
        val config = settings?.configuration as? ProbeRsRunConfiguration
        when (action) {
            ProbeRsExplorerAction.RUN, ProbeRsExplorerAction.DEBUG, ProbeRsExplorerAction.ATTACH, ProbeRsExplorerAction.ATTACH_LOGS -> {
                if (settings == null || config == null) return
                val executor = if (action == ProbeRsExplorerAction.RUN || action == ProbeRsExplorerAction.ATTACH_LOGS)
                    DefaultRunExecutor.getRunExecutorInstance()
                    else DefaultDebugExecutor.getDebugExecutorInstance()
                val launchSettings = if (action == ProbeRsExplorerAction.ATTACH_LOGS) {
                    val snapshot = config.clone() as ProbeRsRunConfiguration
                    snapshot.beforeRunTasks = emptyList()
                    RunManager.getInstance(project).createConfiguration(snapshot, settings.factory)
                } else settings
                val env = ExecutionEnvironmentBuilder.create(executor, launchSettings)
                    .target(ProbeRsBuildProfileExecutionTarget(config.effectiveCargoProfileName())).build()
                if (action == ProbeRsExplorerAction.ATTACH || action == ProbeRsExplorerAction.ATTACH_LOGS)
                    env.putUserData(ProbeRsProgramRunner.ATTACH_OVERRIDE, true)
                ProgramRunnerUtil.executeConfiguration(env, true, true)
            }
            ProbeRsExplorerAction.BUILD, ProbeRsExplorerAction.FLASH, ProbeRsExplorerAction.SIZE -> {
                if (settings != null && config != null) prepareFirmware(action, settings, config)
            }
            ProbeRsExplorerAction.FLASH_IMAGE, ProbeRsExplorerAction.FLASH_MANAGER -> {
                val snapshot = config?.clone() as? ProbeRsRunConfiguration
                background {
                    val configured = hardwareSettings(snapshot, probeOverride)
                    val board = withProbeExecutable(if (snapshot != null && snapshot.chip.isNotBlank())
                        configured.copy(chip = snapshot.validatedChip(configured.envVars)) else configured)
                    val effectiveProbe = ChipProbeProjectProbeService.get(project)
                        .effective(board.probeSelector)
                    onUi { hardwareAction(action, board.copy(probeSelector = effectiveProbe)) }
                }
            }
            else -> {
                val snapshot = config?.clone() as? ProbeRsRunConfiguration
                background {
                    val configured = hardwareSettings(snapshot, probeOverride)
                    val board = withProbeExecutable(if (snapshot != null && snapshot.chip.isNotBlank())
                        configured.copy(chip = snapshot.validatedChip(configured.envVars)) else configured)
                    val guarded = ProbeLaunchGuard.select(project, board) ?: return@background
                    onUi { hardwareAction(action, guarded) }
                }
            }
        }
    }

    // RunManager owns the task list (including External Tools) and its ordering and cancellation.
    // Flash and size use the same configuration and Cargo artifact as a normal IDE launch.
    fun build(settings: RunnerAndConfigurationSettings, done: (success: Boolean, cancelled: Boolean) -> Unit) {
        prepareFirmware(ProbeRsExplorerAction.BUILD, settings, settings.configuration as ProbeRsRunConfiguration, done)
    }

    private fun prepareFirmware(action: ProbeRsExplorerAction, settings: RunnerAndConfigurationSettings,
                                config: ProbeRsRunConfiguration, done: (Boolean, Boolean) -> Unit = { _, _ -> }) {
        FileDocumentManager.getInstance().saveAllDocuments()
        config.ensureLegacyBeforeRunTaskMigrated()
        val env = ExecutionEnvironmentBuilder.create(DefaultRunExecutor.getRunExecutorInstance(), settings)
            .target(ProbeRsBuildProfileExecutionTarget(config.effectiveCargoProfileName())).build()
        env.assignNewExecutionId()
        env.putUserData(ProbeRsCargoBuildBeforeRunTaskProvider.FIRMWARE_PREPARATION, true)
        ProbeRsCargoBuildBeforeRunTaskProvider.prepareBuildResult(env)
        val snapshot = config.clone() as ProbeRsRunConfiguration
        val hasTasks = config.beforeRunTasks.any { it.isEnabled }
        ExecutionManager.getInstance(project).compileAndRun({
            app.executeOnPooledThread {
                try {
                    if (project.isDisposed) {
                        done(false, true)
                        return@executeOnPooledThread
                    }
                    var built = ProbeRsCargoBuildBeforeRunTaskProvider.builtExecutable(env)
                    var linkerLayout = ProbeRsCargoBuildBeforeRunTaskProvider.builtLinkerLayout(env)
                    // Two feature variants can share exactly the same Cargo output path.
                    // Without a build task or an explicit ELF, ask Cargo for this variant's artifact.
                    if (!hasTasks && snapshot.programBinary.isBlank()) {
                        val result = ProbeRsCargoBuildRunner.runCargoBuild(project, snapshot, env)
                        if (!result.success) {
                            done(false, result.cancelled)
                            return@executeOnPooledThread
                        }
                        built = result.executablePath
                        linkerLayout = result.linkerLayout
                    }
                    val firmware = preparedFirmware(snapshot, built)
                    val selected = if (action == ProbeRsExplorerAction.FLASH)
                        firmware.copy(chip = snapshot.validatedChip(firmware.envVars)) else firmware
                    useFirmware(action, snapshot.name, selected, built != null, linkerLayout)
                    done(true, false)
                } catch (e: ProcessCanceledException) {
                    done(false, true)
                    throw e
                } catch (e: Exception) {
                    done(false, false)
                    onUi { notify(e.message ?: e.javaClass.simpleName, NotificationType.ERROR) }
                }
            }
        }, env, { done(false, true) })
    }

    private fun useFirmware(
        action: ProbeRsExplorerAction,
        name: String,
        firmware: ProbeRsLaunchSettings,
        built: Boolean,
        linkerLayout: LinkerScriptLayout?
    ) {
        val elf = File(firmware.programBinary)
        when (action) {
            ProbeRsExplorerAction.FLASH -> {
                require(firmware.chip.isNotBlank()) { message("explorer.chip.required") }
                ProbeLaunchGuard.validateFirmware(firmware)
                val guarded = ProbeLaunchGuard.select(project, firmware) ?: return
                val args = flashDownloadArguments(guarded)
                val board = withProbeExecutable(guarded)
                onUi { showCommand(message("explorer.flash.title", name, firmware.chip), board, args) }
            }
            ProbeRsExplorerAction.SIZE -> showFirmwareSize(name, elf, firmware, linkerLayout)
            ProbeRsExplorerAction.BUILD -> if (!built) onUi {
                notify(message("explorer.build.done", elf.path), NotificationType.INFORMATION)
            }
            else -> error("Unexpected firmware action: $action")
        }
    }

    private fun showFirmwareSize(name: String, elf: File, board: ProbeRsLaunchSettings, builtLayout: LinkerScriptLayout?) {
        val dir = directory(board)
        val info = ProbeRsHardwareOps.getChipMemoryInfo(
            chipName = board.chip,
            probeRsExecutable = board.probeRsExecutable,
            customEnv = board.envVars,
            passParentEnvs = board.passParentEnvs,
            baseDir = dir,
            chipDescriptionPath = board.chipDescriptionPath.takeIf(String::isNotBlank)
        )
        val candidateLayouts = buildList {
            if (builtLayout != null) add(builtLayout)
            addAll(
                LinkerScriptMemoryParser.discoverCandidateLayouts(
                    binaryName = board.cargoBinaryName.takeIf(String::isNotBlank),
                    outDir = null,
                    linkedPaths = emptyList(),
                    packageDir = dir,
                    workDir = dir
                )
            )
        }
        val summary = requireNotNull(ElfSizeAnalyzer.analyze(elf, info?.mappedRamRegions.orEmpty(), candidateLayouts)) {
            message("explorer.elf.invalid", elf.absolutePath)
        }
        val usage = summary.formatSummary(info?.totalFlashBytes, info?.totalRamBytes, info?.programFlashExtents.orEmpty())
        onUi { showMonospaceSizeDialog(name, board.chip, elf.absolutePath, usage) }
    }

    private fun showMonospaceSizeDialog(name: String, chip: String, elfPath: String, usageTable: String) {
        object : DialogWrapper(project, true) {
            init {
                title = message("explorer.size")
                init()
            }

            override fun createActions(): Array<Action> = arrayOf(okAction)

            override fun createCenterPanel(): JComponent {
                val root = JPanel(BorderLayout(0, 8))
                val header = JBLabel("<html><b>${name.escapeHtml()}</b> [${chip.escapeHtml()}]<br/>${elfPath.escapeHtml()}</html>")
                val textArea = JBTextArea(usageTable).apply {
                    isEditable = false
                    font = Font(Font.MONOSPACED, Font.PLAIN, 13)
                    border = JBUI.Borders.empty(8, 10)
                    rows = (usageTable.lines().size + 1).coerceIn(8, 22)
                    columns = (usageTable.lines().maxOfOrNull { it.length } ?: 74).coerceIn(72, 108)
                    caretPosition = 0
                }
                root.add(header, BorderLayout.NORTH)
                root.add(JBScrollPane(textArea), BorderLayout.CENTER)
                return root
            }

            private fun String.escapeHtml(): String =
                replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        }.show()
    }

    fun scanProbes(configuration: ProbeRsRunConfiguration?): List<ProbeInfo> {
        val board = hardwareSettings(configuration, null)
        return ProbeRsCliService.scanProbes(board.probeRsExecutable, board.envVars, board.passParentEnvs,
            workingDir = directory(board)).probes
    }

    private fun hardwareSettings(config: ProbeRsRunConfiguration?, selectedProbe: String?): ProbeRsLaunchSettings {
        if (config != null) {
            config.syncFromCargoRunner(force = false)
            return ProbeRsLaunchSettings(chip = config.chip, probeSelector = config.probeSelector,
                workingDirectory = config.effectiveWorkingDirectory().path,
                probeRsExecutable = config.probeRsExecutable, wireProtocol = config.wireProtocol,
                speedKhz = config.speedKhz, connectUnderReset = config.connectUnderReset,
                programBinary = config.resolveEffectiveBinaryPath(),
                envVars = config.resolveEffectiveEnvironment(), passParentEnvs = config.envData.isPassParentEnvs,
                chipDescriptionPath = config.resolvedChipDescriptionPath(),
                probeRsExtraArgs = config.probeRsExtraArgs.trim())
        }
        val root = project.basePath?.let(::File)
        val service = project.getService(ChipProbeProjectEnvService::class.java)
        val env = ProbeRsCliService.resolveProjectEnvironment(root, root, "",
            ignoreDotEnvDiscovery = service.isIgnoringDotEnv(), globalIdeOverlay = service.resolveIdeOverlay(root, root))
        return ProbeRsLaunchSettings(workingDirectory = root?.path.orEmpty(), probeSelector = selectedProbe.orEmpty(), envVars = env)
    }

    private fun hardwareAction(action: ProbeRsExplorerAction, board: ProbeRsLaunchSettings) {
        val dir = directory(board)
        when (action) {
            ProbeRsExplorerAction.SNIFF -> ProbeRsHardwareDialogs.runMcuConnectionSnifferModal(project,
                board.chip, board.probeSelector, board.wireProtocol, board.speedKhz, board.connectUnderReset,
                board.probeRsExecutable, board.envVars, board.passParentEnvs, dir,
                chipDescriptionPath = board.chipDescriptionPath.takeIf(String::isNotBlank))
            ProbeRsExplorerAction.FLASH_IMAGE, ProbeRsExplorerAction.FLASH_MANAGER -> {
                val initialTab = if (action == ProbeRsExplorerAction.FLASH_IMAGE) {
                    ProbeRsEraseAndDumpDialog.InitialTab.FLASH
                } else {
                    ProbeRsEraseAndDumpDialog.InitialTab.ERASE
                }
                val dialog = ProbeRsEraseAndDumpDialog(project, board.chip, board.probeSelector, board.wireProtocol,
                    board.speedKhz, board.connectUnderReset, board.probeRsExecutable, board.envVars, board.passParentEnvs, dir,
                    chipDescriptionPath = board.chipDescriptionPath.takeIf(String::isNotBlank),
                    initialVerifyFirmware = board.programBinary.takeIf(String::isNotBlank),
                    extraCliArgs = board.probeRsExtraArgs,
                    initialTab = initialTab)
                if (!dialog.showAndGet()) return
                val result = dialog.selectedActionResult ?: return
                val tempCleanup = (result as? ProbeRsEraseAndDumpDialog.DialogActionResult.Erase)?.plan?.tempPayloadFile
                background {
                    val guarded = try {
                        ProbeLaunchGuard.select(project, board)
                    } catch (e: Exception) {
                        tempCleanup?.delete()
                        throw e
                    }
                    if (guarded == null) {
                        tempCleanup?.delete()
                        return@background
                    }
                    val sel = guarded.probeSelector
                    onUi {
                        when (result) {
                            is ProbeRsEraseAndDumpDialog.DialogActionResult.FlashImages -> {
                                val updatedSteps = result.steps.map { step ->
                                    step.copy(commandArgs = ProbeRsHardwareOps.withProbeSelector(step.commandArgs, sel))
                                }
                                showCommandSequence(result.title, guarded, updatedSteps)
                            }
                            is ProbeRsEraseAndDumpDialog.DialogActionResult.Erase ->
                                showCommand(
                                    result.plan.title,
                                    guarded,
                                    ProbeRsHardwareOps.withProbeSelector(result.plan.commandArgs, sel),
                                    result.plan.tempPayloadFile
                                )
                            is ProbeRsEraseAndDumpDialog.DialogActionResult.Readback ->
                                showCommand(
                                    result.title,
                                    guarded,
                                    ProbeRsHardwareOps.withProbeSelector(result.commandArgs, sel)
                                )
                            is ProbeRsEraseAndDumpDialog.DialogActionResult.Verify ->
                                showCommand(
                                    result.title,
                                    guarded,
                                    ProbeRsHardwareOps.withProbeSelector(result.commandArgs, sel)
                                )
                        }
                    }
                }
            }
            ProbeRsExplorerAction.RESET, ProbeRsExplorerAction.INFO -> {
                val reset = action == ProbeRsExplorerAction.RESET
                val args = buildList {
                    add(if (reset) "reset" else "info")
                    if (!reset) add("--verbose")
                    if (board.chip.isNotBlank()) { add("--chip"); add(board.chip) }
                    if (board.chipDescriptionPath.isNotBlank()) { add("--chip-description-path"); add(board.chipDescriptionPath) }
                    if (board.probeSelector.isNotBlank()) { add("--probe"); add(board.probeSelector) }
                    add("--protocol"); add(board.wireProtocol.dapValue.lowercase())
                    if (board.speedKhz > 0) { add("--speed"); add(board.speedKhz.toString()) }
                    if (board.connectUnderReset) add("--connect-under-reset")
                }
                showCommand(if (reset) message("explorer.reset") else "probe-rs info", board, args)
            }
            else -> error("Unexpected hardware action: $action")
        }
    }

    private fun showCommand(title: String, board: ProbeRsLaunchSettings, args: List<String>, cleanup: File? = null) {
        ProbeRsCommandRun(title).start(project, buildProbeCommand(board, args), cleanup)
    }

    private fun showCommandSequence(
        title: String,
        board: ProbeRsLaunchSettings,
        steps: List<ProbeRsHardwareOps.CustomFlashStep>
    ) {
        val runSteps = steps.map { step ->
            ProbeRsCommandRun.Step(step.label, buildProbeCommand(board, step.commandArgs))
        }
        ProbeRsCommandRun(title).startSequence(project, runSteps)
    }

    private fun buildProbeCommand(board: ProbeRsLaunchSettings, args: List<String>): GeneralCommandLine {
        val dir = directory(board)
        val command = GeneralCommandLine(listOf(board.probeRsExecutable) + args).withCharset(StandardCharsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            .withEnvironment(board.envVars).withEnvironment("CLICOLOR_FORCE", "1")
        if (dir != null) command.withWorkDirectory(dir)
        return command
    }

    private fun withProbeExecutable(board: ProbeRsLaunchSettings) = board.copy(
        probeRsExecutable = ProbeRsCliService.resolveExecutable(board.probeRsExecutable.ifBlank { "probe-rs" },
            board.envVars, board.passParentEnvs, directory(board)))

    private fun directory(board: ProbeRsLaunchSettings) = board.workingDirectory.ifBlank { project.basePath.orEmpty() }
        .takeIf(String::isNotBlank)?.let(::File)

    private fun background(action: () -> Unit) {
        app.executeOnPooledThread {
            if (!project.isDisposed) try {
                action()
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                onUi { notify(e.message ?: e.javaClass.simpleName, NotificationType.ERROR) }
            }
        }
    }

    private fun onUi(action: () -> Unit) = app.invokeLater { if (!project.isDisposed) action() }

    private fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("probe-rs.notifications")
            .createNotification("ChipProbe", text, type).notify(project)
    }

    companion object {
        internal fun preparedFirmware(config: ProbeRsRunConfiguration, builtArtifact: String?): ProbeRsLaunchSettings {
            val firmware = config.toLaunchSettings(builtArtifact)
            require(File(firmware.programBinary).isFile) {
                message("explorer.no.elf", firmware.programBinary)
            }
            return firmware
        }

        internal fun flashDownloadArguments(s: ProbeRsLaunchSettings) = ProbeRsHardwareOps.buildFlashDownloadArgs(
            s.chip, s.programBinary, s.probeSelector, s.wireProtocol, s.speedKhz, s.connectUnderReset,
            s.flashEraseMode, s.preverifyBeforeFlashing, s.verifyAfterFlashing, s.allowEraseAll,
            s.chipDescriptionPath.takeIf(String::isNotBlank), s.probeRsExtraArgs)
    }
}
