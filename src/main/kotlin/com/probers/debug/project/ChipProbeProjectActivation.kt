package com.probers.debug.project

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.run.ProbeRsConfigurationType
import java.nio.file.Path

/**
 * Centralized project-level activation gate keeping ChipProbe completely dormant on non-embedded
 * projects until the user explicitly opts in.
 *
 * A project activates ChipProbe automatically only when fast static TOML inspection recognizes an
 * embedded Rust target (bare-metal triple, `probe-rs` runner, `Embed.toml`, `memory.x`, `#![no_std]`,
 * or embedded runtime dependencies). Non-embedded projects (including plain host Rust or Linux/WASM
 * cross-compile crates) stay untouched — zero subprocesses, zero `.env` injection into Terminal or
 * official Cargo runs, and zero `.idea/chipprobe/` writes — unless the user actively creates a
 * ChipProbe run configuration, opens the ChipProbe tool window, or saves ChipProbe env settings.
 */
object ChipProbeProjectActivation {
    private val USER_ACTIVATED_KEY = Key.create<Boolean>("chipprobe.project.userActivated")
    private val EMBEDDED_CACHE_KEY = Key.create<Boolean>("chipprobe.project.embeddedDetected")

    /** Marks [project] as explicitly activated by a direct user action (e.g. opening the tool window). */
    fun markUserActivated(project: Project) {
        if (!project.isDisposed) {
            project.putUserData(USER_ACTIVATED_KEY, true)
        }
    }

    /** Clears the cached static embedded-project scan result after Cargo/Embed config files change. */
    fun invalidateEmbeddedCache(project: Project) {
        if (!project.isDisposed) {
            project.putUserData(EMBEDDED_CACHE_KEY, null)
        }
    }

    internal fun resetActivationForTest(project: Project) {
        if (!project.isDisposed) {
            project.putUserData(USER_ACTIVATED_KEY, null)
            project.putUserData(EMBEDDED_CACHE_KEY, null)
        }
    }

    /**
     * Non-blocking activation check safe for EDT listeners (such as terminal window open events).
     * Never performs filesystem scans; uses cached detection results plus explicit user opt-in state.
     */
    fun isActiveFast(project: Project): Boolean {
        if (project.isDisposed) return false
        if (hasExplicitOptIn(project)) return true
        return project.getUserData(EMBEDDED_CACHE_KEY) == true
    }

    /**
     * Background-thread activation check that populates the static embedded-project cache via
     * [CargoEmbeddedDetector.hasEmbeddedProjectFast] (pure TOML scan, no `cargo metadata` spawn).
     */
    fun isActiveInBackground(project: Project): Boolean {
        if (project.isDisposed) return false
        if (hasExplicitOptIn(project)) return true
        project.getUserData(EMBEDDED_CACHE_KEY)?.let { return it }
        val basePath = project.basePath?.takeIf(String::isNotBlank) ?: return false
        val detected = runCatching {
            CargoEmbeddedDetector.hasEmbeddedProjectFast(Path.of(basePath))
        }.getOrDefault(false)
        if (!project.isDisposed) {
            project.putUserData(EMBEDDED_CACHE_KEY, detected)
        }
        return detected
    }

    private fun hasExplicitOptIn(project: Project): Boolean {
        if (project.getUserData(USER_ACTIVATED_KEY) == true) return true
        val hasRunConfig = runCatching {
            val type = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
            RunManager.getInstance(project).getConfigurationSettingsList(type).isNotEmpty()
        }.getOrDefault(false)
        if (hasRunConfig) return true
        val envService = runCatching {
            project.getService(ChipProbeProjectEnvService::class.java)
        }.getOrNull()
        return envService?.hasExplicitConfigurationOrManagedState() == true
    }
}
