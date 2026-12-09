package com.probers.debug.cli

import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.WireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProbeRsToolchainAndHardwareTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesChipInfoMemoryMapAndCores() {
        val raw = """
            STM32G070CB
            Cores (1):
                - main (Armv6m)
            NVM: 0x08000000..0x08020000 (128.0 KiB)
            RAM: 0x20000000..0x20009000 (36.0 KiB)
            NVM: 0x1fff7000..0x1fff7400 (1.0 KiB)
        """.trimIndent()

        val parsed = ProbeRsHardwareOps.parseChipMemoryInfo("STM32G070CB", raw)
        assertNotNull(parsed)
        parsed!!
        assertEquals("STM32G070CB", parsed.chipName)
        assertEquals(listOf("main (Armv6m)"), parsed.cores)
        assertEquals(2, parsed.nvmRegions.size)
        assertEquals(0x08000000L, parsed.primaryFlashRegion?.startAddress)
        assertEquals(128L * 1024L, parsed.primaryFlashRegion?.sizeBytes)
        assertEquals(36L * 1024L, parsed.totalRamBytes)
    }

    @Test
    fun combinesF439ProgramBanksAndKeepsAuxiliaryNvmOutOfBothEraseHalves() {
        val map = ProbeRsHardwareOps.parseChipMemoryInfo("STM32F439ZI", """
            NVM: 0x1fff7800..0x1fff7a10 (528 B)
            NVM: 0x08100000..0x08200000 (1.0 MiB)
            RAM: 0x10000000..0x10010000 (64.0 KiB)
            NVM: 0x08000000..0x08100000 (1.0 MiB)
            NVM: 0x1fffc000..0x1fffc008 (8 B)
            RAM: 0x20000000..0x20030000 (192.0 KiB)
        """.trimIndent())!!
        assertEquals(4, map.nvmRegions.size)
        assertEquals(2_097_152L, map.totalFlashBytes)
        assertEquals(262_144L, map.totalRamBytes)
        assertEquals("0x08000000..0x08200000 (2.0 MiB)", map.primaryFlashRegion!!.formattedRange)
        val halves = listOf(ProbeRsHardwareOps.StandaloneEraseKind.FIRST_HALF to "0x08000000",
            ProbeRsHardwareOps.StandaloneEraseKind.SECOND_HALF to "0x08100000")
        for ((kind, base) in halves) {
            val plan = ProbeRsHardwareOps.createStandaloneErasePlan(map.chipName, kind, memoryInfo = map)
            try {
                assertEquals(base, plan.commandArgs[plan.commandArgs.indexOf("--base-address") + 1])
                assertEquals(1_048_576L, plan.tempPayloadFile!!.length())
            } finally {
                plan.tempPayloadFile?.delete()
            }
        }
    }

    @Test
    fun h5OtpAndSecureAliasAreExcludedFromCapacityAndEraseHalves() {
        // probe-rs 0.32 chip info STM32H563ZI / STM32H573II
        val raw = """
            NVM: 0x08000000..0x08100000 (1.0 MiB)
            NVM: 0x08100000..0x08200000 (1.0 MiB)
            NVM: 0x08fff000..0x08fff800 (2.0 KiB)
            NVM: 0x0c000000..0x0c200000 (2.0 MiB)
        """.trimIndent()
        for (chip in listOf("STM32H563ZI", "STM32H573II")) {
            val map = ProbeRsHardwareOps.parseChipMemoryInfo(chip, raw)!!
            assertEquals(4, map.nvmRegions.size)
            assertEquals(0x0020_0000L, map.totalFlashBytes)
            assertEquals(0x0820_0000L, map.flashHalf(true).single().endAddress)
        }
    }

    @Test
    fun l1EepromIsExcludedEvenWhenAdjacentToBank2() {
        val map = ProbeRsHardwareOps.parseChipMemoryInfo("STM32L152RE", """
            NVM: 0x08000000..0x08040000 (256.0 KiB)
            NVM: 0x08040000..0x08080000 (256.0 KiB)
            NVM: 0x08080000..0x08084000 (16.0 KiB)
            NVM: 0x1ff80000..0x1ff80028 (40 B)
        """.trimIndent())!!
        assertEquals(0x0008_0000L, map.totalFlashBytes)
        assertEquals(0x0808_0000L, map.flashHalf(true).single().endAddress)
    }

    @Test
    fun h7DiscontinuousSecondBankCountsWithoutExternalMemoryOrHole() {
        val map = ProbeRsHardwareOps.parseChipMemoryInfo("STM32H745XG", """
            NVM: 0x08000000..0x08080000 (512.0 KiB)
            NVM: 0x08100000..0x08180000 (512.0 KiB)
            NVM: 0x60000000..0x64000000 (64.0 MiB)
            NVM: 0x90000000..0x98000000 (128.0 MiB)
            NVM: 0xa0000000..0xc0000000 (512.0 MiB)
        """.trimIndent())!!
        assertEquals(0x0010_0000L, map.totalFlashBytes)
        assertEquals(0x0808_0000L, map.flashHalf(false).single().endAddress)
        assertEquals(0x0810_0000L, map.flashHalf(true).single().startAddress)
    }

    @Test
    fun halfEraseDoesNotFillTheGapBetweenSeparateProgramRegions() {
        // Keep the payload tiny while exercising a half that straddles two program banks.
        val map = ProbeRsHardwareOps.parseChipMemoryInfo("STM32H745XG", """
            NVM: 0x08000000..0x08000008 (8 B)
            NVM: 0x08100000..0x08100018 (24 B)
        """.trimIndent())!!
        val plan = ProbeRsHardwareOps.createStandaloneErasePlan(map.chipName,
            ProbeRsHardwareOps.StandaloneEraseKind.FIRST_HALF, memoryInfo = map)
        val hex = plan.tempPayloadFile!!
        try {
            assertTrue("hex" in plan.commandArgs)
            assertFalse("--base-address" in plan.commandArgs)
            assertEquals(listOf(":020000040800F2", ":08000000FFFFFFFFFFFFFFFF00",
                ":020000040810E2", ":08000000FFFFFFFFFFFFFFFF00", ":00000001FF"), hex.readLines())
        } finally {
            hex.delete()
        }
    }

    @Test
    fun buildsStandaloneErasePlansForFullHalfAndCustomRange() {
        val raw = """
            STM32G070CB
            Cores (1):
                - main (Armv6m)
            NVM: 0x08000000..0x08020000 (128.0 KiB)
            RAM: 0x20000000..0x20009000 (36.0 KiB)
        """.trimIndent()
        val memInfo = ProbeRsHardwareOps.parseChipMemoryInfo("STM32G070CB", raw)!!

        val fullPlan = ProbeRsHardwareOps.createStandaloneErasePlan(
            chip = "STM32G070CB",
            kind = ProbeRsHardwareOps.StandaloneEraseKind.FULL_CHIP,
            probeSelector = "1366:1020:000608888112",
            allowEraseAll = true
        )
        assertTrue(fullPlan.commandArgs.contains("erase"))
        assertTrue(fullPlan.commandArgs.contains("--allow-erase-all"))

        val secondHalfPlan = ProbeRsHardwareOps.createStandaloneErasePlan(
            chip = "STM32G070CB",
            kind = ProbeRsHardwareOps.StandaloneEraseKind.SECOND_HALF,
            primaryFlashRegion = memInfo.primaryFlashRegion,
            verifyAfterErase = true
        )
        try {
            assertTrue(secondHalfPlan.commandArgs.contains("download"))
            assertTrue(secondHalfPlan.commandArgs.contains("--restore-unwritten"))
            assertTrue(secondHalfPlan.commandArgs.contains("0x08010000"))
            assertTrue(secondHalfPlan.commandArgs.contains("--verify"))
            val payload = secondHalfPlan.tempPayloadFile!!
            assertEquals(64L * 1024L, payload.length())
            assertTrue(payload.readBytes().all { it == 0xFF.toByte() })
        } finally {
            secondHalfPlan.tempPayloadFile?.delete()
        }

        val customPlan = ProbeRsHardwareOps.createStandaloneErasePlan(
            chip = "STM32G070CB",
            kind = ProbeRsHardwareOps.StandaloneEraseKind.CUSTOM_RANGE,
            customStartAddress = ProbeRsHardwareOps.parseHexOrSizeNumber("0x08008000"),
            customSizeBytes = ProbeRsHardwareOps.parseHexOrSizeNumber("16KiB")
        )
        try {
            assertTrue(customPlan.commandArgs.contains("0x08008000"))
            assertEquals(16L * 1024L, customPlan.tempPayloadFile!!.length())
        } finally {
            customPlan.tempPayloadFile?.delete()
        }
    }

    @Test
    fun buildsFlashDownloadArgsForEachEraseMode() {
        val fullArgs = ProbeRsHardwareOps.buildFlashDownloadArgs(
            chip = "STM32F439ZI",
            elfPath = "/tmp/fw.elf",
            protocol = WireProtocol.SWD,
            eraseMode = FlashEraseMode.FULL_CHIP_ERASE,
            preverify = true,
            verify = true
        )
        assertTrue("--chip-erase" in fullArgs)
        assertTrue("--preverify" in fullArgs)
        assertTrue("--verify" in fullArgs)

        val preserveArgs = ProbeRsHardwareOps.buildFlashDownloadArgs(
            chip = "STM32F439ZI",
            elfPath = "/tmp/fw.elf",
            eraseMode = FlashEraseMode.RESTORE_UNWRITTEN
        )
        assertTrue("--restore-unwritten" in preserveArgs)
        assertFalse("--chip-erase" in preserveArgs)
    }

    @Test
    fun detectsHostPlatformAndParsesGitHubReleaseJsonAndZipExtraction() {
        val linuxX64 = ProbeRsToolchainManager.detectHostPlatformSpec("Linux", "amd64")
        assertNotNull(linuxX64)
        assertEquals("probe-rs-tools-x86_64-unknown-linux-gnu.tar.xz", linuxX64!!.archiveFileName)

        val winX64 = ProbeRsToolchainManager.detectHostPlatformSpec("Windows 11", "amd64")
        assertNotNull(winX64)
        assertTrue(winX64!!.isZip)

        val json = """
            {
              "tag_name": "v0.32.0",
              "assets": [
                {
                  "name": "probe-rs-tools-x86_64-unknown-linux-gnu.tar.xz",
                  "browser_download_url": "https://example.com/probe-rs.tar.xz"
                },
                {
                  "name": "probe-rs-tools-x86_64-unknown-linux-gnu.tar.xz.sha256",
                  "browser_download_url": "https://example.com/probe-rs.tar.xz.sha256"
                }
              ]
            }
        """.trimIndent()
        val parsed = ProbeRsToolchainManager.parseGitHubReleaseJson(json, linuxX64)
        assertNotNull(parsed)
        assertEquals("v0.32.0", parsed!!.versionTag)
        assertEquals("https://example.com/probe-rs.tar.xz.sha256", parsed.sha256Url)

        val zipFile = tempFolder.newFile("sample.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("probe-rs-tools/probe-rs.exe"))
            zos.write("binary".toByteArray())
            zos.closeEntry()
        }
        val dest = tempFolder.newFolder("extracted")
        ProbeRsToolchainManager.extractZipArchive(zipFile, dest)
        assertTrue(File(dest, "probe-rs-tools/probe-rs.exe").isFile)
    }

    @Test
    fun detectsBusTargetsInProbeRsInfoOutput() {
        val connectedInfo = """
            Probing target via SWD
            ARM Chip with debug port Default:
            Debug Port: Version 1, MINDP, Designer: ARM Ltd
            ├── 0 Memory Access Port (APv1)
            │   └── Cortex-M0+ (ROM Table, 0xe00ff000)
        """.trimIndent()
        assertTrue(ProbeRsHardwareOps.hasDetectedBusTarget(connectedInfo))
        assertTrue(ProbeRsHardwareOps.extractBusDetails(connectedInfo).isNotEmpty())

        val disconnectedInfo = """
            Probing target via SWD
            Error: Unable to communicate with debug port
        """.trimIndent()
        assertFalse(ProbeRsHardwareOps.hasDetectedBusTarget(disconnectedInfo))
    }

    @Test
    fun recognizesIndividualVerboseCoreSightEntries() {
        val entries = listOf(
            "Debug Port: DPv1, MINDP",
            "0 MemoryAP (AmbaAhb3)",
            "0xf0000000 ROM Table (Class 1), Designer: STMicroelectronics"
        )
        for (entry in entries) {
            val node = "│   └── $entry"
            assertTrue(entry, ProbeRsHardwareOps.hasDetectedBusTarget(node))
            assertEquals(listOf(entry), ProbeRsHardwareOps.extractBusDetails(node))
        }
        val verbose = List(6) { "Part: component $it" } + entries
        assertEquals(entries, ProbeRsHardwareOps.extractBusDetails(verbose.joinToString("\n")).take(3))
        assertFalse(ProbeRsHardwareOps.hasDetectedBusTarget("Error: could not read DPIDR or locate a MemoryAP"))
    }

    @Test
    fun snifferShowsTheSelectedChipReadAndOnlyRelevantBusDiagnostics() {
        assumeTrue(File("/bin/sh").canExecute())
        val script = tempFolder.newFile("probe-rs").apply {
            writeText("""
                #!/bin/sh
                case "$1" in
                  list) echo '[0]: J-Link_J-Link Plus -- 1366:1020:000608888112 (J-Link)' ;;
                  chip) echo 'RAM: 0x20000000..0x20009000 (36 KiB)' ;;
                  info) echo "$*" > info.args
                        printf '%s\n' "${'$'}INFO_LOG"; exit "${'$'}INFO_STATUS" ;;
                  read) echo "$*" > read.args
                        printf '%s\n' "${'$'}READ_LOG"; exit "${'$'}READ_STATUS" ;;
                  *) exit 2 ;;
                esac
            """.trimIndent())
            assertTrue(setExecutable(true))
        }
        val topology = "Debug Port: DPv1, MINDP, Designer: ARM Ltd\n└── 0 MemoryAP (AmbaAhb3)"
        val error = "Error: The connected chip could not automatically be determined."
        fun sniff(infoStatus: Int, info: String, readStatus: Int, read: String) =
            ProbeRsHardwareOps.sniffTargetConnection(
                "STM32G071GB", "1366:1020:000608888112", baseDir = tempFolder.root,
                probeRsExecutable = script.absolutePath, passParentEnvs = false,
                customEnv = mapOf(
                    "INFO_LOG" to info, "INFO_STATUS" to infoStatus.toString(),
                    "READ_LOG" to read, "READ_STATUS" to readStatus.toString()
                )
            )

        val bothSucceeded = sniff(0, topology, 0, "00000000")
        assertTrue(bothSucceeded.mcuConnected)
        assertEquals(com.probers.debug.i18n.ChipProbeBundle.message("probe.handshake", "STM32G071GB", " @ 0x20000000 = 0x00000000"), bothSucceeded.detectedDetails.first())
        assertTrue(bothSucceeded.rawOutput.contains(topology))
        val probeFlags = "--protocol swd --speed 4000 --probe 1366:1020:000608888112"
        assertEquals("info --verbose $probeFlags", tempFolder.root.resolve("info.args").readText().trim())
        assertEquals("read --chip STM32G071GB $probeFlags --format simple-hex b32 0x20000000 1",
            tempFolder.root.resolve("read.args").readText().trim())

        val chipSucceeded = sniff(1, error, 0, "20000000: 0x1234abcd\nRead complete")
        assertTrue(chipSucceeded.mcuConnected)
        assertEquals(com.probers.debug.i18n.ChipProbeBundle.message("probe.handshake", "STM32G071GB", " @ 0x20000000 = 0x1234ABCD"), chipSucceeded.detectedDetails.first())
        assertFalse(chipSucceeded.rawOutput.contains("probe-rs info"))
        assertFalse(chipSucceeded.rawOutput.contains(error))
        assertTrue(chipSucceeded.rawOutput.contains("1234abcd"))

        val busOnly = sniff(0, topology, 1, "Error: target memory is protected")
        assertTrue(busOnly.mcuConnected)
        assertEquals(com.probers.debug.i18n.ChipProbeBundle.message("probe.partial", "STM32G071GB"), busOnly.summaryTitle)
        assertTrue(busOnly.rawOutput.contains(topology))
        assertTrue(busOnly.rawOutput.contains("target memory is protected"))

        val failed = sniff(1, error, 1, "Error: target did not respond")
        assertFalse(failed.mcuConnected)
        assertTrue(failed.rawOutput.contains(error))
        assertTrue(failed.rawOutput.contains("Error: target did not respond"))
    }
}
