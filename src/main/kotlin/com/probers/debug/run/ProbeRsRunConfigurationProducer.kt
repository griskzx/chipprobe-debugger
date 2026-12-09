package com.probers.debug.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiElement
import com.probers.debug.model.EmbeddedCargoProject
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
        val (embedded, bin) = target(context) ?: return false
        configuration.name = embedded.chip?.let { "$bin ($it)" } ?: bin
        configuration.applyDetectedProject(embedded, bin)
        configuration.haltAfterReset = false
        return true
    }

    override fun isConfigurationFromContext(
        configuration: ProbeRsRunConfiguration,
        context: ConfigurationContext
    ): Boolean {
        val (embedded, bin) = target(context) ?: return false
        val workingDir = try {
            Path.of(configuration.workingDirectory).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            return false
        }
        return workingDir == Path.of(embedded.projectDir) && configuration.cargoBinaryName == bin
    }

    private fun target(context: ConfigurationContext): Pair<EmbeddedCargoProject, String>? {
        val vFile = context.location?.virtualFile ?: return null
        if (!vFile.isInLocalFileSystem || vFile.isDirectory) return null
        return probeTargetForSource(vFile.toNioPath()) {
            val location = context.psiLocation
            location != null && context.project.getService(ProbeRsTestContext::class.java)?.isTest(location) == true
        }
    }
}

/** The optional Rust plugin supplies the PSI-specific check for tests within a binary source file. */
interface ProbeRsTestContext {
    fun isTest(element: PsiElement): Boolean
}

internal fun probeTargetForSource(source: Path, isTestContext: () -> Boolean): Pair<EmbeddedCargoProject, String>? {
    val path = source.toAbsolutePath().normalize()
    val name = path.fileName?.toString() ?: return null
    val manifest = name.equals("Cargo.toml", ignoreCase = true)
    if (!manifest && !name.endsWith(".rs", ignoreCase = true)) return null
    val dir = generateSequence(path.parent) { it.parent }
        .firstOrNull(CargoEmbeddedDetector::isPackageDirectory) ?: return null
    if (manifest && dir != path.parent) return null
    val sourceBin = if (manifest) null else CargoEmbeddedDetector.binaryForSource(dir, path) ?: return null
    val project = CargoEmbeddedDetector.detectPackageFromToml(dir) ?: return null
    if (sourceBin != null && sourceBin !in project.binaryTargets) return null
    if (!manifest && isTestContext()) return null
    val bin = sourceBin ?: project.defaultBinary ?: project.binaryTargets.firstOrNull() ?: return null
    return project to bin
}
