package com.probers.debug.run

import com.intellij.execution.DefaultExecutionTarget
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.project.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class ProbeRsBuildProfileExecutionTargetTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun exposesDevReleaseAndCustomProfilesOnToolbarAndDerivesArtifactPath() {
        val ws = folder.newFolder("fw")
        File(ws, "Cargo.toml").writeText(
            """
            [package]
            name = "boot"
            version = "0.1.0"

            [profile.release-lto]
            inherits = "release"
            lto = true
            """.trimIndent()
        )
        val project = stubProject(ws.absolutePath)
        val cfg = ProbeRsRunConfiguration(project, ProbeRsConfigurationFactory(stub()), "boot").apply {
            workingDirectory = ws.absolutePath
            cargoBinaryName = "boot"
            cargoTargetTriple = "thumbv6m-none-eabi"
        }

        val provider = ProbeRsBuildProfileExecutionTargetProvider()
        val targets = provider.getTargets(project, cfg)
        assertEquals(listOf("dev", "release", "release-lto"), targets.map { it.displayName })
        assertTrue(targets.all { it.canRun(cfg) && cfg.canRunOn(it) })
        assertFalse("DefaultExecutionTarget must be rejected so '默认' never hides the toolbar profile selector",
            cfg.canRunOn(DefaultExecutionTarget.INSTANCE))
        assertFalse(targets.first().canRun(stub<RunConfiguration>()))

        assertEquals("dev", cfg.effectiveCargoProfileName())
        assertTrue(cfg.resolveEffectiveBinaryPath().endsWith("target/thumbv6m-none-eabi/debug/boot".replace('/', File.separatorChar)))

        cfg.setActiveCargoProfile("release")
        assertTrue(cfg.cargoReleaseBuild)
        assertEquals("release", cfg.effectiveCargoProfileName())
        assertTrue(cfg.resolveEffectiveBinaryPath().endsWith("target/thumbv6m-none-eabi/release/boot".replace('/', File.separatorChar)))

        cfg.setActiveCargoProfile("release-lto")
        assertFalse(cfg.cargoReleaseBuild)
        assertEquals("release-lto", cfg.effectiveCargoProfileName())
        assertTrue(cfg.resolveEffectiveBinaryPath().endsWith("target/thumbv6m-none-eabi/release-lto/boot".replace('/', File.separatorChar)))
    }

    private fun stubProject(basePath: String): Project = Proxy.newProxyInstance(
        Project::class.java.classLoader,
        arrayOf(Project::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "getBasePath" -> basePath
            "getService" -> null
            "isDisposed" -> false
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "StubProject($basePath)"
            else -> null
        }
    } as Project

    private inline fun <reified T> stub(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> T::class.java.simpleName
            else -> null
        }
    } as T
}
