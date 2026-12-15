package com.probers.debug.ui

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.dap.DapDisassembledInstruction
import com.probers.debug.dap.DapVariable
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.CortexMFaultReport
import com.probers.debug.svd.CortexMFaultAnalyzer
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

class MemoryAndDiagPanel(
    private val project: Project,
    private val dapClient: ProbeRsDapClient,
    private val onStepInstruction: (() -> Unit)? = null
) : JPanel(BorderLayout()) {

    companion object {
        internal const val MEMORY_TAB_INDEX = 0
        internal const val DISASM_TAB_INDEX = 1
        internal const val FAULT_TAB_INDEX = 2
    }

    private val subTabs = JBTabbedPane()

    // --- Memory Viewer state ---
    private val memAddrField = JBTextField("0x20000000", 11)
    private val memLengthCombo = JComboBox(arrayOf(64, 128, 256, 512, 1024)).apply { selectedItem = 256 }
    private val liveWatchCheck = JBCheckBox(message("mem.watch"), false)
    private val memStatusLabel = JBLabel(message("mem.address.help")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }
    private val memoryModel = HexMemoryTableModel()
    private val memoryTable = JBTable(memoryModel).apply {
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        sizeMemoryAddressColumn(this, 0L, 0)
    }
    private val disposed = AtomicBoolean(false)
    private val liveWatchInFlight = AtomicBoolean(false)
    private val liveWatchTimer = Timer(500) {
        if (!disposed.get() && liveWatchInFlight.compareAndSet(false, true)) {
            refreshMemoryView(silentErrors = true, onDone = { liveWatchInFlight.set(false) })
        }
    }

    // --- Disassembly state ---
    private val disasmAddrField = JBTextField("0x08000400", 11)
    private val disasmStatusLabel = JBLabel(message("mem.disasm.idle")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }
    private val disasmRequestSeq = AtomicLong(0)
    private var currentPcAddress: String? = null
    private var currentFrameLabel: String? = null
    private val disasmModel = DisassemblyTableModel()
    private val disasmTable = JBTable(disasmModel).apply {
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        setDefaultRenderer(Any::class.java, DisassemblyCellRenderer(disasmModel))
        configureDisassemblyColumns(this)
    }

    // --- Fault Analyzer state ---
    private val faultOutputArea = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, 13)
        text = message("mem.fault.help")
    }

    init {
        subTabs.addTab(message("mem.hex"), ProbeIcons.MemoryMatrix, buildMemoryTab())
        subTabs.addTab(message("mem.disasm"), null, buildDisassemblyTab())
        subTabs.addTab(message("mem.fault"), ProbeIcons.FaultDiagnosis, buildFaultAnalyzerTab())
        add(subTabs, BorderLayout.CENTER)
    }

    fun dispose() {
        if (disposed.compareAndSet(false, true)) {
            ApplicationManager.getApplication().invokeLater {
                liveWatchTimer.stop()
            }
        }
    }

    fun selectDisassemblyTab() {
        val select = {
            if (!disposed.get() && subTabs.tabCount > DISASM_TAB_INDEX) {
                subTabs.selectedIndex = DISASM_TAB_INDEX
            }
        }
        val app = ApplicationManager.getApplication()
        if (app == null || app.isDispatchThread) select() else app.invokeLater(select)
    }

    fun onTargetHalted(
        pcReference: String?,
        frameLabel: String? = null,
        showDisassembly: Boolean = false
    ) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed.get()) return@invokeLater
            if (showDisassembly && subTabs.tabCount > DISASM_TAB_INDEX) {
                subTabs.selectedIndex = DISASM_TAB_INDEX
            }
            if (!pcReference.isNullOrBlank()) {
                currentPcAddress = pcReference
                currentFrameLabel = frameLabel?.takeIf { it.isNotBlank() }
                disasmAddrField.text = pcReference
                refreshDisassembly(pcReference)
            }
        }
    }

    private fun buildToolbarRow(vararg items: Pair<JComponent, Int>): JPanel =
        JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(4, 8)
            )
            items.forEachIndexed { index, (component, gapBefore) ->
                val c = GridBagConstraints().apply {
                    gridx = index
                    gridy = 0
                    anchor = GridBagConstraints.WEST
                    insets = JBUI.insets(0, if (index == 0) 0 else gapBefore, 0, 0)
                }
                add(component, c)
            }
            add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
                gridx = items.size
                gridy = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
            })
        }

    private fun buildStatusBar(label: JBLabel): JPanel =
        JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(3, 8)
            )
            add(label, BorderLayout.CENTER)
        }

    private fun buildMemoryTab(): JPanel {
        val bar = buildToolbarRow(
            JBLabel(message("mem.start")) to 0,
            memAddrField to 6,
            JBLabel(message("mem.length")) to 12,
            memLengthCombo to 6,
            JButton(message("mem.read")).apply {
                addActionListener { refreshMemoryView(silentErrors = false) }
            } to 10,
            liveWatchCheck to 12
        )

        liveWatchCheck.addActionListener {
            if (liveWatchCheck.isSelected) {
                liveWatchTimer.start()
            } else {
                liveWatchTimer.stop()
            }
        }

        memoryTable.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable,
                value: Any?,
                isSelected: Boolean,
                hasFocus: Boolean,
                row: Int,
                column: Int
            ): Component {
                val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                if (!isSelected) {
                    c.foreground = when {
                        column in 1..16 && memoryModel.isByteChanged(row, column - 1) -> JBColor.RED
                        column == 0 -> JBColor.GRAY
                        else -> table.foreground
                    }
                }
                return c
            }
        })

        return JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(memoryTable).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            add(buildStatusBar(memStatusLabel), BorderLayout.SOUTH)
        }
    }

    private fun buildDisassemblyTab(): JPanel {
        val readButton = JButton(message("mem.disasm.read")).apply {
            addActionListener {
                currentFrameLabel = null
                refreshDisassembly(disasmAddrField.text.trim())
            }
        }
        disasmAddrField.addActionListener {
            currentFrameLabel = null
            refreshDisassembly(disasmAddrField.text.trim())
        }
        val stepButton = JButton(message("mem.step")).apply {
            addActionListener {
                onStepInstruction?.invoke() ?: dapClient.stepIn(0, instructionGranularity = true)
            }
        }
        val bar = buildToolbarRow(
            JBLabel(message("mem.pc")) to 0,
            disasmAddrField to 6,
            readButton to 8,
            stepButton to 6
        )
        return JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(disasmTable).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            add(buildStatusBar(disasmStatusLabel), BorderLayout.SOUTH)
        }
    }

    private fun buildFaultAnalyzerTab(): JPanel {
        val bar = buildToolbarRow(
            JButton(message("mem.diagnose")).apply {
                addActionListener { runHardwareFaultAnalysis() }
            } to 0
        )
        return JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(faultOutputArea).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }
    }

    private fun refreshMemoryView(silentErrors: Boolean, onDone: () -> Unit = {}) {
        if (disposed.get()) {
            onDone()
            return
        }
        val addrStr = memAddrField.text.trim()
        val baseAddr = PeripheralRegistersPanel.parseNumericLiteral(addrStr) ?: run {
            if (!silentErrors) {
                Messages.showWarningDialog(project, message("mem.invalid.address"), message("mem.invalid.title"))
            }
            onDone()
            return
        }
        val count = (memLengthCombo.selectedItem as? Int) ?: 256
        val addrHex = PeripheralRegistersPanel.formatHexAddress(baseAddr, padDigits = 1)
        dapClient.readMemory(addrHex, count).whenComplete { res, err ->
            onDone()
            if (disposed.get()) return@whenComplete
            ApplicationManager.getApplication().invokeLater {
                if (err != null || res == null) {
                    if (!silentErrors) {
                        memStatusLabel.text = message("mem.read.failed", err?.cause?.message ?: err?.message)
                    }
                    return@invokeLater
                }
                sizeMemoryAddressColumn(memoryTable, baseAddr, res.data.size)
                memoryModel.updateMemory(baseAddr, res.data)
                memStatusLabel.text = message("mem.read.result", res.data.size, PeripheralRegistersPanel.formatHexAddress(baseAddr))
            }
        }
    }

    private fun refreshDisassembly(addr: String) {
        if (addr.isBlank()) return
        if (!dapClient.capabilities.supportsDisassembleRequest) {
            disasmStatusLabel.text = message("mem.disasm.unsupported")
            return
        }
        val requestId = disasmRequestSeq.incrementAndGet()
        val targetPc = PeripheralRegistersPanel.parseNumericLiteral(addr)
        val frameLabel = currentFrameLabel
        disasmStatusLabel.text = message("mem.disasm.loading", addr)
        // Try showing a few instructions of context before PC; when PC sits at a function or Reset
        // entry right after a vector table, backwards Thumb decoding may fail or miss targetPc,
        // so fall back to instructionOffset = 0.
        dapClient.disassemble(addr, instructionCount = 32, instructionOffset = -4)
            .thenCompose { insns ->
                if (shouldRetryDisassemblyAtZeroOffset(insns, targetPc)) {
                    dapClient.disassemble(addr, instructionCount = 32, instructionOffset = 0)
                } else {
                    CompletableFuture.completedFuture(insns)
                }
            }
            .exceptionallyCompose {
                dapClient.disassemble(addr, instructionCount = 32, instructionOffset = 0)
            }
            .whenComplete { insns, err ->
                ApplicationManager.getApplication().invokeLater {
                    if (disposed.get() || requestId != disasmRequestSeq.get()) return@invokeLater
                    if (err != null || insns == null) {
                        disasmStatusLabel.text = message("mem.disasm.failed", addr, err?.cause?.message ?: err?.message.orEmpty())
                        return@invokeLater
                    }
                    disasmModel.updateInstructions(insns, currentPcAddress)
                    if (insns.isEmpty()) {
                        disasmStatusLabel.text = message("mem.disasm.empty", addr)
                        return@invokeLater
                    }
                    val pcRow = disasmModel.pcRowIndex()
                    if (pcRow >= 0) {
                        disasmTable.scrollRectToVisible(disasmTable.getCellRect(pcRow, 0, true))
                    }
                    disasmStatusLabel.text = if (!frameLabel.isNullOrBlank()) {
                        message("mem.disasm.ready.frame", frameLabel, addr, insns.size)
                    } else {
                        message("mem.disasm.ready", insns.size, addr)
                    }
                }
            }
    }

    private fun runHardwareFaultAnalysis() {
        val scbAddr = "0x${CortexMFaultReport.CFSR_ADDRESS.toString(16)}"
        dapClient.readMemory(scbAddr, 20).whenComplete { res, err ->
            ApplicationManager.getApplication().invokeLater {
                if (err != null || res == null || res.data.size < 20) {
                    faultOutputArea.text = message("mem.fault.failed", scbAddr, err?.cause?.message ?: err?.message ?: message("mem.fault.short"))
                    return@invokeLater
                }
                val bytes = res.data
                val cfsr = readU32LE(bytes, 0)
                val hfsr = readU32LE(bytes, 4)
                val dfsr = readU32LE(bytes, 8)
                val mmfar = readU32LE(bytes, 12)
                val bfar = readU32LE(bytes, 16)

                val report = CortexMFaultAnalyzer.analyze(cfsr, hfsr, mmfar, bfar)
                faultOutputArea.text = buildString {
                    appendLine(message("mem.fault.report"))
                    appendLine(message("mem.fault.summary", report.summary))
                    appendLine()
                    appendLine(message("mem.fault.raw"))
                    appendLine("  CFSR  (0xE000ED28) = 0x${cfsr.toString(16).uppercase().padStart(8, '0')}")
                    appendLine("  HFSR  (0xE000ED2C) = 0x${hfsr.toString(16).uppercase().padStart(8, '0')}")
                    appendLine("  DFSR  (0xE000ED30) = 0x${dfsr.toString(16).uppercase().padStart(8, '0')}")
                    appendLine(
                        "  MMFAR (0xE000ED34) = 0x${mmfar.toString(16).uppercase().padStart(8, '0')}" + " " +
                            if (report.mmfarValid) message("mem.fault.mmvalid") else message("mem.fault.invalid")
                    )
                    appendLine(
                        "  BFAR  (0xE000ED38) = 0x${bfar.toString(16).uppercase().padStart(8, '0')}" + " " +
                            if (report.bfarValid) message("mem.fault.bvalid") else message("mem.fault.invalid")
                    )
                    appendLine()
                    if (report.activeFlags.isEmpty()) {
                        appendLine(message("mem.fault.none"))
                    } else {
                        appendLine(message("mem.fault.flags", report.activeFlags.size))
                        for ((idx, flag) in report.activeFlags.withIndex()) {
                            appendLine("  ${idx + 1}. [${flag.registerName}.${flag.bitName}] ${flag.title}")
                            appendLine(message("mem.fault.advice", flag.explanation))
                        }
                    }
                }
            }
        }
    }

    private fun readU32LE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFFL)) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    private inner class HexMemoryTableModel : AbstractTableModel() {
        private var baseAddress: Long = 0x20000000L
        private var previousData: ByteArray? = null
        private var currentData: ByteArray = ByteArray(0)

        fun updateMemory(newBase: Long, bytes: ByteArray) {
            previousData = if (newBase == baseAddress && currentData.isNotEmpty()) currentData.copyOf() else null
            baseAddress = newBase
            currentData = bytes.copyOf()
            fireTableDataChanged()
        }

        fun isByteChanged(row: Int, byteCol: Int): Boolean {
            val prev = previousData ?: return false
            val idx = row * 16 + byteCol
            if (idx >= currentData.size || idx >= prev.size) return false
            return currentData[idx] != prev[idx]
        }

        override fun getRowCount(): Int = (currentData.size + 15) / 16
        override fun getColumnCount(): Int = 18

        override fun getColumnName(column: Int): String = when (column) {
            0 -> message("mem.address")
            in 1..16 -> "+%02X".format(column - 1)
            else -> "ASCII"
        }

        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean {
            if (columnIndex !in 1..16 || !dapClient.capabilities.supportsWriteMemoryRequest) return false
            val idx = rowIndex * 16 + (columnIndex - 1)
            return idx < currentData.size
        }

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            return when (columnIndex) {
                0 -> PeripheralRegistersPanel.formatHexAddress(baseAddress + rowIndex * 16L)
                in 1..16 -> {
                    val idx = rowIndex * 16 + (columnIndex - 1)
                    if (idx < currentData.size) "%02X".format(currentData[idx].toInt() and 0xFF) else ""
                }
                else -> {
                    val start = rowIndex * 16
                    val end = (start + 16).coerceAtMost(currentData.size)
                    buildString {
                        for (i in start until end) {
                            val v = currentData[i].toInt() and 0xFF
                            append(if (v in 32..126) v.toChar() else '.')
                        }
                    }
                }
            }
        }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex !in 1..16) return
            val hexText = aValue?.toString()?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return
            val byteVal = hexText.toIntOrNull(16)?.takeIf { it in 0..255 } ?: return
            val idx = rowIndex * 16 + (columnIndex - 1)
            if (idx >= currentData.size) return
            val targetAddr = baseAddress + idx
            val targetHex = PeripheralRegistersPanel.formatHexAddress(targetAddr, padDigits = 1)
            dapClient.writeMemory(targetHex, byteArrayOf(byteVal.toByte()))
                .whenComplete { _, err ->
                    ApplicationManager.getApplication().invokeLater {
                        if (err == null) {
                            previousData = currentData.copyOf()
                            currentData[idx] = byteVal.toByte()
                            fireTableRowsUpdated(rowIndex, rowIndex)
                            memStatusLabel.text = message("mem.write.result", "%02X".format(byteVal), PeripheralRegistersPanel.formatHexAddress(targetAddr))
                        } else {
                            memStatusLabel.text = message("mem.write.failed", err.cause?.message ?: err.message)
                        }
                    }
                }
        }
    }

    private class DisassemblyTableModel : AbstractTableModel() {
        private val cols = arrayOf("PC", message("mem.disasm.address"), message("mem.disasm.bytes"), message("mem.disasm.instruction"), message("mem.disasm.symbol"))
        private var items: List<DapDisassembledInstruction> = emptyList()
        private var normalizedPc: Long? = null

        fun updateInstructions(list: List<DapDisassembledInstruction>, pcRef: String?) {
            items = list
            normalizedPc = pcRef?.let { PeripheralRegistersPanel.parseNumericLiteral(it) }
            fireTableDataChanged()
        }

        fun isPcRow(rowIndex: Int): Boolean {
            val pc = normalizedPc ?: return false
            val insn = items.getOrNull(rowIndex) ?: return false
            return PeripheralRegistersPanel.parseNumericLiteral(insn.address) == pc
        }

        fun pcRowIndex(): Int {
            val pc = normalizedPc ?: return -1
            return items.indexOfFirst { PeripheralRegistersPanel.parseNumericLiteral(it.address) == pc }
        }

        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val insn = items[rowIndex]
            return when (columnIndex) {
                0 -> if (isPcRow(rowIndex)) "► PC" else ""
                1 -> insn.address
                2 -> insn.instructionBytes ?: ""
                3 -> insn.instruction
                4 -> buildString {
                    insn.symbol?.let { append(it) }
                    if (insn.location?.name != null && insn.line != null) {
                        if (isNotEmpty()) append("  ")
                        append("(${insn.location.name}:${insn.line})")
                    }
                }
                else -> ""
            }
        }
    }

    private class DisassemblyCellRenderer(
        private val model: DisassemblyTableModel
    ) : DefaultTableCellRenderer() {
        private val pcRowBg = JBColor(0xE8F2FF, 0x2B3D54)
        private val pcMarkerFg = JBColor(0x1D4ED8, 0x60A5FA)

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val modelRow = table.convertRowIndexToModel(row)
            val isPc = model.isPcRow(modelRow)
            c.font = if (isPc) table.font.deriveFont(Font.BOLD) else table.font
            if (!isSelected) {
                c.background = if (isPc) pcRowBg else table.background
                c.foreground = when {
                    isPc && column == 0 -> pcMarkerFg
                    column == 1 || column == 2 -> JBColor.GRAY
                    else -> table.foreground
                }
            }
            return c
        }
    }
}

internal fun shouldRetryDisassemblyAtZeroOffset(
    instructions: List<DapDisassembledInstruction>,
    targetPc: Long?
): Boolean {
    if (instructions.isEmpty()) return true
    if (targetPc == null) return false
    return instructions.none { PeripheralRegistersPanel.parseNumericLiteral(it.address) == targetPc }
}

internal fun extractPcFromCoreRegisters(registers: List<DapVariable>): String? {
    val pcReg = registers.firstOrNull { reg ->
        val n = reg.name.trim()
        n.equals("PC", ignoreCase = true) ||
            n.startsWith("PC ", ignoreCase = true) ||
            n.startsWith("R15", ignoreCase = true) ||
            n.contains("(PC)", ignoreCase = true) ||
            n.equals("mepc", ignoreCase = true)
    } ?: return null
    val raw = pcReg.value.trim()
    val hexMatch = Regex("""0[xX][0-9a-fA-F_]+""").find(raw)
    if (hexMatch != null) return hexMatch.value.replace("_", "")
    val parsed = PeripheralRegistersPanel.parseNumericLiteral(raw) ?: return null
    return PeripheralRegistersPanel.formatHexAddress(parsed)
}

internal fun configureDisassemblyColumns(table: JTable) {
    if (table.columnModel.columnCount < 5) return
    val widths = intArrayOf(JBUI.scale(58), JBUI.scale(105), JBUI.scale(105), JBUI.scale(240), JBUI.scale(240))
    for (i in widths.indices) {
        table.columnModel.getColumn(i).apply {
            preferredWidth = widths[i]
            if (i == 0) {
                minWidth = JBUI.scale(48)
                maxWidth = JBUI.scale(72)
            } else if (i == 1) {
                minWidth = JBUI.scale(92)
            }
        }
    }
}

internal fun sizeMemoryAddressColumn(table: JTable, base: Long, byteCount: Int) {
    val last = base + (byteCount - 1).coerceAtLeast(0)
    val chars = maxOf(8, base.toULong().toString(16).length, last.toULong().toString(16).length)
    val measure = table.getFontMetrics(table.font).stringWidth("0x" + "F".repeat(chars))
    table.columnModel.getColumn(0).apply {
        minWidth = measure + JBUI.scale(12)
        if (preferredWidth < minWidth) preferredWidth = minWidth
    }
}
