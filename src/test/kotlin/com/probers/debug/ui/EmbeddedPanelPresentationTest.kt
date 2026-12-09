package com.probers.debug.ui

import com.probers.debug.i18n.ChipProbeBundle.message
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Font
import java.io.File
import javax.swing.JTable
import javax.swing.SwingUtilities

class EmbeddedPanelPresentationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rttUsesExactAbsoluteOrWorkspaceRelativeSource() {
        val member = temp.newFolder("member (test)")
        val source = File(member, "src/main.rs").apply { parentFile.mkdirs(); writeText("fn main() {}") }
        assertEquals(source, resolveRttSource(source.absolutePath, "", temp.root))
        assertEquals(source, resolveRttSource("""src\main.rs""", member.path, temp.root))
        assertEquals(source, resolveRttSource("src/main.rs", "", temp.root))
        File(temp.newFolder("second"), "src/main.rs").apply { parentFile.mkdirs(); writeText("") }
        assertNull(resolveRttSource("src/main.rs", "", temp.root))
    }

    @Test fun registerStateAndReadResultStayVisibleIndependently() = SwingUtilities.invokeAndWait {
        val bar = PeripheralStatusLine()
        bar.setRunning(false)
        bar.lastOperation.text = "GPIOB.ODR = 0x00000081"
        assertEquals(message("periph.halted"), bar.target.text)
        bar.setRunning(true)
        assertEquals(message("periph.running"), bar.target.text)
        assertEquals("GPIOB.ODR = 0x00000081", bar.lastOperation.text)
    }

    @Test fun changedRegisterRendererResetsOnUnchangedAndRetainsSelectionContrast() = SwingUtilities.invokeAndWait {
        val t = JTable(arrayOf(arrayOf("PC", "42", "changed"), arrayOf("SP", "10", "")), arrayOf("Register", "Value", "Change"))
        val renderer = CoreRegisterRenderer()
        fun cell(row: Int, selected: Boolean = false) = renderer.getTableCellRendererComponent(t, "42", selected, false, row, 1)
        assertTrue(cell(0).font.isBold)
        assertNotEquals(t.foreground, cell(0).foreground)
        assertEquals(t.selectionForeground, cell(0, true).foreground)
        assertEquals(t.foreground, cell(1).foreground)
        assertEquals(t.font, cell(1).font)
    }

    @Test fun addressesFitInNarrowHexTableAtBothAddressWidths() = SwingUtilities.invokeAndWait {
        val table = JTable(1, 18)
        table.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        for ((base, full) in listOf(0x2002FBB4L to "0x2002FBB4", -128L to "0xFFFFFFFFFFFFFF80")) {
            sizeMemoryAddressColumn(table, base, 64)
            table.setSize(480, 60)
            table.doLayout()
            assertTrue(table.columnModel.getColumn(0).width > table.getFontMetrics(table.font).stringWidth(full))
        }
    }
}
