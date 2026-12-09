package com.probers.debug.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.i18n.ChipProbeLanguage
import com.probers.debug.i18n.ChipProbeLanguageSettings
import java.awt.Component
import java.awt.Container
import javax.swing.JTextField
import javax.swing.JComboBox
import javax.swing.JLabel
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

    private fun descendants(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) {
            for (child in component.components) yieldAll(descendants(child))
        }
    }
}
