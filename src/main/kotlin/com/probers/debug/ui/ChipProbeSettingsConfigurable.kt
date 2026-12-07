package com.probers.debug.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.TitledSeparator
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.cli.ProbeRsToolchainSettings
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.model.ProbeRsToolchainMode
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.io.File
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

class ChipProbeSettingsConfigurable(private val project: Project) : SearchableConfigurable {

    private val dotEnvFileField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle("选择工程 .env 环境变量文件")
        )
        (textField as? JBTextField)?.emptyText?.text = "留空则自动读取工程 / Cargo 工作区下的 .env 文件；也可指定额外 .env 文件"
    }

    private val envTableModel = object : DefaultTableModel(arrayOf("变量名 (Key)", "变量值 (Value)"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = true
    }
    private val envTable = JBTable(envTableModel).apply {
        emptyText.text = "点击 + 添加环境变量（与 .env 共存，同名冲突时覆盖 .env）"
        rowHeight = JBUI.scale(24)
        putClientProperty("terminateEditOnFocusLost", java.lang.Boolean.TRUE)
    }

    private val terminalGuideCheck = JBCheckBox(
        "启动终端时提示并提供环境说明快捷入口",
        true
    )

    // Toolchain controls
    private val toolchainModeCombo = ComboBox(ProbeRsToolchainMode.entries.toTypedArray())
    private val customProbePathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle("选择自定义独立安装的 probe-rs 可执行文件")
        )
        (textField as? JBTextField)?.emptyText?.text = "例如 /home/user/.cargo/bin/probe-rs"
    }
    private val toolchainStatusLabel = JBLabel("正在检测当前 probe-rs 工具链状态...")
    private val effectivePathField = JBTextField(20).apply {
        isEditable = false
        accessibleContext.accessibleName = "生效的 probe-rs 路径"
    }
    private val downloadManagedButton = JButton("下载 / 更新...", AllIcons.Actions.Download)
    private val refreshToolchainButton = JButton("刷新状态", AllIcons.Actions.Refresh)

    override fun getId(): String = ID

    override fun getDisplayName(): String = "ChipProbe Debugger"

    override fun createComponent(): JComponent {
        toolchainModeCombo.addActionListener {
            updateToolchainComponentStates()
            refreshToolchainStatusAsync()
        }
        refreshToolchainButton.addActionListener { refreshToolchainStatusAsync() }
        downloadManagedButton.addActionListener {
            ProbeRsHardwareDialogs.downloadManagedProbeRsWithModalProgress(project) {
                toolchainModeCombo.selectedItem = ProbeRsToolchainMode.IDE_MANAGED
                refreshToolchainStatusAsync()
            }
        }

        val tablePanel = ToolbarDecorator.createDecorator(envTable)
            .setAddAction {
                stopTableEditing()
                envTableModel.addRow(arrayOf("", ""))
                val row = envTableModel.rowCount - 1
                envTable.setRowSelectionInterval(row, row)
                envTable.editCellAt(row, 0)
            }
            .setRemoveAction {
                stopTableEditing()
                val rows = envTable.selectedRows.sortedDescending()
                for (r in rows) {
                    if (r in 0 until envTableModel.rowCount) {
                        envTableModel.removeRow(r)
                    }
                }
            }
            .disableUpDownActions()
            .createPanel().apply {
                preferredSize = JBUI.size(260, 150)
            }

        val openGuideLink = ActionLink("打开终端环境说明文件 (terminal-env-guide.md)") {
            val svc = project.getService(ChipProbeProjectEnvService::class.java)
            svc.refresh { guideFile ->
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(guideFile)
                if (vf != null) {
                    OpenFileDescriptor(project, vf).navigate(true)
                } else {
                    Messages.showInfoMessage(project, "说明文件路径: ${guideFile.absolutePath}", "终端环境说明")
                }
            }
        }

        val toolchainActions = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0)).apply {
            add(downloadManagedButton)
            add(refreshToolchainButton)
        }

        val helpLabel = JBTextArea(
            "工程 .env 与手动变量将同步至终端、Cargo、Rust Check/Fmt 和 ChipProbe。同名时手动变量优先。"
        ).apply {
            isEditable = false
            isFocusable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            columns = 24
            font = UIUtil.getLabelFont()
            foreground = UIUtil.getContextHelpForeground()
        }

        val form = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("IDE 与终端环境变量"))
            .addComponent(helpLabel)
            .addVerticalGap(4)
            .addLabeledComponent(".env 文件 (可选):", dotEnvFileField)
            .addComponent(tablePanel)
            .addComponent(terminalGuideCheck)
            .addComponent(openGuideLink)
            .addVerticalGap(10)
            .addComponent(TitledSeparator("probe-rs 工具链"))
            .addLabeledComponent("工具链方案:", toolchainModeCombo)
            .addLabeledComponent("自定义可执行文件:", customProbePathField)
            .addLabeledComponent("当前生效状态:", toolchainStatusLabel)
            // FormBuilder leaves a text field with a column count at its preferred width.
            // The panel fills the row while the field's preferred width stays independent of the path.
            .addLabeledComponent(JBLabel("生效路径:").apply { labelFor = effectivePathField }, JPanel(BorderLayout()).apply {
                add(effectivePathField, BorderLayout.CENTER)
            })
            .addComponent(toolchainActions)
            .panel

        form.border = JBUI.Borders.empty(8)
        reset()
        return JPanel(BorderLayout()).apply {
            add(form, BorderLayout.NORTH)
        }
    }

    private fun stopTableEditing() {
        if (envTable.isEditing) {
            envTable.cellEditor?.stopCellEditing()
        }
    }

    private fun collectTableEnvs(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (i in 0 until envTableModel.rowCount) {
            val k = (envTableModel.getValueAt(i, 0) as? String)?.trim().orEmpty()
            val v = (envTableModel.getValueAt(i, 1) as? String).orEmpty()
            if (k.isNotEmpty()) {
                out[k] = v
            }
        }
        return out
    }

    private fun updateToolchainComponentStates() {
        val tcMode = toolchainModeCombo.selectedItem as? ProbeRsToolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
        customProbePathField.isEnabled = tcMode == ProbeRsToolchainMode.CUSTOM_PATH
    }

    private fun refreshToolchainStatusAsync() {
        val tcMode = toolchainModeCombo.selectedItem as? ProbeRsToolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
        val probeToken = when (tcMode) {
            ProbeRsToolchainMode.CUSTOM_PATH -> customProbePathField.text.trim().ifEmpty { "probe-rs" }
            ProbeRsToolchainMode.IDE_MANAGED -> ProbeRsToolchainManager.MANAGED_SENTINEL
            ProbeRsToolchainMode.AUTO_OR_MANAGED -> "probe-rs"
        }
        toolchainStatusLabel.text = "正在检测 probe-rs 状态..."
        toolchainStatusLabel.icon = null
        effectivePathField.text = ""
        effectivePathField.toolTipText = null
        toolchainStatusLabel.foreground = UIUtil.getLabelForeground()
        val baseDir = project.basePath?.let(::File)
        Thread({
            val status = ProbeRsToolchainManager.inspectStatus(probeToken, baseDir = baseDir)
            ApplicationManager.getApplication().invokeLater({
                if (status.exists) {
                    val ver = status.versionText ?: "可执行文件就绪"
                    toolchainStatusLabel.icon = AllIcons.General.InspectionsOK
                    toolchainStatusLabel.foreground = JBColor(0x1E7E34, 0x57A64A)
                    toolchainStatusLabel.text = "$ver (${status.sourceLabel})"
                    effectivePathField.text = status.resolvedPath
                    effectivePathField.caretPosition = 0
                    effectivePathField.toolTipText = status.resolvedPath
                } else {
                    toolchainStatusLabel.icon = AllIcons.General.Warning
                    toolchainStatusLabel.foreground = JBColor(0xB36B00, 0xE0A82E)
                    toolchainStatusLabel.text = "未找到 probe-rs"
                }
            }, ModalityState.any())
        }, "chipprobe-settings-toolchain-check").apply { isDaemon = true; start() }
    }

    override fun isModified(): Boolean {
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        if (dotEnvFileField.text.trim() != envSvc.dotEnvFilePath) return true
        if (terminalGuideCheck.isSelected != envSvc.showTerminalGuideNotice) return true
        if (envTable.isEditing) {
            val original = envTable.getValueAt(envTable.editingRow, envTable.editingColumn)
            if (envTable.cellEditor.cellEditorValue != original) return true
        }
        if (collectTableEnvs() != envSvc.manualEnvs) return true

        val tcSvc = ProbeRsToolchainSettings.getInstanceOrNull()
        if (tcSvc != null) {
            val selectedTcMode = toolchainModeCombo.selectedItem as? ProbeRsToolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
            if (selectedTcMode != tcSvc.toolchainMode) return true
            if (customProbePathField.text.trim() != tcSvc.customExecutablePath) return true
        }
        return false
    }

    override fun apply() {
        stopTableEditing()
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        envSvc.updateConfiguration(
            dotEnvFilePath = dotEnvFileField.text.trim(),
            manualEnvs = collectTableEnvs(),
            showTerminalGuideNotice = terminalGuideCheck.isSelected
        )

        ProbeRsToolchainSettings.getInstanceOrNull()?.apply {
            toolchainMode = toolchainModeCombo.selectedItem as? ProbeRsToolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
            customExecutablePath = customProbePathField.text.trim()
        }
        refreshToolchainStatusAsync()
    }

    override fun reset() {
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        dotEnvFileField.text = envSvc.dotEnvFilePath
        terminalGuideCheck.isSelected = envSvc.showTerminalGuideNotice

        stopTableEditing()
        envTableModel.rowCount = 0
        for ((k, v) in envSvc.manualEnvs) {
            envTableModel.addRow(arrayOf(k, v))
        }

        val tcSvc = ProbeRsToolchainSettings.getInstanceOrNull()
        toolchainModeCombo.selectedItem = tcSvc?.toolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
        customProbePathField.text = tcSvc?.customExecutablePath.orEmpty()
        updateToolchainComponentStates()
        refreshToolchainStatusAsync()
    }

    companion object {
        const val ID = "io.github.griskzx.chipprobe.settings"

        fun openSettingsDialog(project: Project) {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, ChipProbeSettingsConfigurable::class.java)
        }
    }
}
