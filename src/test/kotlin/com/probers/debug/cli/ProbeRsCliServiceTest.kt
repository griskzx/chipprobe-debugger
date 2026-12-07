package com.probers.debug.cli

import com.probers.debug.model.ProbeChipTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class ProbeRsCliServiceTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun parsesProbeSelectorsWithAndWithoutSerialNumbers() {
        val probes = ProbeRsCliService.parseProbeListOutput("""
            The following debug probes were found:
            [0]: J-Link_J-Link Plus -- 1366:1020:000608888112 (J-Link)
            [1]: CMSIS-DAP -- 0D28:0204 (CMSIS-DAP)
        """.trimIndent())

        assertEquals(2, probes.size)
        assertEquals("J-Link_J-Link Plus", probes[0].identifier)
        assertEquals("000608888112", probes[0].serialNumber)
        assertEquals("1366:1020:000608888112", probes[0].probeSelector)
        assertEquals("CMSIS-DAP", probes[1].identifier)
        assertNull(probes[1].serialNumber)
        assertEquals("0d28:0204", probes[1].probeSelector)
    }

    @Test
    fun parsesOnlyChipVariantsAndKeepsTheirSeries() {
        val output = """
            Available chips:
            MIMXRT1064 Series (Rev A)
                Variants:
                    MIMXRT1064
            EFM32PG22 Series
                Variants:
                    EFM32PG22C200F128IM32
                    EFM32PG22C200F128IM40
        """.trimIndent()

        assertEquals(listOf(
            ProbeChipTarget("MIMXRT1064", "MIMXRT1064 Series (Rev A)"),
            ProbeChipTarget("EFM32PG22C200F128IM32", "EFM32PG22 Series"),
            ProbeChipTarget("EFM32PG22C200F128IM40", "EFM32PG22 Series")
        ), ProbeRsCliService.parseChipListOutput(output))
    }

    @Test
    fun ranksExactPrefixSubstringAndSeriesMatchesAndHonorsLimit() {
        val chips = listOf(
            ProbeChipTarget("BOARD", "aBc family"), ProbeChipTarget("ZABC", "other"),
            ProbeChipTarget("abcz", "other"), ProbeChipTarget("ABC", "other"),
            ProbeChipTarget("ABCa", "other"), ProbeChipTarget("unrelated", "other")
        )
        val ranked = listOf("ABC", "ABCa", "abcz", "ZABC", "BOARD")
        assertEquals(ranked, ProbeRsCliService.searchChipTargets("aBc", chips).map { it.name })
        assertEquals(ranked.take(2), ProbeRsCliService.searchChipTargets("aBc", chips, 2).map { it.name })
        val all = ProbeRsCliService.searchChipTargets("", chips, 0)
        assertEquals(chips.toSet(), all.toSet())
        assertEquals(all.take(2), ProbeRsCliService.searchChipTargets("", chips, 2))
        assertTrue(ProbeRsCliService.searchChipTargets("absent", chips).isEmpty())
    }

    @Test
    fun mergesCustomEnvironmentAndAddsExistingUserToolDirectoriesOnlyWhenInheriting() {
        val path = folder.root.absolutePath
        val custom = mapOf("PATH" to path, "CHIPPROBE_TEST_VALUE" to "from configuration")
        val inherited = ProbeRsCliService.buildEffectiveEnvironment(custom)
        assertEquals("from configuration", inherited["CHIPPROBE_TEST_VALUE"])
        val parentKeys = System.getenv().keys.filterNot { it.equals("PATH", ignoreCase = true) || it in custom }
        if (parentKeys.isNotEmpty()) assertTrue(parentKeys.any { it in inherited })
        val entries = inherited.entries.single { it.key.equals("PATH", ignoreCase = true) }
            .value.split(File.pathSeparatorChar)
        assertTrue(path in entries)
        val home = Path.of(System.getProperty("user.home"))
        for (toolDir in listOf(home.resolve(".cargo/bin"), home.resolve(".local/bin"))) {
            if (Files.isDirectory(toolDir)) assertTrue(toolDir.toString() in entries)
        }
        val isolated = ProbeRsCliService.buildEffectiveEnvironment(custom, passParentEnvs = false)
        assertEquals(custom, isolated)
    }

    @Test
    fun resolvesExecutableFromCustomPathOrExplicitPathAndPreservesUnknownName() {
        val name = if (File.separatorChar == '\\') "test-tool.exe" else "test-tool"
        val executable = folder.newFile(name)
        assertTrue(executable.canExecute() || executable.setExecutable(true))
        val env = mapOf("PATH" to folder.root.absolutePath)
        assertEquals(executable.absolutePath, ProbeRsCliService.resolveExecutable(name, env, false))
        assertEquals(executable.absolutePath, ProbeRsCliService.resolveExecutable(executable.absolutePath, env, false))
        val cwd = Path.of("").toAbsolutePath()
        if (cwd.root == executable.toPath().root) {
            val relative = cwd.relativize(executable.toPath()).toString()
            val resolved = ProbeRsCliService.resolveExecutable(relative, env, false)
            assertEquals(executable.toPath(), Path.of(resolved).toAbsolutePath().normalize())
        }
        val missing = "missing-chipprobe-tool-${folder.root.name}"
        assertEquals(missing, ProbeRsCliService.resolveExecutable(missing, env, false))
    }

    @Test
    fun includesDiagnosticsWhenProbeExecutableCannotStart() {
        val missing = File(folder.root, "missing-probe-rs").absolutePath
        val result = ProbeRsCliService.scanProbes(missing, passParentEnvs = false)
        assertTrue(result.probes.isEmpty())
        assertFalse(result.errorMessage.isNullOrBlank())
        assertEquals(missing, result.resolvedExecutable)
    }

    @Test
    fun cachesOnlySuccessfulNonemptyChipListsPerExecutableAndSupportsRefresh() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")))
        val script = """
            #!/bin/sh
            [ "$1" = chip ] && [ "$2" = list ] || exit 1
            [ -n "${'$'}CHIPPROBE_TEST_TARGET" ] || exit 0
            printf '%s\n' 'Available chips:' 'Test series' '    Variants:' "        ${'$'}CHIPPROBE_TEST_TARGET"
        """.trimIndent()
        fun tool(name: String): String = folder.newFile(name).apply {
            writeText(script)
            assertTrue(setExecutable(true))
        }.absolutePath
        fun chips(executable: String, target: String, refresh: Boolean = false): List<String> =
            ProbeRsCliService.listChips(executable, mapOf("CHIPPROBE_TEST_TARGET" to target),
                passParentEnvs = false, forceRefresh = refresh).map { it.name }

        val first = tool("probe rs")
        assertTrue(chips(first, "").isEmpty())
        assertEquals(listOf("A"), chips(first, "A"))
        assertEquals(listOf("A"), chips(first, "B"))
        assertEquals(listOf("B"), chips(first, "B", refresh = true))
        assertEquals(listOf("C"), chips(tool("different probe rs"), "C"))
    }
}
