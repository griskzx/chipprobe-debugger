package com.probers.debug.run

import com.intellij.build.events.MessageEvent
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.project.CargoEmbeddedDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class ProbeRsRunAndBuildTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun parsesDotEnvAndRespectsPrecedenceAcrossCargoEnvDotEnvAndUserOverrides() {
        val envFile = folder.newFile(".env")
        envFile.writeText(
            """
            # Required BusTap credentials
            BUS_TAP_HOST="mqtt.example.com"
            export BUS_TAP_PORT=8883
            BUS_TAP_AK='ak_live_123'
            BUS_TAP_SK=sk_raw_value # inline comment
            DEFMT_LOG=debug
            """.trimIndent()
        )

        val merged = ProbeRsCliService.mergeConfiguredEnvironment(
            cargoDefaults = mapOf("DEFMT_LOG" to "info", "CARGO_ONLY" to "from_cargo"),
            envFilePaths = listOf(".env"),
            userEnvs = mapOf("BUS_TAP_PORT" to "9999"),
            passParentEnvs = false,
            baseDir = folder.root
        )

        assertEquals("from_cargo", merged["CARGO_ONLY"])
        assertEquals("debug", merged["DEFMT_LOG"])
        assertEquals("mqtt.example.com", merged["BUS_TAP_HOST"])
        assertEquals("9999", merged["BUS_TAP_PORT"])
        assertEquals("ak_live_123", merged["BUS_TAP_AK"])
        assertEquals("sk_raw_value", merged["BUS_TAP_SK"])
    }

    @Test
    fun buildsWorkspaceCargoArgsWithPackageWhenWorkingDirIsWorkspaceRoot() {
        val root = folder.root.toPath()
        Files.writeString(
            root.resolve("Cargo.toml"),
            """
            [workspace]
            members = ["app", "boot"]
            default-members = ["app"]
            """.trimIndent()
        )
        Files.writeString(
            root.resolve(".cargo/config.toml").also { Files.createDirectories(it.parent) },
            """
            [build]
            target = "thumbv6m-none-eabi"
            """.trimIndent()
        )
        val bootDir = Files.createDirectories(root.resolve("boot/src/bin"))
        Files.writeString(
            root.resolve("boot/Cargo.toml"),
            """
            [package]
            name = "boot_pkg"
            [[bin]]
            name = "boot"
            path = "src/bin/boot_nanox.rs"
            """.trimIndent()
        )
        Files.writeString(bootDir.resolve("boot_nanox.rs"), "fn main() {}")

        val fromWorkspaceRoot = ProbeRsCargoBuildRunner.buildCargoCommandArgs(
            workDir = root.toFile(),
            cargoExecutable = "/usr/bin/cargo",
            cargoBinaryName = "boot",
            cargoTargetTriple = "thumbv6m-none-eabi",
            cargoReleaseBuild = true,
            cargoExtraArgs = "--features standalone"
        )
        assertEquals(
            listOf(
                "/usr/bin/cargo",
                "build",
                "--message-format=json-diagnostic-rendered-ansi",
                "--package",
                "boot_pkg",
                "--bin",
                "boot",
                "--target",
                "thumbv6m-none-eabi",
                "--release",
                "--features",
                "standalone"
            ),
            fromWorkspaceRoot
        )

        val fromMemberDir = ProbeRsCargoBuildRunner.buildCargoCommandArgs(
            workDir = root.resolve("boot").toFile(),
            cargoExecutable = "/usr/bin/cargo",
            cargoBinaryName = "boot",
            cargoTargetTriple = "",
            cargoReleaseBuild = false,
            cargoExtraArgs = ""
        )
        assertEquals(
            listOf(
                "/usr/bin/cargo",
                "build",
                "--message-format=json-diagnostic-rendered-ansi",
                "--bin",
                "boot"
            ),
            fromMemberDir
        )
    }

    @Test
    fun parsesCargoJsonCompilerArtifactAndDiagnosticEvents() {
        val artifactJson = """
            {"reason":"compiler-artifact","package_id":"app 0.1.0","target":{"kind":["bin"],"name":"app"},"executable":"/tmp/custom-target/thumbv6m-none-eabi/debug/app","fresh":false}
        """.trimIndent()
        val parsedArtifact = ProbeRsCargoBuildRunner.parseCargoJsonLine(artifactJson)
        assertNotNull(parsedArtifact)
        assertTrue(parsedArtifact!!.isBinArtifact)
        assertEquals("app", parsedArtifact.artifactTargetName)
        assertEquals("/tmp/custom-target/thumbv6m-none-eabi/debug/app", parsedArtifact.artifactExecutable)

        val errorJson = """
            {"reason":"compiler-message","message":{"rendered":"\u001b[31merror[E0425]: cannot find value `x`\u001b[0m\n","level":"error","message":"cannot find value `x`","spans":[{"file_name":"app/src/bin/app.rs","line_start":42,"column_start":9,"is_primary":true}]}}
        """.trimIndent()
        val parsedDiag = ProbeRsCargoBuildRunner.parseCargoJsonLine(errorJson)
        assertNotNull(parsedDiag)
        assertEquals(MessageEvent.Kind.ERROR, parsedDiag!!.severityKind)
        assertEquals("error: cannot find value `x`", parsedDiag.headline)
        assertEquals("app/src/bin/app.rs", parsedDiag.spanFile)
        assertEquals(41, parsedDiag.spanLineZeroBased)
        assertEquals(8, parsedDiag.spanColZeroBased)

        assertNull(ProbeRsCargoBuildRunner.parseCargoJsonLine("plain non-json output"))
    }

    @Test
    fun verifiesRealTest1WorkspaceDetectionWhenPresentOnHost() {
        val test1Path = Path.of("/home/syz/projects/test1")
        assumeTrue(Files.isDirectory(test1Path) && Files.isRegularFile(test1Path.resolve("Cargo.toml")))

        val projects = CargoEmbeddedDetector.detectProjects(test1Path)
        assertEquals(listOf("app", "boot"), projects.map { it.name })

        val app = projects[0]
        assertEquals("STM32G071GB", app.chip)
        assertEquals("thumbv6m-none-eabi", app.targetTriple)
        assertEquals("app", app.defaultBinary)
        assertEquals(listOf("app", "modem_diag", "adc_probe", "pwr_modem_test"), app.binaryTargets)
        assertEquals("info", app.cargoEnv["DEFMT_LOG"])
        assertEquals(
            test1Path.resolve("target/thumbv6m-none-eabi/debug/app").toString(),
            app.defaultElfPath
        )

        val boot = projects[1]
        assertEquals("STM32G071GB", boot.chip)
        assertEquals("boot", boot.defaultBinary)
        assertEquals(
            test1Path.resolve("target/thumbv6m-none-eabi/debug/boot").toString(),
            boot.defaultElfPath
        )
    }
}
