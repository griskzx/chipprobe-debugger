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
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.project.DefmtLogParser
import com.probers.debug.xdebug.ProbeRsDebugProcess
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.io.File

class ProbeRsProgramRunner : AsyncProgramRunner<RunnerSettings>() {

    override fun getRunnerId(): String = "ProbeRsVisualDebuggerRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean {
        if (profile !is ProbeRsRunConfiguration) return false
        return executorId == DefaultDebugExecutor.EXECUTOR_ID ||
            executorId == DefaultRunExecutor.EXECUTOR_ID
    }

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        FileDocumentManager.getInstance().saveAllDocuments()
        val config = environment.runProfile as ProbeRsRunConfiguration
        val settings = config.toLaunchSettings()
        val promise = AsyncPromise<RunContentDescriptor?>()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            environment.project,
            "准备嵌入式固件与调试会话 (${settings.chip})",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    if (settings.buildBeforeLaunch && settings.mode == DebugSessionMode.LAUNCH) {
                        runCargoBuildIfConfigured(settings, indicator)
                    }
                    if (indicator.isCanceled || environment.project.isDisposed) {
                        promise.setResult(null)
                        return
                    }
                    val binaryFile = File(settings.programBinary)
                    if (!binaryFile.isFile) {
                        throw ExecutionException("未找到固件 ELF 文件: ${settings.programBinary}")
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

    private fun runCargoBuildIfConfigured(settings: ProbeRsLaunchSettings, indicator: ProgressIndicator) {
        if (settings.workingDirectory.isBlank()) return
        val workDir = File(settings.workingDirectory)
        if (!File(workDir, "Cargo.toml").isFile) return

        indicator.text = "正在编译嵌入式固件 (cargo build)..."
        val cmd = mutableListOf("cargo", "build")
        if (settings.cargoBinaryName.isNotBlank()) {
            cmd.addAll(listOf("--bin", settings.cargoBinaryName))
        }
        if (settings.cargoTargetTriple.isNotBlank()) {
            cmd.addAll(listOf("--target", settings.cargoTargetTriple))
        }
        if (settings.cargoReleaseBuild) {
            cmd.add("--release")
        }
        if (settings.cargoExtraArgs.isNotBlank()) {
            cmd.addAll(settings.cargoExtraArgs.trim().split(Regex("""\s+""")))
        }

        val buildRes = ProbeRsCliService.runCommand(
            cmd,
            workingDir = workDir,
            timeoutSeconds = 300,
            isCancelled = { indicator.isCanceled }
        )
        if (indicator.isCanceled) return
        if (!buildRes.isSuccess) {
            val cleanErr = DefmtLogParser.stripAnsi(buildRes.combinedOutput)
            throw ExecutionException("cargo build 失败 (exit=${buildRes.exitCode}):\n$cleanErr")
        }
    }
}
