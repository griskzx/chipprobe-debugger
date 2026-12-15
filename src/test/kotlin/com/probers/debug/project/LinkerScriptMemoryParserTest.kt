package com.probers.debug.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LinkerScriptMemoryParserTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun parsesMemoryRegionsWithCommentsExpressionsAttributesAndIncludes() {
        val dir = folder.newFolder("ld")
        File(dir, "common.x").writeText(
            """
            /* Shared constants */
            _BOOT_LEN = 26K;
            _APP_ORIGIN = 0x08000000 + _BOOT_LEN;
            """.trimIndent()
        )
        val mainScript = File(dir, "memory.x")
        mainScript.writeText(
            """
            INCLUDE common.x
            // Partitioned app layout
            MEMORY
            {
              FLASH (rx) : ORIGIN = _APP_ORIGIN, LENGTH = 110K - _BOOT_LEN
              RAM (xrw)  : org = 0x2000_0000, len = 36KiB
              CCMRAM     : o = 0x10000000, l = 0x4000;
            }
            """.trimIndent()
        )

        val regions = LinkerScriptMemoryParser.parseFile(mainScript)
        assertEquals(3, regions.size)

        assertEquals("FLASH", regions[0].name)
        assertEquals("rx", regions[0].attributes)
        assertEquals(0x0800_6800L, regions[0].startAddress)
        assertEquals(84L * 1024L, regions[0].sizeBytes)

        assertEquals("RAM", regions[1].name)
        assertEquals("xrw", regions[1].attributes)
        assertEquals(0x2000_0000L, regions[1].startAddress)
        assertEquals(36L * 1024L, regions[1].sizeBytes)

        assertEquals("CCMRAM", regions[2].name)
        assertEquals(0x1000_0000L, regions[2].startAddress)
        assertEquals(0x4000L, regions[2].sizeBytes)
    }

    @Test
    fun guardsAgainstCyclicIncludesAndOverflowExpressions() {
        val dir = folder.newFolder("cycle")
        val a = File(dir, "a.x")
        val b = File(dir, "b.x")
        a.writeText(
            """
            INCLUDE b.x
            MEMORY {
              BAD : ORIGIN = 0xFFFFFFFFFFFFFFFF, LENGTH = 16K
              FLASH : ORIGIN = 0x08000000, LENGTH = 64K
            }
            """.trimIndent()
        )
        b.writeText("INCLUDE a.x\n")

        val regions = LinkerScriptMemoryParser.parseFile(a)
        assertEquals(1, regions.size)
        assertEquals("FLASH", regions[0].name)
        assertEquals(65536L, regions[0].sizeBytes)
    }

    @Test
    fun discoversDynamicBuildScriptPartitionedAndStandaloneMemoryScripts() {
        val projectRoot = folder.newFolder("firmware")
        val bootDir = File(projectRoot, "link/boot").apply { mkdirs() }
        val appDir = File(projectRoot, "link/app").apply { mkdirs() }
        File(bootDir, "memory.x").writeText("MEMORY {\n  FLASH : ORIGIN = 0x08000000, LENGTH = 26K\n  RAM : ORIGIN = 0x20000000, LENGTH = 36K\n}\n")
        File(appDir, "memory.x").writeText("MEMORY {\n  FLASH : ORIGIN = 0x08006800, LENGTH = 84K\n  RAM : ORIGIN = 0x20000000, LENGTH = 36K\n}\n")

        // Cargo 1.9x+ layout: `<hash>/out` + `<hash>/run/stdout`
        val hashPartitioned = File(projectRoot, "target/thumbv6m-none-eabi/release/build/firmware/part123").apply { mkdirs() }
        val outPartitioned = File(hashPartitioned, "out").apply { mkdirs() }
        val runPartitioned = File(hashPartitioned, "run").apply { mkdirs() }
        File(outPartitioned, "memory.x").writeText("MEMORY {\n  FLASH : ORIGIN = 0x08000000, LENGTH = 128K\n  RAM : ORIGIN = 0x20000000, LENGTH = 36K\n}\n")
        File(runPartitioned, "stdout").writeText(
            """
            cargo::rustc-link-arg-bin=boot=-L
            cargo::rustc-link-arg-bin=boot=${bootDir.absolutePath}
            cargo::rustc-link-arg-bin=app=-L
            cargo::rustc-link-arg-bin=app=${appDir.absolutePath}
            cargo::rustc-link-arg=-L
            cargo::rustc-link-arg=${outPartitioned.absolutePath}
            """.trimIndent()
        )

        val bootLayouts = LinkerScriptMemoryParser.discoverCandidateLayouts(
            binaryName = "boot",
            outDir = outPartitioned,
            linkedPaths = emptyList(),
            packageDir = projectRoot,
            workDir = projectRoot
        )
        assertTrue(bootLayouts.size >= 2)
        assertEquals("link/boot/memory.x", bootLayouts[0].sourceLabel)
        assertEquals(26L * 1024L, bootLayouts[0].regions.first { it.name == "FLASH" }.sizeBytes)

        val appLayouts = LinkerScriptMemoryParser.discoverCandidateLayouts(
            binaryName = "app",
            outDir = outPartitioned,
            linkedPaths = emptyList(),
            packageDir = projectRoot,
            workDir = projectRoot
        )
        assertEquals("link/app/memory.x", appLayouts[0].sourceLabel)
        assertEquals(0x0800_6800L, appLayouts[0].regions.first { it.name == "FLASH" }.startAddress)
        assertEquals(84L * 1024L, appLayouts[0].regions.first { it.name == "FLASH" }.sizeBytes)

        // Classic Cargo <= 1.8x layout: `<hash>/out` + `<hash>/output` with standalone app pointing to OUT_DIR
        val hashStandalone = File(projectRoot, "target/thumbv6m-none-eabi/release/build/firmware/std456").apply { mkdirs() }
        val outStandalone = File(hashStandalone, "out").apply { mkdirs() }
        File(outStandalone, "memory.x").writeText("MEMORY {\n  FLASH : ORIGIN = 0x08000000, LENGTH = 128K\n  RAM : ORIGIN = 0x20000000, LENGTH = 36K\n}\n")
        File(hashStandalone, "output").writeText(
            """
            cargo:rustc-link-arg-bin=app=-L${outStandalone.absolutePath}
            cargo:rustc-link-arg=-Tdefmt.x
            """.trimIndent()
        )

        val standaloneLayouts = LinkerScriptMemoryParser.discoverCandidateLayouts(
            binaryName = "app",
            outDir = outStandalone,
            linkedPaths = emptyList(),
            packageDir = projectRoot,
            workDir = projectRoot
        )
        assertEquals("build.rs -> memory.x", standaloneLayouts[0].sourceLabel)
        assertEquals(128L * 1024L, standaloneLayouts[0].regions.first { it.name == "FLASH" }.sizeBytes)
    }
}
