package com.probers.debug.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class CargoEmbeddedDetectorTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val root: Path get() = folder.root.toPath().toAbsolutePath()

    private fun write(path: String, content: String = ""): Path {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        return Files.writeString(file, content.trimIndent())
    }

    private fun manifest(prefix: String, name: String) =
        write("${prefix}Cargo.toml", "[package]\nname = '$name'")

    @Test
    fun detectsMultipleBinariesAndPicksDefaultForTheConfiguredTarget() {
        write("app/Cargo.toml", """
            [package]
            name = "board"
            default-run = "firmware"
            [[bin]]
            name = "blink"
            [[bin]]
            name = "firmware"
            [[example]]
            name = "example"
            [dependencies]
            log = { package = 'defmt', version = '1' }
        """)
        write("app/.cargo/config.toml", """
            [build]
            target = "thumbv7em-none-eabihf"
            [target.other]
            runner = "probe-rs run --chip OTHER"
            [target.'thumbv7em-none-eabihf']
            runner = [
                "probe-rs", "run",
                "--chip", # chip id follows
                "STM32F439ZI",
            ]
        """)
        write("app/Embed.toml", "chip = 'FALLBACK'")
        write("app/build/cache.svd")
        val svd = write("app/device/chip.SVD")
        val result = CargoEmbeddedDetector.detectProjects(root).single()
        assertEquals("board", result.name)
        assertEquals(root.resolve("app").toString(), result.projectDir)
        assertEquals(root.resolve("app/Cargo.toml").toString(), result.manifestPath)
        assertEquals("STM32F439ZI", result.chip)
        assertEquals("thumbv7em-none-eabihf", result.targetTriple)
        assertEquals(listOf("blink", "firmware"), result.binaryTargets)
        assertEquals(root.resolve("app/target/thumbv7em-none-eabihf/debug/firmware").toString(), result.defaultElfPath)
        assertEquals(svd.toString(), result.svdCandidatePath)
        assertTrue(result.usesDefmt)
    }

    @Test
    fun detectsLegacyConfigAndImplicitBinary() {
        manifest("", "board-test")
        write("src/main.rs", "fn main() {}")
        write(".cargo/config", """
            [target.'cfg(all(target_arch = "arm", target_os = "none"))']
            runner = "probe-rs run --chip STM32F439ZI"
            rustflags = [
                "-C", "link-arg=-Tdefmt.x",
            ]
            [build]
            target = 'thumbv7em-none-eabihf'
        """)
        val result = CargoEmbeddedDetector.detectProjects(root).single()
        assertEquals(listOf("board-test"), result.binaryTargets)
        assertEquals(root.resolve("target/thumbv7em-none-eabihf/debug/board-test").toString(), result.defaultElfPath)
        assertTrue(result.usesDefmt)
        assertEquals("STM32F439ZI", result.chip)
    }

    @Test
    fun readsEmbedProfileSkipsGeneratedAndForeignProjects() {
        listOf("deep/in/app", "too/deep/in/app", "target/app", ".git/app", ".gradle/app",
            ".intellijPlatform/app", "build/app").forEach { dir ->
            manifest("$dir/", "app")
            write("$dir/Embed.toml", """
                [bench.general]
                chip = "BENCH"
                [default.general]
                chip = 'STM32F439ZI'
            """)
        }
        manifest("plain/", "host-only")
        val result = CargoEmbeddedDetector.detectProjects(root).single()
        assertEquals(root.resolve("deep/in/app").toString(), result.projectDir)
        assertEquals("STM32F439ZI", result.chip)
        assertNull(result.targetTriple)
        assertTrue(result.binaryTargets.isEmpty())
        assertNull(result.defaultElfPath)
        assertFalse(result.usesDefmt)
    }

    @Test
    fun readsDefmtIndicatorsOnlyInRelevantSettings() {
        manifest("env/", "env")
        write("env/.cargo/config.toml", "[env]\nDEFMT_LOG = 'trace'")
        write("dep/Cargo.toml", "[package]\nname='dep'\n[dependencies.defmt]\nversion='1'")
        write("dep/Embed.toml")
        write("host/Cargo.toml", "[package]\nname='host'\ndescription='defmt'\n# defmt = '1'")
        write("host/.cargo/config.toml", "# rustflags=['-Tdefmt.x']\n# DEFMT_LOG='trace'")
        val projects = CargoEmbeddedDetector.detectProjects(root).associate { it.name to it.usesDefmt }
        assertEquals(mapOf("env" to true, "dep" to true, "host" to false), projects)
    }
}
