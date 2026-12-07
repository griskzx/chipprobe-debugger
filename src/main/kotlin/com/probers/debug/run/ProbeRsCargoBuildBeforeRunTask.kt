package com.probers.debug.run

import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.util.Key
import com.probers.debug.model.DebugSessionMode
import javax.swing.Icon

class ProbeRsCargoBuildBeforeRunTask : BeforeRunTask<ProbeRsCargoBuildBeforeRunTask>(ProbeRsCargoBuildBeforeRunTaskProvider.ID) {
    init {
        isEnabled = true
    }
}

/**
 * Standard JetBrains "Before launch" (`执行前(B)`) task provider for ChipProbe configurations.
 * Enabled by default on `ProbeRsRunConfiguration` and streams compilation progress to the Build Tool Window.
 */
class ProbeRsCargoBuildBeforeRunTaskProvider : BeforeRunTaskProvider<ProbeRsCargoBuildBeforeRunTask>() {

    override fun getId(): Key<ProbeRsCargoBuildBeforeRunTask> = ID

    override fun getName(): String = "Cargo Build (ChipProbe)"

    override fun getDescription(task: ProbeRsCargoBuildBeforeRunTask): String =
        "执行 cargo build 编译固件"

    override fun getIcon(): Icon = AllIcons.Toolwindows.ToolWindowBuild

    override fun getTaskIcon(task: ProbeRsCargoBuildBeforeRunTask): Icon = AllIcons.Toolwindows.ToolWindowBuild

    override fun isSingleton(): Boolean = true

    override fun createTask(runConfiguration: RunConfiguration): ProbeRsCargoBuildBeforeRunTask? {
        if (runConfiguration !is ProbeRsRunConfiguration) return null
        return ProbeRsCargoBuildBeforeRunTask().apply {
            isEnabled = true
        }
    }

    override fun canExecuteTask(
        configuration: RunConfiguration,
        task: ProbeRsCargoBuildBeforeRunTask
    ): Boolean = configuration is ProbeRsRunConfiguration

    override fun executeTask(
        context: DataContext,
        configuration: RunConfiguration,
        env: ExecutionEnvironment,
        task: ProbeRsCargoBuildBeforeRunTask
    ): Boolean {
        val probeConfig = configuration as? ProbeRsRunConfiguration ?: return true
        // Never rebuild firmware when hot-attaching to an already-running MCU!
        if (probeConfig.sessionMode == DebugSessionMode.ATTACH) {
            return true
        }
        val result = ProbeRsCargoBuildRunner.runCargoBuild(env.project, probeConfig, env)
        if (result.success && !result.executablePath.isNullOrBlank()) {
            env.putUserData(BUILT_EXECUTABLE_PATH_KEY, result.executablePath)
        }
        return result.success
    }

    companion object {
        @JvmField
        val ID: Key<ProbeRsCargoBuildBeforeRunTask> = Key.create("ChipProbe.CargoBuildBeforeRunTask")

        @JvmField
        val BUILT_EXECUTABLE_PATH_KEY: Key<String> = Key.create("ChipProbe.BuiltExecutablePath")
    }
}
