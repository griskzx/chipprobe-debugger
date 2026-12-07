package com.probers.debug.run

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionManager
import com.intellij.execution.Executor
import com.intellij.execution.RunProfileStarter
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.RunContentBuilder
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.probers.debug.icons.ProbeIcons
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.io.File

/** One invocation of a hardware tool. Repeating an erase must go through its confirmation dialog. */
internal class ProbeRsCommandRun(private val title: String) : RunProfile {
    override fun getName() = title
    override fun getIcon() = ProbeIcons.UsbProbe
    override fun getState(executor: Executor, environment: ExecutionEnvironment) = null

    fun start(project: Project, command: GeneralCommandLine, cleanup: File? = null) {
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder.create(project, executor, this).build()
        val starter = object : RunProfileStarter() {
            override fun executeAsync(environment: ExecutionEnvironment): Promise<RunContentDescriptor> {
                val result = AsyncPromise<RunContentDescriptor>()
                val app = ApplicationManager.getApplication()
                val modality = ModalityState.defaultModalityState()
                app.executeOnPooledThread {
                    try {
                        if (project.isDisposed) {
                            cleanup?.delete()
                            result.cancel()
                            return@executeOnPooledThread
                        }
                        cleanup?.let { OSProcessHandler.deleteFileOnTermination(command, it) }
                        val handler = KillableColoredProcessHandler(command)
                        ProcessTerminatedListener.attach(handler)
                        app.invokeLater({
                            try {
                                if (project.isDisposed) {
                                    handler.startNotify()
                                    result.cancel()
                                    return@invokeLater
                                }
                                val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
                                console.attachToProcess(handler)
                                val descriptor = RunContentBuilder(DefaultExecutionResult(console, handler), environment)
                                    .showRunContent(null)
                                result.setResult(descriptor)
                            } catch (e: Exception) {
                                if (!handler.isStartNotified) handler.startNotify()
                                result.setError(e)
                            }
                        }, modality)
                    } catch (e: Exception) {
                        cleanup?.delete()
                        result.setError(e)
                    }
                }
                return result
            }
        }
        // ExecutionManager assigns the platform descriptor ID before showing the Run tab.
        ExecutionManager.getInstance(project).startRunProfile(starter, environment)
    }
}
