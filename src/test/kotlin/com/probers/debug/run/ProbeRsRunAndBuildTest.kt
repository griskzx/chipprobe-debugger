package com.probers.debug.run

import com.intellij.build.events.MessageEvent
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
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
            passParentEnvs = true,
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
    fun discoversDotEnvInTheCargoWorkspaceAndSelectedMemberOnEveryBuild() {
        val project = folder.root
        val workspace = folder.newFolder("firmware")
        workspace.resolve("Cargo.toml").writeText("[workspace]\nmembers = ['app', 'boot']")
        workspace.resolve(".cargo").mkdir()
        workspace.resolve(".cargo/config.toml").writeText(
            "[build]\ntarget = 'thumbv6m-none-eabi'\n[env]\nCHIPPROBE_LAYER = 'cargo'"
        )
        for (name in listOf("app", "boot")) {
            val member = workspace.resolve(name)
            member.resolve("src").mkdirs()
            member.resolve("Cargo.toml").writeText("[package]\nname = '$name'")
            member.resolve("src/main.rs").writeText("fn main() {}")
        }
        project.resolve(".env").writeText("CHIPPROBE_OUTSIDE=other-project")
        val workspaceEnv = workspace.resolve(".env")
        workspaceEnv.writeText("CHIPPROBE_ROOT=workspace\nCHIPPROBE_LAYER=workspace\nPATH=/fixture-only")
        val app = workspace.resolve("app")
        app.resolve(".env").writeText("CHIPPROBE_LAYER=member\nCHIPPROBE_MEMBER=app")
        workspace.resolve("boot/.env").writeText("CHIPPROBE_MEMBER=boot")
        app.resolve("explicit.env").writeText("CHIPPROBE_LAYER=file\nCHIPPROBE_EXPLICIT=file")

        fun resolve(dir: File, bin: String, files: List<String> = emptyList(), values: Map<String, String> = emptyMap()) =
            ProbeRsCliService.resolveProjectEnvironment(
                baseDir = dir, projectDir = project, binaryName = bin, envFilePaths = files, userEnvs = values
            )

        val inherited = resolve(app, "app")
        assertEquals("workspace", inherited["CHIPPROBE_ROOT"])
        assertEquals("member", inherited["CHIPPROBE_LAYER"])
        assertNull(inherited["CHIPPROBE_OUTSIDE"])
        val parentPath = ProbeRsCliService.buildEffectiveEnvironment()["PATH"].orEmpty()
        assertTrue(parentPath.split(File.pathSeparatorChar).filter(String::isNotEmpty).all {
            it in inherited["PATH"].orEmpty().split(File.pathSeparatorChar)
        })
        val boot = resolve(workspace, "boot")
        assertEquals("boot", boot["CHIPPROBE_MEMBER"])
        assertEquals("workspace", boot["CHIPPROBE_LAYER"])
        val explicit = resolve(app, "app", listOf("explicit.env"), mapOf("CHIPPROBE_EXPLICIT" to "user"))
        assertEquals("file", explicit["CHIPPROBE_LAYER"])
        assertEquals("user", explicit["CHIPPROBE_EXPLICIT"])

        workspaceEnv.writeText("CHIPPROBE_ROOT=edited")
        assertEquals("edited", resolve(app, "app")["CHIPPROBE_ROOT"])
    }

    @Test
    fun isolatedEnvironmentReadsOnlyExplicitFilesAndVariables() {
        val workspace = folder.root
        val member = folder.newFolder("app")
        workspace.resolve(".env").writeText("CHIPPROBE_WORKSPACE=hidden")
        member.resolve(".env").writeText("CHIPPROBE_MEMBER=explicit-only")
        member.resolve("chosen.env").writeText("CHIPPROBE_OVERRIDE=file")
        val isolated = ProbeRsCliService.mergeConfiguredEnvironment(
            cargoDefaults = mapOf("CHIPPROBE_CARGO" to "hidden"),
            envFilePaths = listOf(".env", "chosen.env"),
            userEnvs = mapOf("CHIPPROBE_OVERRIDE" to "user"),
            passParentEnvs = false,
            baseDir = member,
            workspaceRoot = workspace
        )
        assertEquals(setOf("CHIPPROBE_MEMBER", "CHIPPROBE_OVERRIDE"), isolated.keys)
        assertEquals("explicit-only", isolated["CHIPPROBE_MEMBER"])
        assertEquals("user", isolated["CHIPPROBE_OVERRIDE"])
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
    fun stripsCargoHyperlinksAtEverySplitAndPreservesColorSequences() {
        val start = "\u001b]8;;https://doc.rust-lang.org/cargo/reference/profiles.html"
        val end = "\u001b]8;;"
        val expected = "\u001b[1;32mFinished\u001b[0m 'release' profile [optimized]\n"
        for (terminator in listOf("\u001b\\", "\u0007")) {
            val raw = "\u001b[1;32mFinished\u001b[0m $start$terminator'release' profile$end$terminator [optimized]\n"
            for (split in 0..raw.length) {
                val stripper = OscStripper()
                assertEquals(expected, stripper.strip(raw.take(split)) + stripper.strip(raw.drop(split)))
            }
            val bytewise = OscStripper()
            assertEquals(expected, raw.map { bytewise.strip(it.toString()) }.joinToString(""))
        }
    }

    @Test
    fun cargoProgressDecodesWithNormalConsoleColorAsItsResetColor() {
        val decoder = CargoOutputDecoder { clean, base, acceptor ->
            assertEquals(ProcessOutputTypes.STDOUT, base)
            acceptor.coloredTextAvailable(clean, base)
        }
        val output = StringBuilder()
        decoder.emit("\u001b[1;32mCompiling\u001b[0m syn v2.0.119\n") { text, type ->
            assertEquals(ProcessOutputType.STDOUT, type)
            output.append(text)
        }
        assertEquals("\u001b[1;32mCompiling\u001b[0m syn v2.0.119\n", output.toString())
    }

    @Test
    fun cargoProfileRespectsExplicitArgumentsAndLegacyReleaseSetting() {
        fun profileArgs(profile: String, release: Boolean = false, extra: String = ""): List<String> =
            ProbeRsCargoBuildRunner.buildCargoCommandArgs(
                folder.root, "cargo", "", "", release, extra, cargoProfile = profile
            ).drop(3)
        assertEquals(emptyList<String>(), profileArgs("dev", release = true))
        assertEquals(listOf("--release"), profileArgs("release"))
        assertEquals(listOf("--profile", "small"), profileArgs("small", release = true))
        assertEquals(listOf("--release"), profileArgs("", release = true))
        assertEquals(listOf("--profile", "fast"), profileArgs("release", extra = "--profile fast"))
        assertEquals(listOf("--profile=fast"), profileArgs("small", extra = "--profile=fast"))
        assertEquals(listOf("-r"), profileArgs("small", extra = "-r"))
        assertEquals(listOf("-vr"), profileArgs("small", extra = "-vr"))
        assertEquals(listOf("--profile", "small", "-Ftrace"), profileArgs("small", extra = "-Ftrace"))
        assertEquals(listOf("--release"), profileArgs("dev", extra = "--release"))
        val request = ProbeRsCargoBuildRunner.CargoBuildRequest(
            "Build", ".", cargoProfile = "small", flashCapacityBytes = 1024
        )
        assertEquals("small", request.copy(title = "Rebuild").cargoProfile)
        assertEquals(1024L, request.copy(title = "Rebuild").flashCapacityBytes)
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
