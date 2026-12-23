package com.probers.debug.run

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.fields.ExpandableTextField
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.util.Locale
import java.util.ResourceBundle
import javax.swing.JButton
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities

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
            assertEquals("Rightmost action button should sit flush with row right edge", width, actions.x + actions.width)
        }
    }

    @Test
    fun editorRowsAlignFlushLeftAndFitWithoutOverflowInEnglishAndChinese() = SwingUtilities.invokeAndWait {
        for (locale in listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)) {
            val bundle = ResourceBundle.getBundle("messages.ChipProbeBundle", locale)
            fun msg(key: String) = bundle.getString(key)

            val chipCombo = ComboBox(arrayOf("STM32G071GB")).apply { prototypeDisplayValue = "STM32H743ZITx_CM7_EXAMPLE" }
            val customBtn = JButton(msg("custom.target.open.button"))
            val sniffBtn = JButton(msg("cmd.chip.connection"))
            val autoFill = ActionLink(msg("cmd.autofill")) {}
            val chipRow = chipSelectionRow(chipCombo, sniffBtn, autoFill, JBLabel(), customBtn, JBLabel())

            val modeCombo = ComboBox(arrayOf(msg("cmd.mode.launch"), msg("cmd.mode.attach")))
            val protocolCombo = ComboBox(WireProtocol.entries.toTypedArray())
            val speedSpinner = JSpinner(SpinnerNumberModel(4000, 50, 50000, 500))
            val coreSpinner = JSpinner(SpinnerNumberModel(0, 0, 15, 1))
            val wireRow = wireOptionsRow(
                modeCombo, JBLabel(msg("cmd.wire.protocol")), protocolCombo,
                JBLabel(msg("cmd.wire.speed")), speedSpinner, JBLabel(msg("cmd.wire.core")), coreSpinner
            )

            val flashCheck = JBCheckBox(msg("cmd.flash.enable"), true)
            val eraseCombo = ComboBox(arrayOf(msg("flash.mode.sector"), msg("flash.mode.restore"), msg("flash.mode.all")))
            val flashRow1 = flashPrimaryRow(flashCheck, JBLabel(msg("cmd.flash.erase")), eraseCombo)

            val preverifyCheck = JBCheckBox(msg("cmd.flash.preverify"))
            val verifyCheck = JBCheckBox(msg("cmd.flash.verify"))
            val eraseBtn = JButton(msg("cmd.flash.manage"))
            val flashRow2 = flashSecondaryRow(preverifyCheck, verifyCheck, eraseBtn)

            val haltCheck = JBCheckBox(msg("cmd.reset.halt"))
            val connectCheck = JBCheckBox(msg("cmd.reset.connect"))
            val faultCheck = JBCheckBox(msg("cmd.reset.hardfault"), true)
            val catchCheck = JBCheckBox(msg("cmd.reset.catch"))
            val (resetRow1, resetRow2) = resetAndExceptionRows(haltCheck, connectCheck, faultCheck, catchCheck)

            val rttCheck = JBCheckBox(msg("cmd.rtt.enable"), true)
            val rttFormatCombo = ComboBox(arrayOf(msg("format.defmt"), msg("format.text"), msg("format.hex")))
            val tsCheck = JBCheckBox(msg("cmd.rtt.timestamp"), true)
            val rttRow = rttOptionsRow(rttCheck, JBLabel(msg("cmd.rtt.format")), rttFormatCombo, tsCheck)

            val dialogControlWidth = 580
            val rows = listOf(chipRow, wireRow, flashRow1, flashRow2, resetRow1, resetRow2, rttRow)
            for (row in rows) {
                layoutRecursively(row, dialogControlWidth)
            }

            // Every left-aligned row starts at exact x = 0 (no FlowLayout leading gap drift)
            assertEquals("chipCombo left ($locale)", 0, chipCombo.x)
            assertTrue("chipCombo width stays usable next to Custom/Check/Auto-fill ($locale): ${chipCombo.width}", chipCombo.width >= 150)
            assertEquals("modeCombo left ($locale)", 0, modeCombo.x)
            assertEquals("flashCheck left ($locale)", 0, flashCheck.x)
            assertEquals("preverifyCheck left ($locale)", 0, preverifyCheck.x)
            assertEquals("haltCheck left ($locale)", 0, haltCheck.x)
            assertEquals("faultCheck left ($locale)", 0, faultCheck.x)
            assertEquals("rttCheck left ($locale)", 0, rttCheck.x)

            // 2x2 reset/exception checkboxes align cleanly on both columns
            assertEquals("Second checkbox column aligns vertically ($locale)", connectCheck.x, catchCheck.x)

            // No horizontal overflow at standard dialog control width
            assertTrue("wireRow fits ($locale): ${coreSpinner.x + coreSpinner.width} <= $dialogControlWidth",
                coreSpinner.x + coreSpinner.width <= dialogControlWidth)
            assertTrue("flashRow1 fits ($locale): ${eraseCombo.x + eraseCombo.width} <= $dialogControlWidth",
                eraseCombo.x + eraseCombo.width <= dialogControlWidth)
            assertTrue("flashRow2 fits ($locale): ${eraseBtn.x + eraseBtn.width} <= $dialogControlWidth",
                eraseBtn.x + eraseBtn.width <= dialogControlWidth)
            assertTrue("resetRow1 fits ($locale): ${connectCheck.x + connectCheck.width} <= $dialogControlWidth",
                connectCheck.x + connectCheck.width <= dialogControlWidth)
            assertTrue("resetRow2 fits ($locale): ${catchCheck.x + catchCheck.width} <= $dialogControlWidth",
                catchCheck.x + catchCheck.width <= dialogControlWidth)
            assertTrue("rttRow fits ($locale): ${tsCheck.x + tsCheck.width} <= $dialogControlWidth",
                tsCheck.x + tsCheck.width <= dialogControlWidth)

            // Column-counted text fields wrapped by fullWidthTextFieldRow stretch to full FormBuilder row width
            val extraField = ExpandableTextField().apply { columns = 20 }
            val extraRow = fullWidthTextFieldRow(extraField)
            layoutRecursively(extraRow, dialogControlWidth)
            assertEquals("extraArgs field fills full row width ($locale)", dialogControlWidth, extraField.width)
        }
    }

    @Test
    fun compactToolchainSummaryStripsCommitSuffixAndPreservesPath() {
        assertEquals(
            "probe-rs 0.32.0 — /home/syz/.cargo/bin/probe-rs",
            formatCompactToolchainSummary(
                "probe-rs 0.32.0 (git commit: 48f5e4d)",
                "/home/syz/.cargo/bin/probe-rs",
                "Ready"
            )
        )
        assertEquals(
            "Ready — /usr/local/bin/probe-rs",
            formatCompactToolchainSummary(null, "/usr/local/bin/probe-rs", "Ready")
        )
    }

    private fun layoutRecursively(container: Container, width: Int) {
        container.setSize(width, container.preferredSize.height)
        container.doLayout()
        for (child in container.components) {
            if (child is Container) {
                child.doLayout()
            }
        }
    }
}
