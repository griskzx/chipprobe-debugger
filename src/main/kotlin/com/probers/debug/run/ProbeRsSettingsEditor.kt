package com.probers.debug.run

import com.intellij.execution.configuration.EnvironmentVariablesComponent
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.ui.ChipProbeSettingsConfigurable
import com.probers.debug.ui.ProbeRsEraseAndDumpDialog
import com.probers.debug.ui.ProbeRsHardwareDialogs
import com.intellij.execution.RunContentExecutor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessTerminatedListener
import java.nio.charset.StandardCharsets
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.io.File
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.plaf.basic.BasicComboBoxEditor

class ProbeRsSettingsEditor(private val project: Project) : SettingsEditor<ProbeRsRunConfiguration>() {

    private data class AutoFillCandidate(
        val cargoProject: EmbeddedCargoProject,
        val binaryName: String,
        val isDefault: Boolean
    )

    private val disposed = AtomicBoolean(false)
    private val probeScanSeq = AtomicInteger(0)
    private val chipLoadSeq = AtomicInteger(0)

    private val modeCombo = ComboBox(DebugSessionMode.entries.toTypedArray())

    private enum class EditorToolchainSource(val label: String) {
        FOLLOW_OR_AUTO("自动检测 / 跟随全局"),
        IDE_MANAGED("IDE 受管下载"),
        CUSTOM_BINARY("自定义独立路径");

        override fun toString(): String = label
    }

    private val probeToolchainSourceCombo = ComboBox(EditorToolchainSource.entries.toTypedArray())

    private val probeExeField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle("选择自定义独立安装的 probe-rs 可执行文件")
        )
        (textField as? JBTextField)?.emptyText?.text = "自动从系统 PATH / ~/.cargo/bin 或 IDE 受管目录解析"
    }

    private val downloadProbeRsButton = JButton("下载到 IDE...", AllIcons.Actions.Download).apply {
        toolTipText = "从官方 probe-rs GitHub Releases 一键下载并安装到 IDE 受管目录"
        addActionListener {
            ProbeRsHardwareDialogs.downloadManagedProbeRsWithModalProgress(project) {
                probeToolchainSourceCombo.selectedItem = EditorToolchainSource.IDE_MANAGED
                updateProbeToolchainRowState()
                refreshProbeListAsync(userInitiated = false)
                loadChipCatalogAsync()
            }
        }
    }

    private val workDirField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("选择 Cargo 嵌入式工程目录")
        )
    }

    private val envComponent = EnvironmentVariablesComponent(project).apply {
        envData = EnvironmentVariablesData.DEFAULT
    }

    private val chipEditorField = JBTextField().apply {
        emptyText.text = "输入或选择芯片型号，例如 STM32G071GB, STM32F439ZI, esp32c3"
    }
    private val chipComboModel = DefaultComboBoxModel<String>()
    private val chipSeriesMap = LinkedHashMap<String, String>()
    private var cachedChipTargets: List<ProbeChipTarget> = emptyList()

    private val chipCombo = ComboBox(chipComboModel).apply {
        isEditable = true
        prototypeDisplayValue = "STM32H743ZITx_CM7_EXAMPLE"
        editor = object : BasicComboBoxEditor() {
            override fun createEditorComponent(): javax.swing.JTextField = chipEditorField
        }
        renderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(
                list: JList<out String>,
                value: String?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                val chipName = value.orEmpty()
                if (chipName.isEmpty()) return
                icon = ProbeIcons.Mcu
                append(chipName, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                chipSeriesMap[chipName]?.let { series ->
                    append("  $series", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
            }
        }
        ComboboxSpeedSearch.installSpeedSearch(this) { it }
    }

    private val probeEditorField = JBTextField().apply {
        emptyText.text = "自动选择 (正在扫描已连接的调试探针...)"
    }
    private val probeComboModel = DefaultComboBoxModel<String>(arrayOf(""))
    private var scannedProbes: List<ProbeInfo> = emptyList()
    private var lastProbeError: String? = null
    private var updatingProbeModel = false

    private val probeCombo = ComboBox(probeComboModel).apply {
        isEditable = true
        editor = object : BasicComboBoxEditor() {
            override fun createEditorComponent(): javax.swing.JTextField = probeEditorField
        }
        renderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(
                list: JList<out String>,
                value: String?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                val selector = value.orEmpty()
                if (selector.isEmpty()) {
                    when {
                        lastProbeError != null -> {
                            icon = AllIcons.General.Warning
                            append("自动选择", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            append("  — 无法调用 probe-rs，请检查下方路径配置", SimpleTextAttributes.ERROR_ATTRIBUTES)
                        }
                        scannedProbes.size == 1 -> {
                            val p = scannedProbes.first()
                            icon = AllIcons.General.InspectionsOK
                            append("自动选择", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            append("  — 当前已连接: ${p.identifier} [${p.probeSelector}]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                        scannedProbes.size > 1 -> {
                            icon = ProbeIcons.UsbProbe
                            append("自动选择", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            append("  — 已连接 ${scannedProbes.size} 个探针 (建议在下方选择指定探针)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                        else -> {
                            icon = AllIcons.General.Information
                            append("自动选择", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                            append("  — 当前未检测到 USB 调试探针", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                        }
                    }
                } else {
                    val matched = scannedProbes.firstOrNull { it.probeSelector == selector }
                    icon = ProbeIcons.UsbProbe
                    if (matched != null) {
                        append(matched.identifier, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append("  [${matched.probeSelector}]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    } else {
                        append(selector, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        append("  (自定义 / 当前未连接)", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                }
            }
        }
        addActionListener {
            if (updatingProbeModel) return@addActionListener
            val selected = selectedItem as? String
            if (selected != null) {
                probeEditorField.text = selected
            }
        }
    }

    private val refreshProbeButton = JButton(AllIcons.Actions.Refresh).apply {
        toolTipText = "重新扫描已连接的调试探针 (J-Link / ST-Link / CMSIS-DAP / ESP USB-JTAG)"
        preferredSize = JBUI.size(28, 28)
        addActionListener { refreshProbeListAsync(userInitiated = true) }
    }

    private val chipSearchButton = JButton("搜索芯片", AllIcons.Actions.Find).apply {
        toolTipText = "浏览并搜索 probe-rs 支持的全部目标芯片型号"
        addActionListener { openChipSearchPopup(this) }
    }

    private val sniffMcuButton = JButton("检测连接", ProbeIcons.UsbProbe).apply {
        toolTipText = "通过 probe-rs 实时嗅探调试探针与目标 MCU 是否物理连接并响应"
        addActionListener { triggerMcuSniffInEditor() }
    }

    private lateinit var autoFillLink: ActionLink

    private val protocolCombo = ComboBox(WireProtocol.entries.toTypedArray())
    private val speedSpinner = JSpinner(SpinnerNumberModel(4000, 50, 50000, 500))
    private val coreSpinner = JSpinner(SpinnerNumberModel(0, 0, 15, 1))

    private val activeProfileBadge = JBLabel("Profile: dev (主工具栏切换)").apply {
        foreground = UIUtil.getContextHelpForeground()
        toolTipText = "构建 Profile (dev / release / 自定义) 已外置到 IDE 右上角主工具栏，与官方 Cargo 一致"
    }
    private val cargoBinField = JBTextField(12).apply {
        emptyText.text = "binary 名称"
    }
    private val cargoTargetField = JBTextField(18).apply {
        emptyText.text = "留空则按 .cargo/config.toml"
    }
    private val cargoExtraArgsField = JBTextField(14).apply {
        emptyText.text = "可选，如 --features standalone"
    }
    private val globalEnvSettingsButton = JButton("全局环境...", AllIcons.General.Settings).apply {
        toolTipText = "打开全局 IDE / 终端 / Rust 环境变量与 .env 统一对齐设置"
        addActionListener { ChipProbeSettingsConfigurable.openSettingsDialog(project) }
    }
    private val elfPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle("选择编译生成的固件 ELF 文件")
        )
        (textField as? JBTextField)?.emptyText?.text = "留空则按 Workspace Target / Bin / Profile 自动推导"
    }
    private val svdPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileDescriptor("svd")
                .withTitle("选择 CMSIS-SVD 文件 (.svd)")
        )
        (textField as? JBTextField)?.emptyText?.text = "可选 (.svd 外设寄存器定义文件)"
    }

    private val connectUnderResetCheck = JBCheckBox("Connect under Reset (NRST)", false)
    private val flashCheck = JBCheckBox("烧录固件", true)
    private val flashEraseModeCombo = ComboBox(FlashEraseMode.entries.toTypedArray())
    private val preverifyCheck = JBCheckBox("预校验跳过未变区", false)
    private val verifyCheck = JBCheckBox("烧录后校验", false)
    private val openEraseDialogButton = JButton("擦除 / 回读...", ProbeIcons.ChipErase).apply {
        toolTipText = "打开独立 Flash 擦除（全片 / 半区 / 指定地址区间）与固件回读对话框"
        addActionListener { openStandaloneEraseDialogFromEditor() }
    }

    private val haltAfterResetCheck = JBCheckBox("复位后停在入口 (__stext)", false)
    private val catchHardfaultCheck = JBCheckBox("拦截 HardFault", true)
    private val catchResetCheck = JBCheckBox("拦截 Reset", false)

    private val rttEnableCheck = JBCheckBox("启用 RTT 实时流", true)
    private val rttFormatCombo = ComboBox(RttDataFormat.entries.toTypedArray())
    private val rttTimestampCheck = JBCheckBox("主机时间戳", true)

    override fun createEditor(): JComponent {
        val probeRow = JPanel(BorderLayout(6, 0)).apply {
            add(probeCombo, BorderLayout.CENTER)
            add(refreshProbeButton, BorderLayout.EAST)
        }

        autoFillLink = ActionLink("自动填充") {
            autoDetectFromWorkspace(autoFillLink)
        }.apply {
            toolTipText = "从 Cargo Workspace、.cargo/config.toml、Embed.toml 或依赖配置自动识别芯片与目标"
        }

        val chipActionsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            border = JBUI.Borders.empty()
            add(chipSearchButton)
            add(sniffMcuButton)
            add(autoFillLink)
        }

        val chipRow = JPanel(BorderLayout(6, 0)).apply {
            add(chipCombo, BorderLayout.CENTER)
            add(chipActionsPanel, BorderLayout.EAST)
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

        val buildRow = JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.empty()
            val gbc = GridBagConstraints().apply {
                gridy = 0
                insets = JBUI.insetsRight(8)
                anchor = GridBagConstraints.WEST
            }
            gbc.gridx = 0
            gbc.weightx = 0.0
            gbc.fill = GridBagConstraints.NONE
            add(JBLabel("Bin:"), gbc)

            gbc.gridx = 1
            gbc.weightx = 0.26
            gbc.fill = GridBagConstraints.HORIZONTAL
            add(cargoBinField, gbc)

            gbc.gridx = 2
            gbc.weightx = 0.0
            gbc.fill = GridBagConstraints.NONE
            add(JBLabel("Target:"), gbc)

            gbc.gridx = 3
            gbc.weightx = 0.40
            gbc.fill = GridBagConstraints.HORIZONTAL
            add(cargoTargetField, gbc)

            gbc.gridx = 4
            gbc.weightx = 0.0
            gbc.fill = GridBagConstraints.NONE
            add(JBLabel("额外参数:"), gbc)

            gbc.gridx = 5
            gbc.weightx = 0.34
            gbc.fill = GridBagConstraints.HORIZONTAL
            add(cargoExtraArgsField, gbc)

            gbc.gridx = 6
            gbc.weightx = 0.0
            gbc.insets = JBUI.emptyInsets()
            gbc.fill = GridBagConstraints.NONE
            add(activeProfileBadge, gbc)
        }

        val envRow = JPanel(BorderLayout(6, 0)).apply {
            add(envComponent.component, BorderLayout.CENTER)
            add(globalEnvSettingsButton, BorderLayout.EAST)
        }

        val flashRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            border = JBUI.Borders.empty()
            add(flashCheck)
            add(JBLabel("擦除:"))
            add(flashEraseModeCombo)
            add(preverifyCheck)
            add(verifyCheck)
            add(openEraseDialogButton)
        }

        val resetCatchRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            border = JBUI.Borders.empty()
            add(haltAfterResetCheck)
            add(catchHardfaultCheck)
            add(catchResetCheck)
            add(connectUnderResetCheck)
        }

        probeToolchainSourceCombo.addActionListener {
            updateProbeToolchainRowState()
            refreshProbeListAsync(userInitiated = false)
            loadChipCatalogAsync()
        }
        flashCheck.addActionListener {
            val en = flashCheck.isSelected
            flashEraseModeCombo.isEnabled = en
            preverifyCheck.isEnabled = en
            verifyCheck.isEnabled = en
        }

        val probeToolchainRow = JPanel(BorderLayout(6, 0)).apply {
            add(probeToolchainSourceCombo, BorderLayout.WEST)
            add(probeExeField, BorderLayout.CENTER)
            add(downloadProbeRsButton, BorderLayout.EAST)
        }

        val rttRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            border = JBUI.Borders.empty()
            add(rttEnableCheck)
            add(JBLabel("格式:"))
            add(rttFormatCombo)
            add(rttTimestampCheck)
        }

        val form = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("目标芯片与调试探针"))
            .addLabeledComponent("目标芯片 (Chip):", chipRow)
            .addLabeledComponent("调试探针 (留空自动):", probeRow)
            .addLabeledComponent("会话与接口:", wireRow)
            .addComponent(TitledSeparator("Cargo 构建与运行环境"))
            .addLabeledComponent("工程目录:", workDirField)
            .addLabeledComponent("编译参数:", buildRow)
            .addLabeledComponent("环境变量:", envRow)
            .addLabeledComponent("自定义 ELF (可选):", elfPathField)
            .addComponent(TitledSeparator("固件烧录、擦除、RTT 与工具链"))
            .addLabeledComponent("烧录与擦除:", flashRow)
            .addLabeledComponent("复位与异常:", resetCatchRow)
            .addLabeledComponent("RTT / defmt:", rttRow)
            .addLabeledComponent("CMSIS-SVD 文件:", svdPathField)
            .addLabeledComponent("probe-rs 工具链:", probeToolchainRow)
            .panel

        form.border = JBUI.Borders.empty(4, 8)
        return JPanel(BorderLayout()).apply {
            add(form, BorderLayout.NORTH)
        }
    }

    override fun disposeEditor() {
        disposed.set(true)
        super.disposeEditor()
    }

    /**
     * Dispatches onto Swing EDT with `ModalityState.any()` so updates inside the modal
     * `EditConfigurationsDialog` execute immediately, while safely ignoring callbacks after editor disposal.
     */
    private fun runOnEdtModalSafe(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            if (!disposed.get() && !project.isDisposed) action()
        } else {
            app.invokeLater({
                if (!disposed.get() && !project.isDisposed) action()
            }, ModalityState.any())
        }
    }

    private fun resolveEditorPackageDir(workDir: File?, binary: String): File? {
        if (workDir == null || binary.isBlank()) return workDir
        return runCatching {
            CargoEmbeddedDetector.findPackageDirectoryForBinary(workDir.toPath(), binary)?.toFile()
        }.getOrNull() ?: workDir
    }

    private fun currentProbeRsExecutable(): String {
        val src = probeToolchainSourceCombo.selectedItem as? EditorToolchainSource ?: EditorToolchainSource.FOLLOW_OR_AUTO
        return when (src) {
            EditorToolchainSource.FOLLOW_OR_AUTO -> "probe-rs"
            EditorToolchainSource.IDE_MANAGED -> ProbeRsToolchainManager.MANAGED_SENTINEL
            EditorToolchainSource.CUSTOM_BINARY -> probeExeField.text.trim().ifEmpty { "probe-rs" }
        }
    }

    private fun updateProbeToolchainRowState() {
        val src = probeToolchainSourceCombo.selectedItem as? EditorToolchainSource ?: EditorToolchainSource.FOLLOW_OR_AUTO
        val isCustom = src == EditorToolchainSource.CUSTOM_BINARY
        probeExeField.isEnabled = isCustom
        val innerField = probeExeField.textField as? JBTextField ?: return
        if (isCustom) {
            innerField.emptyText.text = "选择独立安装的 probe-rs 可执行文件路径"
        } else {
            val token = currentProbeRsExecutable()
            val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
                .takeIf { it.isNotEmpty() }?.let(::File)
            Thread({
                val status = ProbeRsToolchainManager.inspectStatus(token, baseDir = workDir)
                runOnEdtModalSafe {
                    if ((probeToolchainSourceCombo.selectedItem as? EditorToolchainSource) == EditorToolchainSource.CUSTOM_BINARY) {
                        return@runOnEdtModalSafe
                    }
                    innerField.emptyText.text = if (status.exists) {
                        "${status.versionText ?: "已就绪"} (${status.resolvedPath})"
                    } else {
                        "未检测到 probe-rs，请点击右侧「下载到 IDE...」一键安装"
                    }
                }
            }, "chipprobe-editor-toolchain-status").apply { isDaemon = true; start() }
        }
    }

    private fun triggerMcuSniffInEditor() {
        val chip = chipEditorField.text.trim()
        val probe = extractProbeSelector(probeEditorField.text)
        val protocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        val speed = (speedSpinner.value as? Int) ?: 4000
        val underReset = connectUnderResetCheck.isSelected
        val exeToken = currentProbeRsExecutable()
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = project.basePath?.let(::File)
        val binary = cargoBinField.text.trim()
        val passParent = envComponent.isPassParentEnvs
        val files = (envComponent.envFilePaths + listOfNotNull(envComponent.envData.environmentFile)).distinct()
        val overrides = HashMap(envComponent.envs)
        val globalSvc = runCatching { project.getService(ChipProbeProjectEnvService::class.java) }.getOrNull()
        val pkgDir = resolveEditorPackageDir(workDir, binary)
        val env = ProbeRsCliService.resolveProjectEnvironment(
            baseDir = workDir,
            projectDir = projectDir,
            binaryName = binary,
            envFilePaths = files,
            userEnvs = overrides,
            passParentEnvs = passParent,
            ignoreDotEnvDiscovery = globalSvc?.isIgnoringDotEnv() == true,
            globalIdeOverlay = globalSvc?.resolveIdeOverlay(projectDir, pkgDir).orEmpty()
        )
        ProbeRsHardwareDialogs.runMcuConnectionSnifferModal(
            project = project,
            chipName = chip,
            probeSelector = probe,
            protocol = protocol,
            speedKhz = speed,
            connectUnderReset = underReset,
            probeRsExecutable = exeToken,
            customEnv = env,
            passParentEnvs = passParent,
            workDir = workDir
        )
    }

    private fun openStandaloneEraseDialogFromEditor() {
        val chip = chipEditorField.text.trim()
        val probe = extractProbeSelector(probeEditorField.text).takeIf { it.isNotBlank() }
        val protocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        val speed = (speedSpinner.value as? Int) ?: 4000
        val underReset = connectUnderResetCheck.isSelected
        val exeToken = currentProbeRsExecutable()
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = project.basePath?.let(::File)
        val binary = cargoBinField.text.trim()
        val passParent = envComponent.isPassParentEnvs
        val files = (envComponent.envFilePaths + listOfNotNull(envComponent.envData.environmentFile)).distinct()
        val overrides = HashMap(envComponent.envs)
        val globalSvc = runCatching { project.getService(ChipProbeProjectEnvService::class.java) }.getOrNull()
        val pkgDir = resolveEditorPackageDir(workDir, binary)
        val env = ProbeRsCliService.resolveProjectEnvironment(
            baseDir = workDir,
            projectDir = projectDir,
            binaryName = binary,
            envFilePaths = files,
            userEnvs = overrides,
            passParentEnvs = passParent,
            ignoreDotEnvDiscovery = globalSvc?.isIgnoringDotEnv() == true,
            globalIdeOverlay = globalSvc?.resolveIdeOverlay(projectDir, pkgDir).orEmpty()
        )
        val resolvedExe = ProbeRsCliService.resolveExecutable(exeToken, env, passParent, workDir)
        val dialog = ProbeRsEraseAndDumpDialog(
            project = project,
            initialChip = chip,
            probeSelector = probe,
            protocol = protocol,
            speedKhz = speed,
            initialConnectUnderReset = underReset,
            probeRsExecutable = resolvedExe,
            customEnv = env,
            passParentEnvs = passParent,
            workDir = workDir
        )
        if (!dialog.showAndGet()) return
        val action = dialog.selectedActionResult ?: return
        val (title, subArgs, tempFile) = when (action) {
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Erase ->
                Triple(action.plan.title, action.plan.commandArgs, action.plan.tempPayloadFile)
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Readback ->
                Triple(action.title, action.commandArgs, null)
        }
        try {
            val cmd = GeneralCommandLine(listOf(resolvedExe) + subArgs)
                .withCharset(StandardCharsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            cmd.environment.putAll(env)
            cmd.withEnvironment("CLICOLOR_FORCE", "1")
            if (workDir != null && workDir.isDirectory) {
                cmd.withWorkDirectory(workDir)
            }
            val handler = KillableColoredProcessHandler(cmd)
            if (tempFile != null) {
                handler.addProcessListener(object : ProcessListener {
                    override fun processTerminated(event: ProcessEvent) {
                        runCatching { tempFile.delete() }
                    }
                })
            }
            ProcessTerminatedListener.attach(handler)
            RunContentExecutor(project, handler)
                .withTitle(title)
                .withActivateToolWindow(true)
                .run()
        } catch (t: Throwable) {
            tempFile?.delete()
            Messages.showErrorDialog(project, "执行失败: ${t.message}", "ChipProbe")
        }
    }

    private fun withEditorEnvironment(threadName: String, action: (String, Map<String, String>, Boolean) -> Unit) {
        val exe = currentProbeRsExecutable()
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = project.basePath?.let(::File)
        val binary = cargoBinField.text.trim()
        val passParent = envComponent.isPassParentEnvs
        val files = (envComponent.envFilePaths + listOfNotNull(envComponent.envData.environmentFile)).distinct()
        val overrides = HashMap(envComponent.envs)
        val globalSvc = runCatching { project.getService(ChipProbeProjectEnvService::class.java) }.getOrNull()
        Thread({
            val env = ProbeRsCliService.resolveProjectEnvironment(
                baseDir = workDir,
                projectDir = projectDir,
                binaryName = binary,
                envFilePaths = files,
                userEnvs = overrides,
                passParentEnvs = passParent,
                ignoreDotEnvDiscovery = globalSvc?.isIgnoringDotEnv() == true,
                globalIdeOverlay = globalSvc?.resolveIdeOverlay(projectDir, workDir).orEmpty()
            )
            val executable = ProbeRsCliService.resolveExecutable(exe, env, passParent, workDir)
            action(executable, env, passParent)
        }, threadName).apply { isDaemon = true; start() }
    }

    private fun loadChipCatalogAsync(onLoaded: ((List<ProbeChipTarget>) -> Unit)? = null) {
        val seq = chipLoadSeq.incrementAndGet()
        withEditorEnvironment("chipprobe-chip-catalog-loader") { exe, effectiveEnv, passParent ->
            val chips = ProbeRsCliService.listChips(
                probeRsExecutable = exe,
                customEnv = effectiveEnv,
                passParentEnvs = passParent
            )
            runOnEdtModalSafe {
                if (seq != chipLoadSeq.get()) return@runOnEdtModalSafe
                if (chips !== cachedChipTargets) {
                    cachedChipTargets = chips
                    val savedText = chipEditorField.text
                    chipSeriesMap.clear()
                    chipComboModel.removeAllElements()
                    for (c in chips) {
                        chipSeriesMap[c.name] = c.series
                        chipComboModel.addElement(c.name)
                    }
                    chipEditorField.text = savedText
                }
                onLoaded?.invoke(chips)
            }
        }
    }

    private fun openChipSearchPopup(anchor: Component) {
        val exe = currentProbeRsExecutable()
        chipSearchButton.isEnabled = false
        loadChipCatalogAsync { chips ->
            chipSearchButton.isEnabled = true
            if (!anchor.isShowing) return@loadChipCatalogAsync
            if (chips.isEmpty()) {
                Messages.showWarningDialog(
                    project,
                    "无法通过 '$exe chip list' 获取支持芯片列表。\n请确认已安装 probe-rs 或检查下方「probe-rs 路径」配置。",
                    "无法加载芯片列表"
                )
            } else {
                showChipChooserPopup(anchor, chips)
            }
        }
    }

    private fun showChipChooserPopup(anchor: Component, allChips: List<ProbeChipTarget>) {
        if (!anchor.isShowing) return
        val currentChip = chipEditorField.text.trim()
        val orderedChips = if (currentChip.isNotEmpty()) {
            val prioritized = ProbeRsCliService.searchChipTargets(currentChip, allChips, limit = 0)
            if (prioritized.isNotEmpty()) {
                (prioritized + allChips).distinctBy { it.name }
            } else {
                allChips
            }
        } else {
            allChips
        }

        val renderer = object : ColoredListCellRenderer<ProbeChipTarget>() {
            override fun customizeCellRenderer(
                list: JList<out ProbeChipTarget>,
                value: ProbeChipTarget?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                val item = value ?: return
                icon = ProbeIcons.Mcu
                append(item.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                if (item.series.isNotBlank()) {
                    append("   ${item.series}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        }

        val builder = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(orderedChips)
            .setTitle("选择目标芯片 (probe-rs 支持共 ${allChips.size} 款 — 直接输入即可过滤)")
            .setRenderer(renderer)
            .setFilterAlwaysVisible(true)
            .setNamerForFiltering { "${it.name} ${it.series}" }
            .setItemChosenCallback { chosen ->
                chipEditorField.text = chosen.name
            }

        orderedChips.firstOrNull { it.name.equals(currentChip, ignoreCase = true) }?.let {
            builder.setSelectedValue(it, true)
        }

        builder.createPopup().showUnderneathOf(anchor)
    }

    private fun autoDetectFromWorkspace(anchor: Component) {
        val workDirText = workDirField.text.trim()
        val basePath = project.basePath.orEmpty()
        val searchRoots = listOf(workDirText, basePath).filter { it.isNotEmpty() }.distinct()
        if (searchRoots.isEmpty()) {
            Messages.showInfoMessage(project, "当前未设置工程目录，请先选择 Cargo 工程目录。", "自动填充")
            return
        }

        autoFillLink.isEnabled = false
        Thread({
            val collected = LinkedHashMap<String, EmbeddedCargoProject>()
            for (root in searchRoots) {
                val list = runCatching { CargoEmbeddedDetector.detectProjects(Paths.get(root)) }.getOrDefault(emptyList())
                for (p in list) {
                    collected.putIfAbsent(p.projectDir, p)
                    // If workDirText was pointing inside a single workspace member (e.g. test1/app),
                    // also scan its owning workspaceRoot so sibling crates (e.g. test1/boot) remain selectable!
                    if (!p.workspaceRoot.isNullOrBlank()) {
                        val siblings = runCatching { CargoEmbeddedDetector.detectProjects(Paths.get(p.workspaceRoot)) }
                            .getOrDefault(emptyList())
                        for (s in siblings) {
                            collected.putIfAbsent(s.projectDir, s)
                        }
                    }
                }
            }
            val detectedProjects = collected.values.toList()

            runOnEdtModalSafe {
                autoFillLink.isEnabled = true
                if (!anchor.isShowing) return@runOnEdtModalSafe
                if (detectedProjects.isEmpty()) {
                    Messages.showInfoMessage(
                        project,
                        "未在工程目录 (${searchRoots.first()}) 检测到嵌入式 Rust 固件配置。\n" +
                            "请检查是否包含 Cargo.toml 及 .cargo/config.toml、Embed.toml 或嵌入式目标配置，也可点击「搜索芯片」直接选择芯片型号。",
                        "未识别到嵌入式固件工程"
                    )
                    return@runOnEdtModalSafe
                }

                val candidates = detectedProjects.flatMap { proj ->
                    val defaultBin = proj.defaultBinary ?: proj.binaryTargets.firstOrNull() ?: proj.name
                    val bins = proj.binaryTargets.ifEmpty { listOf(proj.name) }
                    bins.map { bin ->
                        AutoFillCandidate(proj, bin, isDefault = bin == defaultBin)
                    }
                }

                if (candidates.size == 1) {
                    applyAutoFillCandidate(candidates.first())
                } else {
                    val renderer = object : ColoredListCellRenderer<AutoFillCandidate>() {
                        override fun customizeCellRenderer(
                            list: JList<out AutoFillCandidate>,
                            value: AutoFillCandidate?,
                            index: Int,
                            selected: Boolean,
                            hasFocus: Boolean
                        ) {
                            val c = value ?: return
                            icon = ProbeIcons.Mcu
                            append("${c.cargoProject.name} :: ${c.binaryName}", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            if (c.isDefault) {
                                append("  default", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                            }
                            val chipLabel = c.cargoProject.chip ?: "未识别芯片"
                            append("   [$chipLabel]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                            c.cargoProject.targetTriple?.let {
                                append(" · $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                            }
                        }
                    }

                    JBPopupFactory.getInstance()
                        .createPopupChooserBuilder(candidates)
                        .setTitle("选择要填充的嵌入式固件目标")
                        .setRenderer(renderer)
                        .setFilterAlwaysVisible(candidates.size > 5)
                        .setNamerForFiltering { c -> "${c.cargoProject.name} ${c.binaryName} ${c.cargoProject.chip.orEmpty()}" }
                        .setItemChosenCallback { chosen -> applyAutoFillCandidate(chosen) }
                        .createPopup()
                        .showUnderneathOf(anchor)
                }
            }
        }, "chipprobe-auto-detect").apply { isDaemon = true; start() }
    }

    private fun applyAutoFillCandidate(candidate: AutoFillCandidate) {
        val chosen = candidate.cargoProject
        workDirField.text = chosen.projectDir
        chipEditorField.text = chosen.chip.orEmpty()
        cargoTargetField.text = chosen.targetTriple.orEmpty()
        cargoBinField.text = candidate.binaryName
        elfPathField.text = ""
        rttFormatCombo.selectedItem = if (chosen.usesDefmt) RttDataFormat.DEFMT else RttDataFormat.STRING
        svdPathField.text = chosen.svdCandidatePath.orEmpty()
        if (chosen.chip.isNullOrBlank()) {
            Messages.showInfoMessage(
                project,
                "已填充工程「${chosen.name} (${candidate.binaryName})」，但配置文件中未声明具体芯片型号 (--chip)。请点击「搜索芯片」选择目标芯片。",
                "提示：请选择目标芯片"
            )
        }
    }

    private fun refreshProbeListAsync(userInitiated: Boolean) {
        val seq = probeScanSeq.incrementAndGet()
        if (userInitiated) {
            refreshProbeButton.isEnabled = false
        }
        withEditorEnvironment("chipprobe-ui-probe-scan") { exe, effectiveEnv, passParent ->
            val scanResult = ProbeRsCliService.scanProbes(
                probeRsExecutable = exe,
                customEnv = effectiveEnv,
                passParentEnvs = passParent
            )
            runOnEdtModalSafe {
                if (seq != probeScanSeq.get()) {
                    if (userInitiated) refreshProbeButton.isEnabled = true
                    return@runOnEdtModalSafe
                }
                refreshProbeButton.isEnabled = true
                scannedProbes = scanResult.probes
                lastProbeError = scanResult.errorMessage

                val current = extractProbeSelector(probeEditorField.text)
                updatingProbeModel = true
                try {
                    probeComboModel.removeAllElements()
                    probeComboModel.addElement("")
                    for (p in scanResult.probes) {
                        probeComboModel.addElement(p.probeSelector)
                    }
                    if (current.isNotEmpty() && scanResult.probes.none { it.probeSelector == current }) {
                        probeComboModel.addElement(current)
                    }
                    probeComboModel.selectedItem = current
                    updateProbeEmptyTextPlaceholder()
                    probeEditorField.text = current
                } finally {
                    updatingProbeModel = false
                }
                probeCombo.repaint()
                probeEditorField.repaint()

                if (userInitiated && probeCombo.isShowing) {
                    if (scanResult.errorMessage != null) {
                        Messages.showWarningDialog(
                            project,
                            "扫描调试探针失败 (可执行文件: ${scanResult.resolvedExecutable}):\n${scanResult.errorMessage}",
                            "调试探针扫描失败"
                        )
                    } else {
                        probeCombo.showPopup()
                    }
                }
            }
        }
    }

    private fun updateProbeEmptyTextPlaceholder() {
        probeEditorField.emptyText.text = when {
            lastProbeError != null -> "无法调用 probe-rs，请检查下方 probe-rs 路径设置"
            scannedProbes.size == 1 -> {
                val p = scannedProbes.first()
                "自动选择 — 已识别: ${p.identifier} [${p.probeSelector}]"
            }
            scannedProbes.size > 1 -> "自动选择 — 已识别 ${scannedProbes.size} 个调试探针 (点击下拉框指定)"
            else -> "自动选择 — 当前未检测到调试探针 (连接探针后点击右侧刷新)"
        }
    }

    private fun extractProbeSelector(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.startsWith("自动选择")) return ""
        val bracketStart = text.lastIndexOf('[')
        val bracketEnd = text.lastIndexOf(']')
        if (bracketStart >= 0 && bracketEnd > bracketStart + 1) {
            return text.substring(bracketStart + 1, bracketEnd).trim()
        }
        return text
    }

    override fun resetEditorFrom(s: ProbeRsRunConfiguration) {
        s.ensureLegacyBeforeRunTaskMigrated()
        modeCombo.selectedItem = s.sessionMode
        val rawExe = s.probeRsExecutable.trim()
        when {
            rawExe.isEmpty() || rawExe.equals("probe-rs", ignoreCase = true) || rawExe.equals("probe-rs.exe", ignoreCase = true) -> {
                probeToolchainSourceCombo.selectedItem = EditorToolchainSource.FOLLOW_OR_AUTO
                probeExeField.text = ""
            }
            rawExe.equals(ProbeRsToolchainManager.MANAGED_SENTINEL, ignoreCase = true) -> {
                probeToolchainSourceCombo.selectedItem = EditorToolchainSource.IDE_MANAGED
                probeExeField.text = ""
            }
            else -> {
                probeToolchainSourceCombo.selectedItem = EditorToolchainSource.CUSTOM_BINARY
                probeExeField.text = rawExe
            }
        }
        updateProbeToolchainRowState()
        workDirField.text = s.workingDirectory
        envComponent.envData = s.envData
        envComponent.envFilePaths = s.envFilePaths
        chipEditorField.text = s.chip
        updatingProbeModel = true
        try {
            if (s.probeSelector.isNotEmpty() && probeComboModel.getIndexOf(s.probeSelector) < 0) {
                probeComboModel.addElement(s.probeSelector)
            }
            probeComboModel.selectedItem = s.probeSelector
            probeEditorField.text = s.probeSelector
        } finally {
            updatingProbeModel = false
        }
        protocolCombo.selectedItem = s.wireProtocol
        speedSpinner.value = s.speedKhz
        coreSpinner.value = s.coreIndex
        activeProfileBadge.text = "Profile: ${s.effectiveCargoProfileName()} (主工具栏切换)"
        cargoTargetField.text = s.cargoTargetTriple
        cargoBinField.text = s.cargoBinaryName
        cargoExtraArgsField.text = s.cargoExtraArgs
        elfPathField.text = s.programBinary
        svdPathField.text = s.svdFilePath
        connectUnderResetCheck.isSelected = s.connectUnderReset
        flashCheck.isSelected = s.flashingEnabled
        flashEraseModeCombo.selectedItem = s.flashEraseMode
        preverifyCheck.isSelected = s.preverifyBeforeFlashing
        haltAfterResetCheck.isSelected = s.haltAfterReset
        verifyCheck.isSelected = s.verifyAfterFlashing
        catchHardfaultCheck.isSelected = s.catchHardfault
        catchResetCheck.isSelected = s.catchReset
        flashEraseModeCombo.isEnabled = s.flashingEnabled
        preverifyCheck.isEnabled = s.flashingEnabled
        verifyCheck.isEnabled = s.flashingEnabled
        rttEnableCheck.isSelected = s.rttEnabled
        rttFormatCombo.selectedItem = s.rttDataFormat
        rttTimestampCheck.isSelected = s.rttShowTimestamps

        refreshProbeListAsync(userInitiated = false)
        chipSearchButton.isEnabled = true
        loadChipCatalogAsync()
    }

    override fun applyEditorTo(s: ProbeRsRunConfiguration) {
        s.sessionMode = (modeCombo.selectedItem as? DebugSessionMode) ?: DebugSessionMode.LAUNCH
        s.probeRsExecutable = currentProbeRsExecutable()
        s.workingDirectory = workDirField.text.trim()
        s.envData = envComponent.envData
        s.envFilePaths = ArrayList(envComponent.envFilePaths)
        s.chip = chipEditorField.text.trim()
        s.probeSelector = extractProbeSelector(probeEditorField.text)
        s.wireProtocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        s.speedKhz = (speedSpinner.value as? Int) ?: 4000
        s.coreIndex = (coreSpinner.value as? Int) ?: 0
        s.cargoTargetTriple = cargoTargetField.text.trim()
        s.cargoBinaryName = cargoBinField.text.trim()
        s.cargoExtraArgs = cargoExtraArgsField.text.trim()
        s.programBinary = elfPathField.text.trim()
        s.svdFilePath = svdPathField.text.trim()
        s.connectUnderReset = connectUnderResetCheck.isSelected
        s.flashingEnabled = flashCheck.isSelected
        s.flashEraseMode = (flashEraseModeCombo.selectedItem as? FlashEraseMode) ?: FlashEraseMode.SECTOR_ERASE
        s.preverifyBeforeFlashing = preverifyCheck.isSelected
        s.haltAfterReset = haltAfterResetCheck.isSelected
        s.verifyAfterFlashing = verifyCheck.isSelected
        s.catchHardfault = catchHardfaultCheck.isSelected
        s.catchReset = catchResetCheck.isSelected
        s.rttEnabled = rttEnableCheck.isSelected
        s.rttDataFormat = (rttFormatCombo.selectedItem as? RttDataFormat) ?: RttDataFormat.DEFMT
        s.rttShowTimestamps = rttTimestampCheck.isSelected
    }
}
