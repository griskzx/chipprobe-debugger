package com.probers.debug.ui

import com.intellij.testFramework.LightPlatformTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JTextField
import javax.swing.SwingUtilities

class ChipProbeSettingsLayoutTest : LightPlatformTestCase() {
    fun testEffectivePathUsesAvailableWidthWithoutExpandingSettings() {
        val panel = ChipProbeSettingsConfigurable(project).createComponent()
        val field = descendants(panel).filterIsInstance<JTextField>()
            .single { it.accessibleContext.accessibleName == "生效的 probe-rs 路径" }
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

    private fun descendants(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) {
            for (child in component.components) yieldAll(descendants(child))
        }
    }
}
