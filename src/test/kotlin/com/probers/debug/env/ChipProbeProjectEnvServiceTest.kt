package com.probers.debug.env

import com.intellij.util.xmlb.XmlSerializer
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
    fun fileAndManualSourcesFollowTheSelectedMode() {
        val root = folder.newFolder("workspace")
        val member = root.resolve("app").apply { mkdir() }
        root.resolve(".env").writeText("ROOT=workspace\nMEMBER=workspace\nLEVEL=workspace\nPATH=/wrong")
        member.resolve(".env").writeText("MEMBER=app\nLEVEL=app\n")
        root.resolve("custom.env").writeText("LEVEL=custom\nFILE=custom\nPATH=/also-wrong")
        val env = ChipProbeEnvState(dotEnvFilePath = "custom.env", manualEnvs = mapOf("LEVEL" to "manual", "UI" to "1"))
        val files = mapOf("ROOT" to "workspace", "MEMBER" to "app", "LEVEL" to "custom", "FILE" to "custom")
        assertEquals(files + env.manualEnvs, env.overlay(root, member))
        assertEquals(files, env.copy(mode = ChipProbeEnvMode.DOTENV_ONLY).overlay(root, member))
        assertEquals("workspace", env.copy(mode = ChipProbeEnvMode.DOTENV_ONLY, dotEnvFilePath = ".env")
            .overlay(root, member)["LEVEL"])
        assertEquals(env.manualEnvs, env.copy(mode = ChipProbeEnvMode.MANUAL_ONLY).overlay(root, member))
        assertTrue(env.copy(mode = ChipProbeEnvMode.DISABLED).overlay(root, member).isEmpty())
        assertEquals("/my-tools", env.copy(manualEnvs = mapOf("PATH" to "/my-tools")).overlay(root, member)["PATH"])

        root.resolve(".env").writeText("CHANGED=1")
        assertEquals("1", env.overlay(root, member)["CHANGED"])
        assertFalse(env.overlay(root, member).containsKey("ROOT"))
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
        val guide = writeTerminalGuide(root, vars, ChipProbeEnvMode.MANUAL_ONLY)
        val markdown = guide.readText()
        assertTrue(markdown.contains("BUS_TAP_SK"))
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
        writeTerminalGuide(root, emptyMap(), ChipProbeEnvMode.DISABLED)
        assertFalse(script.readText().contains("BUS_TAP_SK"))
        assertFalse(guide.readText().contains("BUS_TAP_SK"))
    }

    @Test
    fun neverWritesSecretsThroughExistingSymlinks() {
        assumeTrue(File.separatorChar == '/')
        val root = folder.newFolder("project")
        val guide = writeTerminalGuide(root, emptyMap(), ChipProbeEnvMode.MANUAL_ONLY)
        val script = guide.resolveSibling("chipprobe-env.sh").toPath()
        val outside = folder.newFile("unrelated").apply { writeText("keep this") }.toPath()
        Files.delete(script)
        Files.createSymbolicLink(script, outside)
        writeTerminalGuide(root, mapOf("SECRET" to "test"), ChipProbeEnvMode.MANUAL_ONLY)
        assertFalse(Files.isSymbolicLink(script))
        assertEquals("keep this", Files.readString(outside))
    }
}
