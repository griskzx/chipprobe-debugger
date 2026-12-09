package com.probers.debug.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProbeRsRunConfigurationProducerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun offersOnlyTheManifestDefaultOrTheExactBinarySource() {
        val crate = folder.newFolder()
        fun file(name: String, text: String = "") = crate.resolve(name).apply {
            parentFile.mkdirs()
            writeText(text)
        }.toPath()
        file(".cargo/config.toml", "[build]\ntarget = 'thumbv6m-none-eabi'")
        val manifest = file("Cargo.toml", """
            [package]
            name = "device"
            default-run = "board"
            [[bin]]
            name = "board"
            path = "firmware/entry.rs"
        """.trimIndent())
        val main = file("src/main.rs", "fn main() {}\n#[test] fn sample() {}")
        val named = file("firmware/entry.rs")
        val nested = file("src/bin/monitor/main.rs")

        assertEquals("board", probeTargetForSource(manifest) { error("manifest context") }?.second)
        assertEquals("board", probeTargetForSource(named) { false }?.second)
        assertEquals("device", probeTargetForSource(main) { false }?.second)
        assertEquals("monitor", probeTargetForSource(nested) { false }?.second)
        assertNull(probeTargetForSource(main) { true })
        assertNull(probeTargetForSource(file("src/bin/host.rs", "use std::env;\nfn main() {}")) { false })
        for (path in listOf("src/lib.rs", "src/config.rs", "tests/board.rs", "examples/demo.rs", "benches/bench.rs")) {
            assertNull(probeTargetForSource(file(path)) { error("not a binary source") })
        }
        assertNull(probeTargetForSource(file("nested/Cargo.toml", "[workspace]")) { false })
        assertNull(probeTargetForSource(file("library/Cargo.toml", "[package]\nname = 'library'")) { false })
    }
}
