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
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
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

    private val probeExeField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            "选择 probe-rs 可执行文件",
            null,
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
        )
        (textField as? JBTextField)?.emptyText?.text = "默认 probe-rs (自动从系统 PATH / ~/.cargo/bin 解析)"
    }

    private val workDirField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            "选择 Cargo 嵌入式工程目录",
            null,
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor()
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
    @Volatile
    private var cachedChipTargets: List<ProbeChipTarget> = emptyList()
    @Volatile
    private var cachedChipExecutableKey: String = ""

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

    private lateinit var autoFillLink: ActionLink

    private val protocolCombo = ComboBox(WireProtocol.entries.toTypedArray())
    private val speedSpinner = JSpinner(SpinnerNumberModel(4000, 50, 50000, 500))
    private val coreSpinner = JSpinner(SpinnerNumberModel(0, 0, 15, 1))

    private val releaseCheck = JBCheckBox("--release", false)
    private val cargoBinField = JBTextField(12).apply {
        emptyText.text = "binary 名称"
    }
    private val cargoTargetField = JBTextField(18).apply {
        emptyText.text = "留空则按 .cargo/config.toml"
    }
    private val cargoExtraArgsField = JBTextField(14).apply {
        emptyText.text = "可选，如 --features standalone"
    }
    private val elfPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            "选择编译生成的固件 ELF 文件",
            null,
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
        )
        (textField as? JBTextField)?.emptyText?.text = "留空则按 Workspace Target / Bin / Profile 自动推导"
    }
    private val svdPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            "选择 CMSIS-SVD 文件 (.svd)",
            null,
            project,
            FileChooserDescriptorFactory.createSingleFileDescriptor("svd")
        )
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
            add(releaseCheck, gbc)

            gbc.gridx = 1
            add(JBLabel("Bin:"), gbc)

            gbc.gridx = 2
            gbc.weightx = 0.28
            gbc.fill = GridBagConstraints.HORIZONTAL
            add(cargoBinField, gbc)

            gbc.gridx = 3
            gbc.weightx = 0.0
            gbc.fill = GridBagConstraints.NONE
            add(JBLabel("Target:"), gbc)

            gbc.gridx = 4
            gbc.weightx = 0.42
            gbc.fill = GridBagConstraints.HORIZONTAL
            add(cargoTargetField, gbc)

            gbc.gridx = 5
            gbc.weightx = 0.0
            gbc.fill = GridBagConstraints.NONE
            add(JBLabel("额外参数:"), gbc)

            gbc.gridx = 6
            gbc.weightx = 0.30
            gbc.insets = JBUI.emptyInsets()
            gbc.fill = GridBagConstraints.HORIZONTAL
            add(cargoExtraArgsField, gbc)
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
            .addComponent(TitledSeparator("目标芯片与调试探针"))
            .addLabeledComponent("目标芯片 (Chip):", chipRow)
            .addLabeledComponent("调试探针 (留空自动):", probeRow)
            .addLabeledComponent("会话与接口:", wireRow)
            .addComponent(TitledSeparator("Cargo 构建与运行环境"))
            .addLabeledComponent("工程目录:", workDirField)
            .addLabeledComponent("编译参数:", buildRow)
            .addLabeledComponent("环境变量:", envComponent.component)
            .addLabeledComponent("自定义 ELF (可选):", elfPathField)
            .addComponent(TitledSeparator("固件烧录、RTT 与外设"))
            .addLabeledComponent("烧录与复位:", flashRow)
            .addLabeledComponent("RTT / defmt:", rttRow)
            .addLabeledComponent("CMSIS-SVD 文件:", svdPathField)
            .addLabeledComponent("probe-rs 路径:", probeExeField)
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

    private fun currentProbeRsExecutable(): String =
        probeExeField.text.trim().ifEmpty { "probe-rs" }

    private fun currentEffectiveEditorEnv(): Pair<Map<String, String>, Boolean> {
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val passParent = envComponent.isPassParentEnvs
        val merged = ProbeRsCliService.mergeConfiguredEnvironment(
            envFilePaths = envComponent.envFilePaths,
            userEnvs = HashMap(envComponent.envs),
            passParentEnvs = passParent,
            baseDir = workDir
        )
        return merged to passParent
    }

    private fun loadChipCatalogAsync(forceRefresh: Boolean = false, onLoaded: ((List<ProbeChipTarget>) -> Unit)? = null) {
        val exe = currentProbeRsExecutable()
        val (effectiveEnv, passParent) = currentEffectiveEditorEnv()
        val seq = chipLoadSeq.incrementAndGet()
        Thread({
            val resolvedKey = ProbeRsCliService.resolveExecutable(exe, effectiveEnv, passParent)
            val chips = ProbeRsCliService.listChips(
                probeRsExecutable = resolvedKey,
                customEnv = effectiveEnv,
                passParentEnvs = passParent,
                forceRefresh = forceRefresh
            )
            runOnEdtModalSafe {
                if (seq != chipLoadSeq.get()) return@runOnEdtModalSafe
                cachedChipTargets = chips
                cachedChipExecutableKey = resolvedKey
                if (chips.isNotEmpty()) {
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
        }, "chipprobe-chip-catalog-loader").apply { isDaemon = true; start() }
    }

    private fun openChipSearchPopup(anchor: Component) {
        val exe = currentProbeRsExecutable()
        val (effectiveEnv, passParent) = currentEffectiveEditorEnv()
        val resolvedKey = ProbeRsCliService.resolveExecutable(exe, effectiveEnv, passParent)
        val existing = cachedChipTargets
        if (existing.isNotEmpty() && cachedChipExecutableKey == resolvedKey) {
            showChipChooserPopup(anchor, existing)
            return
        }
        chipSearchButton.isEnabled = false
        loadChipCatalogAsync(forceRefresh = true) { chips ->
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
        val exe = currentProbeRsExecutable()
        val (effectiveEnv, passParent) = currentEffectiveEditorEnv()
        val seq = probeScanSeq.incrementAndGet()
        if (userInitiated) {
            refreshProbeButton.isEnabled = false
        }
        Thread({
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
        }, "chipprobe-ui-probe-scan").apply { isDaemon = true; start() }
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
        probeExeField.text = s.probeRsExecutable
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
        releaseCheck.isSelected = s.cargoReleaseBuild
        cargoTargetField.text = s.cargoTargetTriple
        cargoBinField.text = s.cargoBinaryName
        cargoExtraArgsField.text = s.cargoExtraArgs
        elfPathField.text = s.programBinary
        svdPathField.text = s.svdFilePath
        connectUnderResetCheck.isSelected = s.connectUnderReset
        flashCheck.isSelected = s.flashingEnabled
        haltAfterResetCheck.isSelected = s.haltAfterReset
        verifyCheck.isSelected = s.verifyAfterFlashing
        rttEnableCheck.isSelected = s.rttEnabled
        rttFormatCombo.selectedItem = s.rttDataFormat
        rttTimestampCheck.isSelected = s.rttShowTimestamps

        refreshProbeListAsync(userInitiated = false)
        loadChipCatalogAsync(forceRefresh = false)
    }

    override fun applyEditorTo(s: ProbeRsRunConfiguration) {
        s.sessionMode = (modeCombo.selectedItem as? DebugSessionMode) ?: DebugSessionMode.LAUNCH
        s.probeRsExecutable = probeExeField.text.trim().ifEmpty { "probe-rs" }
        s.workingDirectory = workDirField.text.trim()
        s.envData = envComponent.envData
        s.envFilePaths = ArrayList(envComponent.envFilePaths)
        s.chip = chipEditorField.text.trim()
        s.probeSelector = extractProbeSelector(probeEditorField.text)
        s.wireProtocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        s.speedKhz = (speedSpinner.value as? Int) ?: 4000
        s.coreIndex = (coreSpinner.value as? Int) ?: 0
        s.cargoReleaseBuild = releaseCheck.isSelected
        s.cargoTargetTriple = cargoTargetField.text.trim()
        s.cargoBinaryName = cargoBinField.text.trim()
        s.cargoExtraArgs = cargoExtraArgsField.text.trim()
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
