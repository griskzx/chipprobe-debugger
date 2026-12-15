package com.probers.debug.ui

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.SimpleTree
import com.intellij.util.ui.JBUI
import com.probers.debug.dap.DapVariable
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.SvdDevice
import com.probers.debug.model.SvdField
import com.probers.debug.model.SvdPeripheral
import com.probers.debug.model.SvdRegister
import com.probers.debug.svd.SvdParser
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * CLion-style `Peripherals` & CPU Core Registers debug view.
 */
class PeripheralRegistersPanel(
    private val project: Project,
    private val dapClient: ProbeRsDapClient,
    initialSvdPath: String = "",
    private val targetChip: String = ""
) : JPanel(BorderLayout()) {

    enum class DisplayRadix(private val key: String) {
        HEX("periph.hex"),
        DEC("periph.dec"),
        BIN("periph.bin");

        val label: String get() = message(key)
    }

    private var currentRadix: DisplayRadix = DisplayRadix.HEX
    private var regScopeVariablesRef: Int = 0
    private val previousCoreValues = ConcurrentHashMap<String, String>()
    private val changedCoreNames = ConcurrentHashMap.newKeySet<String>()
    private val coreTableModel = CoreRegisterTableModel()
    private val coreTable = JBTable(coreTableModel).apply {
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        setDefaultRenderer(Any::class.java, CoreRegisterRenderer())
    }

    private var currentSvdDevice: SvdDevice? = null
    private val cachedRegisterValues = ConcurrentHashMap<Long, Long>()
    private val changedRegisterAddresses = ConcurrentHashMap.newKeySet<Long>()
    private val rootNode = DefaultMutableTreeNode(message("periph.root"))
    private val treeModel = DefaultTreeModel(rootNode)
    private val svdTree = SimpleTree(treeModel)

    private val filterField = SearchTextField(false).apply {
        textEditor.emptyText.text = message("periph.filter")
    }
    private val statusLine = PeripheralStatusLine()
    private val statusLabel = statusLine.lastOperation
    private val writeValueField = JBTextField(14).apply {
        emptyText.text = message("periph.write.hint")
    }
    private val selectedTargetLabel = JBLabel(message("periph.write.select"))

    init {
        border = JBUI.Borders.empty()

        // Left pane: CPU Core Registers
        val corePanel = JPanel(BorderLayout()).apply {
            val header = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.compound(
                    JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                    JBUI.Borders.empty(4, 8)
                )
                add(JBLabel(message("periph.cpu")), BorderLayout.WEST)
            }
            add(header, BorderLayout.NORTH)
            add(JBScrollPane(coreTable).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

        // Right pane: CLion-style Peripherals SimpleToolWindowPanel
        val svdToolPanel = SimpleToolWindowPanel(false, true)
        val toolbarActions = DefaultActionGroup().apply {
            add(object : DumbAwareAction(message("periph.svd.load"), message("periph.svd.load.hint"), AllIcons.Actions.MenuOpen) {
                override fun actionPerformed(e: AnActionEvent) = chooseAndLoadSvdFile()
            })
            add(object : DumbAwareAction(message("periph.refresh"), message("periph.refresh.hint"), AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = readSelectedTreeItem(includeSideEffectRegisters = true)
            })
            add(object : DumbAwareAction(message("periph.preset"), message("periph.preset.hint"), ProbeIcons.Mcu) {
                override fun actionPerformed(e: AnActionEvent) = loadBuiltInPreset()
            })
            addSeparator()
            for (radix in DisplayRadix.entries) {
                add(object : ToggleAction(message("periph.radix.action", radix.label), message("periph.radix.hint", radix.label), null) {
                    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                    override fun isSelected(e: AnActionEvent): Boolean = currentRadix == radix
                    override fun setSelected(e: AnActionEvent, state: Boolean) {
                        if (state) {
                            currentRadix = radix
                            svdTree.repaint()
                        }
                    }
                })
            }
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("ProbeRsPeripheralsToolbar", toolbarActions, false)
        toolbar.targetComponent = svdTree
        svdToolPanel.setToolbar(toolbar.component)

        svdTree.isRootVisible = false
        svdTree.showsRootHandles = true
        TreeSpeedSearch.installOn(svdTree, true) { path ->
            when (val uo = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is SvdPeripheral -> uo.name
                is PeripheralRegEntry -> uo.register.name
                is PeripheralFieldEntry -> uo.field.name
                else -> ""
            }
        }

        // CLion-style right-click menu on Peripherals tree to switch Hex / Dec / Bin or Refresh
        svdTree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val path = svdTree.getPathForLocation(x, y)
                if (path != null) svdTree.selectionPath = path
                val popupGroup = DefaultActionGroup().apply {
                    add(object : DumbAwareAction(message("periph.value.refresh"), null, AllIcons.Actions.Refresh) {
                        override fun actionPerformed(e: AnActionEvent) = readSelectedTreeItem(includeSideEffectRegisters = true)
                    })
                    addSeparator()
                    for (radix in DisplayRadix.entries) {
                        add(object : ToggleAction(message("periph.radix.menu", radix.label)) {
                            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                            override fun isSelected(e: AnActionEvent): Boolean = currentRadix == radix
                            override fun setSelected(e: AnActionEvent, state: Boolean) {
                                if (state) {
                                    currentRadix = radix
                                    svdTree.repaint()
                                }
                            }
                        })
                    }
                    addSeparator()
                    add(object : DumbAwareAction(message("periph.svd.load"), null, AllIcons.Actions.MenuOpen) {
                        override fun actionPerformed(e: AnActionEvent) = chooseAndLoadSvdFile()
                    })
                }
                ActionManager.getInstance()
                    .createActionPopupMenu("ProbeRsPeripheralsPopup", popupGroup)
                    .component.show(comp, x, y)
            }
        })

        svdTree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree,
                value: Any?,
                selected: Boolean,
                expanded: Boolean,
                leaf: Boolean,
                row: Int,
                hasFocus: Boolean
            ) {
                val node = value as? DefaultMutableTreeNode ?: return
                when (val obj = node.userObject) {
                    is SvdPeripheral -> {
                        icon = ProbeIcons.Mcu
                        append(obj.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append("  @ ${formatHexAddress(obj.baseAddress)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        if (obj.description.isNotBlank()) {
                            append("  — ${obj.description}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                    is PeripheralRegEntry -> {
                        icon = ProbeIcons.RegisterBitfield
                        val addr = obj.peripheral.absoluteAddress(obj.register)
                        val cached = cachedRegisterValues[addr]
                        val changed = addr in changedRegisterAddresses
                        append(obj.register.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append(
                            " (+0x${obj.register.addressOffset.toULong().toString(16).uppercase()})",
                            SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES
                        )
                        if (cached != null) {
                            val valAttr = if (changed) {
                                SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor.RED)
                            } else {
                                SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x2563EB, 0x60A5FA))
                            }
                            append(" = ${formatByRadix(cached, obj.register.sizeBits)}", valAttr)
                        } else if (!obj.register.access.isReadable) {
                            append(message("periph.wo"), SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
                        } else if (obj.register.hasReadSideEffects) {
                            append(message("periph.read.side"), SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
                        } else {
                            append(message("periph.read.click"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                        if (obj.register.description.isNotBlank()) {
                            append("  ${obj.register.description}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                    is PeripheralFieldEntry -> {
                        icon = AllIcons.Nodes.Field
                        val addr = obj.peripheral.absoluteAddress(obj.register)
                        val regVal = cachedRegisterValues[addr]
                        append("${obj.field.name} ${obj.field.bitRangeLabel}", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        if (regVal != null) {
                            val fv = obj.field.extract(regVal)
                            val enumMatch = obj.field.decodeEnum(regVal)
                            append(
                                " = ${formatByRadix(fv, obj.field.bitWidth)}",
                                SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x16A34A, 0x4ADE80))
                            )
                            if (enumMatch != null) {
                                append(" (${enumMatch.name})", SimpleTextAttributes.REGULAR_ITALIC_ATTRIBUTES)
                            }
                        }
                        if (obj.field.description.isNotBlank()) {
                            append(" — ${obj.field.description}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                    else -> append(obj?.toString() ?: "")
                }
            }
        }

        svdTree.addTreeSelectionListener {
            val node = svdTree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return@addTreeSelectionListener
            when (val uo = node.userObject) {
                is SvdPeripheral -> {
                    selectedTargetLabel.text = "${uo.name} (${formatHexAddress(uo.baseAddress)})"
                    readPeripheralRegisters(uo, includeSideEffectRegisters = false)
                }
                is PeripheralRegEntry -> {
                    val addr = uo.peripheral.absoluteAddress(uo.register)
                    selectedTargetLabel.text = "${uo.peripheral.name}.${uo.register.name}"
                    val cached = cachedRegisterValues[addr]
                    if (cached != null) {
                        writeValueField.text = formatHexAddress(cached)
                    } else if (uo.register.access.isReadable && !uo.register.hasReadSideEffects) {
                        readSingleRegister(uo.peripheral, uo.register, allowSideEffects = false)
                    }
                }
                is PeripheralFieldEntry -> {
                    val addr = uo.peripheral.absoluteAddress(uo.register)
                    selectedTargetLabel.text = "${uo.peripheral.name}.${uo.register.name}.${uo.field.name}"
                    cachedRegisterValues[addr]?.let {
                        writeValueField.text = "0x${uo.field.extract(it).toULong().toString(16).uppercase()}"
                    }
                }
            }
        }

        filterField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = rebuildSvdTree()
            override fun removeUpdate(e: DocumentEvent?) = rebuildSvdTree()
            override fun changedUpdate(e: DocumentEvent?) = rebuildSvdTree()
        })

        val topSearchHeader = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(2, 6)
            )
            add(filterField, BorderLayout.CENTER)
        }

        val svdBottomBar = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(4, 8)
            )
            val editControls = JPanel(GridBagLayout()).apply {
                border = JBUI.Borders.empty()
                add(selectedTargetLabel, GridBagConstraints().apply {
                    gridx = 0; gridy = 0; anchor = GridBagConstraints.WEST
                })
                add(writeValueField, GridBagConstraints().apply {
                    gridx = 1; gridy = 0; anchor = GridBagConstraints.WEST; insets = JBUI.insetsLeft(6)
                })
                add(JButton(message("periph.write")).apply {
                    addActionListener { writeSelectedRegisterOrField() }
                }, GridBagConstraints().apply {
                    gridx = 2; gridy = 0; anchor = GridBagConstraints.WEST; insets = JBUI.insetsLeft(6)
                })
                add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
                    gridx = 3; gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL
                })
            }
            add(editControls, BorderLayout.CENTER)
            add(statusLine, BorderLayout.SOUTH)
        }
        writeValueField.addActionListener { writeSelectedRegisterOrField() }

        svdToolPanel.setContent(JPanel(BorderLayout()).apply {
            add(topSearchHeader, BorderLayout.NORTH)
            add(JBScrollPane(svdTree).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            add(svdBottomBar, BorderLayout.SOUTH)
        })

        val splitter = JBSplitter(false, 0.32f).apply {
            firstComponent = corePanel
            secondComponent = svdToolPanel
        }
        add(splitter, BorderLayout.CENTER)

        if (initialSvdPath.isNotBlank() && File(initialSvdPath).isFile) {
            loadSvdFromFile(initialSvdPath)
        } else if (targetChip.startsWith("STM32F4", ignoreCase = true)) {
            loadBuiltInPreset()
        } else {
            val coreOnly = SvdParser.parse(BuiltInSvdPresets.CORTEX_M_CORE_ONLY_SVD)
            currentSvdDevice = coreOnly
            statusLabel.text = message("periph.core.count", coreOnly.peripherals.size)
            rebuildSvdTree()
        }
    }

    private fun formatByRadix(value: Long, widthBits: Int): String {
        val unsigned = value.toULong()
        return when (currentRadix) {
            DisplayRadix.HEX -> {
                val hexDigits = ((widthBits + 3) / 4).coerceIn(1, 16)
                "0x" + unsigned.toString(16).uppercase().padStart(hexDigits, '0')
            }
            DisplayRadix.DEC -> unsigned.toString(10)
            DisplayRadix.BIN -> {
                val binDigits = widthBits.coerceIn(1, 32)
                "0b" + unsigned.toString(2).padStart(binDigits, '0')
            }
        }
    }

    private fun chooseAndLoadSvdFile() {
        val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("svd")
            .withTitle(message("periph.svd.title"))
            .withDescription(message("periph.svd.description"))
        val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return
        loadSvdFromFile(chosen.path)
    }

    fun updateCoreRegisters(scopeVariablesRef: Int, registers: List<DapVariable>) {
        ApplicationManager.getApplication().invokeLater {
            this.regScopeVariablesRef = scopeVariablesRef
            changedCoreNames.clear()
            for (reg in registers) {
                val prev = previousCoreValues.put(reg.name, reg.value)
                if (prev != null && prev != reg.value) {
                    changedCoreNames.add(reg.name)
                }
            }
            coreTableModel.setRegisters(registers)
        }
    }

    fun onTargetHalted() {
        ApplicationManager.getApplication().invokeLater {
            statusLine.setRunning(false)
        }
    }

    fun refreshExpandedPeripherals() {
        ApplicationManager.getApplication().invokeLater {
            val peripheralsToRefresh = LinkedHashSet<SvdPeripheral>()
            val selected = svdTree.lastSelectedPathComponent as? DefaultMutableTreeNode
            when (val uo = selected?.userObject) {
                is SvdPeripheral -> peripheralsToRefresh.add(uo)
                is PeripheralRegEntry -> peripheralsToRefresh.add(uo.peripheral)
                is PeripheralFieldEntry -> peripheralsToRefresh.add(uo.peripheral)
            }
            for (row in 0 until svdTree.rowCount) {
                if (svdTree.isExpanded(row)) {
                    val node = svdTree.getPathForRow(row)?.lastPathComponent as? DefaultMutableTreeNode
                    val p = node?.userObject as? SvdPeripheral
                    if (p != null) peripheralsToRefresh.add(p)
                }
            }
            for (peripheral in peripheralsToRefresh) {
                readPeripheralRegisters(peripheral, includeSideEffectRegisters = false)
            }
        }
    }

    fun onTargetRunning() {
        ApplicationManager.getApplication().invokeLater {
            statusLine.setRunning(true)
        }
    }

    private fun loadSvdFromFile(path: String) {
        val f = File(path)
        if (!f.isFile) {
            Messages.showWarningDialog(project, message("periph.svd.missing", path), message("periph.svd.failed"))
            return
        }
        Thread({
            try {
                val device = SvdParser.parse(f)
                ApplicationManager.getApplication().invokeLater {
                    currentSvdDevice = device
                    statusLabel.text = message("periph.svd.count", device.name, device.peripherals.size)
                    rebuildSvdTree()
                }
            } catch (t: Throwable) {
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, message("periph.svd.parse", t.message), message("periph.svd.error"))
                }
            }
        }, "probe-rs-svd-loader").apply { isDaemon = true; start() }
    }

    private fun loadBuiltInPreset() {
        val device = SvdParser.parse(BuiltInSvdPresets.STM32F4_CORTEX_M4_SVD)
        currentSvdDevice = device
        statusLabel.text = message("periph.preset.count", device.peripherals.size)
        rebuildSvdTree()
    }

    private fun rebuildSvdTree() {
        rootNode.removeAllChildren()
        val dev = currentSvdDevice ?: run {
            treeModel.reload()
            return
        }
        val query = filterField.text.trim().lowercase()
        for (p in dev.peripherals.sortedBy { it.baseAddress }) {
            val matchingRegs = if (query.isEmpty() || p.name.lowercase().contains(query)) {
                p.registers
            } else {
                p.registers.filter {
                    it.name.lowercase().contains(query) || it.description.lowercase().contains(query)
                }
            }
            if (matchingRegs.isEmpty() && query.isNotEmpty()) continue

            val pNode = DefaultMutableTreeNode(p)
            for (r in matchingRegs.sortedBy { it.addressOffset }) {
                val rNode = DefaultMutableTreeNode(PeripheralRegEntry(p, r))
                for (f in r.fields.sortedBy { it.bitOffset }) {
                    rNode.add(DefaultMutableTreeNode(PeripheralFieldEntry(p, r, f)))
                }
                pNode.add(rNode)
            }
            rootNode.add(pNode)
        }
        treeModel.reload()
    }

    private fun readSelectedTreeItem(includeSideEffectRegisters: Boolean) {
        val node = svdTree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
        when (val uo = node.userObject) {
            is SvdPeripheral -> readPeripheralRegisters(uo, includeSideEffectRegisters)
            is PeripheralRegEntry -> readSingleRegister(uo.peripheral, uo.register, allowSideEffects = includeSideEffectRegisters)
            is PeripheralFieldEntry -> readSingleRegister(uo.peripheral, uo.register, allowSideEffects = includeSideEffectRegisters)
        }
    }

    private fun readPeripheralRegisters(peripheral: SvdPeripheral, includeSideEffectRegisters: Boolean) {
        for (reg in peripheral.registers) {
            if (!reg.access.isReadable) continue
            if (reg.hasReadSideEffects && !includeSideEffectRegisters) continue
            readSingleRegister(peripheral, reg, allowSideEffects = includeSideEffectRegisters)
        }
    }

    private fun readSingleRegister(peripheral: SvdPeripheral, register: SvdRegister, allowSideEffects: Boolean) {
        if (!register.access.isReadable) {
            statusLabel.text = message("periph.wo.register", peripheral.name, register.name)
            return
        }
        if (register.hasReadSideEffects && !allowSideEffects) {
            return
        }
        val addr = peripheral.absoluteAddress(register)
        val addrHex = formatHexAddress(addr, padDigits = 1)
        val expectedBytes = register.byteSize.coerceIn(1, 8)
        dapClient.readMemory(addrHex, expectedBytes).whenComplete { res, err ->
            ApplicationManager.getApplication().invokeLater {
                if (err != null || res == null || res.data.size < expectedBytes) {
                    statusLabel.text = message("periph.read.failed", err?.cause?.message ?: err?.message ?: message("periph.read.incomplete"))
                    return@invokeLater
                }
                val value = decodeLittleEndian(res.data)
                val prev = cachedRegisterValues.put(addr, value)
                if (prev != null && prev != value) {
                    changedRegisterAddresses.add(addr)
                } else {
                    changedRegisterAddresses.remove(addr)
                }
                statusLabel.text = "${peripheral.name}.${register.name} = ${formatHexAddress(value)}"
                svdTree.repaint()
            }
        }
    }

    private fun writeSelectedRegisterOrField() {
        val node = svdTree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
        val parsedInput = parseNumericLiteral(writeValueField.text) ?: run {
            Messages.showWarningDialog(project, message("periph.number.invalid"), message("periph.format.error"))
            return
        }

        when (val uo = node.userObject) {
            is PeripheralRegEntry -> {
                if (!uo.register.access.isWritable) {
                    Messages.showWarningDialog(project, message("periph.ro.register", uo.register.name), message("periph.ro"))
                    return
                }
                val addr = uo.peripheral.absoluteAddress(uo.register)
                writeRegisterValue(uo.peripheral, uo.register, addr, parsedInput)
            }
            is PeripheralFieldEntry -> {
                if (!uo.register.access.isWritable || uo.field.access?.isWritable == false) {
                    Messages.showWarningDialog(project, message("periph.ro.field"), message("periph.ro"))
                    return
                }
                if (!uo.register.access.isReadable) {
                    Messages.showWarningDialog(
                        project,
                        message("periph.wo.field", uo.register.name),
                        message("periph.wo.title")
                    )
                    return
                }
                if (uo.register.hasReadSideEffects) {
                    val ok = Messages.showYesNoDialog(
                        project,
                        message("periph.side.confirm", uo.register.name, uo.register.readAction),
                        message("periph.side.title"),
                        Messages.getWarningIcon()
                    )
                    if (ok != Messages.YES) return
                }
                val addr = uo.peripheral.absoluteAddress(uo.register)
                val expectedBytes = uo.register.byteSize.coerceIn(1, 8)
                dapClient.readMemory(formatHexAddress(addr, padDigits = 1), expectedBytes).whenComplete { res, err ->
                    ApplicationManager.getApplication().invokeLater {
                        if (err != null || res == null || res.data.size < expectedBytes) {
                            statusLabel.text = message("periph.rmw.failed", err?.cause?.message ?: err?.message)
                            return@invokeLater
                        }
                        val current = decodeLittleEndian(res.data)
                        val updated = uo.field.apply(current, parsedInput)
                        writeRegisterValue(uo.peripheral, uo.register, addr, updated)
                    }
                }
            }
            else -> Messages.showInfoMessage(project, message("periph.select"), message("periph.select.title"))
        }
    }

    private fun writeRegisterValue(peripheral: SvdPeripheral, register: SvdRegister, addr: Long, newValue: Long) {
        val bytes = encodeLittleEndian(newValue, register.byteSize.coerceIn(1, 8))
        dapClient.writeMemory(formatHexAddress(addr, padDigits = 1), bytes).whenComplete { _, err ->
            ApplicationManager.getApplication().invokeLater {
                if (err != null) {
                    statusLabel.text = message("periph.write.failed", err.cause?.message ?: err.message)
                } else {
                    cachedRegisterValues[addr] = newValue
                    changedRegisterAddresses.add(addr)
                    statusLabel.text = message("periph.write.result", formatHexAddress(newValue), peripheral.name, register.name)
                    svdTree.repaint()
                }
            }
        }
    }

    private inner class CoreRegisterTableModel : AbstractTableModel() {
        private val cols = arrayOf(message("periph.register"), message("periph.value"), message("periph.change"))
        private var rows: List<DapVariable> = emptyList()

        fun setRegisters(list: List<DapVariable>) {
            rows = list
            fireTableDataChanged()
        }

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]
        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean =
            columnIndex == 1 && regScopeVariablesRef > 0 && dapClient.capabilities.supportsSetVariable

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val r = rows[rowIndex]
            return when (columnIndex) {
                0 -> r.name
                1 -> r.value
                2 -> if (r.name in changedCoreNames) message("periph.changed") else ""
                else -> ""
            }
        }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex != 1) return
            val newVal = aValue?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val reg = rows[rowIndex]
            dapClient.setVariable(regScopeVariablesRef, reg.name, newVal).whenComplete { updated, err ->
                ApplicationManager.getApplication().invokeLater {
                    if (err == null && updated != null) {
                        rows = rows.toMutableList().also { it[rowIndex] = updated }
                        changedCoreNames.add(reg.name)
                        fireTableRowsUpdated(rowIndex, rowIndex)
                    } else {
                        statusLabel.text = message("periph.set.failed", err?.cause?.message ?: err?.message)
                    }
                }
            }
        }
    }

    private data class PeripheralRegEntry(val peripheral: SvdPeripheral, val register: SvdRegister)
    private data class PeripheralFieldEntry(val peripheral: SvdPeripheral, val register: SvdRegister, val field: SvdField)

    companion object {
        fun formatHexAddress(value: Long, padDigits: Int = 8): String =
            "0x" + value.toULong().toString(16).uppercase().padStart(padDigits, '0')

        fun parseNumericLiteral(input: String): Long? {
            val clean = input.trim().replace("_", "")
            return when {
                clean.startsWith("0x", ignoreCase = true) -> clean.substring(2).toULongOrNull(16)?.toLong()
                clean.startsWith("0b", ignoreCase = true) -> clean.substring(2).toULongOrNull(2)?.toLong()
                else -> clean.toULongOrNull(10)?.toLong()
            }
        }

        fun decodeLittleEndian(bytes: ByteArray): Long {
            var res = 0L
            for (i in bytes.indices.take(8)) {
                res = res or ((bytes[i].toLong() and 0xFFL) shl (i * 8))
            }
            return res
        }

        fun encodeLittleEndian(value: Long, byteCount: Int): ByteArray {
            val out = ByteArray(byteCount)
            for (i in 0 until byteCount) {
                out[i] = ((value ushr (i * 8)) and 0xFFL).toByte()
            }
            return out
        }
    }
}

internal class PeripheralStatusLine : JPanel(BorderLayout()) {
    val target = JBLabel(message("periph.connecting")).apply { font = font.deriveFont(Font.BOLD) }
    val lastOperation = JBLabel(message("periph.ready")).apply { horizontalAlignment = SwingConstants.TRAILING }

    init {
        add(target, BorderLayout.WEST)
        add(lastOperation, BorderLayout.CENTER)
    }

    fun setRunning(running: Boolean) {
        target.text = if (running) message("periph.running") else message("periph.halted")
        target.foreground = if (running) JBColor(0x166534, 0x81CB8B) else JBColor(0x895A00, 0xF1C76A)
    }
}

internal class CoreRegisterRenderer : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(
        table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
    ): Component {
        super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
        val changed = table.model.getValueAt(table.convertRowIndexToModel(row), 2)?.toString()?.isNotEmpty() == true
        foreground = when {
            isSelected -> table.selectionForeground
            changed -> JBColor(0xAF2635, 0xFF838C)
            else -> table.foreground
        }
        font = if (changed) table.font.deriveFont(Font.BOLD) else table.font
        return this
    }
}
