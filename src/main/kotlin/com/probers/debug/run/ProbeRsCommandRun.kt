package com.probers.debug.run

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionManager
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.probers.debug.icons.ProbeIcons
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Only start() supplies a confirmed hardware command. The Run tab cannot replay it. */
internal class ProbeRsCommandRun(private val title: String) : RunProfile {
    private data class Invocation(val command: GeneralCommandLine, val cleanup: Disposable?)
    private val pending = AtomicReference<Invocation?>()

    override fun getName() = title
    override fun getIcon() = ProbeIcons.UsbProbe

    override fun getState(executor: Executor, environment: ExecutionEnvironment): CommandLineState? {
        val invocation = pending.getAndSet(null) ?: return null
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                try {
                    if (environment.project.isDisposed) throw ExecutionException(message("command.disposed"))
                    val handler = KillableColoredProcessHandler(invocation.command)
                    invocation.cleanup?.let { cleanup ->
                        handler.addProcessListener(object : ProcessListener {
                            override fun processTerminated(event: ProcessEvent) = Disposer.dispose(cleanup)
                        })
                    }
                    ProcessTerminatedListener.attach(handler)
                    return handler
                } catch (e: Exception) {
                    invocation.cleanup?.let(Disposer::dispose)
                    throw e
                }
            }
        }
    }

    fun start(project: Project, command: GeneralCommandLine, cleanup: File? = null) {
        val lifetime = cleanup?.let { file ->
            file.deleteOnExit()
            Disposable { file.delete() }
        }
        val invocation = Invocation(command, lifetime)
        try {
            if (project.isDisposed || (lifetime != null && !Disposer.tryRegister(project, lifetime))) {
                lifetime?.let(Disposer::dispose)
                return
            }
            val environment = ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), this).build()
            check(pending.compareAndSet(null, invocation)) { message("command.pending") }
            ExecutionManager.getInstance(project).restartRunProfile(environment)
        } catch (e: Exception) {
            pending.compareAndSet(invocation, null)
            lifetime?.let(Disposer::dispose)
            throw e
        }
    }
}
