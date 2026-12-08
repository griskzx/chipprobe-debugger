package com.probers.debug.run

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
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.xdebug.ProbeRsDebugProcess
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.io.File

class ProbeRsProgramRunner : AsyncProgramRunner<RunnerSettings>() {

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
        val justMigratedLegacyTask = config.ensureLegacyBeforeRunTaskMigrated()
        val promise = AsyncPromise<RunContentDescriptor?>()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            environment.project,
            "启动嵌入式调试会话 (${config.chip})",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    // If a pre-v0.1.1 config with empty <method v="2"/> was launched before opening settings,
                    // run the migrated Cargo Build once for this launch too so the fresh ELF exists!
                    if (justMigratedLegacyTask && config.sessionMode != DebugSessionMode.ATTACH) {
                        val buildRes = ProbeRsCargoBuildRunner.runCargoBuild(environment.project, config, environment)
                        if (!buildRes.success) {
                            promise.setResult(null)
                            return
                        }
                        if (!buildRes.executablePath.isNullOrBlank()) {
                            environment.putUserData(
                                ProbeRsCargoBuildBeforeRunTaskProvider.BUILT_EXECUTABLE_PATH_KEY,
                                buildRes.executablePath
                            )
                        }
                    }

                    if (indicator.isCanceled || environment.project.isDisposed) {
                        promise.setResult(null)
                        return
                    }

                    val builtExe = environment.getUserData(ProbeRsCargoBuildBeforeRunTaskProvider.BUILT_EXECUTABLE_PATH_KEY)
                    val settings = config.toLaunchSettings(builtExe)
                    val binaryFile = File(settings.programBinary)
                    if (!binaryFile.isFile) {
                        throw ExecutionException(
                            "未找到固件 ELF 文件: ${settings.programBinary}\n" +
                                "请确认已在「执行前(B)」启用 Cargo Build (ChipProbe)，或检查工程目录 / Bin / Target 配置。"
                        )
                    }

                    // Spawn OS processes on background thread (avoids IntelliJ EDT SlowOperations warnings!)
                    if (environment.executor.id == DefaultDebugExecutor.EXECUTOR_ID) {
                        val spawnedClient = ProbeRsDapClient.spawnProcess(settings)
                        ApplicationManager.getApplication().invokeLater {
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
                        }
                    } else {
                        val execRes = state.execute(environment.executor, this@ProbeRsProgramRunner)
                        ApplicationManager.getApplication().invokeLater {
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
                        }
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
        val modality = ModalityState.defaultModalityState()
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
