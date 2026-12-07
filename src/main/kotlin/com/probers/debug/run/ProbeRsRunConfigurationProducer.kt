package com.probers.debug.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.probers.debug.project.CargoEmbeddedDetector
import java.nio.file.InvalidPathException
import java.nio.file.Path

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
        val cargoDir = packageDirectory(vFile) ?: return false
        val embedded = CargoEmbeddedDetector.detectProjects(cargoDir)
            .firstOrNull { it.projectDir == cargoDir.toString() } ?: return false
        val bin = CargoEmbeddedDetector.binaryForSource(cargoDir, vFile.toNioPath())
            ?: embedded.defaultBinary ?: embedded.name
        configuration.name = embedded.chip?.let { "$bin ($it)" } ?: bin
        configuration.applyDetectedProject(embedded, bin)
        configuration.haltAfterReset = false
        return true
    }

    override fun isConfigurationFromContext(
        configuration: ProbeRsRunConfiguration,
        context: ConfigurationContext
    ): Boolean {
        val vFile = context.location?.virtualFile ?: return false
        val cargoDir = packageDirectory(vFile) ?: return false
        val workingDir = try {
            Path.of(configuration.workingDirectory).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            return false
        }
        if (workingDir != cargoDir) return false
        return configuration.cargoBinaryName == CargoEmbeddedDetector.binaryForSource(cargoDir, vFile.toNioPath())
    }

    private fun packageDirectory(vFile: VirtualFile): Path? {
        if (!vFile.isInLocalFileSystem || vFile.isDirectory) return null
        if (!vFile.extension.equals("rs", true) && !vFile.name.equals("Cargo.toml", true)) return null
        val parent = vFile.toNioPath().toAbsolutePath().normalize().parent
        return generateSequence(parent) { it.parent }.firstOrNull(CargoEmbeddedDetector::isPackageDirectory)
    }
}
