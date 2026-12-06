package com.probers.debug.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.probers.debug.project.CargoEmbeddedDetector
import java.io.File
import java.nio.file.Paths

/**
 * Enables right-clicking any `.rs` binary (`src/main.rs`, `src/bin/hello.rs`) or `Cargo.toml`
 * in Project View or Editor to immediately Run or Debug via `probe-rs`.
 */
class ProbeRsRunConfigurationProducer : LazyRunConfigurationProducer<ProbeRsRunConfiguration>() {

    override fun getConfigurationFactory(): ConfigurationFactory =
        ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
            .configurationFactories.first()

    override fun setupConfigurationFromContext(
        configuration: ProbeRsRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>
    ): Boolean {
        val vFile = context.location?.virtualFile ?: return false
        val resolved = resolveTargetFromVirtualFile(vFile) ?: return false
        val (cargoDir, binName) = resolved
        val embedded = runCatching { CargoEmbeddedDetector.detectProjects(cargoDir.toPath()) }
            .getOrNull()?.firstOrNull() ?: return false
        if (embedded.chip.isNullOrBlank()) return false

        val effectiveBin = binName ?: embedded.binaryTargets.firstOrNull() ?: embedded.name
        configuration.name = "$effectiveBin (${embedded.chip})"
        configuration.applyDetectedProject(embedded, effectiveBin)
        configuration.haltAfterReset = false
        return true
    }

    override fun isConfigurationFromContext(
        configuration: ProbeRsRunConfiguration,
        context: ConfigurationContext
    ): Boolean {
        val vFile = context.location?.virtualFile ?: return false
        val (cargoDir, binName) = resolveTargetFromVirtualFile(vFile) ?: return false
        val sameDir = runCatching {
            Paths.get(configuration.workingDirectory).toAbsolutePath().normalize() ==
                cargoDir.toPath().toAbsolutePath().normalize()
        }.getOrDefault(false)
        if (!sameDir) return false
        return binName == null || configuration.cargoBinaryName == binName
    }

    private fun resolveTargetFromVirtualFile(vFile: VirtualFile): Pair<File, String?>? {
        val ext = vFile.extension?.lowercase()
        val isCargoToml = vFile.name.equals("Cargo.toml", ignoreCase = true)
        if (ext != "rs" && !isCargoToml) return null

        var dir = if (vFile.isDirectory) File(vFile.path) else File(vFile.path).parentFile
        var steps = 0
        while (dir != null && steps < 5) {
            if (File(dir, "Cargo.toml").isFile &&
                (File(dir, ".cargo/config.toml").isFile || File(dir, ".cargo/config").isFile || File(dir, "Embed.toml").isFile)
            ) {
                val binName = if (ext == "rs" && vFile.parent?.name == "bin") {
                    vFile.nameWithoutExtension
                } else {
                    null
                }
                return dir to binName
            }
            dir = dir.parentFile
            steps++
        }
        return null
    }
}
