package com.probers.debug.ui

import com.probers.debug.cli.ProbeRsHardwareOps.ReadbackDumpFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.SwingUtilities

class FlashReadbackLayoutTest {
    @Test
    fun formatIsSelectableOnItsOwnRowAtMinimumAndNormalWidths() {
        SwingUtilities.invokeAndWait {
            val start = JTextField(14)
            val length = JTextField(14)
            val format = JComboBox(ReadbackDumpFormat.entries.toTypedArray())
            val path = JTextField(20)
            val fields = ProbeRsHardwareDialogs.readbackFields(start, length, format, path)
            for (width in listOf(fields.minimumSize.width, 590)) {
                fields.setSize(width, fields.preferredSize.height)
                fields.doLayout()
                assertTrue(start.y + start.height <= length.y)
                assertTrue(length.y + length.height <= format.y)
                assertTrue(format.y + format.height <= path.y)
                assertTrue(format.width >= format.minimumSize.width)
                assertTrue(format.x >= 0 && format.x + format.width <= width)
                format.selectedItem = ReadbackDumpFormat.INTEL_HEX
                assertEquals(ReadbackDumpFormat.INTEL_HEX, format.selectedItem)
            }
        }
    }
}
