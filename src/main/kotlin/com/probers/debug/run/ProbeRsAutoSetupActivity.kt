package com.probers.debug.run

import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.ChipProbeProjectActivation
import java.nio.file.Path

internal data class CargoImportTarget(val pkg: EmbeddedCargoProject, val bin: String) {
    companion object {
        fun from(packages: List<EmbeddedCargoProject>): List<CargoImportTarget> = packages.flatMap { pkg ->
            pkg.binaryTargets.sortedBy { it != pkg.defaultBinary }.map { CargoImportTarget(pkg, it) }
        }.distinctBy { it.pkg.projectDir to it.bin }
    }
}

/** All RunManager reads and writes here run on the EDT. Discovery itself runs in the background. */
internal class FirmwareConfigurationImport(private val project: Project) {
    private val manager = RunManager.getInstance(project)
    private val type = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
    private val state = PropertiesComponent.getInstance(project)
    private val existing get() = manager.getConfigurationSettingsList(type)

    fun shouldDiscoverOnOpen(): Boolean {
        val configurations = existing
        configurations.forEach { (it.configuration as ProbeRsRunConfiguration).ensureLegacyBeforeRunTaskMigrated() }
        val selected = manager.selectedConfiguration?.configuration as? ProbeRsRunConfiguration
        if (selected != null) {
            val target = ProbeRsBuildProfileExecutionTarget(selected.effectiveCargoProfileName())
            if (ExecutionTargetManager.getActiveTarget(project) != target) ExecutionTargetManager.setActiveTarget(project, target)
        }
        if (configurations.isNotEmpty()) state.setValue(INITIALIZED, true)
        return !state.getBoolean(INITIALIZED)
    }

    fun finishFirstOpen(packages: List<EmbeddedCargoProject>) {
        if (state.getBoolean(INITIALIZED)) return
        if (existing.isEmpty()) {
            val created = importTargets(CargoImportTarget.from(packages))
            if (manager.selectedConfiguration == null) manager.selectedConfiguration = created.firstOrNull()
        }
        state.setValue(INITIALIZED, true)
    }

    fun available(targets: List<CargoImportTarget>): List<CargoImportTarget> {
        val configurations = existing.map { it.configuration as ProbeRsRunConfiguration }
        return targets.filterNot { target ->
            configurations.any { config ->
                if (config.cargoBinaryName != target.bin) return@any false
                val cwd = config.effectiveWorkingDirectory().toPath()
                cwd == Path.of(target.pkg.projectDir) || (
                    target.pkg.workspaceRoot?.let(Path::of) == cwd &&
                        target.pkg.name in CargoBuildSelection(cwd.toFile(), ParametersListUtil.parse(config.cargoCommand)).packages
                )
            }
        }
    }

    fun importTargets(selected: List<CargoImportTarget>): List<RunnerAndConfigurationSettings> {
        return available(selected.distinctBy { it.pkg.projectDir to it.bin }).map { target ->
            val name = manager.suggestUniqueName("${target.pkg.name}: ${target.bin}", type)
            manager.createConfiguration(name, type.configurationFactories.first()).also { settings ->
                (settings.configuration as ProbeRsRunConfiguration).applyDetectedProject(target.pkg, target.bin)
                manager.addConfiguration(settings)
            }
        }
    }

    companion object {
        private const val INITIALIZED = "chipprobe.firmware.configurations.initialized"
    }
}

class ProbeRsAutoSetupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val dir = project.basePath?.let(Path::of) ?: return
        val app = ApplicationManager.getApplication()
        app.invokeLater({
            if (project.isDisposed) return@invokeLater
            val importer = FirmwareConfigurationImport(project)
            if (importer.shouldDiscoverOnOpen()) app.executeOnPooledThread {
                if (project.isDisposed) return@executeOnPooledThread
                // Avoid spawning `cargo metadata` or writing workspace flags for non-embedded projects.
                if (!ChipProbeProjectActivation.isActiveInBackground(project)) return@executeOnPooledThread
                val targets = CargoEmbeddedDetector.detectProjects(dir)
                app.invokeLater({ if (!project.isDisposed) importer.finishFirstOpen(targets) }, ProbeRsCargoBuildRunner.writeSafeModality())
            }
        }, ProbeRsCargoBuildRunner.writeSafeModality())
    }
}
