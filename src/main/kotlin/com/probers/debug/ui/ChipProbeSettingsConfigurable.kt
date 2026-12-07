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
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.cli.ProbeRsToolchainSettings
import com.probers.debug.env.ChipProbeEnvMode
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.model.ProbeRsToolchainMode
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.io.File
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

/**
 * Unified Project & Toolchain Settings page (`Settings -> Tools -> ChipProbe Debugger`):
 * 1. Aligns environment variables across the entire IDE (Terminal, Rust, Rust External Linters, Rustfmt, and ChipProbe)
 *    with explicit mode & priority control (`手动输入 > .env`, `仅手动输入 (.env 无效)`, `仅 .env 文件`, `关闭全局同步`).
 * 2. Provides Node.js-style `probe-rs` toolchain management (Auto-detect, 1-click IDE Managed Download, or Custom Path).
 */
class ChipProbeSettingsConfigurable(private val project: Project) : SearchableConfigurable {

    private val modeMergeRadio = JBRadioButton("合并使用（手动输入 > .env 文件，手动输入优先生效）", true)
    private val modeManualOnlyRadio = JBRadioButton("仅使用手动输入环境变量（此时 .env 文件无效）")
    private val modeDotEnvOnlyRadio = JBRadioButton("仅使用 .env 文件（忽略下方手动输入表格）")
    private val modeDisabledRadio = JBRadioButton("关闭全局环境同步（不修改 IDE 终端与 Rust 全局环境）")

    private val dotEnvFileField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle("选择工程 .env 环境变量文件")
        )
        (textField as? JBTextField)?.emptyText?.text = "留空则自动读取工程 / Cargo 工作区根目录下的 .env 文件"
    }

    private val envTableModel = object : DefaultTableModel(arrayOf("变量名 (Key)", "变量值 (Value)"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = true
    }
    private val envTable = JBTable(envTableModel).apply {
        emptyText.text = "点击 + 添加手动环境变量（优先级高于 .env 文件）"
        rowHeight = JBUI.scale(24)
        putClientProperty("terminateEditOnFocusLost", java.lang.Boolean.TRUE)
    }

    private val terminalGuideCheck = JBCheckBox(
        "启动 IDE 终端时自动生成并提示环境说明文件 (.idea/chipprobe/terminal-env-guide.md)",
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
    private val downloadManagedButton = JButton("一键下载 / 更新到 IDE...", AllIcons.Actions.Download)
    private val refreshToolchainButton = JButton("刷新状态", AllIcons.Actions.Refresh)

    override fun getId(): String = ID

    override fun getDisplayName(): String = "ChipProbe Debugger"

    override fun createComponent(): JComponent {
        val group = ButtonGroup()
        group.add(modeMergeRadio)
        group.add(modeManualOnlyRadio)
        group.add(modeDotEnvOnlyRadio)
        group.add(modeDisabledRadio)

        val modeListener: (java.awt.event.ActionEvent) -> Unit = { updateModeComponentStates() }
        modeMergeRadio.addActionListener(modeListener)
        modeManualOnlyRadio.addActionListener(modeListener)
        modeDotEnvOnlyRadio.addActionListener(modeListener)
        modeDisabledRadio.addActionListener(modeListener)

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
                preferredSize = Dimension(JBUI.scale(520), JBUI.scale(150))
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

        val toolchainTopRow = JPanel(BorderLayout(8, 0)).apply {
            add(toolchainModeCombo, BorderLayout.CENTER)
            val actions = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                border = JBUI.Borders.empty()
                add(downloadManagedButton)
                add(refreshToolchainButton)
            }
            add(actions, BorderLayout.EAST)
        }

        val helpLabel = JBLabel(
            "<html>提示：应用后会将计算出的环境变量无损追加同步至 <b>IDE 终端 (Terminal)</b>、" +
                "<b>Rust 全局工程</b>、<b>External Linters (check/clippy)</b>、<b>Rustfmt</b> 及 <b>ChipProbe</b>，" +
                "不会覆盖或丢失您原有的系统与其他自定义环境变量。</html>"
        ).apply {
            foreground = UIUtil.getContextHelpForeground()
        }

        val form = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("全局 IDE 与终端环境变量对齐"))
            .addComponent(modeMergeRadio)
            .addComponent(modeManualOnlyRadio)
            .addComponent(modeDotEnvOnlyRadio)
            .addComponent(modeDisabledRadio)
            .addVerticalGap(4)
            .addLabeledComponent(".env 文件路径:", dotEnvFileField)
            .addLabeledComponent("手动输入环境:", tablePanel)
            .addComponent(terminalGuideCheck)
            .addComponent(openGuideLink)
            .addVerticalGap(4)
            .addComponent(helpLabel)
            .addVerticalGap(10)
            .addComponent(TitledSeparator("probe-rs 工具链来源 (支持 IDE 自动下载或自定义独立安装)"))
            .addLabeledComponent("工具链方案:", toolchainTopRow)
            .addLabeledComponent("自定义可执行文件:", customProbePathField)
            .addLabeledComponent("当前生效状态:", toolchainStatusLabel)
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

    private fun selectedEnvMode(): ChipProbeEnvMode = when {
        modeManualOnlyRadio.isSelected -> ChipProbeEnvMode.MANUAL_ONLY
        modeDotEnvOnlyRadio.isSelected -> ChipProbeEnvMode.DOTENV_ONLY
        modeDisabledRadio.isSelected -> ChipProbeEnvMode.DISABLED
        else -> ChipProbeEnvMode.MANUAL_OVERRIDES_DOTENV
    }

    private fun collectTableEnvs(): Map<String, String> {
        stopTableEditing()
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

    private fun updateModeComponentStates() {
        val mode = selectedEnvMode()
        val enabled = mode != ChipProbeEnvMode.DISABLED
        dotEnvFileField.isEnabled = enabled && mode != ChipProbeEnvMode.MANUAL_ONLY
        envTable.isEnabled = enabled && mode != ChipProbeEnvMode.DOTENV_ONLY
        terminalGuideCheck.isEnabled = enabled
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
        toolchainStatusLabel.foreground = UIUtil.getLabelForeground()
        val baseDir = project.basePath?.let(::File)
        Thread({
            val status = ProbeRsToolchainManager.inspectStatus(probeToken, baseDir = baseDir)
            ApplicationManager.getApplication().invokeLater({
                if (status.exists) {
                    val ver = status.versionText ?: "可执行文件就绪"
                    toolchainStatusLabel.icon = AllIcons.General.InspectionsOK
                    toolchainStatusLabel.foreground = JBColor(0x1E7E34, 0x57A64A)
                    toolchainStatusLabel.text = "$ver  [${status.sourceLabel}: ${status.resolvedPath}]"
                } else {
                    toolchainStatusLabel.icon = AllIcons.General.Warning
                    toolchainStatusLabel.foreground = JBColor(0xB36B00, 0xE0A82E)
                    toolchainStatusLabel.text = "未找到 probe-rs（可点击上方「一键下载 / 更新到 IDE...」自动安装）"
                }
            }, ModalityState.any())
        }, "chipprobe-settings-toolchain-check").apply { isDaemon = true; start() }
    }

    override fun isModified(): Boolean {
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        if (selectedEnvMode() != envSvc.mode) return true
        if (dotEnvFileField.text.trim() != envSvc.dotEnvFilePath) return true
        if (terminalGuideCheck.isSelected != envSvc.showTerminalGuideNotice) return true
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
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        envSvc.updateConfiguration(
            mode = selectedEnvMode(),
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
        when (envSvc.mode) {
            ChipProbeEnvMode.MANUAL_OVERRIDES_DOTENV -> modeMergeRadio.isSelected = true
            ChipProbeEnvMode.MANUAL_ONLY -> modeManualOnlyRadio.isSelected = true
            ChipProbeEnvMode.DOTENV_ONLY -> modeDotEnvOnlyRadio.isSelected = true
            ChipProbeEnvMode.DISABLED -> modeDisabledRadio.isSelected = true
        }
        dotEnvFileField.text = envSvc.dotEnvFilePath
        terminalGuideCheck.isSelected = envSvc.showTerminalGuideNotice

        stopTableEditing()
        envTableModel.rowCount = 0
        for ((k, v) in envSvc.manualEnvs) {
            envTableModel.addRow(arrayOf(k, v))
        }
        updateModeComponentStates()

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
