package com.probers.debug.ui

import com.probers.debug.i18n.ChipProbeBundle.message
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
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeTargetSniffResult
import com.probers.debug.model.WireProtocol
import java.awt.BorderLayout
import java.awt.Dimension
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
            val rows = listOf(message("hw.start") to start, message("hw.length") to size, message("hw.format") to format, message("hw.output") to path)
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

        ProgressManager.getInstance().run(object : Task.Modal(project, message("hw.install"), true) {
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
                    message("hw.install.error", err.message ?: err.javaClass.simpleName) +
                        message("hw.install.help"),
                    message("hw.install.error.title")
                )
            } else if (ok != null) {
                onInstalled(ok)
                Messages.showInfoMessage(
                    project,
                    message("hw.install.ok") +
                        message("hw.version", ok.versionText ?: message("tool.ready")) +
                        message("hw.path", ok.resolvedPath),
                    message("hw.install.done")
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
        workDir: File?,
        chipDescriptionPath: String? = null
    ) {
        var sniffResult: ProbeTargetSniffResult? = null
        ProgressManager.getInstance().run(object : Task.Modal(project, message("hw.detect"), true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = message("hw.scan", protocol.displayName)
                sniffResult = ProbeRsHardwareOps.sniffTargetConnection(
                    chipName = chipName,
                    probeSelector = probeSelector,
                    protocol = protocol,
                    speedKhz = speedKhz,
                    connectUnderReset = connectUnderReset,
                    probeRsExecutable = probeRsExecutable,
                    customEnv = customEnv,
                    passParentEnvs = passParentEnvs,
                    baseDir = workDir,
                    chipDescriptionPath = chipDescriptionPath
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
        title = message("hw.report")
        setOKButtonText(message("hw.close"))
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

        val probeLine = JBLabel(message("hw.connected.probes", result.selectedProbeLabel, result.connectedProbes.size))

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
            .addComponent(TitledSeparator(message("hw.results")))
            .addComponent(JBScrollPane(adviceArea).apply { preferredSize = Dimension(JBUI.scale(540), JBUI.scale(130)) })
            .addComponent(TitledSeparator(message("hw.raw")))
            .panel

        return JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(4)
            add(topForm, BorderLayout.NORTH)
            add(JBScrollPane(rawArea).apply { preferredSize = Dimension(JBUI.scale(540), JBUI.scale(180)) }, BorderLayout.CENTER)
        }
    }
}

/**
 * Interactive Keil / CLion Embedded style Flash Erase, Firmware Readback, and Flash Verify dialog.
 *
 * When a custom `--chip-description-path` YAML is supplied, chip validation verifies YAML file
 * existence instead of rejecting custom targets absent from `probe-rs chip list`.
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
    private val workDir: File?,
    private val chipDescriptionPath: String? = null,
    initialVerifyFirmware: String? = null,
    private val extraCliArgs: String = ""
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

        data class Verify(
            val title: String,
            val commandArgs: List<String>,
            val firmwareFile: File
        ) : DialogActionResult()
    }

    var selectedActionResult: DialogActionResult? = null
        private set

    private val chipField = JBTextField(initialChip, 22).apply {
        emptyText.text = message("hw.chip.example")
    }
    @Volatile private var supportedChips: List<ProbeChipTarget>? = null
    private val detectLayoutButton = JButton(message("hw.layout"), AllIcons.Actions.Refresh)
    private val memoryMapLabel = JBLabel(message("hw.query.layout")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }

    private val tabs = JBTabbedPane()

    // Erase tab controls
    private val fullEraseRadio = JBRadioButton(message("hw.full"), true)
    private val firstHalfRadio = JBRadioButton(message("hw.first"))
    private val secondHalfRadio = JBRadioButton(message("hw.second"))
    private val customRangeRadio = JBRadioButton(message("hw.range"))

    private val nvmRegionComboModel = DefaultComboBoxModel<String>()
    private val nvmRegionCombo = ComboBox(nvmRegionComboModel)
    private val customStartField = JBTextField("0x08000000", 14).apply {
        emptyText.text = message("hw.start.example")
    }
    private val customSizeField = JBTextField("64KiB", 12).apply {
        emptyText.text = message("hw.size.example")
    }

    private val connectUnderResetCheck = JBCheckBox(message("hw.under.reset"), initialConnectUnderReset)
    private val verifyEraseCheck = JBCheckBox(message("hw.verify"), false)
    private val allowEraseAllCheck = JBCheckBox(message("hw.unprotect"), false)

    // Readback / Dump tab controls
    private val dumpStartField = JBTextField("0x08000000", 14)
    private val dumpSizeField = JBTextField("128KiB", 12)
    private val dumpFormatCombo = ComboBox(ProbeRsHardwareOps.ReadbackDumpFormat.entries.toTypedArray())
    private val dumpOutputField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle(message("hw.output.choose"))
        )
        val defaultDir = workDir?.absolutePath ?: project.basePath.orEmpty()
        val defaultName = if (initialChip.isNotBlank()) "${initialChip.lowercase()}-dump.bin" else "firmware-dump.bin"
        text = if (defaultDir.isNotBlank()) File(defaultDir, defaultName).absolutePath else defaultName
    }

    // Verify tab controls
    private val verifyFirmwareField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(message("hw.verify.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("hw.verify.placeholder")
        if (!initialVerifyFirmware.isNullOrBlank()) {
            text = initialVerifyFirmware
        }
    }

    @Volatile
    private var currentMemoryInfo: ChipTargetMemoryInfo? = null
    private var layoutChip: String? = null
    private var currentNvmRegions: List<ChipMemoryRegion> = emptyList()

    init {
        title = message("hw.title")
        setOKButtonText(message("hw.execute"))
        setCancelButtonText(message("hw.cancel"))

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
        ApplicationManager.getApplication().executeOnPooledThread {
            val executable = ProbeRsCliService.resolveExecutable(probeRsExecutable, customEnv, passParentEnvs, workDir)
            supportedChips = ProbeRsCliService.listChips(executable, customEnv, passParentEnvs)
        }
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
            memoryMapLabel.text = message("hw.chip.prompt")
            return
        }
        memoryMapLabel.text = message("hw.chip.loading", chip)
        detectLayoutButton.isEnabled = false
        Thread({
            val info = ProbeRsHardwareOps.getChipMemoryInfo(
                chipName = chip,
                probeRsExecutable = probeRsExecutable,
                customEnv = customEnv,
                passParentEnvs = passParentEnvs,
                baseDir = workDir,
                chipDescriptionPath = chipDescriptionPath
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
                    memoryMapLabel.text = message("hw.chip.map", map, ProbeRsHardwareOps.formatByteSize(info.totalRamBytes))
                    memoryMapLabel.toolTipText = memoryMapLabel.text
                    info.nvmRegions.forEachIndexed { i, reg ->
                        val bank = info.programFlashExtents.any { reg.startAddress >= it.startAddress && reg.endAddress <= it.endAddress }
                        nvmRegionComboModel.addElement("${if (bank) "Flash" else "NVM"} #${i + 1}: ${reg.formattedRange}")
                    }
                    firstHalfRadio.text = message("hw.first.range", info.flashHalf(false).joinToString { it.formattedRange })
                    secondHalfRadio.text = message("hw.second.range", info.flashHalf(true).joinToString { it.formattedRange })
                    nvmRegionCombo.selectedIndex = info.nvmRegions.indexOfFirst { it.startAddress == primary.startAddress }
                    dumpStartField.text = "0x%08X".format(primary.startAddress)
                    dumpSizeField.text = primary.sizeBytes.toString()
                } else {
                    memoryMapLabel.text = message("hw.no.layout", chip)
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
        val probeSummary = probeSelector?.takeIf { it.isNotBlank() } ?: message("hw.auto.probe")
        val headerPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent(message("hw.target"), chipRow)
            .addLabeledComponent(message("hw.bus"), JBLabel("$probeSummary | ${protocol.displayName} @ ${speedKhz} kHz"))
            .addLabeledComponent(message("hw.map"), memoryMapLabel)
            .addComponent(connectUnderResetCheck)
            .panel

        val rangeInputsRow = JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.emptyLeft(20)
            val startLabel = JBLabel(message("hw.start"))
            val lenLabel = JBLabel(message("hw.erase.length"))
            add(startLabel, GridBagConstraints().apply {
                gridx = 0; gridy = 0; anchor = GridBagConstraints.WEST
            })
            add(customStartField, GridBagConstraints().apply {
                gridx = 1; gridy = 0; anchor = GridBagConstraints.WEST
                insets = JBUI.insetsLeft(6)
            })
            add(lenLabel, GridBagConstraints().apply {
                gridx = 2; gridy = 0; anchor = GridBagConstraints.WEST
                insets = JBUI.insetsLeft(14)
            })
            add(customSizeField, GridBagConstraints().apply {
                gridx = 3; gridy = 0; anchor = GridBagConstraints.WEST
                insets = JBUI.insetsLeft(6)
            })
            add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
                gridx = 4; gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL
            })
        }
        val regionPresetRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = JBUI.Borders.emptyLeft(20)
            add(JBLabel(message("hw.region")), BorderLayout.WEST)
            add(nvmRegionCombo, BorderLayout.CENTER)
        }

        val erasePanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("hw.scope")))
            .addComponent(fullEraseRadio)
            .addComponent(firstHalfRadio)
            .addComponent(secondHalfRadio)
            .addComponent(customRangeRadio)
            .addComponent(regionPresetRow)
            .addComponent(rangeInputsRow)
            .addComponent(TitledSeparator(message("hw.protection")))
            .addComponent(verifyEraseCheck)
            .addComponent(allowEraseAllCheck)
            .panel.apply { border = JBUI.Borders.empty(8) }

        val dumpPanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("hw.backup")))
            .addComponent(ProbeRsHardwareDialogs.readbackFields(dumpStartField, dumpSizeField, dumpFormatCombo, dumpOutputField))
            .addComponent(
                JBLabel(message("hw.formats")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                }
            )
            .panel.apply { border = JBUI.Borders.empty(8) }

        val verifyPanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("hw.verify.section")))
            .addLabeledComponent(message("hw.verify.file"), verifyFirmwareField)
            .addComponent(
                JBLabel(message("hw.verify.hint")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                }
            )
            .panel.apply { border = JBUI.Borders.empty(8) }

        tabs.addTab(message("hw.erase.tab"), AllIcons.Actions.GC, erasePanel)
        tabs.addTab(message("hw.read.tab"), AllIcons.Actions.MenuSaveall, dumpPanel)
        tabs.addTab(message("hw.verify.tab"), AllIcons.General.InspectionsOK, verifyPanel)

        return JPanel(BorderLayout(0, 8)).apply {
            border = JBUI.Borders.empty(4)
            preferredSize = Dimension(JBUI.scale(640), JBUI.scale(460))
            add(headerPanel, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        }
    }

    override fun doValidate(): ValidationInfo? {
        val chip = chipField.text.trim()
        if (chip.isEmpty()) {
            return ValidationInfo(message("hw.enter.chip"), chipField)
        }
        val customYaml = chipDescriptionPath?.trim().orEmpty()
        if (customYaml.isNotEmpty()) {
            if (!File(customYaml).isFile) {
                return ValidationInfo(message("chip.yaml.missing", customYaml), chipField)
            }
        } else {
            val catalog = supportedChips
                ?: return ValidationInfo(message("chip.loading"), chipField)
            if (ProbeRsCliService.canonicalChip(chip, catalog) == null)
                return ValidationInfo(message("chip.unsupported", chip), chipField)
        }
        when (tabs.selectedIndex) {
            0 -> {
                if ((firstHalfRadio.isSelected || secondHalfRadio.isSelected) &&
                    (currentMemoryInfo?.primaryFlashRegion == null || layoutChip != chip)) {
                    return ValidationInfo(message("hw.read.layout.first"))
                }
                if (customRangeRadio.isSelected) {
                    val start = ProbeRsHardwareOps.parseHexOrSizeNumber(customStartField.text)
                        ?: return ValidationInfo(message("hw.invalid.erase.start"), customStartField)
                    if (start < 0) return ValidationInfo(message("hw.negative.start"), customStartField)
                    val size = ProbeRsHardwareOps.parseHexOrSizeNumber(customSizeField.text)
                        ?: return ValidationInfo(message("hw.invalid.erase.length"), customSizeField)
                    if (size !in 1L..(64L * 1024L * 1024L)) {
                        return ValidationInfo(message("hw.erase.bounds"), customSizeField)
                    }
                }
            }
            1 -> {
                val start = ProbeRsHardwareOps.parseHexOrSizeNumber(dumpStartField.text)
                    ?: return ValidationInfo(message("hw.invalid.read.start"), dumpStartField)
                if (start < 0) return ValidationInfo(message("hw.negative.start"), dumpStartField)
                val size = ProbeRsHardwareOps.parseHexOrSizeNumber(dumpSizeField.text)
                    ?: return ValidationInfo(message("hw.invalid.read.length"), dumpSizeField)
                if (size !in 1L..(64L * 1024L * 1024L)) {
                    return ValidationInfo(message("hw.read.bounds"), dumpSizeField)
                }
                if (dumpOutputField.text.trim().isEmpty()) {
                    return ValidationInfo(message("hw.choose.output"), dumpOutputField)
                }
            }
            else -> {
                val rawFw = verifyFirmwareField.text.trim()
                if (rawFw.isEmpty()) {
                    return ValidationInfo(message("hw.verify.choose"), verifyFirmwareField)
                }
                val fwFile = resolveDialogFile(rawFw)
                if (!fwFile.isFile) {
                    return ValidationInfo(message("hw.verify.missing", fwFile.path), verifyFirmwareField)
                }
            }
        }
        return null
    }

    private fun resolveDialogFile(rawPath: String): File {
        val candidate = File(rawPath)
        return if (candidate.isAbsolute || workDir == null) candidate else File(workDir, rawPath).normalize()
    }

    override fun doOKAction() {
        doValidate()?.let {
            setErrorText(it.message, it.component)
            startTrackingValidation()
            return
        }
        val chip = if (!chipDescriptionPath.isNullOrBlank()) chipField.text.trim()
            else ProbeRsCliService.canonicalChip(chipField.text, supportedChips.orEmpty()) ?: return
        try {
            when (tabs.selectedIndex) {
                0 -> {
                    val kind = when {
                        fullEraseRadio.isSelected -> ProbeRsHardwareOps.StandaloneEraseKind.FULL_CHIP
                        firstHalfRadio.isSelected -> ProbeRsHardwareOps.StandaloneEraseKind.FIRST_HALF
                        secondHalfRadio.isSelected -> ProbeRsHardwareOps.StandaloneEraseKind.SECOND_HALF
                        else -> ProbeRsHardwareOps.StandaloneEraseKind.CUSTOM_RANGE
                    }
                    val confirmMsg = when (kind) {
                        ProbeRsHardwareOps.StandaloneEraseKind.FULL_CHIP ->
                            message("hw.confirm.full", chip)
                        else ->
                            message("hw.confirm.range", chip, kind.displayName)
                    }
                    val ok = Messages.showYesNoDialog(project, confirmMsg, message("hw.confirm.title"), Messages.getWarningIcon())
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
                        verifyAfterErase = verifyEraseCheck.isSelected,
                        chipDescriptionPath = chipDescriptionPath
                    )
                    selectedActionResult = DialogActionResult.Erase(plan)
                }
                1 -> {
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
                        connectUnderReset = connectUnderResetCheck.isSelected,
                        chipDescriptionPath = chipDescriptionPath
                    )
                    selectedActionResult = DialogActionResult.Readback(
                        title = message("hw.readback.title", chip, outFile.name),
                        commandArgs = args,
                        outputFile = outFile
                    )
                }
                else -> {
                    val fwFile = resolveDialogFile(verifyFirmwareField.text.trim())
                    val args = ProbeRsHardwareOps.buildFlashVerifyArgs(
                        chip = chip,
                        firmwarePath = fwFile.absolutePath,
                        probeSelector = probeSelector,
                        protocol = protocol,
                        speedKhz = speedKhz,
                        connectUnderReset = connectUnderResetCheck.isSelected,
                        chipDescriptionPath = chipDescriptionPath,
                        extraArgs = extraCliArgs
                    )
                    selectedActionResult = DialogActionResult.Verify(
                        title = message("hw.verify.title", chip, fwFile.name),
                        commandArgs = args,
                        firmwareFile = fwFile
                    )
                }
            }
            super.doOKAction()
        } catch (t: Throwable) {
            Messages.showErrorDialog(project, t.message ?: t.javaClass.simpleName, message("hw.invalid"))
        }
    }
}
