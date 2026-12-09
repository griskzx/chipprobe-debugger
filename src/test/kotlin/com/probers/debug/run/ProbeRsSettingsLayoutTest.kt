package com.probers.debug.run

import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.fields.ExpandableTextField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
