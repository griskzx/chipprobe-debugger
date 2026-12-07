package com.probers.debug.run

import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.probers.debug.project.CargoEmbeddedDetector
import java.nio.file.Paths

/**
 * Automatically populates RustRover's top-right Run/Debug Configurations dropdown
 * when opening an embedded Rust workspace (just like CLion Embedded / Cargo),
 * and migrates any unconfigured legacy v0.1.0 placeholder configurations cleanly.
 */
class ProbeRsAutoSetupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val basePath = project.basePath ?: return
        val detected = runCatching { CargoEmbeddedDetector.detectProjects(Paths.get(basePath)) }
            .getOrDefault(emptyList())

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val runManager = RunManager.getInstance(project)
            val configType = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
            val existingSettings = runManager.getConfigurationSettingsList(configType)

            // Migrate legacy v0.1.0 <method v="2"/> tasks on all existing ChipProbe configurations
            for (s in existingSettings) {
                (s.configuration as? ProbeRsRunConfiguration)?.ensureLegacyBeforeRunTaskMigrated()
            }

            fun syncSelectedProfileTarget() {
                val activeCfg = runManager.selectedConfiguration?.configuration as? ProbeRsRunConfiguration ?: return
                val desired = ProbeRsBuildProfileExecutionTarget(activeCfg.effectiveCargoProfileName())
                if (ExecutionTargetManager.getActiveTarget(project) != desired) {
                    ExecutionTargetManager.setActiveTarget(project, desired)
                }
            }

            if (detected.isEmpty()) {
                syncSelectedProfileTarget()
                return@invokeLater
            }

            // If there is an empty/unconfigured placeholder (e.g. v0.1.0 "未命名" created when workspace detection failed),
            // populate it in-place with the primary detected project!
            val blankPlaceholder = existingSettings.firstOrNull { s ->
                val c = s.configuration as? ProbeRsRunConfiguration ?: return@firstOrNull false
                c.chip.isBlank() && c.cargoBinaryName.isBlank() && c.programBinary.isBlank()
            }
            if (blankPlaceholder != null) {
                val firstProj = detected.first()
                val defaultBin = firstProj.defaultBinary ?: firstProj.binaryTargets.firstOrNull() ?: firstProj.name
                val cfg = blankPlaceholder.configuration as ProbeRsRunConfiguration
                cfg.applyDetectedProject(firstProj, defaultBin)
                cfg.haltAfterReset = false
                if (cfg.name.isBlank() || cfg.name == "未命名" || cfg.name == "Unnamed" || cfg.name == "probe-rs Debug") {
                    blankPlaceholder.name = if (detected.size == 1) "${firstProj.name} (probe-rs)" else "${firstProj.name}: $defaultBin"
                }
            }

            val factory = configType.configurationFactories.first()
            val coveredDirs = runManager.getConfigurationSettingsList(configType)
                .mapNotNull { s ->
                    val c = s.configuration as? ProbeRsRunConfiguration ?: return@mapNotNull null
                    runCatching { Paths.get(c.workingDirectory).toAbsolutePath().normalize() }.getOrNull()
                }
                .toMutableSet()

            var firstPreferred: RunnerAndConfigurationSettings? = blankPlaceholder
            for (proj in detected) {
                val projPath = runCatching { Paths.get(proj.projectDir).toAbsolutePath().normalize() }.getOrNull()
                if (projPath != null && projPath in coveredDirs) continue

                val defaultBin = proj.defaultBinary ?: proj.binaryTargets.firstOrNull() ?: proj.name
                val name = if (detected.size == 1 && existingSettings.isEmpty()) {
                    "${proj.name} (probe-rs)"
                } else {
                    "${proj.name}: $defaultBin"
                }
                val settings = runManager.createConfiguration(name, factory)
                val cfg = settings.configuration as ProbeRsRunConfiguration
                cfg.applyDetectedProject(proj, defaultBin)
                cfg.haltAfterReset = false
                runManager.addConfiguration(settings)
                if (projPath != null) coveredDirs.add(projPath)
                if (firstPreferred == null) {
                    firstPreferred = settings
                }
            }

            if (runManager.selectedConfiguration == null && firstPreferred != null) {
                runManager.selectedConfiguration = firstPreferred
            }
            syncSelectedProfileTarget()
        }
    }
}
