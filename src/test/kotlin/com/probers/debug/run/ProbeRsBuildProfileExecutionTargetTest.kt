package com.probers.debug.run

import com.intellij.execution.DefaultExecutionTarget
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.project.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun queuedToolbarSyncIgnoresPreviousVariantAndReadsTheCurrentProfile() {
        val project = stubProject(folder.root.path)
        val factory = ProbeRsConfigurationFactory(stub())
        val a = ProbeRsRunConfiguration(project, factory, "A").apply { cargoProfile = "dev" }
        val b = ProbeRsRunConfiguration(project, factory, "B").apply { cargoProfile = "release" }
        fun settings(config: ProbeRsRunConfiguration) = object : RunnerAndConfigurationSettings by stub<RunnerAndConfigurationSettings>() {
            override fun getConfiguration(): RunConfiguration = config
        }
        val settingsA = settings(a)
        val settingsB = settings(b)
        // A's selection callback is still queued when B is selected and edited.
        b.setActiveCargoProfile("small")
        assertNull(ProbeRsProfileRunManagerListener.targetForSelection(settingsA, settingsB))
        assertEquals("small", ProbeRsProfileRunManagerListener.targetForSelection(settingsB, settingsB)?.profileName)
        assertNull(ProbeRsProfileRunManagerListener.targetForSelection(settingsB, null))
        assertEquals("dev", a.effectiveCargoProfileName())
        assertEquals("small", b.effectiveCargoProfileName())
    }

    @Test
    fun explicitCommandProfilesDriveToolbarSelectionWithoutOverwritingTheFallback() {
        val project = stubProject(folder.root.path)
        val config = ProbeRsRunConfiguration(project, ProbeRsConfigurationFactory(stub()), "firmware").apply {
            cargoProfile = "instrumented"
        }
        val settings = object : RunnerAndConfigurationSettings by stub<RunnerAndConfigurationSettings>() {
            override fun getConfiguration(): RunConfiguration = config
        }
        val provider = ProbeRsBuildProfileExecutionTargetProvider()
        val dev = ProbeRsBuildProfileExecutionTarget("dev")
        for ((command, expected) in listOf(
            "cargo build --profile prod" to "prod", "build --profile=small" to "small",
            "build --release" to "release", "build -vr" to "release"
        )) {
            config.cargoCommand = command
            val target = provider.getTargets(project, config).single()
            assertEquals(expected, target.displayName)
            assertEquals(expected, ProbeRsProfileRunManagerListener.targetForSelection(settings, settings)?.profileName)
            assertTrue(config.canRunOn(target))
            assertFalse(dev.canRun(config))
            assertFalse(config.canRunOn(dev))
            config.setActiveCargoProfile("dev") // A stale IDE target-change notification.
            assertEquals(command, config.cargoCommand)
            assertEquals("instrumented", config.cargoProfile)
        }
        config.cargoExtraArgs = "--features metrics --profile=legacy"
        assertEquals("legacy", provider.getTargets(project, config).single().displayName)
        for (command in listOf("build", "build --profile", "build --profile=", "build --profile --offline", "")) {
            config.cargoCommand = command
            assertEquals("instrumented", config.effectiveCargoProfileName())
            assertTrue(provider.getTargets(project, config).any { it.id == dev.id })
        }
        config.setActiveCargoProfile("release")
        assertEquals("release", config.effectiveCargoProfileName())
    }

    @Test
    fun customElfResolvesRelativeToConfigurationAndUsesItsExplicitEnvironmentWithoutCargo() {
        val dir = folder.newFolder("board package")
        val elf = File(dir, "external board.elf").apply { writeText("prebuilt fixture") }
        dir.resolve("board.env").writeText("FROM_ENV_FILE=ok\nSETTING=file")
        val cfg = ProbeRsRunConfiguration(stubProject(folder.root.absolutePath), ProbeRsConfigurationFactory(stub()), "Board B").apply {
            workingDirectory = dir.name
            envData = EnvironmentVariablesData.create(mapOf("SETTING" to "manual"), false)
            envFilePaths = listOf("board.env")
            cargoBinaryName = "main"
            cargoExtraArgs = "-p alpha --features blue --no-default-features"
            programBinary = elf.name
            svdFilePath = "svd/board.svd"
            chip = "STM32F439ZI"
        }
        assertFalse(cfg.ensureLegacyBeforeRunTaskMigrated())
        assertTrue(cfg.beforeRunTasks.isEmpty())
        cfg.checkConfiguration()
        val launch = cfg.toLaunchSettings("target/from-cargo")
        assertEquals(elf.path, launch.programBinary)
        assertEquals(dir.absolutePath, launch.workingDirectory)
        assertEquals(cfg.cargoExtraArgs, launch.cargoExtraArgs)
        assertEquals(File(dir, "svd/board.svd").path, launch.svdFilePath)
        assertEquals(mapOf("FROM_ENV_FILE" to "ok", "SETTING" to "manual"), launch.envVars)
    }

    @Test
    fun selectedPackageControlsDotEnvAndCargoSelectorsOverrideTheConfigurationDefaults() {
        val ws = folder.newFolder("mixed")
        ws.resolve("Cargo.toml").writeText("[workspace]\nmembers = [\"one\", \"two\"]")
        for (name in listOf("one", "two")) {
            val member = File(ws, name).apply { mkdirs() }
            member.resolve("Cargo.toml").writeText("[package]\nname = \"$name\"\n[[bin]]\nname = \"fw\"")
            member.resolve(".env").writeText("CHIPPROBE_PACKAGE=$name")
        }
        val cfg = ProbeRsRunConfiguration(stubProject(ws.path), ProbeRsConfigurationFactory(stub()), "same bin B").apply {
            workingDirectory = ws.path
            cargoBinaryName = "ignored"
            cargoTargetTriple = "configured"
            cargoProfile = "dev"
            cargoExtraArgs = "-ptwo --bin=fw --features blue --no-default-features --target thumbv6m-none-eabi --release --target-dir \"firmware out\""
        }
        assertEquals("two", cfg.resolveEffectiveEnvironment()["CHIPPROBE_PACKAGE"])
        assertEquals(ws.resolve("firmware out/thumbv6m-none-eabi/release/fw").path, cfg.resolveEffectiveBinaryPath())
        assertEquals(ws.resolve("different/cargo-firmware").path, cfg.toLaunchSettings("different/cargo-firmware").programBinary)
    }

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
        val project = stubProject(folder.root.absolutePath)
        val cfg = ProbeRsRunConfiguration(project, ProbeRsConfigurationFactory(stub()), "boot").apply {
            workingDirectory = ws.name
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
