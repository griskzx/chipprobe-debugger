package com.probers.debug.run

import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.fields.ExpandableTextField
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.swing.JSpinner

class ProbeRsRunnerSyncAndAdvancedOptionsTest : BasePlatformTestCase() {
    private val factory get() = ProbeRsConfigurationFactory(ProbeRsConfigurationType())

    fun testParsesStringAndArrayRunnersAndIgnoresNonProbeRsRunners() {
        val dir = FileUtil.createTempDirectory("runner-parse", null, true)
        val yaml = File(dir, "targets/custom_mcu.yaml").apply {
            parentFile.mkdirs()
            writeText("name: CustomMcu\n")
        }
        File(dir, "Cargo.toml").writeText(
            """
            [package]
            name = "fw"
            version = "0.1.0"
            edition = "2021"
            """.trimIndent()
        )
        File(dir, "src").mkdirs()
        File(dir, "src/main.rs").writeText("#![no_std]\nfn main() {}\n")
        val cargoCfg = File(dir, ".cargo/config.toml").apply { parentFile.mkdirs() }
        cargoCfg.writeText(
            """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "probe-rs run --chip STM32G071GB --probe 1366:1020 --protocol jtag --speed 8000 --connect-under-reset --allow-erase-all --restore-unwritten --preverify --verify --no-catch-hardfault --catch-reset --chip-description-path targets/custom_mcu.yaml --disable-double-buffering --always-print-stacktrace --log-format '{L} {s}'"
            """.trimIndent()
        )

        val parsed = CargoEmbeddedDetector.detectProbeRsRunner(dir.toPath())
        assertNotNull(parsed)
        assertEquals("STM32G071GB", parsed!!.chip)
        assertEquals("1366:1020", parsed.probeSelector)
        assertEquals(WireProtocol.JTAG, parsed.wireProtocol)
        assertEquals(8000, parsed.speedKhz)
        assertEquals(true, parsed.connectUnderReset)
        assertEquals(true, parsed.allowEraseAll)
        assertEquals(FlashEraseMode.RESTORE_UNWRITTEN, parsed.flashEraseMode)
        assertEquals(true, parsed.preverifyBeforeFlashing)
        assertEquals(true, parsed.verifyAfterFlashing)
        assertEquals(false, parsed.catchHardfault)
        assertEquals(true, parsed.catchReset)
        assertEquals(yaml.canonicalPath, File(parsed.chipDescriptionPath!!).canonicalPath)
        assertTrue(parsed.extraArgs.contains("--disable-double-buffering"))
        assertTrue(parsed.extraArgs.contains("--always-print-stacktrace"))
        assertTrue(parsed.extraArgs.contains("--log-format"))
        assertTrue(parsed.extraArgs.contains("{L} {s}"))

        // Array runner form
        cargoCfg.writeText(
            """
            [build]
            target = "thumbv7em-none-eabihf"

            [target.thumbv7em-none-eabihf]
            runner = ["probe-rs", "run", "--chip=STM32F439ZI", "--chip-erase", "--skip-section", ".ext_assets"]
            """.trimIndent()
        )
        val arrayParsed = CargoEmbeddedDetector.detectProbeRsRunner(dir.toPath())
        assertNotNull(arrayParsed)
        assertEquals("STM32F439ZI", arrayParsed!!.chip)
        assertEquals(FlashEraseMode.FULL_CHIP_ERASE, arrayParsed.flashEraseMode)
        assertEquals("--skip-section .ext_assets", arrayParsed.extraArgs)

        // Non-probe-rs runner must return null
        cargoCfg.writeText(
            """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "elf2uf2-rs -d"
            """.trimIndent()
        )
        assertNull(CargoEmbeddedDetector.detectProbeRsRunner(dir.toPath()))
    }

    fun testThreeWaySyncUpdatesUnoverriddenFieldsAndPreservesManualOverrides() {
        val dir = FileUtil.createTempDirectory("runner-sync", null, true)
        File(dir, "Cargo.toml").writeText("[package]\nname = \"app\"\nversion = \"0.1.0\"\n")
        File(dir, "src").mkdirs()
        File(dir, "src/main.rs").writeText("#![no_std]\nfn main() {}\n")
        val cargoCfg = File(dir, ".cargo/config.toml").apply { parentFile.mkdirs() }
        cargoCfg.writeText(
            """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "probe-rs run --chip STM32G071GB --speed 8000 --preverify --disable-double-buffering"
            """.trimIndent()
        )

        val config = ProbeRsRunConfiguration(project, factory, "sync-test").apply {
            workingDirectory = dir.absolutePath
            cargoCommand = "build --package app --bin app"
        }
        val detected = CargoEmbeddedDetector.detectProjects(dir.toPath()).single()
        config.applyDetectedProject(detected, "app")
        assertEquals("STM32G071GB", config.chip)
        assertEquals(8000, config.speedKhz)
        assertTrue(config.preverifyBeforeFlashing)
        assertFalse(config.verifyAfterFlashing)
        assertEquals("--disable-double-buffering", config.probeRsExtraArgs)

        // User edits .cargo/config.toml without manually modifying GUI fields -> everything auto-syncs.
        // Note: preverify defaults to true so omitting `--preverify` keeps smart diff-flashing enabled.
        cargoCfg.writeText(
            """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "probe-rs run --chip STM32G071GB --speed 12000 --verify --always-print-stacktrace"
            """.trimIndent()
        )
        config.syncFromCargoRunner(force = false)
        assertEquals(12000, config.speedKhz)
        assertTrue(config.preverifyBeforeFlashing)
        assertTrue(config.verifyAfterFlashing)
        assertEquals("--always-print-stacktrace", config.probeRsExtraArgs)

        // User manually overrides speed and extraArgs in GUI.
        config.speedKhz = 2000
        config.probeRsExtraArgs = "--cycle-power"

        // Another edit to .cargo/config.toml changes speed, extraArgs, and adds --connect-under-reset.
        cargoCfg.writeText(
            """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "probe-rs run --chip STM32G071GB --speed 16000 --connect-under-reset --verify --log-format short"
            """.trimIndent()
        )
        config.syncFromCargoRunner(force = false)
        assertEquals(2000, config.speedKhz)
        assertEquals("--cycle-power", config.probeRsExtraArgs)
        assertTrue(config.connectUnderReset)

        // Forced resync resets even overridden fields back to config.toml.
        config.syncFromCargoRunner(force = true)
        assertEquals(16000, config.speedKhz)
        assertEquals("--log-format short", config.probeRsExtraArgs)
        assertTrue(config.connectUnderReset)
    }

    fun testSubcommandArgFilteringAndDapChipDescriptionPath() {
        val mixedExtra = "--disable-double-buffering --skip-section .assets --always-print-stacktrace --log-format \"{L} {s}\" -- my_board_test"
        val baseSettings = ProbeRsLaunchSettings(
            mode = DebugSessionMode.LAUNCH,
            flashingEnabled = true,
            chip = "STM32G071GB",
            programBinary = "/tmp/fw.elf",
            chipDescriptionPath = "/tmp/custom.yaml",
            probeRsExtraArgs = mixedExtra
        )

        val runArgs = ProbeRsRunConfiguration.buildRunExecutorCommandArgs(baseSettings)
        assertTrue(runArgs.contains("--chip-description-path"))
        assertTrue(runArgs.contains("/tmp/custom.yaml"))
        assertTrue(runArgs.contains("--no-catch-reset"))
        assertFalse(runArgs.contains("--catch-hardfault"))
        assertFalse(runArgs.contains("--no-catch-hardfault"))
        assertTrue(runArgs.contains("--disable-double-buffering"))
        assertTrue(runArgs.contains("--always-print-stacktrace"))
        assertTrue(runArgs.indexOf("--disable-double-buffering") < runArgs.indexOf("/tmp/fw.elf"))
        assertEquals("my_board_test", runArgs.last())
        assertTrue(runArgs.indexOf("/tmp/fw.elf") < runArgs.indexOf("my_board_test"))

        val catchEnabledArgs = ProbeRsRunConfiguration.buildRunExecutorCommandArgs(
            baseSettings.copy(catchReset = true, catchHardfault = false)
        )
        assertFalse(catchEnabledArgs.contains("--no-catch-reset"))
        assertTrue(catchEnabledArgs.contains("--no-catch-hardfault"))

        val attachArgs = ProbeRsRunConfiguration.buildRunExecutorCommandArgs(baseSettings.copy(mode = DebugSessionMode.ATTACH))
        assertEquals("attach", attachArgs[1])
        assertTrue(attachArgs.contains("--no-catch-reset"))
        assertTrue(attachArgs.contains("--chip-description-path"))
        assertTrue(attachArgs.contains("--always-print-stacktrace"))
        assertTrue(attachArgs.contains("--log-format"))
        assertFalse(attachArgs.contains("--disable-double-buffering"))
        assertFalse(attachArgs.contains("--skip-section"))
        assertFalse(attachArgs.contains("my_board_test"))

        val downloadArgs = ProbeRsHardwareOps.buildFlashDownloadArgs(
            chip = "STM32G071GB",
            elfPath = "/tmp/fw.elf",
            chipDescriptionPath = "/tmp/custom.yaml",
            extraArgs = mixedExtra
        )
        assertEquals("download", downloadArgs[0])
        assertTrue(downloadArgs.contains("--chip-description-path"))
        assertTrue(downloadArgs.contains("--disable-double-buffering"))
        assertTrue(downloadArgs.contains("--skip-section"))
        assertFalse(downloadArgs.contains("--always-print-stacktrace"))
        assertFalse(downloadArgs.contains("--log-format"))

        val verifyArgs = ProbeRsHardwareOps.buildFlashVerifyArgs(
            chip = "STM32G071GB",
            firmwarePath = "/tmp/fw.elf",
            chipDescriptionPath = "/tmp/custom.yaml",
            extraArgs = mixedExtra
        )
        assertEquals("verify", verifyArgs[0])
        assertTrue(verifyArgs.contains("--chip-description-path"))
        assertTrue(verifyArgs.contains("--skip-section"))
        assertFalse(verifyArgs.contains("--disable-double-buffering"))
        assertFalse(verifyArgs.contains("--always-print-stacktrace"))
        assertFalse(verifyArgs.contains("--log-format"))
        assertEquals("/tmp/fw.elf", verifyArgs.last())

        val dapClient = ProbeRsDapClient.overStreams(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream())
        val payload = dapClient.buildLaunchPayload(baseSettings)
        assertTrue(payload.has("chipDescriptionPath"))
        assertTrue(payload.get("chipDescriptionPath").asString.endsWith("custom.yaml"))
        assertFalse(payload.toString().contains("disable-double-buffering"))
    }

    fun testCustomChipYamlAllowsUnlistedChipAndRejectsMissingFile() {
        val dir = FileUtil.createTempDirectory("custom-yaml", null, true)
        val windows = File.separatorChar == '\\'
        val exe = dir.resolve(if (windows) "probe-test.cmd" else "probe-test")
        val lines = listOf("Available chips:", "STM32F4", "    Variants:", "        STM32F439ZI")
        exe.writeText(if (windows) "@echo off\r\n" + lines.joinToString("\r\n") { "echo($it" }
            else "#!/bin/sh\nprintf '%s\\n' " + lines.joinToString(" ") { "'$it'" } + "\n")
        exe.setExecutable(true)
        assertEquals(1, ProbeRsCliService.listChips(exe.absolutePath).size)

        val yaml = File(dir, "custom_gd32.yaml").apply { writeText("name: GD32Custom\n") }
        val config = ProbeRsRunConfiguration(project, factory, "custom-chip").apply {
            workingDirectory = dir.absolutePath
            probeRsExecutable = exe.absolutePath
            programBinary = "fw.elf"
            chip = "GD32F303RCT6_CUSTOM"
            chipDescriptionPath = "custom_gd32.yaml"
        }
        config.checkConfiguration()
        assertEquals("GD32F303RCT6_CUSTOM", config.chip)

        config.chipDescriptionPath = "missing_target.yaml"
        assertInstanceOf(runCatching { config.checkConfiguration() }.exceptionOrNull(), RuntimeConfigurationError::class.java)
    }

    fun testSettingsEditorSyncsBidirectionallyBetweenGuiAndArgsBoxWithoutMutatingConfigToml() {
        val dir = FileUtil.createTempDirectory("editor-runner-sync", null, true)
        File(dir, "Cargo.toml").writeText("[package]\nname = \"fw\"\nversion = \"0.1.0\"\n")
        File(dir, "src").mkdirs()
        File(dir, "src/main.rs").writeText("#![no_std]\nfn main() {}\n")
        val cargoCfg = File(dir, ".cargo/config.toml").apply { parentFile.mkdirs() }
        val initialToml = """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "probe-rs run --chip STM32G071GB --speed 6000 --no-catch-reset --disable-double-buffering"
            """.trimIndent()
        cargoCfg.writeText(initialToml)

        val config = ProbeRsRunConfiguration(project, factory, "editor-sync").apply {
            workingDirectory = dir.absolutePath
            cargoCommand = "build --package fw --bin fw"
        }
        val editor = ProbeRsSettingsEditor(project)
        Disposer.register(testRootDisposable, editor)
        val tree = UIUtil.uiTraverser(editor.component)
        editor.resetFrom(config)

        val argsField = tree.filter(ExpandableTextField::class.java).toList().single { it.name == "chipprobe.probers.args" }
        val chipField = tree.filter(com.probers.debug.ui.ChipSearchField::class.java).toList().single()
        val speedSpinner = tree.filter(JSpinner::class.java).toList().first { it.value == 6000 }
        val checkboxes = tree.filter(javax.swing.JCheckBox::class.java).toList()
        val catchResetCheck = checkboxes.single { it.text == com.probers.debug.i18n.ChipProbeBundle.message("cmd.reset.catch") }
        val connectResetCheck = checkboxes.single { it.text == com.probers.debug.i18n.ChipProbeBundle.message("cmd.reset.connect") }
        val verifyCheck = checkboxes.single { it.text == com.probers.debug.i18n.ChipProbeBundle.message("cmd.flash.verify") }

        assertTrue(argsField.parent.parent.isVisible)
        assertTrue(argsField.text.contains("--chip STM32G071GB"))
        assertTrue(argsField.text.contains("--speed 6000"))
        assertTrue(argsField.text.contains("--preverify"))
        assertTrue(argsField.text.contains("--no-catch-reset"))
        assertTrue(argsField.text.contains("--disable-double-buffering"))
        assertFalse(catchResetCheck.isSelected)

        // 1. GUI -> Arguments box: toggling checkboxes and chip updates arguments live while keeping unmapped flags.
        catchResetCheck.doClick()
        assertTrue(catchResetCheck.isSelected)
        assertFalse(argsField.text.contains("--no-catch-reset"))
        assertTrue(argsField.text.contains("--disable-double-buffering"))

        verifyCheck.doClick()
        assertTrue(argsField.text.contains("--verify"))

        chipField.setChip("STM32F439ZI")
        assertTrue(argsField.text.contains("--chip STM32F439ZI"))
        assertTrue(argsField.text.contains("--disable-double-buffering"))

        // 2. Arguments box -> GUI: editing flags directly (even with pasted `probe-rs run` prefix & unmapped flags)
        //    updates matching GUI controls and silently preserves unmapped CLI flags.
        argsField.text = "probe-rs run --chip STM32G070CB --speed 12000 --connect-under-reset --verify --no-catch-reset --always-print-stacktrace"
        assertEquals("STM32G070CB", chipField.text)
        assertEquals(12000, speedSpinner.value)
        assertTrue(connectResetCheck.isSelected)
        assertTrue(verifyCheck.isSelected)
        assertFalse(catchResetCheck.isSelected)

        editor.applyTo(config)
        assertEquals("STM32G070CB", config.chip)
        assertEquals(12000, config.speedKhz)
        assertTrue(config.connectUnderReset)
        assertTrue(config.verifyAfterFlashing)
        assertFalse(config.catchReset)
        assertEquals("--always-print-stacktrace", config.probeRsExtraArgs)

        // 3. Strictly one-way: IDE edits must never modify `.cargo/config.toml` on disk.
        assertEquals(initialToml, cargoCfg.readText())

        // 4. Editing `.cargo/config.toml` syncs unoverridden fields one-way into the plugin on next reset.
        val untouched = ProbeRsRunConfiguration(project, factory, "untouched-sync").apply {
            workingDirectory = dir.absolutePath
            cargoCommand = "build --package fw --bin fw"
        }
        editor.resetFrom(untouched)
        assertTrue(argsField.text.contains("--speed 6000"))
        assertTrue(argsField.text.contains("--disable-double-buffering"))

        cargoCfg.writeText(
            """
            [build]
            target = "thumbv6m-none-eabi"

            [target.thumbv6m-none-eabi]
            runner = "probe-rs run --chip STM32G071GB --speed 9000 --always-print-stacktrace"
            """.trimIndent()
        )
        editor.resetFrom(untouched)
        assertEquals(9000, speedSpinner.value)
        assertTrue(argsField.text.contains("--speed 9000"))
        assertTrue(argsField.text.contains("--always-print-stacktrace"))
        assertFalse(argsField.text.contains("--disable-double-buffering"))
    }
}
