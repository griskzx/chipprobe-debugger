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
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeTargetSniffResult
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.ProbeRsFlashManifest
import com.probers.debug.project.ProbeRsFlashManifest.FlashImageEntry
import com.probers.debug.project.ProbeRsFlashManifest.FlashImageFormat
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.io.File
import java.nio.charset.StandardCharsets
import javax.swing.ButtonGroup
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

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

    internal fun binaryFormatAddressRow(
        formatCombo: JComponent,
        baseAddressField: JComponent,
        skipField: JComponent
    ): JPanel = JPanel(GridBagLayout()).apply {
        add(JBLabel(message("hw.flash.format.label")).apply { labelFor = formatCombo }, GridBagConstraints().apply {
            gridx = 0; gridy = 0; anchor = GridBagConstraints.LINE_START; insets = JBUI.insets(0, 0, 0, 6)
        })
        add(formatCombo, GridBagConstraints().apply {
            gridx = 1; gridy = 0; anchor = GridBagConstraints.LINE_START; insets = JBUI.insets(0, 0, 0, 12)
        })
        add(JBLabel(message("hw.flash.base.address")).apply { labelFor = baseAddressField }, GridBagConstraints().apply {
            gridx = 2; gridy = 0; anchor = GridBagConstraints.LINE_START; insets = JBUI.insets(0, 0, 0, 6)
        })
        add(baseAddressField, GridBagConstraints().apply {
            gridx = 3; gridy = 0; weightx = 0.65; fill = GridBagConstraints.HORIZONTAL; insets = JBUI.insets(0, 0, 0, 12)
        })
        add(JBLabel(message("hw.flash.skip")).apply { labelFor = skipField }, GridBagConstraints().apply {
            gridx = 4; gridy = 0; anchor = GridBagConstraints.LINE_START; insets = JBUI.insets(0, 0, 0, 6)
        })
        add(skipField, GridBagConstraints().apply {
            gridx = 5; gridy = 0; weightx = 0.35; fill = GridBagConstraints.HORIZONTAL
        })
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
 * Interactive Flash Management dialog supporting:
 * - Custom Image Flashing (single `.bin`/`.hex`/`.elf`/`.uf2` or multi-image `chipprobe-flash.toml`)
 * - Flash Erase (full chip, half chip, or address range preserving unwritten bytes)
 * - Flash Readback / Firmware Dump (`.bin` or `.hex`)
 * - Read-only Flash Verify (`.elf`, `.hex`, `.uf2`, or raw `.bin` with base address)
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
    private val extraCliArgs: String = "",
    private val initialTab: InitialTab = InitialTab.FLASH
) : DialogWrapper(project, true) {

    enum class InitialTab {
        FLASH,
        ERASE,
        READBACK,
        VERIFY
    }

    sealed class DialogActionResult {
        data class FlashImages(
            val title: String,
            val steps: List<ProbeRsHardwareOps.CustomFlashStep>
        ) : DialogActionResult()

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

    // Flash Image tab controls
    private val singleImageModeRadio = JBRadioButton(message("hw.flash.mode.single"), true)
    private val manifestModeRadio = JBRadioButton(message("hw.flash.mode.manifest"), false)
    private val flashModeCardLayout = CardLayout()
    private val flashModeCards = JPanel(flashModeCardLayout)

    private val singleImageField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle(message("hw.flash.file.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("hw.flash.file.placeholder")
    }
    private val singleFormatCombo = ComboBox(FlashImageFormat.entries.toTypedArray())
    private val singleAddressField = JBTextField("0x08000000", 12).apply {
        emptyText.text = message("hw.flash.base.placeholder")
    }
    private val singleSkipField = JBTextField("0", 7)
    private val singleStatusLabel = JBLabel(message("hw.flash.single.hint")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }

    private val manifestFileField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle(message("hw.flash.manifest.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("hw.flash.manifest.placeholder")
    }
    private val reloadManifestButton = JButton(message("hw.flash.manifest.reload"), AllIcons.Actions.Refresh)
    private val newManifestButton = JButton(message("hw.flash.manifest.new"))
    private val manifestTableModel = ManifestImageTableModel()
    private val manifestTable = JBTable(manifestTableModel).apply {
        setShowGrid(false)
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        rowHeight = JBUI.scale(22)
        autoResizeMode = JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS
    }
    private val manifestSummaryLabel = JBLabel(message("hw.flash.manifest.empty.hint")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }

    private val flashEraseModeCombo = ComboBox(
        arrayOf(
            FlashEraseMode.RESTORE_UNWRITTEN,
            FlashEraseMode.SECTOR_ERASE,
            FlashEraseMode.FULL_CHIP_ERASE
        )
    )
    private val flashVerifyCheck = JBCheckBox(message("hw.flash.verify.after"), true)
    private val flashPreverifyCheck = JBCheckBox(message("hw.flash.preverify"), false)
    private val flashResetCheck = JBCheckBox(message("hw.flash.reset.after"), true)
    private val flashAllowEraseAllCheck = JBCheckBox(message("hw.unprotect"), false)

    private var manifestEntries: MutableList<FlashImageEntry> = mutableListOf()
    private var manifestParseError: String? = null
    private var manifestValidation: ProbeRsFlashManifest.PlanValidation? = null

    private var updatingAddressProgrammatically = false
    private var singleAddressUserEdited = false
    private var verifyAddressUserEdited = false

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
            FileChooserDescriptorFactory.singleFile()
                .withTitle(message("hw.verify.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("hw.verify.placeholder")
        if (!initialVerifyFirmware.isNullOrBlank()) {
            text = initialVerifyFirmware
        }
    }
    private val verifyFormatCombo = ComboBox(FlashImageFormat.entries.toTypedArray())
    private val verifyAddressField = JBTextField("0x08000000", 12).apply {
        emptyText.text = message("hw.flash.base.placeholder")
    }
    private val verifySkipField = JBTextField("0", 7)

    @Volatile
    private var currentMemoryInfo: ChipTargetMemoryInfo? = null
    private var layoutChip: String? = null
    private var currentNvmRegions: List<ChipMemoryRegion> = emptyList()

    init {
        title = message("hw.title")
        setOKButtonText(message("hw.execute"))
        setCancelButtonText(message("hw.cancel"))

        val flashModeGroup = ButtonGroup()
        flashModeGroup.add(singleImageModeRadio)
        flashModeGroup.add(manifestModeRadio)
        singleImageModeRadio.addActionListener { updateFlashModeView() }
        manifestModeRadio.addActionListener { updateFlashModeView() }

        val singleDocListener = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                updateSingleImageControls()
            }
        }
        singleImageField.textField.document.addDocumentListener(singleDocListener)
        singleAddressField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!updatingAddressProgrammatically) singleAddressUserEdited = true
                updateSingleImageControls()
            }
        })
        singleSkipField.document.addDocumentListener(singleDocListener)
        singleFormatCombo.addActionListener { updateSingleImageControls() }

        reloadManifestButton.addActionListener { loadManifestFromField(applyDefaults = true) }
        newManifestButton.addActionListener { createStarterManifestTemplate() }
        manifestFileField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val raw = manifestFileField.text.trim()
                if (raw.isEmpty()) {
                    manifestEntries.clear()
                    manifestParseError = null
                    manifestValidation = null
                    manifestTableModel.fireTableDataChanged()
                    manifestSummaryLabel.text = message("hw.flash.manifest.empty.hint")
                    manifestSummaryLabel.foreground = UIUtil.getContextHelpForeground()
                } else {
                    val file = resolveDialogFile(raw)
                    if (file.isFile) {
                        loadManifestFromField(applyDefaults = true)
                    } else {
                        manifestEntries.clear()
                        manifestValidation = null
                        manifestParseError = message("hw.flash.manifest.missing", file.path)
                        manifestTableModel.fireTableDataChanged()
                        manifestSummaryLabel.text = manifestParseError
                        manifestSummaryLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
                    }
                }
            }
        })

        val verifyDocListener = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                updateVerifyBinFieldEnablement()
            }
        }
        verifyFirmwareField.textField.document.addDocumentListener(verifyDocListener)
        verifyAddressField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!updatingAddressProgrammatically) verifyAddressUserEdited = true
            }
        })
        verifyFormatCombo.addActionListener { updateVerifyBinFieldEnablement() }

        val eraseGroup = ButtonGroup()
        eraseGroup.add(fullEraseRadio)
        eraseGroup.add(firstHalfRadio)
        eraseGroup.add(secondHalfRadio)
        eraseGroup.add(customRangeRadio)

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

        configureManifestTableColumns()
        init()

        // Discover an existing project flash manifest without modifying the user's workspace.
        val discoveredManifest = ProbeRsFlashManifest.discoverDefaultManifest(
            workDir = workDir,
            projectBaseDir = project.basePath?.let(::File)
        )
        if (discoveredManifest != null) {
            manifestFileField.text = ProbeRsFlashManifest.preferRelativePath(discoveredManifest, workDir ?: project.basePath?.let(::File))
            loadManifestFromField(applyDefaults = false)
        }

        tabs.selectedIndex = initialTab.ordinal
        updateFlashModeView()
        updateSingleImageControls()
        updateVerifyBinFieldEnablement()
        updateEraseFieldEnablement()

        ApplicationManager.getApplication().executeOnPooledThread {
            val executable = ProbeRsCliService.resolveExecutable(probeRsExecutable, customEnv, passParentEnvs, workDir)
            supportedChips = ProbeRsCliService.listChips(executable, customEnv, passParentEnvs)
        }
        reloadChipMemoryLayoutAsync()
    }

    private fun configureManifestTableColumns() {
        manifestTable.columnModel.getColumn(0).apply {
            maxWidth = JBUI.scale(32)
            minWidth = JBUI.scale(28)
            preferredWidth = JBUI.scale(30)
        }
        manifestTable.columnModel.getColumn(1).apply {
            minWidth = JBUI.scale(90)
            preferredWidth = JBUI.scale(115)
        }
        manifestTable.columnModel.getColumn(2).apply {
            minWidth = JBUI.scale(145)
            preferredWidth = JBUI.scale(190)
        }
        manifestTable.columnModel.getColumn(3).apply {
            minWidth = JBUI.scale(135)
            preferredWidth = JBUI.scale(150)
        }
        manifestTable.columnModel.getColumn(4).apply {
            minWidth = JBUI.scale(110)
            preferredWidth = JBUI.scale(155)
        }

        val tooltipRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable,
                value: Any?,
                isSelected: Boolean,
                hasFocus: Boolean,
                row: Int,
                column: Int
            ): Component {
                val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                val entry = manifestEntries.getOrNull(row)
                val diag = manifestValidation?.items?.getOrNull(row)
                toolTipText = when (column) {
                    2 -> entry?.resolvedFile?.absolutePath
                    4 -> diag?.error ?: diag?.warning ?: value?.toString()
                    else -> value?.toString()
                }
                if (!isSelected) {
                    foreground = when {
                        column != 4 -> if (entry?.enabled == false) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
                        diag == null -> UIUtil.getLabelForeground()
                        !diag.entry.enabled -> UIUtil.getContextHelpForeground()
                        diag.error != null -> JBColor.namedColor("Label.errorForeground", JBColor.RED)
                        diag.warning != null -> JBColor(0xB36B00, 0xE0A82E)
                        else -> UIUtil.getLabelForeground()
                    }
                }
                return c
            }
        }
        for (col in 1..4) {
            manifestTable.columnModel.getColumn(col).cellRenderer = tooltipRenderer
        }
    }

    private fun updateFlashModeView() {
        flashModeCardLayout.show(flashModeCards, if (singleImageModeRadio.isSelected) CARD_SINGLE else CARD_MANIFEST)
        if (manifestModeRadio.isSelected && manifestFileField.text.isNotBlank() && manifestEntries.isEmpty() && manifestParseError == null) {
            loadManifestFromField(applyDefaults = true)
        }
    }

    private fun updateSingleImageControls() {
        val rawPath = singleImageField.text.trim()
        val format = (singleFormatCombo.selectedItem as? FlashImageFormat) ?: FlashImageFormat.AUTO
        val effective = FlashImageFormat.resolveEffective(format, rawPath)
        val isBin = effective == FlashImageFormat.BIN
        singleAddressField.isEnabled = isBin
        singleSkipField.isEnabled = isBin

        if (rawPath.isEmpty()) {
            singleStatusLabel.text = message("hw.flash.single.hint")
            singleStatusLabel.foreground = UIUtil.getContextHelpForeground()
            return
        }
        val file = resolveDialogFile(rawPath)
        if (!file.isFile) {
            singleStatusLabel.text = message("hw.flash.file.missing", file.path)
            singleStatusLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
            return
        }
        val fileSize = file.length()
        if (!isBin) {
            singleStatusLabel.text = message(
                "hw.flash.single.summary.embedded",
                effective.cliValue?.uppercase() ?: "ELF",
                ProbeRsHardwareOps.formatByteSize(fileSize)
            )
            singleStatusLabel.foreground = UIUtil.getContextHelpForeground()
            return
        }
        val base = ProbeRsHardwareOps.parseHexOrSizeNumber(singleAddressField.text)
        val skip = parseSkipBytes(singleSkipField.text)
        if (base == null || base < 0L) {
            singleStatusLabel.text = message("hw.flash.address.invalid")
            singleStatusLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
            return
        }
        if (skip == null || skip < 0L || skip >= fileSize) {
            singleStatusLabel.text = message("hw.flash.bin.skip.invalid", file.name, skip ?: -1L, fileSize)
            singleStatusLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
            return
        }
        val entry = FlashImageEntry(
            name = file.name,
            rawPath = rawPath,
            resolvedFile = file,
            format = format,
            baseAddress = base,
            skipBytes = skip,
            enabled = true
        )
        val plan = ProbeRsFlashManifest.validatePlan(listOf(entry), currentMemoryInfo)
        val diag = plan.items.firstOrNull()
        val payload = diag?.payloadBytes ?: (fileSize - skip)
        val end = diag?.endAddressExclusive ?: (base + payload)
        val rangeText = "0x%08X..0x%08X".format(base, end)
        when {
            diag?.error != null -> {
                singleStatusLabel.text = diag.error
                singleStatusLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
            }
            diag?.warning != null -> {
                singleStatusLabel.text = message(
                    "hw.flash.single.summary.bin",
                    ProbeRsHardwareOps.formatByteSize(payload),
                    rangeText,
                    message("hw.flash.single.summary.bin.out")
                )
                singleStatusLabel.foreground = JBColor(0xB36B00, 0xE0A82E)
            }
            else -> {
                val regionStatus = if (currentMemoryInfo?.nvmRegions?.isNotEmpty() == true) {
                    message("hw.flash.single.summary.bin.in")
                } else {
                    "BIN"
                }
                singleStatusLabel.text = message(
                    "hw.flash.single.summary.bin",
                    ProbeRsHardwareOps.formatByteSize(payload),
                    rangeText,
                    regionStatus
                )
                singleStatusLabel.foreground = UIUtil.getContextHelpForeground()
            }
        }
    }

    private fun loadManifestFromField(applyDefaults: Boolean) {
        val raw = manifestFileField.text.trim()
        if (raw.isEmpty()) {
            manifestEntries.clear()
            manifestParseError = null
            manifestValidation = null
            manifestTableModel.fireTableDataChanged()
            manifestSummaryLabel.text = message("hw.flash.manifest.empty.hint")
            manifestSummaryLabel.foreground = UIUtil.getContextHelpForeground()
            return
        }
        val manifestFile = resolveDialogFile(raw)
        try {
            val parsed = ProbeRsFlashManifest.parseFile(manifestFile, workDir = workDir)
            manifestParseError = null
            manifestEntries.clear()
            manifestEntries.addAll(parsed.images)
            if (applyDefaults) {
                applyManifestDefaults(parsed.defaults)
            }
            refreshManifestValidation()
        } catch (t: Throwable) {
            manifestEntries.clear()
            manifestValidation = null
            manifestParseError = t.message ?: t.javaClass.simpleName
            manifestTableModel.fireTableDataChanged()
            manifestSummaryLabel.text = manifestParseError
            manifestSummaryLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
        }
    }

    private fun applyManifestDefaults(defaults: ProbeRsFlashManifest.ManifestDefaults) {
        when {
            defaults.chipErase == true -> flashEraseModeCombo.selectedItem = FlashEraseMode.FULL_CHIP_ERASE
            defaults.restoreUnwritten == true -> flashEraseModeCombo.selectedItem = FlashEraseMode.RESTORE_UNWRITTEN
            defaults.restoreUnwritten == false -> flashEraseModeCombo.selectedItem = FlashEraseMode.SECTOR_ERASE
        }
        defaults.preverify?.let { flashPreverifyCheck.isSelected = it }
        defaults.verify?.let { flashVerifyCheck.isSelected = it }
        defaults.resetAfter?.let { flashResetCheck.isSelected = it }
        defaults.allowEraseAll?.let { flashAllowEraseAllCheck.isSelected = it }
        if (chipField.text.isBlank() && !defaults.chip.isNullOrBlank()) {
            chipField.text = defaults.chip
            reloadChipMemoryLayoutAsync()
        }
    }

    private fun refreshManifestValidation() {
        if (manifestParseError != null) return
        val validation = ProbeRsFlashManifest.validatePlan(manifestEntries, currentMemoryInfo)
        manifestValidation = validation
        manifestTableModel.fireTableDataChanged()

        val enabledCount = manifestEntries.count { it.enabled }
        val totalBytes = validation.items
            .filter { it.entry.enabled }
            .mapNotNull { it.payloadBytes }
            .sum()
        when {
            validation.hasErrors -> {
                manifestSummaryLabel.text = validation.blockingErrors.first()
                manifestSummaryLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
            }
            validation.hasWarnings -> {
                manifestSummaryLabel.text = validation.warnings.first()
                manifestSummaryLabel.foreground = JBColor(0xB36B00, 0xE0A82E)
            }
            else -> {
                manifestSummaryLabel.text = message(
                    "hw.flash.manifest.summary",
                    enabledCount,
                    manifestEntries.size,
                    ProbeRsHardwareOps.formatByteSize(totalBytes)
                )
                manifestSummaryLabel.foreground = UIUtil.getContextHelpForeground()
            }
        }
    }

    private fun createStarterManifestTemplate() {
        val baseDir = workDir ?: project.basePath?.let(::File)
        val defaultPath = if (baseDir != null) {
            File(baseDir, "chipprobe-flash.toml").absolutePath
        } else {
            "chipprobe-flash.toml"
        }
        val chosen = Messages.showInputDialog(
            project,
            message("hw.flash.manifest.new.prompt"),
            message("hw.flash.manifest.new.title"),
            Messages.getQuestionIcon(),
            defaultPath,
            null
        )?.trim().orEmpty()
        if (chosen.isEmpty()) return

        val targetFile = resolveDialogFile(chosen)
        if (targetFile.exists()) {
            val overwrite = Messages.showYesNoDialog(
                project,
                message("hw.flash.manifest.overwrite", targetFile.path),
                message("hw.flash.manifest.new.title"),
                Messages.getQuestionIcon()
            )
            if (overwrite != Messages.YES) return
        }
        try {
            targetFile.parentFile?.mkdirs()
            val primary = currentMemoryInfo?.programFlashExtents?.firstOrNull()
            val template = ProbeRsFlashManifest.renderSampleManifest(
                chipName = chipField.text.trim().takeIf(String::isNotEmpty),
                primaryFlashStart = primary?.startAddress,
                primaryFlashSize = primary?.sizeBytes
            )
            targetFile.writeText(template, StandardCharsets.UTF_8)
            manifestFileField.text = ProbeRsFlashManifest.preferRelativePath(targetFile, baseDir)
            loadManifestFromField(applyDefaults = true)
            Messages.showInfoMessage(
                project,
                message("hw.flash.manifest.created", targetFile.absolutePath),
                message("hw.flash.manifest.new.title")
            )
        } catch (t: Throwable) {
            Messages.showErrorDialog(project, t.message ?: t.javaClass.simpleName, message("hw.invalid"))
        }
    }

    private fun updateVerifyBinFieldEnablement() {
        val rawPath = verifyFirmwareField.text.trim()
        val fmt = (verifyFormatCombo.selectedItem as? FlashImageFormat) ?: FlashImageFormat.AUTO
        val isBin = FlashImageFormat.resolveEffective(fmt, rawPath) == FlashImageFormat.BIN
        verifyAddressField.isEnabled = isBin
        verifySkipField.isEnabled = isBin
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

                    val primaryHex = "0x%08X".format(primary.startAddress)
                    updatingAddressProgrammatically = true
                    try {
                        if (!singleAddressUserEdited) singleAddressField.text = primaryHex
                        if (!verifyAddressUserEdited) verifyAddressField.text = primaryHex
                    } finally {
                        updatingAddressProgrammatically = false
                    }
                } else {
                    memoryMapLabel.text = message("hw.no.layout", chip)
                }
                updateEraseFieldEnablement()
                updateSingleImageControls()
                if (manifestEntries.isNotEmpty()) refreshManifestValidation()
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

        // Tab 0: Flash Image (.bin / .hex / .elf / .uf2 or TOML manifest)
        val flashModeRow = JPanel(GridBagLayout()).apply {
            add(singleImageModeRadio, GridBagConstraints().apply {
                gridx = 0; gridy = 0; anchor = GridBagConstraints.LINE_START; insets = JBUI.insetsRight(16)
            })
            add(manifestModeRadio, GridBagConstraints().apply {
                gridx = 1; gridy = 0; anchor = GridBagConstraints.LINE_START
            })
            add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
                gridx = 2; gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL
            })
        }

        val singleCard = FormBuilder.createFormBuilder()
            .addLabeledComponent(message("hw.flash.file"), singleImageField)
            .addComponent(ProbeRsHardwareDialogs.binaryFormatAddressRow(singleFormatCombo, singleAddressField, singleSkipField))
            .addComponent(singleStatusLabel)
            .addComponentFillVertically(JPanel().apply { isOpaque = false }, 0)
            .panel.apply { border = JBUI.Borders.emptyTop(4) }

        val manifestButtons = JPanel(GridBagLayout()).apply {
            add(reloadManifestButton, GridBagConstraints().apply {
                gridx = 0; gridy = 0; insets = JBUI.insetsRight(4)
            })
            add(newManifestButton, GridBagConstraints().apply {
                gridx = 1; gridy = 0
            })
        }
        val manifestTopRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(JBLabel(message("hw.flash.manifest.file")).apply { labelFor = manifestFileField }, BorderLayout.WEST)
            add(manifestFileField, BorderLayout.CENTER)
            add(manifestButtons, BorderLayout.EAST)
        }
        val manifestScroll = JBScrollPane(manifestTable).apply {
            preferredSize = Dimension(JBUI.scale(620), JBUI.scale(128))
            minimumSize = Dimension(JBUI.scale(480), JBUI.scale(96))
        }
        val manifestCard = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border = JBUI.Borders.emptyTop(4)
            add(manifestTopRow, BorderLayout.NORTH)
            add(manifestScroll, BorderLayout.CENTER)
            add(manifestSummaryLabel, BorderLayout.SOUTH)
        }

        flashModeCards.add(singleCard, CARD_SINGLE)
        flashModeCards.add(manifestCard, CARD_MANIFEST)

        val flashOptionsGrid = JPanel(GridLayout(2, 2, JBUI.scale(12), JBUI.scale(2))).apply {
            isOpaque = false
            add(flashVerifyCheck)
            add(flashPreverifyCheck)
            add(flashResetCheck)
            add(flashAllowEraseAllCheck)
        }
        val flashOptionsPanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("hw.flash.options")))
            .addLabeledComponent(message("hw.flash.erase.mode"), flashEraseModeCombo)
            .addComponent(flashOptionsGrid)
            .panel

        val flashPanel = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border = JBUI.Borders.empty(8)
            add(flashModeRow, BorderLayout.NORTH)
            add(flashModeCards, BorderLayout.CENTER)
            add(flashOptionsPanel, BorderLayout.SOUTH)
        }

        // Tab 1: Erase Flash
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

        // Tab 2: Readback / Dump
        val dumpPanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("hw.backup")))
            .addComponent(ProbeRsHardwareDialogs.readbackFields(dumpStartField, dumpSizeField, dumpFormatCombo, dumpOutputField))
            .addComponent(
                JBLabel(message("hw.formats")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                }
            )
            .addComponentFillVertically(JPanel().apply { isOpaque = false }, 0)
            .panel.apply { border = JBUI.Borders.empty(8) }

        // Tab 3: Verify Flash
        val verifyPanel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("hw.verify.section")))
            .addLabeledComponent(message("hw.verify.file"), verifyFirmwareField)
            .addComponent(ProbeRsHardwareDialogs.binaryFormatAddressRow(verifyFormatCombo, verifyAddressField, verifySkipField))
            .addComponent(
                JBLabel(message("hw.verify.hint")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                }
            )
            .addComponentFillVertically(JPanel().apply { isOpaque = false }, 0)
            .panel.apply { border = JBUI.Borders.empty(8) }

        tabs.addTab(message("hw.flash.tab"), ProbeIcons.Flash, flashPanel)
        tabs.addTab(message("hw.erase.tab"), AllIcons.Actions.GC, erasePanel)
        tabs.addTab(message("hw.read.tab"), AllIcons.Actions.MenuSaveall, dumpPanel)
        tabs.addTab(message("hw.verify.tab"), AllIcons.General.InspectionsOK, verifyPanel)

        return JPanel(BorderLayout(0, 8)).apply {
            border = JBUI.Borders.empty(4)
            preferredSize = Dimension(JBUI.scale(680), JBUI.scale(520))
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
            InitialTab.FLASH.ordinal -> return validateFlashTab()
            InitialTab.ERASE.ordinal -> {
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
            InitialTab.READBACK.ordinal -> {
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
                val fmt = (verifyFormatCombo.selectedItem as? FlashImageFormat) ?: FlashImageFormat.AUTO
                if (FlashImageFormat.resolveEffective(fmt, fwFile.name) == FlashImageFormat.BIN) {
                    val base = ProbeRsHardwareOps.parseHexOrSizeNumber(verifyAddressField.text)
                        ?: return ValidationInfo(message("hw.flash.address.invalid"), verifyAddressField)
                    if (base < 0L) return ValidationInfo(message("hw.negative.start"), verifyAddressField)
                    val skip = parseSkipBytes(verifySkipField.text)
                        ?: return ValidationInfo(message("hw.flash.skip.invalid"), verifySkipField)
                    if (skip < 0L || skip >= fwFile.length()) {
                        return ValidationInfo(
                            message("hw.flash.bin.skip.invalid", fwFile.name, skip, fwFile.length()),
                            verifySkipField
                        )
                    }
                }
            }
        }
        return null
    }

    private fun validateFlashTab(): ValidationInfo? {
        if (singleImageModeRadio.isSelected) {
            val rawPath = singleImageField.text.trim()
            if (rawPath.isEmpty()) {
                return ValidationInfo(message("hw.flash.choose.file"), singleImageField)
            }
            val file = resolveDialogFile(rawPath)
            if (!file.isFile) {
                return ValidationInfo(message("hw.flash.file.missing", file.path), singleImageField)
            }
            val format = (singleFormatCombo.selectedItem as? FlashImageFormat) ?: FlashImageFormat.AUTO
            val isBin = FlashImageFormat.resolveEffective(format, file.name) == FlashImageFormat.BIN
            val baseAddress = if (isBin) {
                ProbeRsHardwareOps.parseHexOrSizeNumber(singleAddressField.text)
                    ?: return ValidationInfo(message("hw.flash.address.invalid"), singleAddressField)
            } else null
            val skipBytes = if (isBin) {
                parseSkipBytes(singleSkipField.text)
                    ?: return ValidationInfo(message("hw.flash.skip.invalid"), singleSkipField)
            } else 0L
            val entry = FlashImageEntry(
                name = file.name,
                rawPath = rawPath,
                resolvedFile = file,
                format = format,
                baseAddress = baseAddress,
                skipBytes = skipBytes,
                enabled = true
            )
            val validation = ProbeRsFlashManifest.validatePlan(listOf(entry), currentMemoryInfo)
            val err = validation.blockingErrors.firstOrNull()
            if (err != null) {
                return ValidationInfo(err, singleImageField)
            }
            return null
        }

        val rawManifest = manifestFileField.text.trim()
        if (rawManifest.isEmpty()) {
            return ValidationInfo(message("hw.flash.manifest.choose"), manifestFileField)
        }
        val manifestFile = resolveDialogFile(rawManifest)
        if (!manifestFile.isFile) {
            return ValidationInfo(message("hw.flash.manifest.missing", manifestFile.path), manifestFileField)
        }
        if (manifestParseError != null) {
            return ValidationInfo(manifestParseError!!, manifestFileField)
        }
        if (manifestEntries.isEmpty()) {
            loadManifestFromField(applyDefaults = false)
            if (manifestParseError != null) {
                return ValidationInfo(manifestParseError!!, manifestFileField)
            }
        }
        val validation = ProbeRsFlashManifest.validatePlan(manifestEntries, currentMemoryInfo)
        manifestValidation = validation
        manifestTableModel.fireTableDataChanged()
        val err = validation.blockingErrors.firstOrNull()
        if (err != null) {
            return ValidationInfo(err, manifestTable)
        }
        return null
    }

    private fun parseSkipBytes(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return 0L
        return ProbeRsHardwareOps.parseHexOrSizeNumber(text)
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
                InitialTab.FLASH.ordinal -> {
                    val entries = if (singleImageModeRadio.isSelected) {
                        val rawPath = singleImageField.text.trim()
                        val file = resolveDialogFile(rawPath)
                        val format = (singleFormatCombo.selectedItem as? FlashImageFormat) ?: FlashImageFormat.AUTO
                        val isBin = FlashImageFormat.resolveEffective(format, file.name) == FlashImageFormat.BIN
                        listOf(
                            FlashImageEntry(
                                name = file.name,
                                rawPath = rawPath,
                                resolvedFile = file,
                                format = format,
                                baseAddress = if (isBin) ProbeRsHardwareOps.parseHexOrSizeNumber(singleAddressField.text) else null,
                                skipBytes = if (isBin) (parseSkipBytes(singleSkipField.text) ?: 0L) else 0L,
                                enabled = true
                            )
                        )
                    } else {
                        manifestEntries.filter { it.enabled }
                    }
                    val validation = ProbeRsFlashManifest.validatePlan(entries, currentMemoryInfo)
                    if (validation.hasErrors) {
                        setErrorText(validation.blockingErrors.first())
                        return
                    }
                    val eraseMode = (flashEraseModeCombo.selectedItem as? FlashEraseMode)
                        ?: FlashEraseMode.RESTORE_UNWRITTEN
                    if (eraseMode == FlashEraseMode.FULL_CHIP_ERASE) {
                        val ok = Messages.showYesNoDialog(
                            project,
                            message("hw.flash.confirm.full.erase", chip, entries.size),
                            message("hw.flash.confirm.title"),
                            Messages.getWarningIcon()
                        )
                        if (ok != Messages.YES) return
                    }
                    if (validation.hasWarnings) {
                        val warningBody = validation.warnings.joinToString("\n") { "• $it" }
                        val ok = Messages.showYesNoDialog(
                            project,
                            message("hw.flash.confirm.warnings", chip, warningBody),
                            message("hw.flash.confirm.title"),
                            Messages.getWarningIcon()
                        )
                        if (ok != Messages.YES) return
                    }
                    val steps = ProbeRsHardwareOps.buildCustomFlashBatchPlan(
                        chip = chip,
                        entries = entries,
                        probeSelector = probeSelector,
                        protocol = protocol,
                        speedKhz = speedKhz,
                        connectUnderReset = connectUnderResetCheck.isSelected,
                        eraseMode = eraseMode,
                        preverify = flashPreverifyCheck.isSelected,
                        verify = flashVerifyCheck.isSelected,
                        allowEraseAll = flashAllowEraseAllCheck.isSelected,
                        resetAfter = flashResetCheck.isSelected,
                        chipDescriptionPath = chipDescriptionPath,
                        extraArgs = extraCliArgs
                    )
                    val title = if (steps.size == 1) {
                        message("hw.flash.title.single", chip, steps.first().label)
                    } else {
                        message("hw.flash.title.batch", chip, steps.size)
                    }
                    selectedActionResult = DialogActionResult.FlashImages(title = title, steps = steps)
                }
                InitialTab.ERASE.ordinal -> {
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
                InitialTab.READBACK.ordinal -> {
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
                    val fmt = (verifyFormatCombo.selectedItem as? FlashImageFormat) ?: FlashImageFormat.AUTO
                    val isBin = FlashImageFormat.resolveEffective(fmt, fwFile.name) == FlashImageFormat.BIN
                    val base = if (isBin) ProbeRsHardwareOps.parseHexOrSizeNumber(verifyAddressField.text) else null
                    val skip = if (isBin) (parseSkipBytes(verifySkipField.text) ?: 0L) else 0L
                    val args = ProbeRsHardwareOps.buildFlashVerifyArgs(
                        chip = chip,
                        firmwarePath = fwFile.absolutePath,
                        probeSelector = probeSelector,
                        protocol = protocol,
                        speedKhz = speedKhz,
                        connectUnderReset = connectUnderResetCheck.isSelected,
                        chipDescriptionPath = chipDescriptionPath,
                        extraArgs = extraCliArgs,
                        binaryFormat = fmt,
                        baseAddress = base,
                        skipBytes = skip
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

    private inner class ManifestImageTableModel : AbstractTableModel() {
        private val columnKeys = arrayOf(
            "hw.flash.manifest.col.on",
            "hw.flash.manifest.col.name",
            "hw.flash.manifest.col.file",
            "hw.flash.manifest.col.target",
            "hw.flash.manifest.col.status"
        )

        override fun getRowCount(): Int = manifestEntries.size
        override fun getColumnCount(): Int = columnKeys.size
        override fun getColumnName(column: Int): String = message(columnKeys[column])
        override fun getColumnClass(columnIndex: Int): Class<*> =
            if (columnIndex == 0) Boolean::class.javaObjectType else String::class.java

        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = columnIndex == 0

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val entry = manifestEntries[rowIndex]
            val diag = manifestValidation?.items?.getOrNull(rowIndex)
            return when (columnIndex) {
                0 -> entry.enabled
                1 -> entry.displayName
                2 -> entry.rawPath
                3 -> {
                    val fmtTag = entry.effectiveFormat.cliValue?.uppercase() ?: "ELF"
                    if (entry.effectiveFormat == FlashImageFormat.BIN && entry.baseAddress != null) {
                        val skipNote = if (entry.skipBytes > 0L) " (+0x%X)".format(entry.skipBytes) else ""
                        "$fmtTag @ 0x%08X$skipNote".format(entry.baseAddress)
                    } else {
                        fmtTag
                    }
                }
                else -> when {
                    !entry.enabled -> message("hw.flash.status.disabled")
                    diag?.error != null -> diag.error
                    diag?.warning != null -> diag.warning
                    diag?.payloadBytes != null -> {
                        val sizeText = ProbeRsHardwareOps.formatByteSize(diag.payloadBytes)
                        val limit = entry.maxSizeBytes
                        if (limit != null) {
                            message("hw.flash.status.ok.limit", sizeText, ProbeRsHardwareOps.formatByteSize(limit))
                        } else {
                            message("hw.flash.status.ok", sizeText)
                        }
                    }
                    else -> ""
                }
            }
        }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex != 0 || rowIndex !in manifestEntries.indices) return
            val enabled = (aValue as? Boolean) ?: return
            manifestEntries[rowIndex] = manifestEntries[rowIndex].copy(enabled = enabled)
            refreshManifestValidation()
        }
    }

    companion object {
        private const val CARD_SINGLE = "single"
        private const val CARD_MANIFEST = "manifest"
    }
}
