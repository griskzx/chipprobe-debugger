package com.probers.debug.env

import com.intellij.openapi.project.Project
import org.rust.cargo.project.settings.RsExternalLinterProjectSettingsService
import org.rust.cargo.project.settings.RustProjectSettingsService
import org.rust.cargo.project.settings.RustfmtProjectSettingsService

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
