package com.probers.debug.run

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.fields.ExpandableTextField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JButton

class ProbeRsSettingsLayoutTest {
    @Test
    fun longCommandFitsNextToTheProfileOnOneRow() {
        val command = ExpandableTextField().apply { columns = 20 }
        val profile = JBLabel("dev")
        val fields = cargoBuildFields(command, profile)
        val preferredWidth = fields.preferredSize.width
        command.text = "cargo build --bin app --features " + "feature,".repeat(48)
        assertEquals(preferredWidth, fields.preferredSize.width)
        for (width in listOf(420, 600)) {
            fields.setSize(width, fields.preferredSize.height)
            fields.doLayout()
            assertTrue(command.width > 250)
            assertEquals(command.y, profile.y)
            assertTrue(profile.x >= command.x + command.width)
            assertTrue(profile.x + profile.width <= width)
        }
    }

    @Test
    fun probeRowKeepsActionButtonsVisibleOnNarrowDialogs() {
        val combo = ComboBox(arrayOf("Follow project default  STLink V2-1  [0483:374b:066DFF485756785187072928]")).apply {
            prototypeDisplayValue = "0483:374b:066DFF4857567851"
        }
        val manual = JButton("Custom…")
        val setDefault = JButton("Set Default")
        val refresh = JButton("R")
        val row = probeSelectionRow(combo, manual, setDefault, refresh)
        for (width in listOf(420, 560)) {
            row.setSize(width, row.preferredSize.height)
            row.doLayout()
            val actions = row.getComponent(1)
            actions.doLayout()
            assertTrue(combo.width >= 150)
            assertTrue(actions.x >= combo.x + combo.width)
            assertTrue(actions.x + actions.width <= width)
            assertTrue(refresh.x + refresh.width <= actions.width)
        }
    }
}
