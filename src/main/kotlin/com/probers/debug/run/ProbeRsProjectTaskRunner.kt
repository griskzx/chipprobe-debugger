package com.probers.debug.run

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.task.ExecuteRunConfigurationTask
import com.intellij.task.ModuleBuildTask
import com.intellij.task.ProjectModelBuildTask
import com.intellij.task.ProjectTask
import com.intellij.task.ProjectTaskContext
import com.intellij.task.ProjectTaskRunner
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.ui.ProbeRsExplorerOperations
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.util.concurrent.atomic.AtomicBoolean

class ProbeRsProjectTaskRunner : ProjectTaskRunner() {
    override fun canRun(project: Project, projectTask: ProjectTask, context: ProjectTaskContext?): Boolean {
        // A Make task invoked by Before Launch belongs to the IDE's native builder. Taking it over
        // here would re-enter the very same list of before-launch tasks.
        if (context?.sessionId != null && context.runConfiguration != null) return false
        val target = targetConfiguration(projectTask, context?.runConfiguration) {
            RunManager.getInstance(project).selectedConfiguration?.configuration
        } ?: return false
        // Dispatch and execution can be separated by a toolbar configuration change.
        context?.putUserData(BUILD_TARGET, target)
        return true
    }

    override fun run(project: Project, context: ProjectTaskContext, vararg tasks: ProjectTask): Promise<Result> {
        val promise = AsyncPromise<Result>()
        val settled = AtomicBoolean(false)
        fun complete(outcome: BuildOutcome) {
            if (settled.compareAndSet(false, true)) {
                promise.setResult(outcome)
            }
        }
        val target = context.getUserData(BUILD_TARGET) ?: tasks.firstOrNull()?.let { task ->
            targetConfiguration(task, context.runConfiguration) {
                RunManager.getInstance(project).selectedConfiguration?.configuration
            }
        }
        if (project.isDisposed || target == null || tasks.isEmpty()) {
            complete(BuildOutcome.ABORTED)
            return promise
        }

        val settings = RunManager.getInstance(project).findSettings(target)
        if (settings != null) {
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) complete(BuildOutcome.ABORTED)
                else try {
                    ProbeRsExplorerOperations(project).build(settings) { success, cancelled ->
                        complete(when {
                            cancelled -> BuildOutcome.ABORTED
                            success -> BuildOutcome.SUCCESS
                            else -> BuildOutcome.FAILURE
                        })
                    }
                } catch (e: Exception) {
                    promise.setError(e)
                }
            }, ProbeRsCargoBuildRunner.writeSafeModality())
            return promise
        }

        // ProjectTaskManager groups the workspace's module tasks by runner. Build the selected bin once.
        object : Task.Backgroundable(project, message("cmd.build.title", target.name), true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.checkCanceled()
                val build = ProbeRsCargoBuildRunner.runCargoBuild(project, target)
                complete(when {
                    build.cancelled || indicator.isCanceled || project.isDisposed -> BuildOutcome.ABORTED
                    build.success -> BuildOutcome.SUCCESS
                    else -> BuildOutcome.FAILURE
                })
            }

            override fun onCancel() {
                complete(BuildOutcome.ABORTED)
            }

            override fun onThrowable(error: Throwable) {
                complete(BuildOutcome.FAILURE)
                super.onThrowable(error)
            }
        }.queue()
        return promise
    }

    private enum class BuildOutcome(private val aborted: Boolean, private val errors: Boolean) : Result {
        SUCCESS(false, false),
        FAILURE(false, true),
        ABORTED(true, false);

        override fun isAborted(): Boolean = aborted
        override fun hasErrors(): Boolean = errors
    }

    companion object {
        private val BUILD_TARGET = Key.create<ProbeRsRunConfiguration>("chipprobe.projectTask.buildTarget")

        internal fun targetConfiguration(
            task: ProjectTask,
            contextConfiguration: RunConfiguration?,
            selectedConfiguration: () -> RunConfiguration?
        ): ProbeRsRunConfiguration? {
            if (task !is ModuleBuildTask && task !is ProjectModelBuildTask<*> && task !is ExecuteRunConfigurationTask) return null
            val target = (contextConfiguration ?: selectedConfiguration()) as? ProbeRsRunConfiguration ?: return null
            // Execution-environment queries can describe another profile, e.g. a child of a compound run.
            if (task is ExecuteRunConfigurationTask && task.runProfile !== target) return null
            return target
        }
    }
}
