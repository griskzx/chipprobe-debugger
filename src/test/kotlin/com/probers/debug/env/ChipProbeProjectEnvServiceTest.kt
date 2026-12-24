package com.probers.debug.env

import com.intellij.util.xmlb.XmlSerializer
import com.probers.debug.project.CargoEmbeddedDetector
import org.jdom.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

class ChipProbeProjectEnvServiceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun mergesProjectMemberExtraFileAndManualValuesInOrder() {
        val root = folder.newFolder("workspace")
        val member = root.resolve("app").apply { mkdir() }
        root.resolve(".env").writeText("ROOT=workspace\nMEMBER=workspace\nLEVEL=workspace\nPATH=/wrong")
        member.resolve(".env").writeText("MEMBER=app\nLEVEL=app\n")
        root.resolve("custom.env").writeText("LEVEL=custom\nFILE=custom\nPATH=/also-wrong")
        val env = ChipProbeEnvState(dotEnvFilePath = "custom.env", manualEnvs = mapOf("LEVEL" to "manual", "UI" to "1"))
        val files = mapOf("ROOT" to "workspace", "MEMBER" to "app", "LEVEL" to "custom", "FILE" to "custom")
        fun resolve(state: ChipProbeEnvState): Map<String, String> = state.overlay(state.envFiles(root, member))
        assertEquals(files + env.manualEnvs, resolve(env))
        assertEquals(files, resolve(env.copy(manualEnvs = emptyMap())))
        for (invalid in listOf("missing.env", "invalid\u0000path")) {
            assertEquals(mapOf("ROOT" to "workspace", "MEMBER" to "app") + env.manualEnvs, resolve(env.copy(dotEnvFilePath = invalid)))
        }
        assertEquals("workspace", resolve(env.copy(dotEnvFilePath = ".env", manualEnvs = emptyMap()))["LEVEL"])
        assertEquals("/my-tools", resolve(env.copy(manualEnvs = mapOf("PATH" to "/my-tools")))["PATH"])

        root.resolve(".env").writeText("CHANGED=1")
        assertEquals("1", resolve(env)["CHANGED"])
        assertFalse(resolve(env).containsKey("ROOT"))
    }

    @Test
    fun discoversWorkspaceDotEnvWhenTheIdeOpensAMember() {
        val workspace = folder.newFolder("workspace")
        val member = workspace.resolve("app").apply { mkdir() }
        workspace.resolve("Cargo.toml").writeText("[workspace]\nmembers = ['app']")
        member.resolve("Cargo.toml").writeText("[package]\nname = 'app'")
        workspace.resolve(".env").writeText("SHARED=workspace\nOVERRIDE=workspace")
        member.resolve(".env").writeText("OVERRIDE=member")
        member.resolve("extra.env").writeText("EXTRA=relative-to-ide-project")
        val state = ChipProbeEnvState(dotEnvFilePath = "extra.env")
        val env = state.overlay(state.envFiles(member, null))
        assertEquals(mapOf("SHARED" to "workspace", "OVERRIDE" to "member", "EXTRA" to "relative-to-ide-project"), env)
    }

    @Test
    fun readsLegacyModeXmlWithoutDisablingEitherEnvironmentSource() {
        val root = folder.newFolder("migrated")
        root.resolve(".env").writeText("DOTENV=on\nPRIORITY=file")
        val oldConfig = ChipProbeEnvState(
            manualEnvs = mapOf("MANUAL" to "on", "PRIORITY" to "manual"),
            showTerminalGuideNotice = false,
            managedKeysByTarget = mapOf("terminal" to listOf("PRIORITY")),
            backedUpValuesByTarget = mapOf("terminal" to mapOf("PRIORITY" to "original"))
        )
        for (mode in listOf("MANUAL_ONLY", "DOTENV_ONLY", "DISABLED", "MANUAL_OVERRIDES_DOTENV")) {
            val xml = XmlSerializer.serialize(oldConfig).apply {
                setAttribute("mode", mode)
                addContent(Element("option").setAttribute("name", "mode").setAttribute("value", mode))
            }
            val state = XmlSerializer.deserialize(xml, ChipProbeEnvState::class.java)
            assertEquals(oldConfig, state)
            assertEquals(mapOf("DOTENV" to "on") + oldConfig.manualEnvs, state.overlay(state.envFiles(root, null)))
        }
    }

    @Test
    fun restoresPerTargetOriginalsAcrossEditsAndRestart() {
        val first = mapOf("OLD" to "terminal", "EMPTY" to "", "OUTSIDE" to "unchanged")
        val env = mapOf("OLD" to "v1", "EMPTY" to "filled", "NEW" to "new")
        val terminal = mergeTargetEnvironment(first, env, emptySet(), emptyMap())
        val rust = mergeTargetEnvironment(mapOf("OLD" to "rust"), env, emptySet(), emptyMap())
        assertEquals(mapOf("OLD" to "terminal", "EMPTY" to ""), terminal.originals)
        assertEquals(mapOf("OLD" to "rust"), rust.originals)
        val state = ChipProbeEnvState(
            manualEnvs = env,
            managedKeysByTarget = mapOf("terminal" to env.keys.toList(), "rust" to env.keys.toList()),
            backedUpValuesByTarget = mapOf("terminal" to terminal.originals, "rust" to rust.originals)
        )
        val serialized = XmlSerializer.serialize(state)
        val loaded = XmlSerializer.deserialize(serialized, ChipProbeEnvState::class.java)
        assertEquals(state, loaded)

        val edited = terminal.environment + ("OUTSIDE" to "user edit")
        val next = mapOf("OLD" to "v2", "ANOTHER" to "v2")
        val second = mergeTargetEnvironment(
            edited, next, loaded.managedKeysByTarget.getValue("terminal"), loaded.backedUpValuesByTarget.getValue("terminal")
        )
        assertEquals(mapOf("OUTSIDE" to "user edit", "EMPTY" to "") + next, second.environment)
        val restored = mergeTargetEnvironment(second.environment, emptyMap(), next.keys, second.originals)
        assertEquals(first + ("OUTSIDE" to "user edit"), restored.environment)
        assertTrue(restored.originals.isEmpty())
        assertEquals(mapOf("OLD" to "rust"), mergeTargetEnvironment(
            rust.environment, emptyMap(), loaded.managedKeysByTarget.getValue("rust"), loaded.backedUpValuesByTarget.getValue("rust")
        ).environment)
    }

    @Test
    fun guideHidesValuesAndShellImportsLiteralData() {
        val root = folder.newFolder("quoted project")
        val secret = "do not show ' apostrophe\n\$(touch BAD) `touch BAD` \";echo should-not-run"
        val vars = mapOf("BUS_TAP_SK" to secret, "app.with.dots" to "IDE only")
        val guide = writeTerminalGuide(root, vars)
        val markdown = guide.readText()
        assertTrue(markdown.contains("BUS_TAP_SK"))
        assertTrue(markdown.contains(com.probers.debug.i18n.ChipProbeBundle.message("guide.precedence")))
        assertTrue(markdown.contains("echo \$BUS_TAP_HOST"))
        assertTrue(markdown.contains("echo \$PATH"))
        assertTrue(markdown.contains(com.probers.debug.i18n.ChipProbeBundle.message("guide.reload")))
        assertTrue(markdown.contains(". ./.idea/chipprobe/chipprobe-env.sh"))
        assertFalse(markdown.contains("apostrophe"))
        val script = guide.resolveSibling("chipprobe-env.sh")
        assertFalse(script.readText().contains("app.with.dots"))
        if (Files.getFileAttributeView(script.toPath(), PosixFileAttributeView::class.java) != null) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(script.toPath()))
        }
        if (File("/bin/sh").canExecute()) {
            val process = ProcessBuilder("/bin/sh", "-c", ". \"\$1\" && printf '%s' \"\$BUS_TAP_SK\"", "sh", script.absolutePath)
                .directory(root).redirectErrorStream(true).start()
            assertEquals(secret, process.inputStream.bufferedReader().readText())
            assertEquals(0, process.waitFor())
            assertFalse(root.resolve("BAD").exists())
        }
        writeTerminalGuide(root, emptyMap())
        assertFalse(script.readText().contains("BUS_TAP_SK"))
        assertFalse(guide.readText().contains("BUS_TAP_SK"))
    }

    @Test
    fun neverWritesSecretsThroughExistingSymlinks() {
        assumeTrue(File.separatorChar == '/')
        val root = folder.newFolder("project")
        val guide = writeTerminalGuide(root, emptyMap())
        val script = guide.resolveSibling("chipprobe-env.sh").toPath()
        val outside = folder.newFile("unrelated").apply { writeText("keep this") }.toPath()
        Files.delete(script)
        Files.createSymbolicLink(script, outside)
        writeTerminalGuide(root, mapOf("SECRET" to "test"))
        assertFalse(Files.isSymbolicLink(script))
        assertEquals("keep this", Files.readString(outside))
    }

    @Test
    fun skipsWritingTerminalGuideDirectoryWhenEnvIsEmptyAndNoPriorFilesExist() {
        val root = folder.newFolder("plain-rust")
        assertFalse(shouldWriteTerminalGuide(root, emptyMap(), explicitRequest = false))
        assertFalse(root.resolve(".idea/chipprobe").exists())

        // Explicit user request ("View environment guide") is still honored.
        assertTrue(shouldWriteTerminalGuide(root, emptyMap(), explicitRequest = true))

        // Non-empty env triggers writing, and later emptying the env still writes to wipe old secrets.
        assertTrue(shouldWriteTerminalGuide(root, mapOf("DEFMT_LOG" to "info")))
        writeTerminalGuide(root, mapOf("DEFMT_LOG" to "info"))
        assertTrue(root.resolve(".idea/chipprobe/chipprobe-env.sh").isFile)
        assertTrue(shouldWriteTerminalGuide(root, emptyMap(), explicitRequest = false))
    }

    @Test
    fun fastEmbeddedDetectorIgnoresHostAndNonMcuCrossProjectsWhileDetectingMixedEmbeddedWorkspaces() {
        // 1. Plain host Rust project (even with .env) must not activate ChipProbe.
        val hostProject = folder.newFolder("dududu")
        hostProject.resolve("Cargo.toml").writeText("[package]\nname = \"dududu\"\nversion = \"0.1.0\"\n")
        hostProject.resolve("src").apply { mkdir() }.resolve("main.rs").writeText("fn main() { println!(\"hi\"); }\n")
        hostProject.resolve(".env").writeText("DATABASE_URL=postgres://localhost/app\n")
        assertFalse(CargoEmbeddedDetector.hasEmbeddedProjectFast(hostProject.toPath()))

        // 2. Non-MCU cross-compile targets (Linux ARM64 / WASM) must not activate ChipProbe.
        val linuxCross = folder.newFolder("linux-cross")
        linuxCross.resolve("Cargo.toml").writeText("[package]\nname = \"cli\"\nversion = \"0.1.0\"\n")
        linuxCross.resolve("src").apply { mkdir() }.resolve("main.rs").writeText("fn main() {}\n")
        linuxCross.resolve(".cargo").apply { mkdir() }
            .resolve("config.toml").writeText("[build]\ntarget = \"aarch64-unknown-linux-gnu\"\n")
        assertFalse(CargoEmbeddedDetector.hasEmbeddedProjectFast(linuxCross.toPath()))

        val wasmCross = folder.newFolder("wasm-cross")
        wasmCross.resolve("Cargo.toml").writeText("[package]\nname = \"web\"\nversion = \"0.1.0\"\n")
        wasmCross.resolve("src").apply { mkdir() }.resolve("main.rs").writeText("fn main() {}\n")
        wasmCross.resolve(".cargo").apply { mkdir() }
            .resolve("config.toml").writeText("[build]\ntarget = \"wasm32-unknown-unknown\"\n")
        assertFalse(CargoEmbeddedDetector.hasEmbeddedProjectFast(wasmCross.toPath()))

        // 3. Bare-metal MCU target triple activates ChipProbe.
        val bareMetal = folder.newFolder("mcu-single")
        bareMetal.resolve("Cargo.toml").writeText("[package]\nname = \"blink\"\nversion = \"0.1.0\"\n")
        bareMetal.resolve("src").apply { mkdir() }.resolve("main.rs").writeText("#![no_std]\n#![no_main]\n")
        bareMetal.resolve(".cargo").apply { mkdir() }
            .resolve("config.toml").writeText("[build]\ntarget = \"thumbv6m-none-eabi\"\n")
        assertTrue(CargoEmbeddedDetector.hasEmbeddedProjectFast(bareMetal.toPath()))

        // 4. Mixed workspace WITHOUT root [build] target still activates via embedded member signals.
        val mixedWs = folder.newFolder("mixed-ws")
        mixedWs.resolve("Cargo.toml").writeText("[workspace]\nmembers = [\"xtask\", \"firmware\"]\n")
        val xtask = mixedWs.resolve("xtask").apply { mkdir() }
        xtask.resolve("Cargo.toml").writeText("[package]\nname = \"xtask\"\nversion = \"0.1.0\"\n")
        xtask.resolve("src").apply { mkdir() }.resolve("main.rs").writeText("use std::env;\nfn main() {}\n")
        val fw = mixedWs.resolve("firmware").apply { mkdir() }
        fw.resolve("Cargo.toml").writeText(
            "[package]\nname = \"firmware\"\nversion = \"0.1.0\"\n[dependencies]\ncortex-m-rt = \"0.7\"\n"
        )
        fw.resolve("src").apply { mkdir() }.resolve("main.rs").writeText("#![no_std]\n#![no_main]\n")
        assertTrue(CargoEmbeddedDetector.hasEmbeddedProjectFast(mixedWs.toPath()))
    }
}
