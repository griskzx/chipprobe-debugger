package com.probers.debug.run

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.RunContentBuilder
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.util.Key
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.reflashesOnStart
import com.probers.debug.xdebug.ProbeRsDebugProcess
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.io.File

class ProbeRsProgramRunner : AsyncProgramRunner<RunnerSettings>() {

    companion object {
        // One invocation can attach without rewriting the user's persistent launch configuration.
        internal val ATTACH_OVERRIDE = Key.create<Boolean>("ChipProbe.AttachThisSession")
        internal val GUARDED_SETTINGS = Key.create<com.probers.debug.model.ProbeRsLaunchSettings>("ChipProbe.GuardedSettings")
    }

    override fun getRunnerId(): String = "ProbeRsVisualDebuggerRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean {
        if (profile is ProbeRsCommandRun) return executorId == DefaultRunExecutor.EXECUTOR_ID
        if (profile !is ProbeRsRunConfiguration) return false
        return executorId == DefaultDebugExecutor.EXECUTOR_ID ||
            executorId == DefaultRunExecutor.EXECUTOR_ID
    }

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        if (environment.runProfile is ProbeRsCommandRun) return executeCommand(environment, state)
        FileDocumentManager.getInstance().saveAllDocuments()
        val config = environment.runProfile as ProbeRsRunConfiguration
        val promise = AsyncPromise<RunContentDescriptor?>()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            environment.project,
            message("debug.starting", config.chip),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    if (indicator.isCanceled || environment.project.isDisposed) {
                        promise.setResult(null)
                        return
                    }

                    val builtExe = ProbeRsCargoBuildBeforeRunTaskProvider.builtExecutable(environment)
                    val attachOverride = environment.getUserData(ATTACH_OVERRIDE) == true
                    val useExistingElf = ProbeRsCargoBuildBeforeRunTaskProvider.skipCargoForLaunch(
                        config.sessionMode, config.flashingEnabled, attachOverride, false)
                    val configured = config.toLaunchSettings(builtExe.takeUnless { useExistingElf })
                    val chip = config.validatedChip(configured.envVars)
                    val requested = if (attachOverride)
                        configured.copy(chip = chip, mode = DebugSessionMode.ATTACH) else configured.copy(chip = chip)
                    val binaryFile = File(requested.programBinary)
                    if (!binaryFile.isFile) {
                        throw ExecutionException(
                            if (useExistingElf) message("tier2.elf.missing", requested.programBinary) else
                            message("debug.elf.missing", requested.programBinary) +
                                message("debug.elf.hint")
                        )
                    }
                    ProbeLaunchGuard.validateFirmware(requested)
                    val settings = ProbeLaunchGuard.select(environment.project, requested)
                    if (settings == null || indicator.isCanceled || environment.project.isDisposed) {
                        promise.setResult(null)
                        return
                    }

                    // Spawn OS processes on background thread (avoids IntelliJ EDT SlowOperations warnings!)
                    if (environment.executor.id == DefaultDebugExecutor.EXECUTOR_ID) {
                        val spawnedClient = ProbeRsDapClient.spawnProcess(settings)
                        ApplicationManager.getApplication().invokeLater({
                            if (indicator.isCanceled || environment.project.isDisposed) {
                                Thread({ spawnedClient.close() }, "probe-rs-cleanup").apply { isDaemon = true; start() }
                                promise.setResult(null)
                                return@invokeLater
                            }
                            try {
                                val starter = object : XDebugProcessStarter() {
                                    override fun start(session: XDebugSession): XDebugProcess {
                                        return ProbeRsDebugProcess(session, settings, spawnedClient)
                                    }
                                }
                                // RustRover 2026.x Split-Debugger compatible session builder API
                                val started = XDebuggerManager.getInstance(environment.project)
                                    .newSessionBuilder(starter)
                                    .environment(environment)
                                    .startSession()
                                promise.setResult(started.runContentDescriptor)
                            } catch (t: Throwable) {
                                Thread({ spawnedClient.close() }, "probe-rs-cleanup").apply { isDaemon = true; start() }
                                promise.setError(t)
                            }
                        }, ProbeRsCargoBuildRunner.writeSafeModality())
                    } else {
                        environment.putUserData(GUARDED_SETTINGS, settings)
                        val execRes = try {
                            state.execute(environment.executor, this@ProbeRsProgramRunner)
                        } finally {
                            environment.putUserData(GUARDED_SETTINGS, null)
                        }
                        (execRes?.executionConsole as? ConsoleView)?.print(
                            message(if (settings.reflashesOnStart) "tier2.banner.flash" else "tier2.banner.logs") + "\n",
                            ConsoleViewContentType.SYSTEM_OUTPUT)
                        ApplicationManager.getApplication().invokeLater({
                            if (indicator.isCanceled || environment.project.isDisposed) {
                                execRes?.processHandler?.destroyProcess()
                                promise.setResult(null)
                                return@invokeLater
                            }
                            try {
                                val descriptor = execRes?.let {
                                    RunContentBuilder(it, environment).showRunContent(environment.contentToReuse)
                                }
                                promise.setResult(descriptor)
                            } catch (t: Throwable) {
                                promise.setError(t)
                            }
                        }, ProbeRsCargoBuildRunner.writeSafeModality())
                    }
                } catch (t: Throwable) {
                    promise.setError(t)
                }
            }
        })

        return promise
    }

    private fun executeCommand(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        val promise = AsyncPromise<RunContentDescriptor?>()
        val app = ApplicationManager.getApplication()
        val modality = ProbeRsCargoBuildRunner.writeSafeModality()
        app.executeOnPooledThread {
            try {
                val result = state.execute(environment.executor, this)
                app.invokeLater({
                    try {
                        if (result == null || environment.project.isDisposed) {
                            result?.processHandler?.let { if (!it.isStartNotified) it.startNotify() }
                            promise.setResult(null)
                        } else {
                            promise.setResult(RunContentBuilder(result, environment).showRunContent(environment.contentToReuse))
                        }
                    } catch (e: Throwable) {
                        result?.processHandler?.let { if (!it.isStartNotified) it.startNotify() }
                        promise.setError(e)
                    }
                }, modality)
            } catch (e: Throwable) {
                promise.setError(e)
            }
        }
        return promise
    }
}
