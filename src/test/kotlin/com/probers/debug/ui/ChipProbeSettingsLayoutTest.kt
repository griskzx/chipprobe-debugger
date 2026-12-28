package com.probers.debug.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.i18n.ChipProbeLanguage
import com.probers.debug.i18n.ChipProbeLanguageSettings
import com.probers.debug.run.ProbeRsSettingsEditor
import com.probers.debug.xdebug.ChipProbeSteppingSettings
import java.awt.Component
import java.awt.Container
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities

class ChipProbeSettingsLayoutTest : BasePlatformTestCase() {
    fun testEffectivePathUsesAvailableWidthWithoutExpandingSettings() {
        val settings = ChipProbeSettingsConfigurable(project)
        Disposer.register(testRootDisposable) { settings.disposeUIResources() }
        val panel = settings.createComponent()
        val field = descendants(panel).filterIsInstance<JTextField>()
            .single { it.accessibleContext.accessibleName == message("settings.exe.accessible") }
        val preferredWidth = panel.preferredSize.width
        field.text = "C:/" + "long-directory/".repeat(24) + "probe-rs.exe"
        assertEquals(preferredWidth, panel.preferredSize.width)

        for (width in listOf(560, 780)) {
            panel.setSize(width, panel.preferredSize.height)
            descendants(panel).filterIsInstance<Container>().forEach { it.doLayout() }
            val rightEdge = SwingUtilities.convertPoint(field, field.width, 0, panel).x
            assertTrue("Path field right edge $rightEdge for width $width", rightEdge in (width - 24)..width)
        }
    }

    fun testLanguageIsAppliedAcrossProjectsAndRelabelsTheOpenSettingsPage() {
        val languages = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
        val initial = languages.language
        val settings = ChipProbeSettingsConfigurable(project)
        try {
            languages.select(ChipProbeLanguage.ENGLISH)
            val panel = settings.createComponent()
            val combo = descendants(panel).filterIsInstance<JComboBox<*>>().single { it.selectedItem is ChipProbeLanguage }
            val labels = descendants(panel).filterIsInstance<JLabel>().toList()
            assertTrue(labels.any { it.text == "Interface language:" })
            combo.selectedItem = ChipProbeLanguage.SIMPLIFIED_CHINESE
            assertTrue(settings.isModified)
            settings.apply()
            assertEquals(ChipProbeLanguage.SIMPLIFIED_CHINESE, languages.language)
            assertTrue(labels.any { it.text == "界面语言：" })
            assertFalse(labels.any { it.text == "Interface language:" })
            assertFalse(settings.isModified)

            combo.selectedItem = ChipProbeLanguage.ENGLISH
            settings.reset()
            assertEquals(ChipProbeLanguage.SIMPLIFIED_CHINESE, combo.selectedItem)
        } finally {
            settings.disposeUIResources()
            languages.select(initial)
        }
    }

    fun testStepIntoLibrariesOptionDefaultsUncheckedAndSyncsWithSteppingSettings() {
        val languages = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
        val stepping = ChipProbeSteppingSettings.get()
        val initialLang = languages.language
        val initialSkip = stepping.skipLibraryFrames
        val settings = ChipProbeSettingsConfigurable(project)
        try {
            stepping.skipLibraryFrames = true
            languages.select(ChipProbeLanguage.ENGLISH)
            val panel = settings.createComponent()
            val check = descendants(panel).filterIsInstance<JCheckBox>()
                .single { it.text == message("tier3.step.filter") }
            val help = descendants(panel).filterIsInstance<JTextArea>()
                .single { it.text == message("tier3.step.filter.help") }
            assertFalse("Stepping into libraries must default to unchecked (Just My Code)", check.isSelected)
            assertFalse(settings.isModified)

            check.isSelected = true
            assertTrue(settings.isModified)
            settings.apply()
            assertFalse(stepping.skipLibraryFrames)
            assertTrue(stepping.stepIntoLibraries)
            assertFalse(settings.isModified)

            languages.select(ChipProbeLanguage.SIMPLIFIED_CHINESE)
            assertEquals(message("tier3.step.filter"), check.text)
            assertEquals(message("tier3.step.filter.help"), help.text)

            check.isSelected = false
            settings.reset()
            assertTrue(check.isSelected)
        } finally {
            settings.disposeUIResources()
            stepping.skipLibraryFrames = initialSkip
            languages.select(initialLang)
        }
    }

    fun testRunConfigurationEditorFitsAndAlignsInBothLanguages() {
        val languages = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
        val initial = languages.language
        try {
            val expectedByLang = listOf(
                ChipProbeLanguage.ENGLISH to "Halt at reset vector",
                ChipProbeLanguage.SIMPLIFIED_CHINESE to "复位后停在启动向量"
            )
            for ((lang, haltLabel) in expectedByLang) {
                languages.select(lang)
                val editor = ProbeRsSettingsEditor(project)
                try {
                    val panel = editor.component
                    val dialogWidth = 760
                    panel.setSize(dialogWidth, panel.preferredSize.height)
                    descendants(panel).filterIsInstance<Container>().forEach { it.doLayout() }

                    val checks = descendants(panel).filterIsInstance<JCheckBox>().toList()
                    val haltCheck = checks.single { it.text == haltLabel }
                    assertFalse("Reset-halt checkbox must have explanatory tooltip ($lang)", haltCheck.toolTipText.isNullOrBlank())

                    if (lang == ChipProbeLanguage.ENGLISH) {
                        val labels = descendants(panel).filterIsInstance<JLabel>().mapNotNull { it.text }.toSet()
                        assertTrue("Session & wire label must keep literal '&'", "Session & wire" in labels)
                        assertTrue("Reset & exceptions label must keep literal '&'", "Reset & exceptions" in labels)
                    }

                    val faultCheck = checks.single { it.text == message("cmd.reset.hardfault") }
                    val rttCheck = checks.single { it.text == message("cmd.rtt.enable") }
                    val flashCheck = checks.single { it.text == message("cmd.flash.enable") }
                    val preverifyCheck = checks.single { it.text == message("cmd.flash.preverify") }

                    val haltX = SwingUtilities.convertPoint(haltCheck, 0, 0, panel).x
                    assertEquals("Catch hardfault aligns flush with halt checkbox ($lang)",
                        haltX, SwingUtilities.convertPoint(faultCheck, 0, 0, panel).x)
                    assertEquals("Flash checkbox aligns flush with reset checkbox ($lang)",
                        haltX, SwingUtilities.convertPoint(flashCheck, 0, 0, panel).x)
                    assertEquals("Preverify checkbox aligns flush with flash checkbox ($lang)",
                        haltX, SwingUtilities.convertPoint(preverifyCheck, 0, 0, panel).x)
                    assertEquals("RTT checkbox aligns flush with flash checkbox ($lang)",
                        haltX, SwingUtilities.convertPoint(rttCheck, 0, 0, panel).x)

                    val rightMostCheck = checks.maxOf { SwingUtilities.convertPoint(it, it.width, 0, panel).x }
                    assertTrue("All checkboxes fit inside ${dialogWidth}px ($lang): rightMost=$rightMostCheck",
                        rightMostCheck <= dialogWidth)
                } finally {
                    Disposer.dispose(editor)
                }
            }
        } finally {
            languages.select(initial)
        }
    }

    private fun descendants(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) {
            for (child in component.components) yieldAll(descendants(child))
        }
    }
}
