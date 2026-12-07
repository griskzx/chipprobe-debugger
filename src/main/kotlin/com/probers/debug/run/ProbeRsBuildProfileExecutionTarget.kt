package com.probers.debug.run

import com.intellij.execution.ExecutionTarget
import com.intellij.execution.ExecutionTargetListener
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.ExecutionTargetProvider
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import javax.swing.Icon

/**
 * Exposes Cargo build profiles (`dev`, `release`, and custom `[profile.<name>]` from `Cargo.toml`)
 * directly in the main IDE toolbar to the left of the Run Configuration selector —
 * matching JetBrains RustRover's official Cargo profile dropdown (`dev v` / `release v`).
 */
class ProbeRsBuildProfileExecutionTarget(val profileName: String) : ExecutionTarget() {

    override fun getId(): String = "$ID_PREFIX$profileName"

    override fun getDisplayName(): String = profileName

    override fun getGroupName(): String = "Cargo Build Profiles"

    override fun getIcon(): Icon? = null

    override fun canRun(configuration: RunConfiguration): Boolean =
        configuration is ProbeRsRunConfiguration

    companion object {
        const val ID_PREFIX = "ChipProbeBuildProfile:"
        const val PROFILE_DEV = "dev"
        const val PROFILE_RELEASE = "release"
    }
}

class ProbeRsBuildProfileExecutionTargetProvider : ExecutionTargetProvider() {

    override fun getTargets(project: Project, configuration: RunConfiguration): List<ExecutionTarget> {
        if (configuration !is ProbeRsRunConfiguration) return emptyList()
        val activeProfile = configuration.effectiveCargoProfileName()
        val customProfiles = configuration.detectAvailableCustomProfiles()

        val orderedNames = LinkedHashSet<String>().apply {
            add(ProbeRsBuildProfileExecutionTarget.PROFILE_DEV)
            add(ProbeRsBuildProfileExecutionTarget.PROFILE_RELEASE)
            addAll(customProfiles)
            if (activeProfile.isNotBlank()) {
                add(activeProfile)
            }
        }
        return orderedNames.map { ProbeRsBuildProfileExecutionTarget(it) }
    }
}

/**
 * Updates the selected `ProbeRsRunConfiguration` when the user switches `dev` <-> `release` (or custom profile)
 * in the main toolbar dropdown.
 */
class ProbeRsProfileExecutionTargetListener(private val project: Project) : ExecutionTargetListener {

    override fun activeTargetChanged(newTarget: ExecutionTarget) {
        if (newTarget !is ProbeRsBuildProfileExecutionTarget) return
        val selected = RunManager.getInstance(project).selectedConfiguration?.configuration as? ProbeRsRunConfiguration
            ?: return
        if (selected.effectiveCargoProfileName() != newTarget.profileName) {
            selected.setActiveCargoProfile(newTarget.profileName)
        }
    }
}

/**
 * Syncs the outer main toolbar profile dropdown whenever the user selects or edits a `ProbeRsRunConfiguration`.
 */
class ProbeRsProfileRunManagerListener(private val project: Project) : RunManagerListener {

    override fun runConfigurationSelected(settings: RunnerAndConfigurationSettings?) {
        syncToolbarTarget(settings)
    }

    override fun runConfigurationChanged(settings: RunnerAndConfigurationSettings, existingId: String?) {
        if (RunManager.getInstance(project).selectedConfiguration === settings) {
            syncToolbarTarget(settings)
        }
    }

    private fun syncToolbarTarget(settings: RunnerAndConfigurationSettings?) {
        val config = settings?.configuration as? ProbeRsRunConfiguration ?: return
        val profile = config.effectiveCargoProfileName()
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val desired = ProbeRsBuildProfileExecutionTarget(profile)
            if (ExecutionTargetManager.getActiveTarget(project) != desired) {
                ExecutionTargetManager.setActiveTarget(project, desired)
            }
        }
    }
}
