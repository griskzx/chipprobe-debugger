package com.probers.debug.project

import com.google.gson.Gson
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

    private fun fallback(directory: Path) = CargoEmbeddedDetector.detectProjects(directory) { null }

    @Test
    fun listsCustomProfilesFromMemberAndOwningWorkspaceOnce() {
        write("Cargo.toml", """
            [workspace]
            members = ["crates/*"]
            exclude = ["crates/standalone"]
            [profile.dev]
            [profile.release]
            [profile.test]
            [profile.bench]
            [profile.'board-ci'] # toolbar profile
            inherits = 'release'
            [profile.dev.package."some-crate"]
            [profile.subtable-only.build-override]
            ['profile.fake']
            # [profile.commented]
            [workspace.metadata.docs]
            example = '''
            [profile.illustration]
            '''
        """)
        write("crates/app/Cargo.toml", """
            [package]
            name = 'app'
            [profile.board-ci]
            inherits = 'release'
            [profile . "fast-dev"]
            inherits = 'dev'
        """)
        write("crates/standalone/Cargo.toml", "[package]\nname = 'standalone'\n[profile.local]")

        assertEquals(listOf("board-ci"), CargoEmbeddedDetector.detectCustomProfiles(root))
        assertEquals(listOf("board-ci", "fast-dev"), CargoEmbeddedDetector.detectCustomProfiles(root.resolve("crates/app")))
        assertEquals(listOf("local"), CargoEmbeddedDetector.detectCustomProfiles(root.resolve("crates/standalone")))
        assertTrue(CargoEmbeddedDetector.detectCustomProfiles(root.resolve("absent")).isEmpty())
    }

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
        val result = fallback(root).single()
        assertEquals("board", result.name)
        assertEquals(root.resolve("app").toString(), result.projectDir)
        assertEquals(root.resolve("app/Cargo.toml").toString(), result.manifestPath)
        assertEquals("STM32F439ZI", result.chip)
        assertEquals("thumbv7em-none-eabihf", result.targetTriple)
        assertEquals(listOf("blink", "firmware"), result.binaryTargets)
        assertEquals("firmware", result.defaultBinary)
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
        val result = fallback(root).single()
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
            write("$dir/src/main.rs")
            write("$dir/Embed.toml", """
                [bench.general]
                chip = "BENCH"
                [default.general]
                chip = 'STM32F439ZI'
            """)
        }
        manifest("plain/", "host-only")
        val result = fallback(root).single()
        assertEquals(root.resolve("deep/in/app").toString(), result.projectDir)
        assertEquals("STM32F439ZI", result.chip)
        assertNull(result.targetTriple)
        assertEquals(listOf("app"), result.binaryTargets)
        assertEquals(root.resolve("deep/in/app/target/debug/app").toString(), result.defaultElfPath)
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
        manifest("quiet/", "quiet")
        write("quiet/.cargo/config.toml", "[build]\ntarget='thumbv6m-none-eabi'\n# DEFMT_LOG='trace'")
        listOf("env","dep","host","quiet").forEach { write("$it/src/main.rs") }
        val projects = fallback(root).associate { it.name to it.usesDefmt }
        assertEquals(mapOf("env" to true, "dep" to true, "quiet" to false), projects)
    }

    @Test
    fun detectsWorkspaceFromRootOrMemberAndResolvesBinariesInSharedTarget() {
        write("Cargo.toml", """
            [workspace]
            members = ["boot", "app"]
            default-members = ["app"]
        """)
        write(".cargo/config.toml", """
            [target.other]
            runner = "probe-rs run --chip OTHER"
            [target.'cfg(all(target_arch = "arm", target_os = "none"))']
            runner = "probe-rs run --chip STM32G071GB"
            [build]
            target = "thumbv6m-none-eabi"
            [env]
            DEFMT_LOG = "info"
        """)
        write("app/Cargo.toml", """
            [package]
            name = "app"
            default-run = "app"
            [[bin]]
            name = "adc_probe"
            path = "src/bin/adc_probe.rs"
            [[bin]]
            name = "app"
            path = "src/bin/app.rs"
            [dependencies]
            stm32-metapac = { version = "21.0.0", features = ["stm32g071gb", "rt"] }
        """)
        write("app/src/bin/app.rs")
        write("app/src/bin/adc_probe.rs")
        write("boot/Cargo.toml", """
            [package]
            name = "bootstrap"
            [[bin]]
            name = "boot"
            path = "src/bin/boot_nanox.rs"
        """)
        val bootSource = write("boot/src/bin/boot_nanox.rs")

        val projects = fallback(root)
        assertEquals(listOf("app", "bootstrap"), projects.map { it.name })
        val app = projects.first()
        val memberDir = root.resolve("app")
        assertEquals(app, fallback(memberDir).single())
        assertEquals(listOf("adc_probe", "app"), app.binaryTargets)
        assertEquals("app", app.defaultBinary)
        assertEquals("boot", projects.last().defaultBinary)
        for (project in projects) {
            assertEquals(root.toString(), project.workspaceRoot)
            assertEquals(root.resolve("target").toString(), project.targetDirectory)
            assertEquals("thumbv6m-none-eabi", project.targetTriple)
            assertEquals("STM32G071GB", project.chip)
            assertEquals(mapOf("DEFMT_LOG" to "info"), project.cargoEnv)
            assertEquals(root.resolve("target/thumbv6m-none-eabi/debug/${project.defaultBinary}").toString(),
                project.defaultElfPath)
        }
        assertEquals(root.resolve("target"), CargoEmbeddedDetector.resolveTargetDirectory(memberDir))
        assertEquals(memberDir, CargoEmbeddedDetector.findPackageDirectoryForBinary(root, "adc_probe"))
        assertEquals(root.resolve("boot"), CargoEmbeddedDetector.findPackageDirectoryForBinary(root, "boot"))
        assertNull(CargoEmbeddedDetector.findPackageDirectoryForBinary(root, "missing"))
        assertEquals("app", CargoEmbeddedDetector.binaryForSource(memberDir, memberDir.resolve("Cargo.toml")))
        assertEquals("adc_probe", CargoEmbeddedDetector.binaryForSource(memberDir, memberDir.resolve("src/bin/adc_probe.rs")))
        assertEquals("boot", CargoEmbeddedDetector.binaryForSource(root.resolve("boot"), bootSource))
    }

    @Test
    fun resolvesGlobMembersAndMergesConfigAtItsDeclaringDirectory() {
        write("Cargo.toml", """
            [workspace]
            members = ["crates/*"]
            default-members = ["crates/zeta"]
        """)
        write(".cargo/config", """
            [build]
            target = 'thumbv6m-none-eabi'
            target-dir = 'artifacts'
            [env]
            DEFMT_LOG = 'info'
            BOARD_FILES = { value = "boards", force = true, relative = true }
        """)
        write("Embed.toml", "[default.general]\nchip = 'ROOT'")
        manifest("crates/alpha/", "alpha")
        write("crates/alpha/src/main.rs")
        manifest("crates/zeta/", "zeta")
        write("crates/zeta/src/main.rs")
        write("crates/zeta/.cargo/config.toml", """
            [build]
            target-dir = 'out'
            [env]
            DEFMT_LOG = { value = 'trace', force = true }
        """)
        write("crates/zeta/Embed.toml", "[default.general]\nchip = 'MEMBER'")

        val projects = fallback(root)
        assertEquals(listOf("zeta", "alpha"), projects.map { it.name })
        val zeta = projects.first()
        val alpha = projects.last()
        assertEquals("ROOT", alpha.chip)
        assertEquals("MEMBER", zeta.chip)
        assertEquals(mapOf("DEFMT_LOG" to "trace", "BOARD_FILES" to root.resolve("boards").toString()), zeta.cargoEnv)
        assertEquals("info", alpha.cargoEnv["DEFMT_LOG"])
        assertEquals(root.resolve("artifacts").toString(), alpha.targetDirectory)
        assertEquals(root.resolve("crates/zeta/out").toString(), zeta.targetDirectory)
        assertEquals(root.resolve("crates/zeta/out/thumbv6m-none-eabi/debug/zeta").toString(), zeta.defaultElfPath)
        assertEquals(root.resolve("artifacts"), CargoEmbeddedDetector.resolveTargetDirectory(root))
    }

    @Test
    fun infersChipsFromDependencyFeatures() {
        val features = listOf(
            Triple("stm32-metapac", "stm32g071gb", "STM32G071GB"),
            Triple("embassy-nrf", "nrf52840", "nRF52840_xxAA"),
            Triple("esp-hal", "esp32c3", "esp32c3"),
            Triple("embassy-rp", "rp2040", "RP2040")
        )
        for ((dependency, feature, _) in features) {
            write("$feature/Cargo.toml", """
                [package]
                name = "$feature"
                [dependencies]
                $dependency = { version = "1", features = ["$feature"] }
            """)
            write("$feature/Embed.toml")
            write("$feature/src/main.rs")
        }
        val chips = fallback(root).associate { it.name to it.chip }
        assertEquals(features.associate { it.second to it.third }, chips)
    }

    @Test
    fun detectsRuntimeWithAncestorMemoryScriptAndIgnoresCommentedDependencies() {
        write("memory.x")
        write("device/Cargo.toml", """
            [package]
            name = "device"
            [dependencies]
            cortex-m-rt = "0.7"
        """)
        write("host/Cargo.toml", """
            [package]
            name = "host"
            [dependencies]
            # cortex-m-rt = "0.7"
            # stm32-metapac = { version = "1", features = ["stm32g071gb"] }
        """)
        write("device/src/main.rs")
        write("host/src/main.rs")
        val device = fallback(root).single()
        assertEquals("device", device.name)
        assertNull(device.chip)
    }
    @Test
    fun metadataDiscoversImplicitMembersAndOnlyBinaryTargets() {
        write("Cargo.toml", "[workspace]\nmembers=['host']")
        write(".cargo/config.toml", "[target.thumbv7em-none-eabihf]\nrunner='probe-rs run --chip STM32F439ZI'")
        manifest("host/", "host")
        manifest("hidden/", "firmware")
        manifest("lib/", "embedded-library")
        write("hidden/nonstandard/entry.rs", "#![no_std]\n#![no_main]")
        write("lib/Embed.toml")
        write("lib/src/lib.rs")
        val host = root.resolve("host")
        val hidden = root.resolve("hidden")
        val lib = root.resolve("lib")
        val targetDir = root.resolve("nonstandard-output")
        fun pkg(id: String, dir: Path, name: String, kinds: List<String>) = mapOf(
            "id" to id, "manifest_path" to dir.resolve("Cargo.toml").toString(), "name" to name,
            "targets" to kinds.map { kind -> mapOf("name" to "${name}_$kind", "kind" to listOf(kind),
                "crate_types" to listOf("bin"), "required-features" to listOf("rt"),
                "src_path" to dir.resolve("nonstandard/entry.rs").toString()) }, "dependencies" to emptyList<Any>()
        )
        val json = Gson().toJson(mapOf("version" to 1, "workspace_root" to root.toString(),
            "target_directory" to targetDir.toString(), "workspace_members" to listOf("id1","id2","id3"),
            "packages" to listOf(pkg("id1", host, "host", listOf("bin")),
                pkg("id2", hidden, "firmware", listOf("lib","bin","example","test","bench","custom-build")),
                pkg("id3", lib, "embedded-library", listOf("lib")),
                pkg("external-dependency", lib, "not-a-member", listOf("bin")))))
        val metadata = requireNotNull(CargoMetadata.parse(json))
        val firmware = CargoEmbeddedDetector.detectProjects(root) { metadata }.single()
        assertEquals(hidden.toString(), firmware.projectDir)
        assertEquals(targetDir.toString(), firmware.targetDirectory)
        assertEquals(listOf("firmware_bin"), firmware.binaryTargets)
        assertEquals(mapOf("firmware_bin" to listOf("rt")), firmware.binaryRequiredFeatures)
        assertEquals(root.toString(), firmware.workspaceRoot)
        assertNull(CargoMetadata.parse("{broken"))
    }

    @Test
    fun crossTargetWorkspaceKeepsOnlyFirmwareBinariesEvenWhenHostToolsUseTheSameEmbeddedDependency() {
        write("Cargo.toml", "[workspace]\nmembers=['mixed','host','runtime']\nresolver='2'")
        write(".cargo/config.toml", "[build]\ntarget='thumbv7em-none-eabihf'")
        write("runtime/Cargo.toml", "[package]\nname='cortex-m-rt'\nversion='0.1.0'\nedition='2021'")
        write("runtime/src/lib.rs", "#![no_std]")
        write("host/Cargo.toml", """
            [package]
            name='host'
            version='0.1.0'
            edition='2021'
            [dependencies]
            cortex-m-rt={ path='../runtime' }
        """)
        write("host/src/main.rs", "fn main() { let args = std::env::args(); }")
        write("mixed/Cargo.toml", """
            [package]
            name='mixed'
            version='0.1.0'
            edition='2021'
            default-run='tool'
            [dependencies]
            cortex-m-rt={ path='../runtime' }
            [[bin]]
            name='tool'
            path='entry/tool.rs'
            [[bin]]
            name='dual'
            path='entry/dual.rs'
            [[bin]]
            name='device'
            path='entry/device.rs'
            [[bin]]
            name='opaque'
            path='entry/opaque.rs'
        """)
        write("mixed/entry/tool.rs", "use std::env;\nfn main() {}")
        write("mixed/entry/dual.rs", "#![cfg_attr(target_os = \"none\", no_std)]\n#[cfg(test)]\nuse std::env;")
        write("mixed/entry/device.rs", "#![no_std]\n#![no_main]")
        write("mixed/entry/opaque.rs", "fn main() { boot(); }")

        for (packages in listOf(CargoEmbeddedDetector.detectProjects(root), fallback(root))) {
            val project = packages.single()
            assertEquals("mixed", project.name)
            assertEquals(setOf("device", "dual", "opaque"), project.binaryTargets.toSet())
            assertTrue(project.defaultBinary in project.binaryTargets)
        }
    }

    @Test
    fun offlineFallbackExcludesLibraryOnlyPackagesDespiteEmbeddedChipAndBuildScript() {
        manifest("", "drivers")
        write("src/lib.rs")
        write("tests/integration.rs")
        write("examples/example.rs")
        write("build.rs")
        write("Embed.toml", "[default.general]\nchip='STM32F439ZI'")
        assertTrue(fallback(root).isEmpty())
    }

}
