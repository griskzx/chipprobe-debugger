package com.probers.debug.run

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.util.Key
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.project.LinkerScriptLayout
import java.util.concurrent.atomic.AtomicReference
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

    override fun getName(): String = message("build.task")

    override fun getDescription(task: ProbeRsCargoBuildBeforeRunTask): String =
        message("build.task.description")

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
        if (probeConfig.cargoCommand.isBlank() && probeConfig.programBinary.isNotBlank()) return true
        if (skipCargoForLaunch(probeConfig.sessionMode, probeConfig.flashingEnabled,
                env.getUserData(ProbeRsProgramRunner.ATTACH_OVERRIDE) == true,
                env.getUserData(FIRMWARE_PREPARATION) == true)) {
            return true
        }
        val result = ProbeRsCargoBuildRunner.runCargoBuild(env.project, probeConfig, env)
        if (result.success && !result.executablePath.isNullOrBlank()) {
            recordExecutable(env, result.executablePath, result.linkerLayout)
        }
        return result.success
    }

    companion object {
        // Leave a missing ELF to the launcher, which can explain how to provision the symbols.
        internal fun skipCargoForLaunch(mode: DebugSessionMode, flashingEnabled: Boolean,
                                        attachOverride: Boolean, firmwarePreparation: Boolean): Boolean =
            !firmwarePreparation && (attachOverride || mode == DebugSessionMode.ATTACH || !flashingEnabled)

        private data class RecordedBuildArtifact(
            val executable: String,
            val linkerLayout: LinkerScriptLayout? = null
        )

        val FIRMWARE_PREPARATION = Key.create<Boolean>("ChipProbe.PrepareFirmware")
        private val BUILD_RESULT = Key.create<AtomicReference<RecordedBuildArtifact?>>("ChipProbe.CargoBuildResult")

        // The IDE copies user data into a child ExecutionEnvironment for each Before Launch task.
        // Give one launch and its task environments the same holder, including concurrent launches of one config.
        fun prepareBuildResult(environment: ExecutionEnvironment) {
            environment.putUserData(BUILD_RESULT, AtomicReference(null))
            environment.putUserData(BUILT_EXECUTABLE_PATH_KEY, null)
        }

        fun builtExecutable(environment: ExecutionEnvironment): String? =
            environment.getUserData(BUILD_RESULT)?.get()?.executable ?: environment.getUserData(BUILT_EXECUTABLE_PATH_KEY)

        fun builtLinkerLayout(environment: ExecutionEnvironment): LinkerScriptLayout? =
            environment.getUserData(BUILD_RESULT)?.get()?.linkerLayout

        internal fun recordExecutable(
            environment: ExecutionEnvironment,
            executable: String,
            linkerLayout: LinkerScriptLayout? = null
        ) {
            environment.getUserData(BUILD_RESULT)?.set(RecordedBuildArtifact(executable, linkerLayout))
            environment.putUserData(BUILT_EXECUTABLE_PATH_KEY, executable)
        }

        @JvmField
        val ID: Key<ProbeRsCargoBuildBeforeRunTask> = Key.create("ChipProbe.CargoBuildBeforeRunTask")

        @JvmField
        val BUILT_EXECUTABLE_PATH_KEY: Key<String> = Key.create("ChipProbe.BuiltExecutablePath")
    }
}
