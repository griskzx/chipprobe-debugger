package com.probers.debug.ui

import com.probers.debug.xdebug.ChipProbeSteppingSettings

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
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
import com.intellij.openapi.util.Disposer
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
import com.probers.debug.i18n.ChipProbeBundle
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.i18n.ChipProbeLanguage
import com.probers.debug.i18n.ChipProbeLanguageSettings
import com.probers.debug.model.ProbeRsToolchainMode
import java.awt.BorderLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.io.File
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.DefaultListCellRenderer
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

class ChipProbeSettingsConfigurable(private val project: Project) : SearchableConfigurable {

    private val languageSettings get() = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
    private val stepIntoLibraries = JBCheckBox(message("tier3.step.filter"))
    private val stepIntoLibrariesHelp = JBTextArea(message("tier3.step.filter.help")).apply {
        isEditable = false
        isFocusable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        columns = 24
        font = UIUtil.getLabelFont()
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(0, 24, 2, 0)
    }
    private val languageCombo = ComboBox(ChipProbeLanguage.entries.toTypedArray()).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focused: Boolean) =
                super.getListCellRendererComponent(list, when (value) {
                    ChipProbeLanguage.FOLLOW_IDE -> message("settings.language.follow")
                    ChipProbeLanguage.SIMPLIFIED_CHINESE -> message("settings.language.zh")
                    ChipProbeLanguage.ENGLISH -> message("settings.language.en")
                    else -> ""
                }, index, selected, focused)
        }
    }
    private var panel: JPanel? = null
    private var lifetime: Disposable? = null
    private var statusRevision = 0L
    private val textBindings = mutableListOf<() -> Unit>()

    private val envDescriptor = FileChooserDescriptorFactory.singleFile()
    private val executableDescriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
    private val dotEnvFileField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, envDescriptor)
    }

    private val envTableModel = object : DefaultTableModel(arrayOf(message("settings.env.key"), message("settings.env.value")), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = true
    }
    private val envTable = JBTable(envTableModel).apply {
        emptyText.text = message("settings.env.empty")
        rowHeight = JBUI.scale(24)
        putClientProperty("terminateEditOnFocusLost", java.lang.Boolean.TRUE)
    }

    private val terminalGuideCheck = JBCheckBox(
        message("settings.env.notice"),
        true
    )

    // Toolchain controls
    private val toolchainModeCombo = ComboBox(ProbeRsToolchainMode.entries.toTypedArray())
    private val customProbePathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, executableDescriptor)
    }
    private val toolchainStatusLabel = JBLabel(message("settings.tools.detecting"))
    private val effectivePathField = JBTextField(20).apply {
        isEditable = false
        accessibleContext.accessibleName = message("settings.exe.accessible")
    }
    private val downloadManagedButton = JButton(message("settings.tools.download"), AllIcons.Actions.Download)
    private val refreshToolchainButton = JButton(message("settings.tools.refresh"), AllIcons.Actions.Refresh)

    override fun getId(): String = ID

    override fun getDisplayName(): String = "ChipProbe Debugger"

    init {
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
    }

    override fun createComponent(): JComponent {
        panel?.let { return it }
        fun label(key: String) = JBLabel().apply {
            textBindings.add { text = message(key) }
        }
        fun section(key: String) = TitledSeparator().apply {
            textBindings.add { text = message(key) }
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

        val openGuideLink = ActionLink(message("settings.env.guide")) {
            val svc = project.getService(ChipProbeProjectEnvService::class.java)
            svc.refresh(requireGuide = true) { guideFile ->
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(guideFile)
                if (vf != null) {
                    OpenFileDescriptor(project, vf).navigate(true)
                } else {
                    Messages.showInfoMessage(project, message("settings.env.file", guideFile.absolutePath), message("settings.env.guide.title"))
                }
            }
        }

        val toolchainActions = JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.emptyTop(2)
            add(downloadManagedButton, GridBagConstraints().apply {
                gridx = 0
                gridy = 0
                anchor = GridBagConstraints.WEST
            })
            add(refreshToolchainButton, GridBagConstraints().apply {
                gridx = 1
                gridy = 0
                anchor = GridBagConstraints.WEST
                insets = JBUI.insetsLeft(6)
            })
            add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
                gridx = 2
                gridy = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
            })
        }

        val helpLabel = JBTextArea(
            message("settings.env.help")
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
            .addLabeledComponent(label("settings.language"), languageCombo)
            .addComponent(stepIntoLibraries)
            .addComponent(stepIntoLibrariesHelp)
            .addVerticalGap(8)
            .addComponent(section("settings.env.title"))
            .addComponent(helpLabel)
            .addVerticalGap(4)
            .addLabeledComponent(label("settings.env.path"), dotEnvFileField)
            .addComponent(tablePanel)
            .addComponent(terminalGuideCheck)
            .addComponent(openGuideLink)
            .addVerticalGap(10)
            .addComponent(section("settings.tools.title"))
            .addLabeledComponent(label("settings.tools.mode"), toolchainModeCombo)
            .addLabeledComponent(label("settings.exe.custom"), customProbePathField)
            .addLabeledComponent(label("settings.tools.status"), toolchainStatusLabel)
            // FormBuilder leaves a text field with a column count at its preferred width.
            // The panel fills the row while the field's preferred width stays independent of the path.
            .addLabeledComponent(label("settings.exe.path").apply { labelFor = effectivePathField }, JPanel(BorderLayout()).apply {
                add(effectivePathField, BorderLayout.CENTER)
            })
            .addComponent(toolchainActions)
            .panel

        form.border = JBUI.Borders.empty(8)
        textBindings.add {
            envDescriptor.withTitle(message("settings.env.choose"))
            executableDescriptor.withTitle(message("settings.exe.choose"))
            (dotEnvFileField.textField as? JBTextField)?.emptyText?.text = message("settings.env.hint")
            (customProbePathField.textField as? JBTextField)?.emptyText?.text = message("settings.exe.hint")
            envTable.columnModel.getColumn(0).headerValue = message("settings.env.key")
            envTable.columnModel.getColumn(1).headerValue = message("settings.env.value")
            envTable.tableHeader.repaint()
            envTable.emptyText.text = message("settings.env.empty")
            effectivePathField.accessibleContext.accessibleName = message("settings.exe.accessible")
            terminalGuideCheck.text = message("settings.env.notice")
            stepIntoLibraries.text = message("tier3.step.filter")
            stepIntoLibrariesHelp.text = message("tier3.step.filter.help")
            downloadManagedButton.text = message("settings.tools.download")
            refreshToolchainButton.text = message("settings.tools.refresh")
            openGuideLink.text = message("settings.env.guide")
            helpLabel.text = message("settings.env.help")
            languageCombo.selectedItem = languageSettings.language
            languageCombo.repaint()
            val metrics = toolchainModeCombo.getFontMetrics(toolchainModeCombo.font)
            toolchainModeCombo.prototypeDisplayValue = null
            toolchainModeCombo.prototypeDisplayValue = ProbeRsToolchainMode.entries.maxBy { metrics.stringWidth(it.displayName) }
            toolchainModeCombo.repaint()
        }
        textBindings.forEach { it() }
        lifetime = Disposer.newDisposable().also { owner ->
            ChipProbeBundle.subscribe(owner) {
                textBindings.forEach { it() }
                refreshToolchainStatusAsync()
                form.revalidate()
                form.repaint()
            }
        }
        reset()
        return JPanel(BorderLayout()).apply {
            add(form, BorderLayout.NORTH)
        }.also { panel = it }
    }

    override fun disposeUIResources() {
        statusRevision++
        lifetime?.let(Disposer::dispose)
        lifetime = null
        textBindings.clear()
        panel = null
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
        val request = ++statusRevision
        val tcMode = toolchainModeCombo.selectedItem as? ProbeRsToolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
        val probeToken = when (tcMode) {
            ProbeRsToolchainMode.CUSTOM_PATH -> customProbePathField.text.trim().ifEmpty { "probe-rs" }
            ProbeRsToolchainMode.IDE_MANAGED -> ProbeRsToolchainManager.MANAGED_SENTINEL
            ProbeRsToolchainMode.AUTO_OR_MANAGED -> "probe-rs"
        }
        toolchainStatusLabel.text = message("settings.tools.check")
        toolchainStatusLabel.icon = null
        effectivePathField.text = ""
        effectivePathField.toolTipText = null
        toolchainStatusLabel.foreground = UIUtil.getLabelForeground()
        val baseDir = project.basePath?.let(::File)
        ApplicationManager.getApplication().executeOnPooledThread {
            val status = ProbeRsToolchainManager.inspectStatus(probeToken, baseDir = baseDir)
            ApplicationManager.getApplication().invokeLater({
                if (request != statusRevision || project.isDisposed) return@invokeLater
                if (status.exists) {
                    val ver = status.versionText ?: message("settings.exe.ready")
                    toolchainStatusLabel.icon = AllIcons.General.InspectionsOK
                    toolchainStatusLabel.foreground = JBColor(0x1E7E34, 0x57A64A)
                    toolchainStatusLabel.text = "$ver (${status.sourceLabel})"
                    effectivePathField.text = status.resolvedPath
                    effectivePathField.caretPosition = 0
                    effectivePathField.toolTipText = status.resolvedPath
                } else {
                    toolchainStatusLabel.icon = AllIcons.General.Warning
                    toolchainStatusLabel.foreground = JBColor(0xB36B00, 0xE0A82E)
                    toolchainStatusLabel.text = message("settings.exe.missing")
                }
            }, ModalityState.any())
        }
    }

    override fun isModified(): Boolean {
        if (stepIntoLibraries.isSelected != ChipProbeSteppingSettings.get().stepIntoLibraries) return true
        if (languageCombo.selectedItem != languageSettings.language) return true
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
        ChipProbeSteppingSettings.get().stepIntoLibraries = stepIntoLibraries.isSelected
        stopTableEditing()
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        val path = dotEnvFileField.text.trim()
        val variables = collectTableEnvs()
        if (path != envSvc.dotEnvFilePath || variables != envSvc.manualEnvs ||
            terminalGuideCheck.isSelected != envSvc.showTerminalGuideNotice) {
            envSvc.updateConfiguration(path, variables, terminalGuideCheck.isSelected)
        }

        ProbeRsToolchainSettings.getInstanceOrNull()?.apply {
            toolchainMode = toolchainModeCombo.selectedItem as? ProbeRsToolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
            customExecutablePath = customProbePathField.text.trim()
        }
        val language = languageCombo.selectedItem as ChipProbeLanguage
        if (language == languageSettings.language) refreshToolchainStatusAsync() else languageSettings.select(language)
    }

    override fun reset() {
        stepIntoLibraries.isSelected = ChipProbeSteppingSettings.get().stepIntoLibraries
        languageCombo.selectedItem = languageSettings.language
        val envSvc = project.getService(ChipProbeProjectEnvService::class.java)
        if (dotEnvFileField.text != envSvc.dotEnvFilePath) dotEnvFileField.text = envSvc.dotEnvFilePath
        terminalGuideCheck.isSelected = envSvc.showTerminalGuideNotice

        stopTableEditing()
        envTableModel.rowCount = 0
        for ((k, v) in envSvc.manualEnvs) {
            envTableModel.addRow(arrayOf(k, v))
        }

        val tcSvc = ProbeRsToolchainSettings.getInstanceOrNull()
        toolchainModeCombo.selectedItem = tcSvc?.toolchainMode ?: ProbeRsToolchainMode.AUTO_OR_MANAGED
        val path = tcSvc?.customExecutablePath.orEmpty()
        if (customProbePathField.text != path) customProbePathField.text = path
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
