package com.probers.debug.cli

import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.WireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
}
