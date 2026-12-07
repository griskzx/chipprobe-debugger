package com.probers.debug.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.JBColor
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.ProbeTargetSniffResult
import com.probers.debug.model.WireProtocol
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.io.File
import javax.swing.ButtonGroup
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

object ProbeRsHardwareDialogs {

    internal fun readbackFields(start: JComponent, size: JComponent, format: JComponent, path: JComponent): JPanel =
        JPanel(GridBagLayout()).apply {
            val rows = listOf("起始地址:" to start, "读取长度:" to size, "导出格式:" to format, "保存文件路径:" to path)
            for ((row, entry) in rows.withIndex()) {
                val (name, field) = entry
                val c = GridBagConstraints().apply {
                    gridx = 0
                    gridy = row
                    anchor = GridBagConstraints.LINE_START
                    insets = JBUI.insets(2, 0, 2, 6)
                }
                add(JLabel(name).apply { labelFor = field }, c)
                c.gridx = 1
                c.weightx = 1.0
                c.fill = GridBagConstraints.HORIZONTAL
                add(field, c)
            }
        }

    /**
     * Runs the IDE-managed `probe-rs` GitHub Release download inside a cancellable modal progress dialog
     * and invokes `onInstalled` on the Swing EDT (`ModalityState.any()`) when complete.
     */
    fun downloadManagedProbeRsWithModalProgress(
        project: Project,
        onInstalled: (ProbeRsToolchainManager.InstalledToolchainStatus) -> Unit
    ) {
        var result: ProbeRsToolchainManager.InstalledToolchainStatus? = null
        var failure: Throwable? = null

        ProgressManager.getInstance().run(object : Task.Modal(project, "下载并安装 probe-rs 工具链", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                try {
                    result = ProbeRsToolchainManager.downloadAndInstallLatest(indicator)
                } catch (t: Throwable) {
                    failure = t
                }
            }
        })

        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            val err = failure
            val ok = result
            if (err != null) {
                Messages.showErrorDialog(
                    project,
                    "自动下载安装 probe-rs 失败：\n${err.message ?: err.javaClass.simpleName}\n\n" +
                        "提示：请检查网络连接或 IDE HTTP 代理设置，也可在终端运行 cargo install probe-rs-tools 后选择自定义路径。",
                    "下载 probe-rs 失败"
                )
            } else if (ok != null) {
                onInstalled(ok)
                Messages.showInfoMessage(
                    project,
                    "已成功将官方 probe-rs 安装到 IDE 受管目录：\n" +
                        "版本：${ok.versionText ?: "已就绪"}\n" +
                        "路径：${ok.resolvedPath}",
                    "probe-rs 安装完成"
                )
            }
        }, ModalityState.any())
    }

    /**
     * Runs the two-stage MCU connection sniffer in a cancellable modal progress dialog and presents
     * a structured hardware diagnostic report.
     */
    fun runMcuConnectionSnifferModal(
        project: Project,
        chipName: String,
        probeSelector: String,
        protocol: WireProtocol,
        speedKhz: Int,
        connectUnderReset: Boolean,
        probeRsExecutable: String,
        customEnv: Map<String, String>,
        passParentEnvs: Boolean,
        workDir: File?
    ) {
        var sniffResult: ProbeTargetSniffResult? = null
        ProgressManager.getInstance().run(object : Task.Modal(project, "正在嗅探调试探针与目标 MCU 连接...", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在扫描 USB 调试探针与 ${protocol.displayName} 总线..."
                sniffResult = ProbeRsHardwareOps.sniffTargetConnection(
                    chipName = chipName,
                    probeSelector = probeSelector,
                    protocol = protocol,
                    speedKhz = speedKhz,
                    connectUnderReset = connectUnderReset,
                    probeRsExecutable = probeRsExecutable,
                    customEnv = customEnv,
                    passParentEnvs = passParentEnvs,
                    baseDir = workDir
                )
            }
        })

        val res = sniffResult ?: return
        ProbeRsSniffResultDialog(project, res).show()
    }
}

class ProbeRsSniffResultDialog(
    project: Project,
    private val result: ProbeTargetSniffResult
) : DialogWrapper(project, true) {

    init {
        title = "MCU 硬件连接嗅探诊断报告"
        setOKButtonText("关闭")
        init()
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel(): JComponent {
        val statusIcon = when {
            result.probeFound && result.mcuConnected -> AllIcons.General.InspectionsOK
            result.probeFound -> AllIcons.General.Warning
            else -> AllIcons.General.Error
        }
        val headlineColor = when {
            result.probeFound && result.mcuConnected -> JBColor(0x1E7E34, 0x57A64A)
            result.probeFound -> JBColor(0xB36B00, 0xE0A82E)
            else -> JBColor.RED
        }

        val headline = JBLabel(result.summaryTitle, statusIcon, JBLabel.LEFT).apply {
            font = font.deriveFont(Font.BOLD, font.size2D + 2f)
            foreground = headlineColor
        }

        val probeLine = JBLabel("调试探针: ${result.selectedProbeLabel} (在线探针数: ${result.connectedProbes.size})")

        val detailsText = buildString {
            if (result.detectedDetails.isNotEmpty()) {
                result.detectedDetails.forEach { appendLine("• $it") }
                appendLine()
            }
            append(result.diagnosticAdvice)
        }.trim()

        val adviceArea = JBTextArea(detailsText, 6, 62).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            background = UIUtil.getPanelBackground()
            border = JBUI.Borders.empty(6)
        }

        val rawArea = JBTextArea(result.rawOutput, 10, 62).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f))
        }

        val topForm = FormBuilder.createFormBuilder()
            .addComponent(headline)
            .addVerticalGap(4)
            .addComponent(probeLine)
            .addComponent(TitledSeparator("诊断结果与硬件建议"))
            .addComponent(JBScrollPane(adviceArea).apply { preferredSize = Dimension(JBUI.scale(540), JBUI.scale(130)) })
            .addComponent(TitledSeparator("probe-rs 原始总线探测日志"))
            .panel

        return JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(4)
            add(topForm, BorderLayout.NORTH)
            add(JBScrollPane(rawArea).apply { preferredSize = Dimension(JBUI.scale(540), JBUI.scale(180)) }, BorderLayout.CENTER)
        }
    }
}

/**
 * Interactive Keil / CLion Embedded style Flash Erase & Firmware Readback Manager.
 */
class ProbeRsEraseAndDumpDialog(
    private val project: Project,
    initialChip: String,
    private val probeSelector: String?,
    private val protocol: WireProtocol,
    private val speedKhz: Int,
    initialConnectUnderReset: Boolean,
    private val probeRsExecutable: String,
    private val customEnv: Map<String, String>,
    private val passParentEnvs: Boolean,
    private val workDir: File?
) : DialogWrapper(project, true) {

    sealed class DialogActionResult {
        data class Erase(
            val plan: ProbeRsHardwareOps.EraseExecutionPlan
        ) : DialogActionResult()

        data class Readback(
            val title: String,
            val commandArgs: List<String>,
            val outputFile: File
        ) : DialogActionResult()
    }

    var selectedActionResult: DialogActionResult? = null
        private set

    private val chipField = JBTextField(initialChip, 22).apply {
        emptyText.text = "例如 STM32G070CB 或 STM32F439ZI"
    }
    private val detectLayoutButton = JButton("读取 Flash 布局", AllIcons.Actions.Refresh)
    private val memoryMapLabel = JBLabel("正在查询芯片 Flash 扇区布局...").apply {
        foreground = UIUtil.getContextHelpForeground()
    }

    private val tabs = JBTabbedPane()

    // Erase tab controls
    private val fullEraseRadio = JBRadioButton("全片擦除 (Full Chip Erase — 擦除全部非易失性 Flash)", true)
    private val firstHalfRadio = JBRadioButton("前半区擦除 (前 50% 主 Flash，自动保留其余区域)")
    private val secondHalfRadio = JBRadioButton("后半区擦除 (后 50% 主 Flash，自动保留其余区域)")
    private val customRangeRadio = JBRadioButton("指定地址区间擦除 (按起始地址 + 长度精准擦除，保留跨扇区未触及字节)")

    private val nvmRegionComboModel = DefaultComboBoxModel<String>()
    private val nvmRegionCombo = ComboBox(nvmRegionComboModel)
    private val customStartField = JBTextField("0x08000000", 14).apply {
        emptyText.text = "如 0x08008000"
    }
    private val customSizeField = JBTextField("64KiB", 12).apply {
        emptyText.text = "如 64KiB 或 0x10000"
    }

    private val connectUnderResetCheck = JBCheckBox("Connect under Reset (NRST 硬件复位连接)", initialConnectUnderReset)
    private val verifyEraseCheck = JBCheckBox("区间擦除后回读校验 (Verify 0xFF)", false)
    private val allowEraseAllCheck = JBCheckBox("允许擦除受保护区域 (--allow-erase-all，含锁定位/密钥区，慎用)", false)

    // Readback / Dump tab controls
    private val dumpStartField = JBTextField("0x08000000", 14)
    private val dumpSizeField = JBTextField("128KiB", 12)
    private val dumpFormatCombo = ComboBox(ProbeRsHardwareOps.ReadbackDumpFormat.entries.toTypedArray())
    private val dumpOutputField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle("选择固件回读导出保存路径 (.bin / .hex)")
        )
        val defaultDir = workDir?.absolutePath ?: project.basePath.orEmpty()
        val defaultName = if (initialChip.isNotBlank()) "${initialChip.lowercase()}-dump.bin" else "firmware-dump.bin"
        text = if (defaultDir.isNotBlank()) File(defaultDir, defaultName).absolutePath else defaultName
    }

    @Volatile
    private var currentMemoryInfo: ChipTargetMemoryInfo? = null
    private var layoutChip: String? = null
    private var currentNvmRegions: List<ChipMemoryRegion> = emptyList()

    init {
        title = "Flash 擦除与固件回读管理"
        setOKButtonText("执行操作")
        setCancelButtonText("取消")

        val group = ButtonGroup()
        group.add(fullEraseRadio)
        group.add(firstHalfRadio)
        group.add(secondHalfRadio)
        group.add(customRangeRadio)

        val radioListener: (java.awt.event.ActionEvent) -> Unit = { updateEraseFieldEnablement() }
        fullEraseRadio.addActionListener(radioListener)
        firstHalfRadio.addActionListener(radioListener)
        secondHalfRadio.addActionListener(radioListener)
        customRangeRadio.addActionListener(radioListener)

        detectLayoutButton.addActionListener { reloadChipMemoryLayoutAsync() }
        nvmRegionCombo.addActionListener {
            val idx = nvmRegionCombo.selectedIndex
            val region = currentNvmRegions.getOrNull(idx) ?: return@addActionListener
            customStartField.text = "0x%08X".format(region.startAddress)
            customSizeField.text = region.sizeBytes.toString()
        }
        dumpFormatCombo.addActionListener {
            val fmt = dumpFormatCombo.selectedItem as? ProbeRsHardwareOps.ReadbackDumpFormat ?: return@addActionListener
            val cur = dumpOutputField.text.trim()
            if (cur.endsWith(".bin", true) || cur.endsWith(".hex", true)) {
                dumpOutputField.text = cur.substringBeforeLast('.') + "." + fmt.extension
            }
        }

        init()
        updateEraseFieldEnablement()
        reloadChipMemoryLayoutAsync()
    }

    private fun updateEraseFieldEnablement() {
        val isCustom = customRangeRadio.isSelected
        nvmRegionCombo.isEnabled = isCustom && currentNvmRegions.isNotEmpty()
        customStartField.isEnabled = isCustom
        customSizeField.isEnabled = isCustom
        verifyEraseCheck.isEnabled = !fullEraseRadio.isSelected
    }

    private fun reloadChipMemoryLayoutAsync() {
        val chip = chipField.text.trim()
        if (chip.isEmpty()) {
            memoryMapLabel.text = "请先填写目标芯片型号以查询 Flash 地址映射"
            return
        }
        memoryMapLabel.text = "正在查询 $chip 的 Flash 存储器映射..."
        detectLayoutButton.isEnabled = false
        Thread({
            val info = ProbeRsHardwareOps.getChipMemoryInfo(
                chipName = chip,
                probeRsExecutable = probeRsExecutable,
                customEnv = customEnv,
                passParentEnvs = passParentEnvs,
                baseDir = workDir
            )
            ApplicationManager.getApplication().invokeLater({
                detectLayoutButton.isEnabled = true
                if (chip != chipField.text.trim() || project.isDisposed) return@invokeLater
                currentMemoryInfo = info
                layoutChip = chip
                currentNvmRegions = info?.nvmRegions.orEmpty()
                nvmRegionComboModel.removeAllElements()
                if (info != null && info.nvmRegions.isNotEmpty()) {
                    val primary = info.programFlashExtents.first()
                    val map = info.programFlashExtents.joinToString { it.formattedRange }
                    memoryMapLabel.text = "主 Flash: $map | RAM: ${ProbeRsHardwareOps.formatByteSize(info.totalRamBytes)}"
                    memoryMapLabel.toolTipText = memoryMapLabel.text
                    info.nvmRegions.forEachIndexed { i, reg ->
                        val bank = info.programFlashExtents.any { reg.startAddress >= it.startAddress && reg.endAddress <= it.endAddress }
                        nvmRegionComboModel.addElement("${if (bank) "Flash" else "NVM"} #${i + 1}: ${reg.formattedRange}")
                    }
                    firstHalfRadio.text = "前半区擦除: ${info.flashHalf(false).joinToString { it.formattedRange }}"
                    secondHalfRadio.text = "后半区擦除: ${info.flashHalf(true).joinToString { it.formattedRange }}"
                    nvmRegionCombo.selectedIndex = info.nvmRegions.indexOfFirst { it.startAddress == primary.startAddress }
                    dumpStartField.text = "0x%08X".format(primary.startAddress)
                    dumpSizeField.text = primary.sizeBytes.toString()
                } else {
                    memoryMapLabel.text = "未能从 probe-rs 查询到 '$chip' 的预设 Flash 区间（仍可执行全片擦除或手动输入地址区间）"
                }
                updateEraseFieldEnablement()
            }, ModalityState.any())
        }, "chipprobe-chip-layout-loader").apply { isDaemon = true; start() }
    }

    override fun createCenterPanel(): JComponent {
        val chipRow = JPanel(BorderLayout(6, 0)).apply {
            add(chipField, BorderLayout.CENTER)
            add(detectLayoutButton, BorderLayout.EAST)
        }
        val probeSummary = probeSelector?.takeIf { it.isNotBlank() } ?: "自动选择在线探针"
        val headerPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent("目标芯片 (Chip):", chipRow)
            .addLabeledComponent("探针与总线:", JBLabel("$probeSummary | ${protocol.displayName} @ ${speedKhz} kHz"))
            .addLabeledComponent("存储器映射:", memoryMapLabel)
            .addComponent(connectUnderResetCheck)
            .panel

        val rangeInputsRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            border = JBUI.Borders.emptyLeft(20)
            add(JBLabel("起始地址:"))
            add(customStartField)
            add(JBLabel("擦除长度:"))
            add(customSizeField)
        }
        val regionPresetRow = JPanel(BorderLayout(6, 0)).apply {
            border = JBUI.Borders.empty(0, 20, 0, 0)
            add(JBLabel("快速选择 NVM 分区:"), BorderLayout.WEST)
            add(nvmRegionCombo, BorderLayout.CENTER)
        }

        val erasePanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("选择擦除范围"))
            .addComponent(fullEraseRadio)
            .addComponent(firstHalfRadio)
            .addComponent(secondHalfRadio)
            .addComponent(customRangeRadio)
            .addComponent(regionPresetRow)
            .addComponent(rangeInputsRow)
            .addComponent(TitledSeparator("高级保护与校验选项"))
            .addComponent(verifyEraseCheck)
            .addComponent(allowEraseAllCheck)
            .panel.apply { border = JBUI.Borders.empty(8) }

        val dumpPanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("片上 Flash 数据回读备份 (不修改芯片内容)"))
            .addComponent(ProbeRsHardwareDialogs.readbackFields(dumpStartField, dumpSizeField, dumpFormatCombo, dumpOutputField))
            .addComponent(
                JBLabel("支持原始二进制和 Intel HEX 格式。").apply {
                    foreground = UIUtil.getContextHelpForeground()
                }
            )
            .panel.apply { border = JBUI.Borders.empty(8) }

        tabs.addTab("Flash 擦除", AllIcons.Actions.GC, erasePanel)
        tabs.addTab("Flash 回读导出", AllIcons.Actions.MenuSaveall, dumpPanel)

        return JPanel(BorderLayout(0, 8)).apply {
            border = JBUI.Borders.empty(4)
            preferredSize = Dimension(JBUI.scale(590), JBUI.scale(430))
            add(headerPanel, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        }
    }

    override fun doValidate(): ValidationInfo? {
        val chip = chipField.text.trim()
        if (chip.isEmpty()) {
            return ValidationInfo("请填写目标芯片型号", chipField)
        }
        if (tabs.selectedIndex == 0) {
            if ((firstHalfRadio.isSelected || secondHalfRadio.isSelected) &&
                (currentMemoryInfo?.primaryFlashRegion == null || layoutChip != chip)) {
                return ValidationInfo("尚未获取到该芯片的主 Flash 大小，请先点击「读取 Flash 布局」或改用「指定地址区间擦除」")
            }
            if (customRangeRadio.isSelected) {
                val start = ProbeRsHardwareOps.parseHexOrSizeNumber(customStartField.text)
                    ?: return ValidationInfo("请输入有效的起始地址，如 0x08008000", customStartField)
                if (start < 0) return ValidationInfo("起始地址不能为负数", customStartField)
                val size = ProbeRsHardwareOps.parseHexOrSizeNumber(customSizeField.text)
                    ?: return ValidationInfo("请输入有效的擦除长度，如 64KiB、32K 或 0x10000", customSizeField)
                if (size !in 1L..(64L * 1024L * 1024L)) {
                    return ValidationInfo("擦除长度必须在 1 B ~ 64 MiB 之间", customSizeField)
                }
            }
        } else {
            val start = ProbeRsHardwareOps.parseHexOrSizeNumber(dumpStartField.text)
                ?: return ValidationInfo("请输入有效的起始地址，如 0x08000000", dumpStartField)
            if (start < 0) return ValidationInfo("起始地址不能为负数", dumpStartField)
            val size = ProbeRsHardwareOps.parseHexOrSizeNumber(dumpSizeField.text)
                ?: return ValidationInfo("请输入有效的读取长度，如 128KiB 或 0x20000", dumpSizeField)
            if (size !in 1L..(64L * 1024L * 1024L)) {
                return ValidationInfo("回读长度必须在 1 B ~ 64 MiB 之间", dumpSizeField)
            }
            if (dumpOutputField.text.trim().isEmpty()) {
                return ValidationInfo("请选择导出文件保存路径", dumpOutputField)
            }
        }
        return null
    }

    override fun doOKAction() {
        val chip = chipField.text.trim()
        try {
            if (tabs.selectedIndex == 0) {
                val kind = when {
                    fullEraseRadio.isSelected -> ProbeRsHardwareOps.StandaloneEraseKind.FULL_CHIP
                    firstHalfRadio.isSelected -> ProbeRsHardwareOps.StandaloneEraseKind.FIRST_HALF
                    secondHalfRadio.isSelected -> ProbeRsHardwareOps.StandaloneEraseKind.SECOND_HALF
                    else -> ProbeRsHardwareOps.StandaloneEraseKind.CUSTOM_RANGE
                }
                val confirmMsg = when (kind) {
                    ProbeRsHardwareOps.StandaloneEraseKind.FULL_CHIP ->
                        "确定要全片擦除目标芯片 $chip 的全部 Flash 存储器吗？此操作不可恢复。"
                    else ->
                        "确定要对目标芯片 $chip 执行「${kind.displayName}」吗？"
                }
                val ok = Messages.showYesNoDialog(project, confirmMsg, "确认执行 Flash 擦除", Messages.getWarningIcon())
                if (ok != Messages.YES) return

                val plan = ProbeRsHardwareOps.createStandaloneErasePlan(
                    chip = chip,
                    kind = kind,
                    memoryInfo = currentMemoryInfo,
                    customStartAddress = if (kind == ProbeRsHardwareOps.StandaloneEraseKind.CUSTOM_RANGE) {
                        ProbeRsHardwareOps.parseHexOrSizeNumber(customStartField.text)
                    } else null,
                    customSizeBytes = if (kind == ProbeRsHardwareOps.StandaloneEraseKind.CUSTOM_RANGE) {
                        ProbeRsHardwareOps.parseHexOrSizeNumber(customSizeField.text)
                    } else null,
                    probeSelector = probeSelector,
                    protocol = protocol,
                    speedKhz = speedKhz,
                    connectUnderReset = connectUnderResetCheck.isSelected,
                    allowEraseAll = allowEraseAllCheck.isSelected,
                    verifyAfterErase = verifyEraseCheck.isSelected
                )
                selectedActionResult = DialogActionResult.Erase(plan)
            } else {
                val start = ProbeRsHardwareOps.parseHexOrSizeNumber(dumpStartField.text)!!
                val size = ProbeRsHardwareOps.parseHexOrSizeNumber(dumpSizeField.text)!!
                val fmt = dumpFormatCombo.selectedItem as? ProbeRsHardwareOps.ReadbackDumpFormat
                    ?: ProbeRsHardwareOps.ReadbackDumpFormat.BINARY
                val outFile = File(dumpOutputField.text.trim())
                outFile.parentFile?.mkdirs()
                val args = ProbeRsHardwareOps.buildFlashReadbackArgs(
                    chip = chip,
                    startAddress = start,
                    sizeBytes = size,
                    outputFile = outFile,
                    format = fmt,
                    probeSelector = probeSelector,
                    protocol = protocol,
                    speedKhz = speedKhz,
                    connectUnderReset = connectUnderResetCheck.isSelected
                )
                selectedActionResult = DialogActionResult.Readback(
                    title = "Readback: $chip -> ${outFile.name}",
                    commandArgs = args,
                    outputFile = outFile
                )
            }
            super.doOKAction()
        } catch (t: Throwable) {
            Messages.showErrorDialog(project, t.message ?: t.javaClass.simpleName, "操作参数错误")
        }
    }
}
