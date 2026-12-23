package com.probers.debug.project

import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.ProbeRsFlashManifest.FlashImageEntry
import com.probers.debug.project.ProbeRsFlashManifest.FlashImageFormat
import com.probers.debug.ui.ProbeRsHardwareDialogs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.SwingUtilities

/**
 * Verifies declarative TOML flash manifest parsing, relative-path-first resolution, range/overlap
 * validation, multi-image `probe-rs download` and `probe-rs verify` CLI generation, and Swing row
 * layout for custom `.bin` / `.hex` / `.elf` / `.uf2` images.
 */
class ProbeRsFlashManifestTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parsesTomlManifestWithDefaultsRangesCommentsAndRelativePathPriority() {
        val projectRoot = temp.newFolder("project")
        val manifestDir = File(projectRoot, "deploy").apply { mkdirs() }
        val localBoot = File(manifestDir, "firmware/boot.bin").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(1024) { 0x5A })
        }
        // Create an identically named file in projectRoot to prove manifest-relative wins first.
        File(projectRoot, "firmware/boot.bin").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(2048) { 0x11 })
        }
        val workFallbackApp = File(projectRoot, "out/app_packed.bin").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(4096) { 0xA5.toByte() })
        }
        val absFixture = temp.newFile("nv_fixture.bin").apply {
            writeBytes(ByteArray(512) { 0x33 })
        }

        val manifestFile = File(manifestDir, "chipprobe-flash.toml").apply {
            writeText(
                """
                # Project multi-image flash manifest
                chip = "STM32F439ZI"
                reset_after = true
                restore_unwritten = true
                preverify = true
                verify = false

                [[image]]
                name = "Bootloader"
                path = 'firmware\boot.bin'   # literal Windows-style relative path
                address = 0x0800_0000
                max_size = "64KiB"

                [[image]]
                name = "Packed App"
                path = "out/app_packed.bin"  # falls back to project workDir
                range = "0x08010000..0x08040000"
                skip = 0x100

                [[images]]
                name = "Test NVS Fixture"
                path = '${absFixture.absolutePath}'
                address = "0x08060000"
                end_address = 0x08064000
                enabled = false
                """.trimIndent()
            )
        }

        val parsed = ProbeRsFlashManifest.parseFile(manifestFile, workDir = projectRoot)
        assertEquals("STM32F439ZI", parsed.defaults.chip)
        assertEquals(true, parsed.defaults.resetAfter)
        assertEquals(true, parsed.defaults.restoreUnwritten)
        assertEquals(true, parsed.defaults.preverify)
        assertEquals(false, parsed.defaults.verify)
        assertEquals(3, parsed.images.size)

        val boot = parsed.images[0]
        assertEquals("Bootloader", boot.name)
        assertEquals(localBoot.canonicalPath, boot.resolvedFile.canonicalPath)
        assertEquals(0x08000000L, boot.baseAddress)
        assertEquals(65536L, boot.maxSizeBytes)
        assertEquals(FlashImageFormat.BIN, boot.effectiveFormat)
        assertTrue(boot.enabled)

        val app = parsed.images[1]
        assertEquals("Packed App", app.name)
        assertEquals(workFallbackApp.canonicalPath, app.resolvedFile.canonicalPath)
        assertEquals(0x08010000L, app.baseAddress)
        assertEquals(0x30000L, app.maxSizeBytes)
        assertEquals(0x100L, app.skipBytes)

        val fixture = parsed.images[2]
        assertEquals(absFixture.canonicalPath, fixture.resolvedFile.canonicalPath)
        assertEquals(0x08060000L, fixture.baseAddress)
        assertEquals(0x4000L, fixture.maxSizeBytes)
        assertFalse(fixture.enabled)

        assertEquals(manifestFile.canonicalPath, ProbeRsFlashManifest.discoverDefaultManifest(manifestDir, projectRoot)?.canonicalPath)
        assertEquals("firmware/boot.bin", ProbeRsFlashManifest.preferRelativePath(localBoot, manifestDir))
    }

    @Test
    fun validatesPartitionLimitOverlapsSkipBoundsAndNvmCoverageWarnings() {
        val flashInfo = ChipTargetMemoryInfo(
            chipName = "THD89-E512",
            cores = listOf("main (Armv6m)"),
            nvmRegions = listOf(
                ChipMemoryRegion("NVM", 0x0C000000L, 0x0C040000L, 0x40000L, "256 KiB"),
                ChipMemoryRegion("NVM", 0x0C040000L, 0x0C080000L, 0x40000L, "256 KiB")
            ),
            ramRegions = listOf(ChipMemoryRegion("RAM", 0x20000000L, 0x20002800L, 0x2800L, "10 KiB"))
        )

        val okBoot = temp.newFile("boot.bin").apply { writeBytes(ByteArray(4096)) }
        val okApp = temp.newFile("app.bin").apply { writeBytes(ByteArray(8192)) }

        // Valid contiguous placement spanning across adjacent banks produces zero errors & zero warnings.
        val spanning = FlashImageEntry(
            name = "Span",
            rawPath = "app.bin",
            resolvedFile = okApp,
            baseAddress = 0x0C03F000L,
            maxSizeBytes = 0x4000L
        )
        val clean = ProbeRsFlashManifest.validatePlan(listOf(spanning), flashInfo)
        assertFalse(clean.hasErrors)
        assertFalse(clean.hasWarnings)

        // Exceeds declared max_size -> blocking error.
        val tooBig = FlashImageEntry(
            name = "TooBig",
            rawPath = "app.bin",
            resolvedFile = okApp,
            baseAddress = 0x0C000000L,
            maxSizeBytes = 4096L
        )
        assertTrue(ProbeRsFlashManifest.validatePlan(listOf(tooBig), flashInfo).hasErrors)

        // Overlapping enabled BIN placements -> blocking error.
        val overlapPlan = ProbeRsFlashManifest.validatePlan(
            listOf(
                FlashImageEntry("A", "boot.bin", okBoot, baseAddress = 0x0C000000L, enabled = true),
                FlashImageEntry("B", "app.bin", okApp, baseAddress = 0x0C000800L, enabled = true)
            ),
            flashInfo
        )
        assertTrue(overlapPlan.hasErrors)

        // Disabled overlapping image should not block.
        val disabledOverlap = ProbeRsFlashManifest.validatePlan(
            listOf(
                FlashImageEntry("A", "boot.bin", okBoot, baseAddress = 0x0C000000L, enabled = true),
                FlashImageEntry("B", "app.bin", okApp, baseAddress = 0x0C000800L, enabled = false)
            ),
            flashInfo
        )
        assertFalse(disabledOverlap.hasErrors)

        // Outside known NVM extents -> non-blocking warning (no error).
        val externalFlash = ProbeRsFlashManifest.validatePlan(
            listOf(FlashImageEntry("Ext", "boot.bin", okBoot, baseAddress = 0x90000000L, enabled = true)),
            flashInfo
        )
        assertFalse(externalFlash.hasErrors)
        assertTrue(externalFlash.hasWarnings)

        // Skip >= file size -> blocking error.
        val badSkip = ProbeRsFlashManifest.validatePlan(
            listOf(FlashImageEntry("BadSkip", "boot.bin", okBoot, baseAddress = 0x0C000000L, skipBytes = 4096L)),
            flashInfo
        )
        assertTrue(badSkip.hasErrors)
    }

    @Test
    fun buildsSequentialBatchArgsProtectingFirstChipEraseAndFinalResetAndVerifyBin() {
        val bootFile = temp.newFile("boot.bin").apply { writeBytes(ByteArray(1024)) }
        val hexFile = temp.newFile("assets.hex").apply { writeText(":00000001FF\n") }
        val appFile = temp.newFile("app.bin").apply { writeBytes(ByteArray(2048)) }

        val entries = listOf(
            FlashImageEntry("Boot", "boot.bin", bootFile, FlashImageFormat.AUTO, baseAddress = 0x0C000000L, enabled = true),
            FlashImageEntry("Assets", "assets.hex", hexFile, FlashImageFormat.AUTO, baseAddress = null, enabled = true),
            FlashImageEntry("Disabled", "skip.bin", bootFile, FlashImageFormat.BIN, baseAddress = 0x0C070000L, enabled = false),
            FlashImageEntry("App", "app.bin", appFile, FlashImageFormat.BIN, baseAddress = 0x0C010000L, skipBytes = 256L, enabled = true)
        )

        val steps = ProbeRsHardwareOps.buildCustomFlashBatchPlan(
            chip = "THD89-E512",
            entries = entries,
            probeSelector = "0483:374b",
            protocol = WireProtocol.SWD,
            speedKhz = 1800,
            connectUnderReset = true,
            eraseMode = FlashEraseMode.FULL_CHIP_ERASE,
            preverify = true,
            verify = true,
            allowEraseAll = true,
            resetAfter = true,
            chipDescriptionPath = "device/THD89-E512.yaml",
            extraArgs = "--binary-format elf --base-address 0x08000000 --chip-erase --reset --log-format oneline --dry-run"
        )

        assertEquals(3, steps.size)

        // Step 1: full chip erase allowed ONLY here; NO --reset yet; conflicting extra flags stripped; --dry-run preserved.
        val step1 = steps[0].commandArgs
        assertTrue("--chip-erase" in step1)
        assertFalse("--restore-unwritten" in step1)
        assertFalse("--reset" in step1)
        assertTrue("--binary-format" in step1 && step1[step1.indexOf("--binary-format") + 1] == "bin")
        assertTrue("--base-address" in step1 && step1[step1.indexOf("--base-address") + 1] == "0x0C000000")
        assertEquals(1, step1.count { it == "--binary-format" })
        assertEquals(1, step1.count { it == "--base-address" })
        assertTrue("--dry-run" in step1)
        assertFalse("--log-format" in step1)
        assertTrue("--chip-description-path" in step1)

        // Step 2 (HEX): MUST NOT pass --chip-erase or --base-address or --reset.
        val step2 = steps[1].commandArgs
        assertFalse("--chip-erase" in step2)
        assertTrue("--restore-unwritten" in step2)
        assertFalse("--reset" in step2)
        assertTrue("--binary-format" in step2 && step2[step2.indexOf("--binary-format") + 1] == "hex")
        assertFalse("--base-address" in step2)

        // Step 3 (final BIN with --skip): receives --reset and --skip, NO --chip-erase.
        val step3 = steps[2].commandArgs
        assertFalse("--chip-erase" in step3)
        assertTrue("--restore-unwritten" in step3)
        assertTrue("--reset" in step3)
        assertTrue("--skip" in step3 && step3[step3.indexOf("--skip") + 1] == "256")
        assertEquals("0x0C010000", step3[step3.indexOf("--base-address") + 1])

        // Verify CLI builder supports raw .bin + base address + skip and filters conflicting extraArgs.
        val verifyBin = ProbeRsHardwareOps.buildFlashVerifyArgs(
            chip = "THD89-E512",
            firmwarePath = appFile.absolutePath,
            chipDescriptionPath = "device/THD89-E512.yaml",
            extraArgs = "--binary-format elf --base-address 0x08000000 --chip-erase --dry-run",
            binaryFormat = FlashImageFormat.AUTO,
            baseAddress = 0x0C010000L,
            skipBytes = 256L
        )
        assertEquals("verify", verifyBin[0])
        assertEquals("bin", verifyBin[verifyBin.indexOf("--binary-format") + 1])
        assertEquals("0x0C010000", verifyBin[verifyBin.indexOf("--base-address") + 1])
        assertEquals("256", verifyBin[verifyBin.indexOf("--skip") + 1])
        assertEquals(1, verifyBin.count { it == "--binary-format" })
        assertFalse("--chip-erase" in verifyBin)
        assertTrue("--dry-run" in verifyBin)

        // Deferred probe selector injection adds --probe once without duplicating existing flags.
        val withoutProbe = listOf("download", "--chip", "STM32F439ZI", "app.bin")
        val injected = ProbeRsHardwareOps.withProbeSelector(withoutProbe, "0483:374b:1234")
        assertEquals(listOf("download", "--probe", "0483:374b:1234", "--chip", "STM32F439ZI", "app.bin"), injected)
        assertEquals(injected, ProbeRsHardwareOps.withProbeSelector(injected, "9999:0000"))
    }

    @Test
    fun starterTemplateRoundTripsCleanly() {
        val sample = ProbeRsFlashManifest.renderSampleManifest(
            chipName = "THD89-E512",
            primaryFlashStart = 0x0C000000L,
            primaryFlashSize = 0x80000L
        )
        val parsed = ProbeRsFlashManifest.parse(sample, manifestDir = temp.root)
        assertEquals(3, parsed.images.size)
        assertEquals(0x0C000000L, parsed.images[0].baseAddress)
        assertEquals(0x0C010000L, parsed.images[1].baseAddress)
        assertEquals(0x0C060000L, parsed.images[2].baseAddress)
        assertTrue(parsed.images[0].enabled)
        assertTrue(parsed.images[1].enabled)
        assertFalse(parsed.images[2].enabled)
    }

    @Test
    fun binaryFormatAddressRowFitsCleanlyAtDialogWidths() {
        SwingUtilities.invokeAndWait {
            val format = JComboBox(FlashImageFormat.entries.toTypedArray())
            val address = JTextField("0x08000000", 12)
            val skip = JTextField("0", 7)
            val row = ProbeRsHardwareDialogs.binaryFormatAddressRow(format, address, skip)
            for (width in listOf(row.minimumSize.width, 620)) {
                row.setSize(width, row.preferredSize.height)
                row.doLayout()
                assertTrue(format.x >= 0 && format.width > 0)
                assertTrue(address.x >= format.x + format.width)
                assertTrue(skip.x >= address.x + address.width)
                assertTrue(skip.x + skip.width <= width)
            }
        }
    }
}
