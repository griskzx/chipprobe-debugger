package com.probers.debug.run

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Paths
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

class ProbeRsSettingsEditor(private val project: Project) : SettingsEditor<ProbeRsRunConfiguration>() {

    private val modeCombo = ComboBox(DebugSessionMode.entries.toTypedArray())
    private val probeExeField = JBTextField("probe-rs", 18)
    private val workDirField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener("选择 Cargo 嵌入式工程目录", null, project, FileChooserDescriptorFactory.createSingleFolderDescriptor())
    }
    private val chipField = JBTextField(18).apply {
        emptyText.text = "例如 STM32F439ZI, nRF52840_xxAA, esp32c3"
    }
    private val probeCombo = ComboBox<String>().apply { isEditable = true }
    private val protocolCombo = ComboBox(WireProtocol.entries.toTypedArray())
    private val speedSpinner = JSpinner(SpinnerNumberModel(4000, 50, 50000, 500))
    private val coreSpinner = JSpinner(SpinnerNumberModel(0, 0, 15, 1))

    private val buildBeforeCheck = JBCheckBox("启动前自动执行 cargo build", true)
    private val releaseCheck = JBCheckBox("--release 构建", false)
    private val cargoTargetField = JBTextField(18).apply {
        emptyText.text = "例如 thumbv7em-none-eabihf"
    }
    private val cargoBinField = JBTextField(14).apply {
        emptyText.text = "binary 名称"
    }
    private val elfPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener("选择编译生成的固件 ELF 文件", null, project, FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor())
        (textField as? JBTextField)?.emptyText?.text = "留空则按 Cargo Target / Bin / Profile 自动推导"
    }
    private val svdPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener("选择 CMSIS-SVD 文件 (.svd)", null, project, FileChooserDescriptorFactory.createSingleFileDescriptor("svd"))
        (textField as? JBTextField)?.emptyText?.text = "可选 (.svd 外设寄存器定义文件)"
    }

    private val connectUnderResetCheck = JBCheckBox("Connect under Reset (需硬件连接 NRST)", false)
    private val flashCheck = JBCheckBox("烧录固件 (Download)", true)
    private val haltAfterResetCheck = JBCheckBox("复位后停在启动入口 (__stext)", false)
    private val verifyCheck = JBCheckBox("烧录后校验 (Verify)", false)

    private val rttEnableCheck = JBCheckBox("启用 RTT 实时流", true)
    private val rttFormatCombo = ComboBox(RttDataFormat.entries.toTypedArray())
    private val rttTimestampCheck = JBCheckBox("主机时间戳", true)

    override fun createEditor(): JComponent {
        val probeRow = JPanel(BorderLayout(6, 0)).apply {
            add(probeCombo, BorderLayout.CENTER)
            add(JButton(AllIcons.Actions.Refresh).apply {
                toolTipText = "重新扫描已连接的调试探针"
                preferredSize = JBUI.size(28, 28)
                addActionListener { refreshProbeListAsync() }
            }, BorderLayout.EAST)
        }

        val chipRow = JPanel(BorderLayout(8, 0)).apply {
            add(chipField, BorderLayout.CENTER)
            add(ActionLink("从 .cargo/config.toml 自动填充") {
                autoDetectFromWorkspace()
            }, BorderLayout.EAST)
        }

        val wireRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            border = JBUI.Borders.empty()
            add(modeCombo)
            add(JBLabel("接口:"))
            add(protocolCombo)
            add(JBLabel("速率 (kHz):"))
            add(speedSpinner)
            add(JBLabel("Core:"))
            add(coreSpinner)
        }

        val buildRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            border = JBUI.Borders.empty()
            add(buildBeforeCheck)
            add(releaseCheck)
            add(JBLabel("Bin:"))
            add(cargoBinField)
            add(JBLabel("Target:"))
            add(cargoTargetField)
        }

        val flashRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            border = JBUI.Borders.empty()
            add(flashCheck)
            add(verifyCheck)
            add(haltAfterResetCheck)
            add(connectUnderResetCheck)
        }

        val rttRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            border = JBUI.Borders.empty()
            add(rttEnableCheck)
            add(JBLabel("格式:"))
            add(rttFormatCombo)
            add(rttTimestampCheck)
        }

        val form = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("Target & Debug Probe"))
            .addLabeledComponent("目标芯片 (Chip):", chipRow)
            .addLabeledComponent("调试探针 (留空自动):", probeRow)
            .addLabeledComponent("会话与接口:", wireRow)
            .addComponent(TitledSeparator("Cargo Build & Firmware"))
            .addLabeledComponent("工程目录:", workDirField)
            .addLabeledComponent("编译选项:", buildRow)
            .addLabeledComponent("自定义 ELF (可选):", elfPathField)
            .addComponent(TitledSeparator("Flashing, RTT & Peripherals"))
            .addLabeledComponent("烧录与复位:", flashRow)
            .addLabeledComponent("RTT / defmt:", rttRow)
            .addLabeledComponent("CMSIS-SVD 文件:", svdPathField)
            .addLabeledComponent("probe-rs 路径:", probeExeField)
            .panel

        form.border = JBUI.Borders.empty(4, 8)
        refreshProbeListAsync()
        return JPanel(BorderLayout()).apply {
            add(form, BorderLayout.NORTH)
        }
    }

    private fun autoDetectFromWorkspace() {
        val root = workDirField.text.trim().ifEmpty { project.basePath ?: "" }
        if (root.isEmpty()) return
        Thread({
            val detectedList = CargoEmbeddedDetector.detectProjects(Paths.get(root))
                .ifEmpty { project.basePath?.let { CargoEmbeddedDetector.detectProjects(Paths.get(it)) }.orEmpty() }
            ApplicationManager.getApplication().invokeLater {
                if (detectedList.isEmpty()) {
                    Messages.showInfoMessage(project, "未在工作区检测到包含 .cargo/config.toml 或 Embed.toml 的嵌入式 Rust 项目。", "自动识别结果")
                    return@invokeLater
                }
                val chosen = if (detectedList.size == 1) {
                    detectedList.first()
                } else {
                    val labels = detectedList.map { "${it.name} (${it.chip ?: "未知芯片"} — ${it.projectDir})" }.toTypedArray()
                    val idx = Messages.showChooseDialog(project, "检测到多个嵌入式固件工程，请选择：", "选择嵌入式工程", null, labels, labels[0])
                    if (idx < 0) return@invokeLater
                    detectedList[idx]
                }
                workDirField.text = chosen.projectDir
                chosen.chip?.let { chipField.text = it }
                cargoTargetField.text = chosen.targetTriple ?: ""
                val bin = chosen.binaryTargets.firstOrNull() ?: chosen.name
                cargoBinField.text = bin
                elfPathField.text = ""
                rttFormatCombo.selectedItem = if (chosen.usesDefmt) RttDataFormat.DEFMT else RttDataFormat.STRING
                chosen.svdCandidatePath?.let { svdPathField.text = it }
            }
        }, "probe-rs-auto-detect").apply { isDaemon = true; start() }
    }

    private fun refreshProbeListAsync() {
        val exe = probeExeField.text.trim().ifEmpty { "probe-rs" }
        Thread({
            val probes = ProbeRsCliService.listProbes(exe)
            ApplicationManager.getApplication().invokeLater {
                val current = probeCombo.editor.item?.toString() ?: ""
                probeCombo.removeAllItems()
                probeCombo.addItem("")
                for (p in probes) {
                    probeCombo.addItem(p.probeSelector)
                }
                probeCombo.editor.item = current
            }
        }, "probe-rs-ui-probe-scan").apply { isDaemon = true; start() }
    }

    override fun resetEditorFrom(s: ProbeRsRunConfiguration) {
        modeCombo.selectedItem = s.sessionMode
        probeExeField.text = s.probeRsExecutable
        workDirField.text = s.workingDirectory
        chipField.text = s.chip
        probeCombo.editor.item = s.probeSelector
        protocolCombo.selectedItem = s.wireProtocol
        speedSpinner.value = s.speedKhz
        coreSpinner.value = s.coreIndex
        buildBeforeCheck.isSelected = s.buildBeforeLaunch
        releaseCheck.isSelected = s.cargoReleaseBuild
        cargoTargetField.text = s.cargoTargetTriple
        cargoBinField.text = s.cargoBinaryName
        elfPathField.text = s.programBinary
        svdPathField.text = s.svdFilePath
        connectUnderResetCheck.isSelected = s.connectUnderReset
        flashCheck.isSelected = s.flashingEnabled
        haltAfterResetCheck.isSelected = s.haltAfterReset
        verifyCheck.isSelected = s.verifyAfterFlashing
        rttEnableCheck.isSelected = s.rttEnabled
        rttFormatCombo.selectedItem = s.rttDataFormat
        rttTimestampCheck.isSelected = s.rttShowTimestamps
    }

    override fun applyEditorTo(s: ProbeRsRunConfiguration) {
        s.sessionMode = (modeCombo.selectedItem as? DebugSessionMode) ?: DebugSessionMode.LAUNCH
        s.probeRsExecutable = probeExeField.text.trim().ifEmpty { "probe-rs" }
        s.workingDirectory = workDirField.text.trim()
        s.chip = chipField.text.trim()
        s.probeSelector = probeCombo.editor.item?.toString()?.trim() ?: ""
        s.wireProtocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        s.speedKhz = (speedSpinner.value as? Int) ?: 4000
        s.coreIndex = (coreSpinner.value as? Int) ?: 0
        s.buildBeforeLaunch = buildBeforeCheck.isSelected
        s.cargoReleaseBuild = releaseCheck.isSelected
        s.cargoTargetTriple = cargoTargetField.text.trim()
        s.cargoBinaryName = cargoBinField.text.trim()
        s.programBinary = elfPathField.text.trim()
        s.svdFilePath = svdPathField.text.trim()
        s.connectUnderReset = connectUnderResetCheck.isSelected
        s.flashingEnabled = flashCheck.isSelected
        s.haltAfterReset = haltAfterResetCheck.isSelected
        s.verifyAfterFlashing = verifyCheck.isSelected
        s.rttEnabled = rttEnableCheck.isSelected
        s.rttDataFormat = (rttFormatCombo.selectedItem as? RttDataFormat) ?: RttDataFormat.DEFMT
        s.rttShowTimestamps = rttTimestampCheck.isSelected
    }
}
