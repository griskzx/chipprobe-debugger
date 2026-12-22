package com.probers.debug.run

import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configuration.EnvironmentVariablesTextFieldWithBrowseButton
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.TransactionGuard
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.components.fields.ExpandableTextField
import com.intellij.ui.components.JBTextField
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.i18n.ChipProbeLanguage
import com.probers.debug.i18n.ChipProbeLanguageSettings
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.WireProtocol
import com.probers.debug.ui.ChipSearchField
import com.probers.debug.ui.ProbeRsEraseAndDumpDialog
import org.jdom.Element
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JLabel
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JTextField

class ProbeRsCargoPreviewTest : BasePlatformTestCase() {
    private val factory get() = ProbeRsConfigurationFactory(ProbeRsConfigurationType())

    fun testNoFlashSkipsAutomaticCargoButKeepsExplicitFirmwarePreparation() {
        val skip = ProbeRsCargoBuildBeforeRunTaskProvider::skipCargoForLaunch
        assertTrue(skip(DebugSessionMode.LAUNCH, true, true, false))
        assertTrue(skip(DebugSessionMode.ATTACH, true, false, false))
        assertTrue(skip(DebugSessionMode.LAUNCH, false, false, false))
        assertFalse(skip(DebugSessionMode.LAUNCH, true, false, false))
        assertFalse(skip(DebugSessionMode.ATTACH, false, true, true))
    }

    fun testAttachModeDisablesFlashAndRestoresSavedSelectionOnReturningToLaunch() {
        val config = ProbeRsRunConfiguration(project, factory, "attach").apply {
            sessionMode = DebugSessionMode.ATTACH
            flashingEnabled = true
        }
        val editor = ProbeRsSettingsEditor(project)
        Disposer.register(testRootDisposable, editor)
        val tree = UIUtil.uiTraverser(editor.component)
        editor.resetFrom(config)
        val reflash = tree.filter(JCheckBox::class.java).toList().single { it.text == message("cmd.flash.enable") }
        val combos = tree.filter(JComboBox::class.java).toList()
        val mode = combos.single { it.getItemAt(0) is DebugSessionMode }
        val erase = combos.single { it.getItemAt(0) is FlashEraseMode }
        assertFalse(reflash.isEnabled)
        assertFalse(erase.isEnabled)
        mode.selectedItem = DebugSessionMode.LAUNCH
        assertTrue(reflash.isEnabled)
        assertTrue(reflash.isSelected)
        assertTrue(erase.isEnabled)
        reflash.doClick()
        assertFalse(erase.isEnabled)
    }

    fun testEnvironmentPlaceholderUsesPluginLanguageAfterEnvFileChooserInstallation() {
        val languages = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
        val original = languages.language
        val config = ProbeRsRunConfiguration(project, factory, "environment")
        try {
            for ((language, expected) in mapOf(ChipProbeLanguage.ENGLISH to "Environment variables or .env files",
                ChipProbeLanguage.SIMPLIFIED_CHINESE to "环境变量或 .env 文件")) {
                languages.select(language)
                val editor = ProbeRsSettingsEditor(project)
                Disposer.register(testRootDisposable, editor)
                val browse = UIUtil.uiTraverser(editor.component)
                    .filter(EnvironmentVariablesTextFieldWithBrowseButton::class.java).toList().single()
                editor.resetCargoFieldsFrom(config)
                assertEquals(expected, (browse.textField as JBTextField).emptyText.text)
            }
        } finally {
            languages.select(original)
        }
    }

    fun testEditorMigratesLegacyConfigurationAndKeepsExplicitProfile() {
        val config = ProbeRsRunConfiguration(project, factory, "board")
        val old = Element("configuration")
        for ((name, value) in mapOf("cargoBinaryName" to "board", "cargoTargetTriple" to "thumbv6m-none-eabi",
            "cargoExtraArgs" to "--features trace", "chip" to "STM32F439ZI", "cargoProfile" to "small")) {
            old.addContent(Element("option").setAttribute("name", name).setAttribute("value", value))
        }
        config.readExternal(old)
        assertEquals(listOf("build", "--bin", "board", "--target", "thumbv6m-none-eabi", "--features", "trace"),
            ParametersListUtil.parse(config.cargoCommand))
        val editor = ProbeRsSettingsEditor(project)
        Disposer.register(testRootDisposable, editor)
        val tree = UIUtil.uiTraverser(editor.component)
        editor.resetCargoFieldsFrom(config)
        val field = tree.filter(ExpandableTextField::class.java).toList().single { it.name == "chipprobe.cargo.command" }
        assertEquals(config.cargoCommand, field.text)
        field.text = "cargo build -p alternate --bin next --features \"trace logs\" --profile production"
        assertTrue(tree.filter(JLabel::class.java).any { it.text.orEmpty().contains("production") })
        editor.applyTo(config)
        assertEquals("next", config.cargoBinaryName)
        val saved = Element("configuration")
        config.writeExternal(saved)
        val copy = ProbeRsRunConfiguration(project, factory, "copy").apply { readExternal(saved) }
        assertEquals(config.cargoCommand, copy.cargoCommand)
        assertEquals(listOf("-p", "alternate", "--bin", "next", "--features", "trace logs", "--profile", "production"),
            FirmwareCargoCommand.arguments(copy.cargoCommand))
        copy.programBinary = "custom.elf"
        copy.cargoCommand = ""
        assertEquals("", copy.cargoBinaryName)
        assertEquals("", copy.cargoExtraArgs)
    }

    fun testInlineChipFilteringAndCatalogRefreshPreserveEditing() {
        val field = ChipSearchField()
        val stm = ProbeChipTarget("STM32G071GB", "STM32G0")
        val nrf = ProbeChipTarget("nRF52840_xxAA", "Nordic")
        val all = listOf(stm, nrf)
        field.setCatalog(all)
        assertEquals(all, field.matches())
        field.replaceSelection("g01")
        field.caretPosition = 2
        field.setCatalog(all.reversed())
        assertEquals(2, field.caretPosition)
        assertNull(field.selectedText)
        field.replaceSelection("7")
        assertEquals("g071", field.text)
        assertEquals(listOf(stm), field.matches())
        field.selectAll()
        field.replaceSelection("nord")
        assertEquals(listOf(nrf), field.matches())
        field.choose(field.matches().single())
        assertEquals(nrf.name, field.text)
        assertNull(field.selectedText)
        field.replaceSelection("x")
        assertTrue(field.matches().isEmpty())
        field.text = ""
        assertEquals(all.reversed(), field.matches())
    }

    fun testApplyAndResetDoNotSelectOrRewindEditableFields() {
        val config = ProbeRsRunConfiguration(project, factory, "editing").apply {
            cargoCommand = "build --bin fw"
            programBinary = "fw.elf"
            svdFilePath = "fw.svd"
        }
        val editor = ProbeRsSettingsEditor(project)
        Disposer.register(testRootDisposable, editor)
        val fields = UIUtil.uiTraverser(editor.component).filter(JTextField::class.java).toList()
        editor.resetFrom(config)
        editor.applyTo(config)
        for (initial in listOf(config.cargoCommand, config.programBinary, config.svdFilePath)) {
            val field = fields.single { it.text == initial }
            val pos = initial.indexOf("fw")
            field.caretPosition = pos
            for (c in "adb") {
                field.replaceSelection(c.toString())
                editor.applyTo(config)
                editor.resetFrom(config)
                assertNull(field.selectedText)
            }
            assertEquals(initial.replace("fw", "adbfw"), field.text)
            assertEquals(pos + 3, field.caretPosition)
        }
    }

    fun testCatalogChecksExactChipAndRejectsUnlistedChipInRunConfiguration() {
        val binDir = FileUtil.createTempDirectory("catalog", null, true)
        val windows = File.separatorChar == '\\'
        val exe = binDir.resolve(if (windows) "probe-test.cmd" else "probe-test")
        val lines = listOf("Available chips:", "STM32F4", "    Variants:", "        STM32F439ZI")
        exe.writeText(if (windows) "@echo off\r\n" + lines.joinToString("\r\n") { "echo($it" }
            else "#!/bin/sh\nprintf '%s\\n' " + lines.joinToString(" ") { "'$it'" } + "\n")
        exe.setExecutable(true)
        val catalog = ProbeRsCliService.listChips(exe.absolutePath)
        assertEquals(listOf(ProbeChipTarget("STM32F439ZI", "STM32F4")), catalog)
        val config = ProbeRsRunConfiguration(project, factory, "chip").apply {
            programBinary = "test.elf"
            workingDirectory = binDir.absolutePath
            probeRsExecutable = exe.absolutePath
            chip = "stm32f439zi"
        }
        config.checkConfiguration()
        assertEquals("STM32F439ZI", config.chip)
        for (bad in listOf("STM32F4", "STM32F439", "unknown")) {
            config.chip = bad
            assertInstanceOf(runCatching { config.checkConfiguration() }.exceptionOrNull(), RuntimeConfigurationError::class.java)
        }

        val editor = ProbeRsSettingsEditor(project)
        Disposer.register(testRootDisposable, editor)
        val tree = UIUtil.uiTraverser(editor.component)
        editor.resetFrom(config)
        val input = tree.filter(JTextField::class.java).toList().single { it.text == "unknown" }
        PlatformTestUtil.waitWithEventsDispatching("invalid chip is not indicated", {
            tree.filter(JLabel::class.java).any { it.isVisible && it.text.orEmpty().contains("unknown") }
        }, 10)
        assertInstanceOf(runCatching { editor.applyTo(config) }.exceptionOrNull(), ConfigurationException::class.java)
        input.text = "stm32f439zi"
        editor.applyTo(config)
        assertEquals("STM32F439ZI", config.chip)

        val dialog = ProbeRsEraseAndDumpDialog(project, "invalid-target", null, WireProtocol.SWD, 4000, false,
            exe.absolutePath, emptyMap(), true, binDir)
        try {
            val validate = dialog.javaClass.getDeclaredMethod("doValidate").apply { isAccessible = true }
            PlatformTestUtil.waitWithEventsDispatching("unknown chip accepted in erase/readback dialog", {
                (validate.invoke(dialog) as? ValidationInfo)?.message?.contains("invalid-target") == true
            }, 10)
            dialog.javaClass.getDeclaredMethod("doOKAction").apply { isAccessible = true }.invoke(dialog)
            assertNull(dialog.selectedActionResult)
        } finally {
            Disposer.dispose(dialog.disposable)
        }

        config.probeRsExecutable = binDir.resolve("uninstalled-probe").absolutePath
        config.chip = "not-in-other-catalog"
        config.checkConfiguration()
        assertNull(ProbeRsCliService.cachedChips(config.probeRsExecutable))
        config.probeRsExecutable = exe.absolutePath
        assertInstanceOf(runCatching { config.checkConfiguration() }.exceptionOrNull(), RuntimeConfigurationError::class.java)
    }

    fun testInjectedOutputFormatAndExplicitProfileDriveTheActualProcessArguments() {
        val workDir = FileUtil.createTempDirectory("cargo-command", null, true)
        val cmd = "cargo build --package fw --bin main --target thumbv7em-none-eabi --release " +
            "--message-format short --message-format=human --features log --no-default-features"
        val arguments = ProbeRsCargoBuildRunner.buildCargoCommandArgs(workDir, "cargo", "", "", false,
            ParametersListUtil.join(FirmwareCargoCommand.arguments(cmd)), true, "small")
        assertEquals(listOf("cargo", "build", "--message-format=json-diagnostic-rendered-ansi", "--package", "fw",
            "--bin", "main", "--target", "thumbv7em-none-eabi", "--release", "--features", "log",
            "--no-default-features"), arguments)
        val config = ProbeRsRunConfiguration(project, factory, "invalid").apply { chip = "STM32F439ZI" }
        config.getOptions().cargoCommand = "cargo clean"
        assertInstanceOf(runCatching { config.checkConfiguration() }.exceptionOrNull(), RuntimeConfigurationError::class.java)
    }

    fun testCargoRunCommandProducesSpecificGuidanceAndDiscoveredUsesPackageFlag() {
        assertEquals(
            "build --package fw-app --bin fw-app --target thumbv7em-none-eabihf --features defmt-log",
            FirmwareCargoCommand.discovered("fw-app", "fw-app", "thumbv7em-none-eabihf", listOf("defmt-log"))
        )
        for (bad in listOf("run --package fw-app --bin fw-app", "cargo run --package fw-app --bin fw-app")) {
            val err = runCatching { FirmwareCargoCommand.arguments(bad) }.exceptionOrNull()
            assertInstanceOf(err, IllegalArgumentException::class.java)
            assertEquals(message("cargo.command.run.invalid"), err!!.message)
        }
        val config = ProbeRsRunConfiguration(project, factory, "run-prefix").apply {
            chip = "STM32F439ZI"
            probeRsExecutable = "nonexistent-probe-rs-for-unit-test"
        }
        config.getOptions().cargoCommand = "run --package fw-app --bin fw-app"
        val checkErr = runCatching { config.checkConfiguration() }.exceptionOrNull()
        assertInstanceOf(checkErr, RuntimeConfigurationError::class.java)
        assertEquals(message("cargo.command.run.invalid"), checkErr!!.message)

        val editor = ProbeRsSettingsEditor(project)
        Disposer.register(testRootDisposable, editor)
        val tree = UIUtil.uiTraverser(editor.component)
        editor.resetFrom(config)
        val field = tree.filter(ExpandableTextField::class.java).toList().single { it.name == "chipprobe.cargo.command" }
        assertEquals(message("cargo.command.tip"), field.toolTipText)
        assertTrue(tree.filter(JLabel::class.java).any { it.text == message("cargo.command.label") })
        val applyErr = runCatching { editor.applyTo(config) }.exceptionOrNull()
        assertInstanceOf(applyErr, ConfigurationException::class.java)
        assertEquals(message("cargo.command.run.invalid"), applyErr!!.message)
    }

    fun testWriteSafeModalityFallsBackFromAnyAndSavesDocumentsFromBackgroundThread() {
        verifyWriteSafeModalityAndBackgroundSave()
    }

    private fun verifyWriteSafeModalityAndBackgroundSave() {
        assertEquals(ModalityState.nonModal(), ProbeRsCargoBuildRunner.writeSafeModality(ModalityState.any()))
        assertEquals(ModalityState.nonModal(), ProbeRsCargoBuildRunner.writeSafeModality(ModalityState.nonModal()))
        assertSame(ModalityState.any(), ProbeRsCargoBuildRunner.writeSafeModality(ModalityState.any()) { true })

        val finished = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                ApplicationManager.getApplication().invokeAndWait({
                    assertTrue(TransactionGuard.getInstance().isWritingAllowed())
                    FileDocumentManager.getInstance().saveAllDocuments()
                }, ProbeRsCargoBuildRunner.writeSafeModality(ModalityState.any()))
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                finished.set(true)
            }
        }
        PlatformTestUtil.waitWithEventsDispatching("background saveAllDocuments did not finish", { finished.get() }, 10)
        failure.get()?.let { throw it }
    }
}
