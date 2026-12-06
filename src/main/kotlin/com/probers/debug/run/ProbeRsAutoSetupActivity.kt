package com.probers.debug.run

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.probers.debug.project.CargoEmbeddedDetector
import java.nio.file.Paths

/**
 * Automatically populates RustRover's top-right Run/Debug Configurations dropdown
 * when opening an embedded Rust workspace (just like CLion Embedded / Cargo).
 */
class ProbeRsAutoSetupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val basePath = project.basePath ?: return
        val detected = runCatching { CargoEmbeddedDetector.detectProjects(Paths.get(basePath)) }
            .getOrDefault(emptyList())
        if (detected.isEmpty()) return

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val runManager = RunManager.getInstance(project)
            val configType = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
            val existing = runManager.getConfigurationSettingsList(configType)
            if (existing.isNotEmpty()) return@invokeLater

            val factory = configType.configurationFactories.first()
            var firstCreated: com.intellij.execution.RunnerAndConfigurationSettings? = null
            for (proj in detected) {
                val defaultBin = proj.binaryTargets.firstOrNull() ?: proj.name
                val name = if (detected.size == 1) "${proj.name} (probe-rs)" else "${proj.name}: $defaultBin"
                val settings = runManager.createConfiguration(name, factory)
                val cfg = settings.configuration as ProbeRsRunConfiguration
                cfg.applyDetectedProject(proj, defaultBin)
                // Default haltAfterReset = false so clicking Debug runs directly to user source breakpoints
                cfg.haltAfterReset = false
                runManager.addConfiguration(settings)
                if (firstCreated == null) {
                    firstCreated = settings
                }
            }
            if (runManager.selectedConfiguration == null && firstCreated != null) {
                runManager.selectedConfiguration = firstCreated
            }
        }
    }
}
