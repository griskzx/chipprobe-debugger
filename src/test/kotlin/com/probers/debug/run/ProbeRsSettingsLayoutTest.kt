package com.probers.debug.run

import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JLabel
import javax.swing.JTextField

class ProbeRsSettingsLayoutTest {
    @Test
    fun extraArgumentsHaveTheirOwnExpandableRow() {
        val bin = JTextField(12)
        val target = JTextField("thumbv7em-none-eabihf", 18)
        val extra = JTextField("--features standalone", 14)
        val profile = JLabel("Profile: dev")
        val fields = cargoBuildFields(bin, target, extra, profile)
        for (width in listOf(420, 600)) {
            fields.setSize(width, fields.preferredSize.height)
            fields.doLayout()
            assertTrue(extra.y >= bin.y + bin.height)
            assertTrue(target.x >= bin.x + bin.width)
            assertTrue(extra.width > extra.getFontMetrics(extra.font).stringWidth(extra.text))
            assertTrue(profile.x + profile.width <= width)
        }
    }
}
