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
import com.intellij.openapi.ui.Messages
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.project.ElfSizeAnalyzer
import com.probers.debug.run.ProbeRsBuildProfileExecutionTarget
import com.probers.debug.run.ProbeRsCargoBuildBeforeRunTaskProvider
import com.probers.debug.run.ProbeRsCargoBuildRunner
import com.probers.debug.run.ProbeRsCommandRun
import com.probers.debug.run.ProbeRsProgramRunner
import com.probers.debug.run.ProbeRsRunConfiguration
import com.probers.debug.run.ProbeLaunchGuard
import java.io.File
import java.nio.charset.StandardCharsets

internal enum class ProbeRsExplorerAction { RUN, DEBUG, ATTACH, ATTACH_LOGS, BUILD, FLASH, SIZE, RESET, FLASH_MANAGER, SNIFF, INFO }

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
                    // Two feature variants can share exactly the same Cargo output path.
                    // Without a build task or an explicit ELF, ask Cargo for this variant's artifact.
                    if (!hasTasks && snapshot.programBinary.isBlank()) {
                        val result = ProbeRsCargoBuildRunner.runCargoBuild(project, snapshot, env)
                        if (!result.success) {
                            done(false, result.cancelled)
                            return@executeOnPooledThread
                        }
                        built = result.executablePath
                    }
                    val firmware = preparedFirmware(snapshot, built)
                    val selected = if (action == ProbeRsExplorerAction.FLASH)
                        firmware.copy(chip = snapshot.validatedChip(firmware.envVars)) else firmware
                    useFirmware(action, snapshot.name, selected, built != null)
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

    private fun useFirmware(action: ProbeRsExplorerAction, name: String, firmware: ProbeRsLaunchSettings, built: Boolean) {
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
            ProbeRsExplorerAction.SIZE -> showFirmwareSize(name, elf, firmware)
            ProbeRsExplorerAction.BUILD -> if (!built) onUi {
                notify(message("explorer.build.done", elf.path), NotificationType.INFORMATION)
            }
            else -> error("Unexpected firmware action: $action")
        }
    }

    private fun showFirmwareSize(name: String, elf: File, board: ProbeRsLaunchSettings) {
        val info = ProbeRsHardwareOps.getChipMemoryInfo(board.chip, board.probeRsExecutable, board.envVars,
            board.passParentEnvs, directory(board))
        val summary = requireNotNull(ElfSizeAnalyzer.analyze(elf, info?.mappedRamRegions.orEmpty())) {
            message("explorer.elf.invalid", elf.absolutePath)
        }
        val usage = summary.formatSummary(info?.totalFlashBytes, info?.totalRamBytes)
        onUi { Messages.showInfoMessage(project, "$name [${board.chip}]\n${elf.absolutePath}\n\n$usage", message("explorer.size")) }
    }

    fun scanProbes(configuration: ProbeRsRunConfiguration?): List<ProbeInfo> {
        val board = hardwareSettings(configuration, null)
        return ProbeRsCliService.scanProbes(board.probeRsExecutable, board.envVars, board.passParentEnvs,
            workingDir = directory(board)).probes
    }

    private fun hardwareSettings(config: ProbeRsRunConfiguration?, selectedProbe: String?): ProbeRsLaunchSettings {
        if (config != null) {
            return ProbeRsLaunchSettings(chip = config.chip, probeSelector = config.probeSelector,
                workingDirectory = config.effectiveWorkingDirectory().path,
                probeRsExecutable = config.probeRsExecutable, wireProtocol = config.wireProtocol,
                speedKhz = config.speedKhz, connectUnderReset = config.connectUnderReset,
                envVars = config.resolveEffectiveEnvironment(), passParentEnvs = config.envData.isPassParentEnvs)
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
                board.probeRsExecutable, board.envVars, board.passParentEnvs, dir)
            ProbeRsExplorerAction.FLASH_MANAGER -> {
                val dialog = ProbeRsEraseAndDumpDialog(project, board.chip, board.probeSelector, board.wireProtocol,
                    board.speedKhz, board.connectUnderReset, board.probeRsExecutable, board.envVars, board.passParentEnvs, dir)
                if (!dialog.showAndGet()) return
                when (val result = dialog.selectedActionResult) {
                    is ProbeRsEraseAndDumpDialog.DialogActionResult.Erase ->
                        showCommand(result.plan.title, board, result.plan.commandArgs, result.plan.tempPayloadFile)
                    is ProbeRsEraseAndDumpDialog.DialogActionResult.Readback -> showCommand(result.title, board, result.commandArgs)
                    null -> Unit
                }
            }
            ProbeRsExplorerAction.RESET, ProbeRsExplorerAction.INFO -> {
                val reset = action == ProbeRsExplorerAction.RESET
                val args = buildList {
                    add(if (reset) "reset" else "info")
                    if (!reset) add("--verbose")
                    if (board.chip.isNotBlank()) { add("--chip"); add(board.chip) }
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
        val dir = directory(board)
        val command = GeneralCommandLine(listOf(board.probeRsExecutable) + args).withCharset(StandardCharsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            .withEnvironment(board.envVars).withEnvironment("CLICOLOR_FORCE", "1")
        if (dir != null) command.withWorkDirectory(dir)
        ProbeRsCommandRun(title).start(project, command, cleanup)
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
            s.flashEraseMode, s.preverifyBeforeFlashing, s.verifyAfterFlashing, s.allowEraseAll)
    }
}
