package com.probers.debug.env

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.probers.debug.project.ChipProbeProjectActivation
import org.rust.cargo.project.settings.RsExternalLinterProjectSettingsService
import org.rust.cargo.project.settings.RustProjectSettingsService
import org.rust.cargo.project.settings.RustfmtProjectSettingsService
import org.rust.cargo.runconfig.CargoCommandConfigurationExtension
import org.rust.cargo.runconfig.ConfigurationExtensionContext
import org.rust.cargo.runconfig.command.CargoCommandConfiguration
import java.io.File

class ChipProbeRustEnvBridge : ChipProbeEnvSyncTarget {
    override val targetId = "rust"

    override fun sync(project: Project, merge: (Map<String, String>) -> Map<String, String>) {
        val settings = project.getService(RustProjectSettingsService::class.java)
        val merged = merge(settings.envs)
        if (merged != settings.envs) settings.modify { it.envs = merged.toMutableMap() }
    }
}

class ChipProbeExternalLinterEnvBridge : ChipProbeEnvSyncTarget {
    override val targetId = "rust.externalLinter"

    override fun sync(project: Project, merge: (Map<String, String>) -> Map<String, String>) {
        val settings = project.getService(RsExternalLinterProjectSettingsService::class.java)
        val merged = merge(settings.envs)
        if (merged != settings.envs) settings.modify { it.envs = merged.toMutableMap() }
    }
}

class ChipProbeRustfmtEnvBridge : ChipProbeEnvSyncTarget {
    override val targetId = "rust.rustfmt"

    override fun sync(project: Project, merge: (Map<String, String>) -> Map<String, String>) {
        val settings = project.getService(RustfmtProjectSettingsService::class.java)
        val merged = merge(settings.envs)
        if (merged != settings.envs) settings.modify { it.envs = merged.toMutableMap() }
    }
}

class ChipProbeCargoRunEnvExtension : CargoCommandConfigurationExtension() {
    override fun isApplicableFor(configuration: CargoCommandConfiguration): Boolean = true

    override fun isEnabledFor(applicableConfiguration: CargoCommandConfiguration, runnerSettings: RunnerSettings?): Boolean = true

    override fun patchCommandLine(
        configuration: CargoCommandConfiguration,
        environment: ExecutionEnvironment,
        cmdLine: GeneralCommandLine,
        context: ConfigurationExtensionContext
    ) {
        val project = configuration.project
        // Never inject `.env` variables into native Cargo runs on non-embedded projects.
        if (!ChipProbeProjectActivation.isActiveInBackground(project)) return
        val projectDir = project.basePath?.let(::File)
        val workDir = configuration.workingDirectory?.takeIf { it.isNotBlank() }?.let {
            projectDir?.resolve(it) ?: File(it)
        }
        val overlay = project.getService(ChipProbeProjectEnvService::class.java)
            .resolveIdeOverlay(projectDir, workDir)
        appendCargoEnvironment(cmdLine, overlay, configuration.envs)
    }

    override fun attachToProcess(
        configuration: CargoCommandConfiguration,
        handler: ProcessHandler,
        environment: ExecutionEnvironment,
        context: ConfigurationExtensionContext
    ) = Unit
}

internal fun appendCargoEnvironment(
    cmdLine: GeneralCommandLine,
    overlay: Map<String, String>,
    explicit: Map<String, String>
) {
    val explicitKeys = if (File.separatorChar == '\\') explicit.keys.toSortedSet(String.CASE_INSENSITIVE_ORDER) else explicit.keys
    for ((key, value) in overlay) {
        if (key !in explicitKeys && !key.equals("PATH", ignoreCase = true)) cmdLine.withEnvironment(key, value)
    }
}
