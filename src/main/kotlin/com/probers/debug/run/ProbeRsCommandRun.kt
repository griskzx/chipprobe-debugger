package com.probers.debug.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionManager
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.probers.debug.console.ProbeRsColoredProcessHandler
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.icons.ProbeIcons
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Ephemeral one-shot hardware command runner (single command or ordered multi-step sequence).
 * Only `start()` / `startSequence()` supplies a confirmed command; the Run tab cannot replay it.
 */
internal class ProbeRsCommandRun(private val title: String) : RunProfile {
    data class Step(val label: String, val command: GeneralCommandLine)

    private sealed class Invocation {
        abstract val cleanup: Disposable?

        data class Single(val command: GeneralCommandLine, override val cleanup: Disposable?) : Invocation()
        data class Sequence(val steps: List<Step>, override val cleanup: Disposable?) : Invocation()
    }

    private val pending = AtomicReference<Invocation?>()

    override fun getName() = title
    override fun getIcon() = ProbeIcons.UsbProbe

    override fun getState(executor: Executor, environment: ExecutionEnvironment): CommandLineState? {
        val invocation = pending.getAndSet(null) ?: return null
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                try {
                    if (environment.project.isDisposed) throw ExecutionException(message("command.disposed"))
                    val handler: ProcessHandler = when (invocation) {
                        is Invocation.Single -> ProbeRsColoredProcessHandler(invocation.command)
                        is Invocation.Sequence -> SequentialCommandProcessHandler(invocation.steps)
                    }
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
        launchInvocation(project, Invocation.Single(command, lifetime))
    }

    fun startSequence(project: Project, steps: List<Step>) {
        if (steps.isEmpty()) return
        if (steps.size == 1) {
            start(project, steps.first().command)
            return
        }
        launchInvocation(project, Invocation.Sequence(steps, null))
    }

    private fun launchInvocation(project: Project, invocation: Invocation) {
        val lifetime = invocation.cleanup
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

    private class SequentialCommandProcessHandler(
        private val steps: List<Step>
    ) : ProcessHandler() {
        @Volatile private var activeChild: ProbeRsColoredProcessHandler? = null
        @Volatile private var cancelled = false

        override fun startNotify() {
            super.startNotify()
            Thread({
                var finalExit = 0
                try {
                    for ((idx, step) in steps.withIndex()) {
                        if (cancelled) {
                            finalExit = -1
                            break
                        }
                        if (idx > 0) notifyTextAvailable("\n", ProcessOutputTypes.SYSTEM)
                        notifyTextAvailable(
                            message("command.step.header", idx + 1, steps.size, step.label) + "\n",
                            ProcessOutputTypes.SYSTEM
                        )
                        notifyTextAvailable(step.command.commandLineString + "\n", ProcessOutputTypes.SYSTEM)

                        val child = ProbeRsColoredProcessHandler(step.command)
                        activeChild = child
                        val stepExit = AtomicInteger(-1)
                        val done = CountDownLatch(1)
                        child.addProcessListener(object : ProcessListener {
                            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                                if (outputType != ProcessOutputTypes.SYSTEM) {
                                    notifyTextAvailable(event.text, outputType)
                                }
                            }

                            override fun processTerminated(event: ProcessEvent) {
                                stepExit.set(event.exitCode)
                                done.countDown()
                            }
                        })
                        child.startNotify()
                        if (cancelled) {
                            child.destroyProcess()
                            done.await()
                            finalExit = -1
                            break
                        }
                        done.await()
                        activeChild = null
                        val code = stepExit.get()
                        if (code != 0) {
                            finalExit = code
                            if (!cancelled) {
                                notifyTextAvailable(
                                    "\n" + message("command.step.failed", idx + 1, steps.size, step.label, code) + "\n",
                                    ProcessOutputTypes.STDERR
                                )
                            }
                            break
                        }
                    }
                    if (finalExit == 0 && !cancelled && steps.size > 1) {
                        notifyTextAvailable(
                            "\n" + message("command.step.all.done", steps.size) + "\n",
                            ProcessOutputTypes.SYSTEM
                        )
                    }
                } catch (t: Throwable) {
                    finalExit = -1
                    notifyTextAvailable(
                        "\n" + (t.message ?: t.javaClass.simpleName) + "\n",
                        ProcessOutputTypes.STDERR
                    )
                } finally {
                    activeChild = null
                    notifyProcessTerminated(finalExit)
                }
            }, "chipprobe-command-sequence").apply {
                isDaemon = true
                start()
            }
        }

        override fun destroyProcessImpl() {
            cancelled = true
            activeChild?.destroyProcess()
        }

        override fun detachProcessImpl() {
            cancelled = true
            activeChild?.detachProcess()
        }

        override fun detachIsDefault(): Boolean = false

        override fun getProcessInput(): OutputStream? = null
    }
}
