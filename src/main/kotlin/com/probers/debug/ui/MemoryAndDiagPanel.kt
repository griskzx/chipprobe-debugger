package com.probers.debug.ui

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
import com.probers.debug.dap.DapDisassembledInstruction
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.CortexMFaultReport
import com.probers.debug.svd.CortexMFaultAnalyzer
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

class MemoryAndDiagPanel(
    private val project: Project,
    private val dapClient: ProbeRsDapClient
) : JPanel(BorderLayout()) {

    private val subTabs = JBTabbedPane()

    // --- Memory Viewer state ---
    private val memAddrField = JBTextField("0x20000000", 14)
    private val memLengthCombo = JComboBox(arrayOf(64, 128, 256, 512, 1024)).apply { selectedItem = 256 }
    private val liveWatchCheck = JBCheckBox("Live Watch (500ms 不停机刷新)", false)
    private val memStatusLabel = JBLabel("输入 SRAM (0x20000000) 或 Flash (0x08000000) 地址读取内存")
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
    private val disasmAddrField = JBTextField("0x08000400", 14)
    private var currentPcAddress: String? = null
    private val disasmModel = DisassemblyTableModel()
    private val disasmTable = JBTable(disasmModel).apply {
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
    }

    // --- Fault Analyzer state ---
    private val faultOutputArea = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, 13)
        text = "点击上方「一键读取 SCB 故障寄存器并诊断」，插件将通过 SWD 读取 0xE000ED28..0xE000ED3B (CFSR / HFSR / DFSR / MMFAR / BFAR) 并自动解码 Cortex-M 硬件故障原因。"
    }

    init {
        subTabs.addTab("Memory Hex / Live Watch", ProbeIcons.MemoryMatrix, buildMemoryTab())
        subTabs.addTab("Disassembly", null, buildDisassemblyTab())
        subTabs.addTab("Cortex-M Fault Analyzer", ProbeIcons.FaultDiagnosis, buildFaultAnalyzerTab())
        add(subTabs, BorderLayout.CENTER)
    }

    fun dispose() {
        if (disposed.compareAndSet(false, true)) {
            ApplicationManager.getApplication().invokeLater {
                liveWatchTimer.stop()
            }
        }
    }

    fun onTargetHalted(pcReference: String?) {
        ApplicationManager.getApplication().invokeLater {
            if (!pcReference.isNullOrBlank()) {
                currentPcAddress = pcReference
                disasmAddrField.text = pcReference
                refreshDisassembly(pcReference)
            }
        }
    }

    private fun buildMemoryTab(): JPanel {
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(JBLabel("起始地址:"))
            add(memAddrField)
            add(JBLabel("字节数:"))
            add(memLengthCombo)
            add(JButton("读取内存").apply {
                addActionListener { refreshMemoryView(silentErrors = false) }
            })
            add(liveWatchCheck)
            add(memStatusLabel)
        }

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
            add(JBScrollPane(memoryTable), BorderLayout.CENTER)
        }
    }

    private fun buildDisassemblyTab(): JPanel {
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(JBLabel("反汇编地址 / PC:"))
            add(disasmAddrField)
            add(JButton("读取汇编").apply {
                addActionListener { refreshDisassembly(disasmAddrField.text.trim()) }
            })
            add(JButton("汇编级单步 (Step Instruction)").apply {
                addActionListener {
                    dapClient.stepIn(0, instructionGranularity = true)
                }
            })
        }
        return JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(disasmTable), BorderLayout.CENTER)
        }
    }

    private fun buildFaultAnalyzerTab(): JPanel {
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(JButton("一键读取 SCB 故障寄存器并诊断 (CFSR / HFSR / MMFAR / BFAR)").apply {
                addActionListener { runHardwareFaultAnalysis() }
            })
        }
        return JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(faultOutputArea), BorderLayout.CENTER)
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
                Messages.showWarningDialog(project, "请输入合法的内存地址，如 0x20000000", "地址格式错误")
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
                        memStatusLabel.text = "读取失败: ${err?.cause?.message ?: err?.message}"
                    }
                    return@invokeLater
                }
                sizeMemoryAddressColumn(memoryTable, baseAddr, res.data.size)
                memoryModel.updateMemory(baseAddr, res.data)
                memStatusLabel.text = "✓ 已读取 ${res.data.size} 字节 @ ${PeripheralRegistersPanel.formatHexAddress(baseAddr)} (双击字节可在线写内存)"
            }
        }
    }

    private fun refreshDisassembly(addr: String) {
        if (addr.isBlank() || !dapClient.capabilities.supportsDisassembleRequest) return
        // Try showing a few instructions of context before PC; if PC is at a function start where Thumb-2 backwards
        // disassembly is rejected by probe-rs, automatically fall back to instructionOffset = 0.
        dapClient.disassemble(addr, instructionCount = 32, instructionOffset = -4)
            .exceptionallyCompose {
                dapClient.disassemble(addr, instructionCount = 32, instructionOffset = 0)
            }
            .whenComplete { insns, err ->
                ApplicationManager.getApplication().invokeLater {
                    if (err == null && insns != null) {
                        disasmModel.updateInstructions(insns, currentPcAddress)
                    }
                }
            }
    }

    private fun runHardwareFaultAnalysis() {
        val scbAddr = "0x${CortexMFaultReport.CFSR_ADDRESS.toString(16)}"
        dapClient.readMemory(scbAddr, 20).whenComplete { res, err ->
            ApplicationManager.getApplication().invokeLater {
                if (err != null || res == null || res.data.size < 20) {
                    faultOutputArea.text = "读取 SCB 故障寄存器失败 (${scbAddr}): ${err?.cause?.message ?: err?.message ?: "返回字节不足 20B"}"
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
                    appendLine("=== Cortex-M 硬件异常诊断报告 ===")
                    appendLine("结论摘要: ${report.summary}")
                    appendLine()
                    appendLine("原始 SCB 寄存器快照:")
                    appendLine("  CFSR  (0xE000ED28) = 0x${cfsr.toString(16).uppercase().padStart(8, '0')}")
                    appendLine("  HFSR  (0xE000ED2C) = 0x${hfsr.toString(16).uppercase().padStart(8, '0')}")
                    appendLine("  DFSR  (0xE000ED30) = 0x${dfsr.toString(16).uppercase().padStart(8, '0')}")
                    appendLine(
                        "  MMFAR (0xE000ED34) = 0x${mmfar.toString(16).uppercase().padStart(8, '0')}" +
                            if (report.mmfarValid) "  [★ MMARVALID 有效故障地址]" else "  (无效/未锁存)"
                    )
                    appendLine(
                        "  BFAR  (0xE000ED38) = 0x${bfar.toString(16).uppercase().padStart(8, '0')}" +
                            if (report.bfarValid) "  [★ BFARVALID 有效故障地址]" else "  (无效/未锁存)"
                    )
                    appendLine()
                    if (report.activeFlags.isEmpty()) {
                        appendLine("✓ 当前未检测到任何置位的 MemManage / BusFault / UsageFault / HardFault 异常标志。")
                    } else {
                        appendLine("触发的异常位详情 (${report.activeFlags.size} 项):")
                        for ((idx, flag) in report.activeFlags.withIndex()) {
                            appendLine("  ${idx + 1}. [${flag.registerName}.${flag.bitName}] ${flag.title}")
                            appendLine("     排查建议: ${flag.explanation}")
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
            0 -> "Address"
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
                            memStatusLabel.text = "✓ 已向 ${PeripheralRegistersPanel.formatHexAddress(targetAddr)} 写入 0x${"%02X".format(byteVal)}"
                        } else {
                            memStatusLabel.text = "写入内存失败: ${err.cause?.message ?: err.message}"
                        }
                    }
                }
        }
    }

    private class DisassemblyTableModel : AbstractTableModel() {
        private val cols = arrayOf("PC", "地址", "机器码", "汇编指令", "符号 / 源码")
        private var items: List<DapDisassembledInstruction> = emptyList()
        private var normalizedPc: Long? = null

        fun updateInstructions(list: List<DapDisassembledInstruction>, pcRef: String?) {
            items = list
            normalizedPc = pcRef?.let { PeripheralRegistersPanel.parseNumericLiteral(it) }
            fireTableDataChanged()
        }

        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val insn = items[rowIndex]
            val isPc = normalizedPc != null &&
                PeripheralRegistersPanel.parseNumericLiteral(insn.address) == normalizedPc
            return when (columnIndex) {
                0 -> if (isPc) "► PC" else ""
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
