package com.probers.debug.xdebug

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.Icon
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel

class ProbeRsLineBreakpointType : XLineBreakpointType<XBreakpointProperties<*>>(
    "probe-rs-line",
    message("bp.line.type")
) {
    private val supportedExtensions = setOf("rs", "s", "asm", "c", "cc", "cpp", "h", "hpp")

    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null

    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean {
        val ext = file.extension?.lowercase() ?: return false
        if (ext !in supportedExtensions) return false
        val doc = FileDocumentManager.getInstance().getDocument(file) ?: return false
        if (line < 0 || line >= doc.lineCount) return false
        val start = doc.getLineStartOffset(line)
        val end = doc.getLineEndOffset(line)
        val text = doc.charsSequence.subSequence(start, end).toString().trim()
        return text.isNotEmpty() && !text.startsWith("//")
    }

    override fun getPriority(): Int = 150
}

class ProbeRsFunctionBreakpointProperties(
    @Attribute("functionName")
    var functionName: String = ""
) : XBreakpointProperties<ProbeRsFunctionBreakpointProperties>() {
    @Transient
    var runtimeStatusNote: String? = null

    override fun getState(): ProbeRsFunctionBreakpointProperties = this
    override fun loadState(state: ProbeRsFunctionBreakpointProperties) {
        this.functionName = state.functionName
    }
}

class ProbeRsFunctionBreakpointType :
    XBreakpointType<XBreakpoint<ProbeRsFunctionBreakpointProperties>, ProbeRsFunctionBreakpointProperties>(
        "probe-rs-function",
        message("bp.function.type")
    ) {

    override fun getDisplayText(breakpoint: XBreakpoint<ProbeRsFunctionBreakpointProperties>): String {
        val fn = breakpoint.properties?.functionName?.ifBlank { message("bp.no.function") } ?: message("bp.no.function")
        val note = breakpoint.properties?.runtimeStatusNote?.let { " [$it]" } ?: ""
        return message("bp.function", fn, note)
    }

    override fun getEnabledIcon(): Icon = AllIcons.Debugger.Db_method_breakpoint
    override fun getDisabledIcon(): Icon = AllIcons.Debugger.Db_disabled_method_breakpoint
    override fun createProperties(): ProbeRsFunctionBreakpointProperties = ProbeRsFunctionBreakpointProperties()
    override fun isAddBreakpointButtonVisible(): Boolean = true

    override fun addBreakpoint(project: Project, parentComponent: JComponent?): XBreakpoint<ProbeRsFunctionBreakpointProperties>? {
        val dialog = SimpleInputDialog(
            project = project,
            title = message("bp.add.function"),
            labelText = message("bp.function.symbol"),
            defaultValue = "HardFault"
        )
        if (!dialog.showAndGet()) return null
        val fnName = dialog.inputValue.trim()
        if (fnName.isEmpty()) return null
        val props = ProbeRsFunctionBreakpointProperties(fnName)
        return XDebuggerManager.getInstance(project).breakpointManager.addBreakpoint(this, props)
    }
}

class ProbeRsWatchpointProperties(
    @Attribute("targetExpression")
    var targetExpression: String = "",
    @Attribute("accessType")
    var accessType: String = "write"
) : XBreakpointProperties<ProbeRsWatchpointProperties>() {
    @Transient
    var runtimeStatusNote: String? = null

    override fun getState(): ProbeRsWatchpointProperties = this
    override fun loadState(state: ProbeRsWatchpointProperties) {
        this.targetExpression = state.targetExpression
        this.accessType = state.accessType
    }
}

class ProbeRsWatchpointType :
    XBreakpointType<XBreakpoint<ProbeRsWatchpointProperties>, ProbeRsWatchpointProperties>(
        "probe-rs-watchpoint",
        message("bp.watch.type")
    ) {

    override fun getDisplayText(breakpoint: XBreakpoint<ProbeRsWatchpointProperties>): String {
        val expr = breakpoint.properties?.targetExpression?.ifBlank { message("bp.no.address") } ?: message("bp.no.address")
        val access = accessLabel(breakpoint.properties?.accessType ?: "write")
        val note = breakpoint.properties?.runtimeStatusNote?.let { " [$it]" } ?: ""
        return message("bp.watch", expr, access, note)
    }

    override fun getEnabledIcon(): Icon = AllIcons.Debugger.Db_watch
    override fun getDisabledIcon(): Icon = AllIcons.Debugger.Db_disabled_field_breakpoint
    override fun createProperties(): ProbeRsWatchpointProperties = ProbeRsWatchpointProperties()
    override fun isAddBreakpointButtonVisible(): Boolean = true

    override fun addBreakpoint(project: Project, parentComponent: JComponent?): XBreakpoint<ProbeRsWatchpointProperties>? {
        val dialog = WatchpointInputDialog(project)
        if (!dialog.showAndGet()) return null
        val expr = dialog.expression.trim()
        if (expr.isEmpty()) return null
        val props = ProbeRsWatchpointProperties(expr, dialog.accessType)
        return XDebuggerManager.getInstance(project).breakpointManager.addBreakpoint(this, props)
    }
}

private class SimpleInputDialog(
    project: Project,
    title: String,
    private val labelText: String,
    defaultValue: String
) : DialogWrapper(project) {
    private val inputField = JBTextField(defaultValue, 32)
    val inputValue: String get() = inputField.text

    init {
        this.title = title
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(GridBagLayout()).apply {
        val c = GridBagConstraints().apply {
            gridx = 0; gridy = 0; weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = Insets(4, 4, 4, 4)
        }
        add(JBLabel(labelText), c)
        c.gridy = 1
        add(inputField, c)
    }

    override fun getPreferredFocusedComponent(): JComponent = inputField
}

private fun accessLabel(mode: String) = when (mode) {
    "read" -> message("watch.read")
    "readWrite" -> message("watch.read.write")
    else -> message("watch.write")
}

private class WatchpointInputDialog(project: Project) : DialogWrapper(project) {
    private val exprField = JBTextField("0x20000000", 28)
    private val accessModes = listOf("write", "read", "readWrite")
    private val accessCombo = JComboBox(accessModes.map(::accessLabel).toTypedArray())

    val expression: String get() = exprField.text
    val accessType: String get() = accessModes[accessCombo.selectedIndex]

    init {
        title = message("bp.add.watch")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(GridBagLayout()).apply {
        val c = GridBagConstraints().apply {
            gridx = 0; gridy = 0; weightx = 0.0
            anchor = GridBagConstraints.WEST
            insets = Insets(4, 4, 4, 4)
        }
        add(JBLabel(message("bp.address")), c)
        c.gridx = 1; c.weightx = 1.0; c.fill = GridBagConstraints.HORIZONTAL
        add(exprField, c)

        c.gridx = 0; c.gridy = 1; c.weightx = 0.0; c.fill = GridBagConstraints.NONE
        add(JBLabel(message("bp.access")), c)
        c.gridx = 1; c.weightx = 1.0; c.fill = GridBagConstraints.HORIZONTAL
        add(accessCombo, c)
    }

    override fun getPreferredFocusedComponent(): JComponent = exprField
}
