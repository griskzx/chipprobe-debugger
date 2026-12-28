package com.probers.debug.run

import com.intellij.execution.ExecutionTarget
import com.intellij.execution.ExecutionTargetListener
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.execution.configuration.EnvironmentVariablesComponent
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.ComponentValidator
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.fields.ExpandableTextField
import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.probers.debug.ui.ChipSearchField
import com.intellij.ui.DocumentAdapter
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
import com.probers.debug.cli.ProbeRsCustomTargetManager
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.cli.ProbeRsToolchainManager
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.CargoProbeRsRunnerConfig
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.ProbeRsTargetYamlParser
import com.probers.debug.ui.ChipProbeSettingsConfigurable
import com.probers.debug.ui.ProbeRsCustomTargetDialog
import com.probers.debug.ui.ProbeRsEraseAndDumpDialog
import com.probers.debug.ui.ProbeRsHardwareDialogs
import com.intellij.execution.configurations.GeneralCommandLine
import java.nio.charset.StandardCharsets
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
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
import javax.swing.Timer
import javax.swing.event.DocumentEvent

internal fun cargoBuildFields(command: ExpandableTextField, profile: JBLabel): JPanel =
    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        add(command, BorderLayout.CENTER)
        add(profile, BorderLayout.EAST)
    }

internal fun horizontalInlineRow(vararg items: Pair<JComponent, Int>): JPanel =
    JPanel(GridBagLayout()).apply {
        border = JBUI.Borders.empty()
        items.forEachIndexed { index, (component, gapBefore) ->
            add(component, GridBagConstraints().apply {
                gridx = index
                gridy = 0
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(0, if (index == 0) 0 else gapBefore, 0, 0)
            })
        }
        add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
            gridx = items.size
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
        })
    }

internal fun rightAlignedActionStrip(vararg items: Pair<JComponent, Int>): JPanel =
    JPanel(GridBagLayout()).apply {
        border = JBUI.Borders.empty()
        items.forEachIndexed { index, (component, gapBefore) ->
            add(component, GridBagConstraints().apply {
                gridx = index
                gridy = 0
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(0, if (index == 0) 0 else gapBefore, 0, 0)
            })
        }
    }

internal fun probeSelectionRow(
    probeCombo: JComponent,
    manualButton: JComponent,
    defaultButton: JComponent,
    refreshButton: JComponent
): JPanel {
    val minHeight = probeCombo.minimumSize?.height ?: probeCombo.preferredSize?.height ?: JBUI.scale(28)
    probeCombo.minimumSize = Dimension(JBUI.scale(160), minHeight)
    val actions = rightAlignedActionStrip(
        manualButton to 0,
        defaultButton to 4,
        refreshButton to 4
    )
    return JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        border = JBUI.Borders.empty()
        add(probeCombo, BorderLayout.CENTER)
        add(actions, BorderLayout.EAST)
    }
}

internal fun chipSelectionRow(
    chipCombo: JComponent,
    sniffButton: JComponent,
    autoFillLink: JComponent,
    errorLabel: JComponent,
    customTargetButton: JComponent? = null,
    customBanner: JComponent? = null
): JPanel {
    val minHeight = chipCombo.minimumSize?.height ?: chipCombo.preferredSize?.height ?: JBUI.scale(28)
    chipCombo.minimumSize = Dimension(JBUI.scale(150), minHeight)
    val actionPairs = buildList {
        if (customTargetButton != null) add(customTargetButton to 0)
        add(sniffButton to if (customTargetButton != null) 4 else 0)
        add(autoFillLink to 10)
    }.toTypedArray()
    val actions = rightAlignedActionStrip(*actionPairs)
    val southPanel: JComponent = if (customBanner != null) {
        JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            isOpaque = false
            border = JBUI.Borders.empty()
            add(customBanner, BorderLayout.NORTH)
            add(errorLabel, BorderLayout.SOUTH)
        }
    } else {
        errorLabel
    }
    return JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        border = JBUI.Borders.empty()
        add(chipCombo, BorderLayout.CENTER)
        add(actions, BorderLayout.EAST)
        add(southPanel, BorderLayout.SOUTH)
    }
}

internal fun wireOptionsRow(
    modeCombo: JComponent,
    protocolLabel: JComponent,
    protocolCombo: JComponent,
    speedLabel: JComponent,
    speedSpinner: JSpinner,
    coreLabel: JComponent,
    coreSpinner: JSpinner
): JPanel {
    (speedSpinner.editor as? JSpinner.DefaultEditor)?.textField?.columns = 6
    (coreSpinner.editor as? JSpinner.DefaultEditor)?.textField?.columns = 2
    return horizontalInlineRow(
        modeCombo to 0,
        protocolLabel to 12,
        protocolCombo to 6,
        speedLabel to 12,
        speedSpinner to 6,
        coreLabel to 12,
        coreSpinner to 6
    )
}

internal fun flashPrimaryRow(
    flashCheck: JComponent,
    eraseLabel: JComponent,
    eraseModeCombo: JComponent
): JPanel = horizontalInlineRow(
    flashCheck to 0,
    eraseLabel to 16,
    eraseModeCombo to 6
)

internal fun flashSecondaryRow(
    preverifyCheck: JComponent,
    verifyCheck: JComponent,
    eraseDialogButton: JComponent
): JPanel = horizontalInlineRow(
    preverifyCheck to 0,
    verifyCheck to 14,
    eraseDialogButton to 14
)

internal fun resetAndExceptionRows(
    haltAfterResetCheck: JComponent,
    connectUnderResetCheck: JComponent,
    catchHardfaultCheck: JComponent,
    catchResetCheck: JComponent
): Pair<JPanel, JPanel> {
    val leftColumnWidth = maxOf(
        haltAfterResetCheck.preferredSize.width,
        catchHardfaultCheck.preferredSize.width
    )
    haltAfterResetCheck.preferredSize = Dimension(leftColumnWidth, haltAfterResetCheck.preferredSize.height)
    haltAfterResetCheck.minimumSize = Dimension(leftColumnWidth, haltAfterResetCheck.minimumSize.height)
    catchHardfaultCheck.preferredSize = Dimension(leftColumnWidth, catchHardfaultCheck.preferredSize.height)
    catchHardfaultCheck.minimumSize = Dimension(leftColumnWidth, catchHardfaultCheck.minimumSize.height)
    val row1 = horizontalInlineRow(
        haltAfterResetCheck to 0,
        connectUnderResetCheck to 24
    )
    val row2 = horizontalInlineRow(
        catchHardfaultCheck to 0,
        catchResetCheck to 24
    )
    return row1 to row2
}

internal fun rttOptionsRow(
    rttEnableCheck: JComponent,
    formatLabel: JComponent,
    rttFormatCombo: JComponent,
    rttTimestampCheck: JComponent
): JPanel = horizontalInlineRow(
    rttEnableCheck to 0,
    formatLabel to 16,
    rttFormatCombo to 6,
    rttTimestampCheck to 16
)

internal fun probeToolchainRow(
    sourceCombo: JComponent,
    exeField: JComponent,
    downloadButton: JComponent
): JPanel {
    val minHeight = exeField.minimumSize?.height ?: exeField.preferredSize?.height ?: JBUI.scale(28)
    exeField.minimumSize = Dimension(JBUI.scale(150), minHeight)
    return JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        border = JBUI.Borders.empty()
        add(sourceCombo, BorderLayout.WEST)
        add(exeField, BorderLayout.CENTER)
        add(downloadButton, BorderLayout.EAST)
    }
}

/**
 * Wraps a `JTextField` with an explicit column count so `FormBuilder` stretches it across the full
 * row width instead of clamping it to its column preferred width.
 */
internal fun fullWidthTextFieldRow(field: JComponent): JPanel =
    JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty()
        add(field, BorderLayout.CENTER)
    }

internal fun formatCompactToolchainSummary(
    versionText: String?,
    resolvedPath: String,
    readyFallback: String
): String {
    val compactVersion = versionText
        ?.replace(Regex("""\s*\(git commit:[^)]*\)"""), "")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: readyFallback
    return if (resolvedPath.isNotBlank()) "$compactVersion — $resolvedPath" else compactVersion
}

private fun <T> ComboBox<T>.formatItems(format: (T) -> String) {
    renderer = object : ColoredListCellRenderer<T>() {
        override fun customizeCellRenderer(list: JList<out T>, value: T?, index: Int, selected: Boolean, hasFocus: Boolean) {
            value?.let { append(format(it)) }
        }
    }
}

/**
 * Swing Run/Debug Configuration editor for ChipProbe (`probe-rs`) targets.
 *
 * Keeps target, bus, flashing, exception, and custom chip YAML controls bidirectionally bound to
 * the editable `probe-rs` arguments field inside the collapsible Advanced panel, while consuming
 * `.cargo/config.toml` `runner` definitions strictly one-way (never writing back to Cargo config).
 */
class ProbeRsSettingsEditor(private val project: Project) : SettingsEditor<ProbeRsRunConfiguration>() {

    private data class AutoFillCandidate(
        val cargoProject: EmbeddedCargoProject,
        val binaryName: String,
        val isDefault: Boolean
    )

    private val disposed = AtomicBoolean(false)
    private val probeScanSeq = AtomicInteger(0)
    private val chipLoadSeq = AtomicInteger(0)

    private val modeCombo = ComboBox(DebugSessionMode.entries.toTypedArray()).apply {
        toolTipText = message("cmd.mode.tip")
        formatItems { message(if (it == DebugSessionMode.LAUNCH) "cmd.mode.launch" else "cmd.mode.attach") }
    }

    private enum class EditorToolchainSource(val label: String) {
        FOLLOW_OR_AUTO("cmd.toolchain.source.auto"),
        IDE_MANAGED("cmd.toolchain.source.managed"),
        CUSTOM_BINARY("cmd.toolchain.source.custom");

        override fun toString(): String = message(label)
    }

    private val probeToolchainSourceCombo = ComboBox(EditorToolchainSource.entries.toTypedArray())

    private val probeExeField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(message("cmd.toolchain.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("cmd.toolchain.placeholder")
    }

    private val downloadProbeRsButton = JButton(message("cmd.toolchain.download"), AllIcons.Actions.Download).apply {
        toolTipText = message("cmd.toolchain.download.tip")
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
                .withTitle(message("cmd.directory.choose"))
        )
    }

    private val envComponent = EnvironmentVariablesComponent(project).apply {
        envData = EnvironmentVariablesData.DEFAULT
    }

    private val chipEditorField = ChipSearchField { loadChipCatalogAsync() }
    private var cachedChipTargets: List<ProbeChipTarget> = emptyList()
    private var currentCatalog = false
    private val chipErrorLabel = JBLabel().apply {
        foreground = com.intellij.ui.JBColor.namedColor("Label.errorForeground", com.intellij.ui.JBColor.RED)
        isVisible = false
    }

    private val projectProbe = ChipProbeProjectProbeService.get(project)
    private fun probeSelection() = probeCombo.selectedItem?.toString().orEmpty()

    private fun selectProbe(selector: String) {
        if (probeComboModel.getIndexOf(selector) < 0) probeComboModel.addElement(selector)
        probeComboModel.selectedItem = selector
    }
    private val probeComboModel = DefaultComboBoxModel<String>(arrayOf(""))
    private var scannedProbes: List<ProbeInfo> = emptyList()
    private var lastProbeError: String? = null

    private val probeCombo = ComboBox(probeComboModel).apply {
        prototypeDisplayValue = "0483:374b:066DFF4857567851"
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
                    val default = projectProbe.selector
                    if (default.isNotBlank()) {
                        append(message("tier1.probe.follow") + "  ")
                        val probe = scannedProbes.firstOrNull { it.probeSelector == default }
                        if (probe != null) appendProbe(probe)
                        else append("[$default]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        return
                    }
                    when {
                        lastProbeError != null -> {
                            icon = AllIcons.General.Warning
                            append(message("cmd.probe.auto"), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            append(message("cmd.probe.failure.suffix"), SimpleTextAttributes.ERROR_ATTRIBUTES)
                        }
                        scannedProbes.size == 1 -> {
                            val p = scannedProbes.first()
                            icon = AllIcons.General.InspectionsOK
                            append(message("cmd.probe.auto"), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            append(message("cmd.probe.single.suffix", p.identifier, p.probeSelector), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                        scannedProbes.size > 1 -> {
                            icon = ProbeIcons.UsbProbe
                            append(message("cmd.probe.auto"), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                            append(message("cmd.probe.multiple.suffix", scannedProbes.size), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                        else -> {
                            icon = AllIcons.General.Information
                            append(message("cmd.probe.auto"), SimpleTextAttributes.REGULAR_ATTRIBUTES)
                            append(message("cmd.probe.none.suffix"), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                        }
                    }
                } else {
                    val matched = scannedProbes.firstOrNull { it.probeSelector == selector }
                    icon = ProbeIcons.UsbProbe
                    if (matched != null) {
                        appendProbe(matched)
                    } else {
                        append(selector, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        append(message("cmd.probe.custom.suffix"), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                }
            }
        }
    }

    private val manualProbeButton = JButton(message("tier1.probe.manual")).apply {
        toolTipText = message("tier1.probe.manual.tip")
        addActionListener {
            Messages.showInputDialog(project, message("tier1.probe.manual.prompt"), message("tier1.probe.manual"),
                null, probeSelection(), null)?.trim()?.let(::selectProbe)
        }
    }
    private val defaultProbeButton = JButton(message("tier1.probe.set.default")).apply {
        toolTipText = message("tier1.probe.set.default.tip")
        addActionListener {
            val choice = probeSelection()
            if (choice.isNotBlank()) {
                projectProbe.select(choice)
                selectProbe("")
            }
        }
    }

    private val refreshProbeButton = JButton(AllIcons.Actions.Refresh).apply {
        toolTipText = message("cmd.probe.refresh.tip")
        preferredSize = JBUI.size(28, 28)
        addActionListener { refreshProbeListAsync(userInitiated = true) }
    }

    private val sniffMcuButton = JButton(message("cmd.chip.connection"), ProbeIcons.UsbProbe).apply {
        toolTipText = message("cmd.chip.connection.tip")
        addActionListener { triggerMcuSniffInEditor() }
    }

    private lateinit var autoFillLink: ActionLink

    private val protocolCombo = ComboBox(WireProtocol.entries.toTypedArray())
    private val speedSpinner = JSpinner(SpinnerNumberModel(4000, 50, 50000, 500))
    private val coreSpinner = JSpinner(SpinnerNumberModel(0, 0, 15, 1))

    private val activeProfileBadge = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val commandField = ExpandableTextField().apply {
        name = "chipprobe.cargo.command"
        columns = 20
        setMonospaced(true)
        toolTipText = message("cargo.command.tip")
        emptyText.text = "build --package firmware --bin app --target thumbv7em-none-eabihf"
        accessibleContext.accessibleName = message("cargo.command.label")
    }
    private var editedConfiguration: ProbeRsRunConfiguration? = null
    private var toolbarProfile = "dev"
    private val catalogTimer = Timer(220) { loadChipCatalogAsync() }.apply { isRepeats = false }
    private val commandValidator = ComponentValidator(this)
    private val chipValidator = ComponentValidator(this)

    private val globalEnvSettingsButton = JButton(message("cmd.env.button"), AllIcons.General.Settings).apply {
        toolTipText = message("cmd.env.tip")
        addActionListener {
            ChipProbeSettingsConfigurable.openSettingsDialog(project)
            refreshCatalogSoon()
        }
    }
    private val elfPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(message("cmd.elf.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("cmd.elf.placeholder")
    }
    private val svdPathField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileDescriptor("svd")
                .withTitle(message("cmd.svd.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("cmd.svd.placeholder")
    }

    private val connectUnderResetCheck = JBCheckBox(message("cmd.reset.connect"), false).apply {
        toolTipText = message("cmd.reset.connect.tip")
    }
    private val flashCheck = JBCheckBox(message("cmd.flash.enable"), true).apply {
        toolTipText = message("tier2.flash.tip")
    }
    private val flashEraseModeCombo = ComboBox(FlashEraseMode.entries.toTypedArray())
    private val preverifyCheck = JBCheckBox(message("cmd.flash.preverify"), ProbeRsRunnerSync.DEFAULT_PREVERIFY).apply {
        toolTipText = message("cmd.flash.preverify.tip")
    }
    private val verifyCheck = JBCheckBox(message("cmd.flash.verify"), false)
    private val openEraseDialogButton = JButton(message("cmd.flash.manage"), ProbeIcons.ChipErase).apply {
        toolTipText = message("cmd.flash.manage.tip")
        addActionListener { openStandaloneEraseDialogFromEditor() }
    }

    private val haltAfterResetCheck = JBCheckBox(message("cmd.reset.halt"), false).apply {
        toolTipText = message("cmd.reset.halt.tip")
    }
    private val catchHardfaultCheck = JBCheckBox(message("cmd.reset.hardfault"), true).apply {
        toolTipText = message("cmd.reset.hardfault.tip")
    }
    private val catchResetCheck = JBCheckBox(message("cmd.reset.catch"), false).apply {
        toolTipText = message("cmd.reset.catch.tip")
    }

    private val rttEnableCheck = JBCheckBox(message("cmd.rtt.enable"), true)
    private val rttFormatCombo = ComboBox(RttDataFormat.entries.toTypedArray()).apply { formatItems { it.displayName } }
    private val rttTimestampCheck = JBCheckBox(message("cmd.rtt.timestamp"), true)

    private val customTargetButton = JButton(message("custom.target.open.button"), ProbeIcons.Mcu).apply {
        toolTipText = message("custom.target.open.tip")
        addActionListener { openCustomTargetDialog() }
    }
    private val customYamlBadgeLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        icon = ProbeIcons.Mcu
    }
    private lateinit var clearCustomYamlLink: ActionLink
    private lateinit var customYamlBannerRow: JPanel
    private val manageCustomYamlButton = JButton(message("custom.target.manage.button"), ProbeIcons.Mcu).apply {
        toolTipText = message("custom.target.open.tip")
        addActionListener { openCustomTargetDialog() }
    }
    private val chipYamlField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.singleFile()
                .withTitle(message("cmd.advanced.yaml.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("cmd.advanced.yaml.placeholder")
    }
    private val probeRsArgsField = ExpandableTextField().apply {
        name = "chipprobe.probers.args"
        columns = 20
        setMonospaced(true)
        toolTipText = message("cmd.advanced.extra.tip")
        emptyText.text = message("cmd.advanced.extra.placeholder")
        accessibleContext.accessibleName = message("cmd.advanced.extra.label")
    }
    private val runnerSyncStatusLabel = JBLabel(message("cmd.runner.sync.none")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }
    private lateinit var runnerSyncActionLink: ActionLink
    private var detectedRunnerConfig: CargoProbeRsRunnerConfig? = null
    private var currentExtraArgs: String = ""
    private var currentAllowEraseAll: Boolean = false
    private var syncingFromGui = false
    private var syncingFromArgs = false
    private var resettingEditor = false
    private var advancedExpanded = false
    private lateinit var advancedToggleLink: ActionLink
    private lateinit var advancedContentPanel: JPanel

    override fun createEditor(): JComponent {
        projectProbe.subscribe(this) { probeCombo.repaint() }
        probeCombo.addActionListener { defaultProbeButton.isEnabled = probeSelection().isNotBlank() }
        defaultProbeButton.isEnabled = probeSelection().isNotBlank()
        val probeRow = probeSelectionRow(probeCombo, manualProbeButton, defaultProbeButton, refreshProbeButton)

        autoFillLink = ActionLink(message("cmd.autofill")) {
            autoDetectFromWorkspace(autoFillLink)
        }.apply {
            toolTipText = message("cmd.autofill.tip")
        }

        clearCustomYamlLink = ActionLink(message("custom.target.clear")) {
            chipYamlField.text = ""
        }.apply {
            toolTipText = message("custom.target.clear.tip")
        }
        customYamlBannerRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(3)
            add(customYamlBadgeLabel, BorderLayout.CENTER)
            add(clearCustomYamlLink, BorderLayout.EAST)
            isVisible = false
        }

        val chipRow = chipSelectionRow(
            chipCombo = chipEditorField,
            sniffButton = sniffMcuButton,
            autoFillLink = autoFillLink,
            errorLabel = chipErrorLabel,
            customTargetButton = customTargetButton,
            customBanner = customYamlBannerRow
        )

        val wireRow = wireOptionsRow(
            modeCombo = modeCombo,
            protocolLabel = JBLabel(message("cmd.wire.protocol")),
            protocolCombo = protocolCombo,
            speedLabel = JBLabel(message("cmd.wire.speed")),
            speedSpinner = speedSpinner,
            coreLabel = JBLabel(message("cmd.wire.core")),
            coreSpinner = coreSpinner
        )

        val buildRow = cargoBuildFields(commandField, activeProfileBadge)
        commandValidator.withValidator {
            runCatching { FirmwareCargoCommand.arguments(commandField.text) }.exceptionOrNull()?.let { err ->
                ValidationInfo(err.message?.takeIf(String::isNotBlank) ?: message("cargo.command.invalid"), commandField)
            }
        }.installOn(commandField)
        chipValidator.withValidator {
            chipError()?.let { ValidationInfo(it, chipEditorField) }
        }.installOn(chipEditorField)
        chipEditorField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = updateChipError()
        })
        chipEditorField.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusLost(e: java.awt.event.FocusEvent) {
                if (resolvedEditorChipYamlPath().isNotEmpty()) return
                val name = ProbeRsCliService.canonicalChip(chipEditorField.text, cachedChipTargets)
                if (currentCatalog && name != null && name != chipEditorField.text) chipEditorField.setChip(name)
            }
        })
        commandField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                updateProfileBadge()
                commandValidator.revalidate()
                refreshCatalogSoon()
            }
        })
        val toolchainChanged = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshCatalogSoon()
        }
        workDirField.textField.document.addDocumentListener(toolchainChanged)
        probeExeField.textField.document.addDocumentListener(toolchainChanged)
        envComponent.addChangeListener {
            refreshCatalogSoon()
            refreshCustomYamlTargets()
            updateChipError()
        }
        project.messageBus.connect(this).subscribe(ExecutionTargetManager.TOPIC, object : ExecutionTargetListener {
            override fun activeTargetChanged(newTarget: ExecutionTarget) {
                runOnEdtModalSafe { updatePreviewProfile(newTarget) }
            }
        })

        val envRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = JBUI.Borders.empty()
            add(envComponent.component, BorderLayout.CENTER)
            add(globalEnvSettingsButton, BorderLayout.EAST)
        }

        val flashRow1 = flashPrimaryRow(flashCheck, JBLabel(message("cmd.flash.erase")), flashEraseModeCombo)
        val flashRow2 = flashSecondaryRow(preverifyCheck, verifyCheck, openEraseDialogButton)
        val (resetRow1, resetRow2) = resetAndExceptionRows(
            haltAfterResetCheck = haltAfterResetCheck,
            connectUnderResetCheck = connectUnderResetCheck,
            catchHardfaultCheck = catchHardfaultCheck,
            catchResetCheck = catchResetCheck
        )

        probeToolchainSourceCombo.addActionListener {
            updateProbeToolchainRowState()
            refreshProbeListAsync(userInitiated = false)
            loadChipCatalogAsync()
        }
        flashCheck.addActionListener {
            updateFlashControls()
            onGuiOptionChanged()
        }
        modeCombo.addActionListener {
            updateFlashControls()
            onGuiOptionChanged()
        }
        rttEnableCheck.addActionListener { updateRttControls() }
        updateFlashControls()
        updateRttControls()

        val probeToolchainRow = probeToolchainRow(probeToolchainSourceCombo, probeExeField, downloadProbeRsButton)

        val rttRow = rttOptionsRow(rttEnableCheck, JBLabel(message("cmd.rtt.format")), rttFormatCombo, rttTimestampCheck)

        runnerSyncActionLink = ActionLink(message("cmd.runner.sync.action")) {
            val runner = detectedRunnerConfig ?: return@ActionLink
            applyRunnerConfigToEditor(runner)
        }.apply {
            toolTipText = message("cmd.runner.sync.action.tip")
            isVisible = false
        }
        val runnerSyncRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.empty()
            add(runnerSyncStatusLabel, BorderLayout.CENTER)
            add(runnerSyncActionLink, BorderLayout.EAST)
        }
        val chipYamlRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = JBUI.Borders.empty()
            add(chipYamlField, BorderLayout.CENTER)
            add(manageCustomYamlButton, BorderLayout.EAST)
        }
        // Wrap FormBuilder labels in JBLabel so literal '&' characters (e.g. "Session & wire")
        // are not interpreted as Swing keyboard mnemonics.
        fun formLabel(key: String) = JBLabel(message(key))

        advancedContentPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent(formLabel("cmd.advanced.yaml.label"), chipYamlRow)
            .addLabeledComponent(formLabel("cmd.advanced.extra.label"), fullWidthTextFieldRow(probeRsArgsField))
            .addComponent(runnerSyncRow)
            .panel.apply {
                border = JBUI.Borders.empty(4, 16, 2, 0)
                isVisible = false
            }
        advancedToggleLink = ActionLink(message("cmd.advanced.toggle")) {
            setAdvancedExpanded(!advancedExpanded)
        }.apply {
            icon = AllIcons.General.ArrowRight
            iconTextGap = JBUI.scale(4)
        }
        val advancedHeaderRow = horizontalInlineRow(advancedToggleLink to 0)

        chipYamlField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                refreshCustomYamlTargets()
                updateChipError()
                onGuiOptionChanged()
            }
        })
        probeRsArgsField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = syncArgsFieldToGui()
        })
        chipEditorField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = onGuiOptionChanged()
        })
        probeCombo.addActionListener { onGuiOptionChanged() }
        protocolCombo.addActionListener { onGuiOptionChanged() }
        speedSpinner.addChangeListener { onGuiOptionChanged() }
        connectUnderResetCheck.addActionListener { onGuiOptionChanged() }
        flashEraseModeCombo.addActionListener { onGuiOptionChanged() }
        preverifyCheck.addActionListener { onGuiOptionChanged() }
        verifyCheck.addActionListener { onGuiOptionChanged() }
        catchHardfaultCheck.addActionListener { onGuiOptionChanged() }
        catchResetCheck.addActionListener { onGuiOptionChanged() }

        val form = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator(message("cmd.target.section")))
            .addLabeledComponent(formLabel("cmd.target.chip"), chipRow)
            .addLabeledComponent(formLabel("cmd.target.probe"), probeRow)
            .addLabeledComponent(formLabel("cmd.target.session"), wireRow)
            .addVerticalGap(6)
            .addComponent(TitledSeparator(message("cmd.build.section")))
            .addLabeledComponent(formLabel("cmd.build.directory"), workDirField)
            .addLabeledComponent(formLabel("cargo.command.label"), buildRow)
            .addLabeledComponent(formLabel("cmd.build.env"), envRow)
            .addLabeledComponent(formLabel("cmd.build.elf"), elfPathField)
            .addVerticalGap(6)
            .addComponent(TitledSeparator(message("cmd.flash.section")))
            .addLabeledComponent(formLabel("cmd.flash.options"), flashRow1)
            .addLabeledComponent(JBLabel(), flashRow2, JBUI.scale(4), false)
            .addLabeledComponent(formLabel("cmd.reset.options"), resetRow1)
            .addLabeledComponent(JBLabel(), resetRow2, JBUI.scale(4), false)
            .addLabeledComponent(formLabel("cmd.rtt.label"), rttRow)
            .addLabeledComponent(formLabel("cmd.svd.label"), svdPathField)
            .addLabeledComponent(formLabel("cmd.toolchain.label"), probeToolchainRow)
            .addVerticalGap(6)
            .addComponent(advancedHeaderRow)
            .addComponent(advancedContentPanel)
            .panel

        form.border = JBUI.Borders.empty(4, 8)
        return JPanel(BorderLayout()).apply {
            add(form, BorderLayout.NORTH)
        }
    }

    override fun disposeEditor() {
        disposed.set(true)
        chipEditorField.dismiss()
        catalogTimer.stop()
        super.disposeEditor()
    }

    private fun updatePreviewProfile(target: ExecutionTarget) {
        val config = editedConfiguration ?: return
        val selected = RunManager.getInstance(project).selectedConfiguration?.configuration
        toolbarProfile = if (selected is ProbeRsRunConfiguration && selected.name == config.name &&
            selected.commandCargoProfile() == null && target is ProbeRsBuildProfileExecutionTarget) {
            target.profileName
        } else config.fallbackCargoProfileName()
        updateProfileBadge()
    }

    private fun commandArgs() = runCatching { FirmwareCargoCommand.arguments(commandField.text) }.getOrDefault(emptyList())

    private fun commandBinary() = CargoBuildSelection(File("."), commandArgs()).bins.singleOrNull().orEmpty()

    private fun updateProfileBadge() {
        val selection = CargoBuildSelection(File("."), commandArgs())
        val explicit = selection.explicitProfile
        activeProfileBadge.text = message(if (explicit != null) "cargo.profile.command" else "cargo.profile.toolbar", explicit ?: toolbarProfile)
    }

    private fun refreshCatalogSoon() {
        chipLoadSeq.incrementAndGet()
        currentCatalog = false
        catalogTimer.restart()
    }

    private fun setAdvancedExpanded(expanded: Boolean) {
        advancedExpanded = expanded
        if (::advancedContentPanel.isInitialized) {
            advancedContentPanel.isVisible = expanded
            advancedToggleLink.icon = if (expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
            advancedContentPanel.parent?.revalidate()
            advancedContentPanel.parent?.repaint()
        }
    }

    private fun resolvedEditorChipYamlPath(): String {
        val raw = chipYamlField.text.trim()
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        if (raw.isNotEmpty()) {
            return if (File(raw).isAbsolute || workDir == null) raw else workDir.resolve(raw).normalize().path
        }
        val fromEnv = envComponent.envData.envs["PROBE_RS_CHIP_DESCRIPTION_PATH"]?.trim().orEmpty()
        if (fromEnv.isEmpty()) return ""
        return if (File(fromEnv).isAbsolute || workDir == null) fromEnv else workDir.resolve(fromEnv).normalize().path
    }

    private fun openCustomTargetDialog() {
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = project.basePath?.let(::File)
        val binary = commandBinary()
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
        val dialog = ProbeRsCustomTargetDialog(
            project = project,
            workDir = workDir,
            initialChipName = chipEditorField.text.trim(),
            initialYamlPath = resolvedEditorChipYamlPath(),
            customEnv = env,
            passParentEnvs = passParent
        )
        if (!dialog.showAndGet()) return
        val selection = dialog.selectedTarget ?: return
        val storedYamlPath = ProbeRsCustomTargetManager.formatStoredPath(selection.yamlFile, workDir)
        resettingEditor = true
        try {
            chipYamlField.text = storedYamlPath
            chipEditorField.setChip(selection.chipName)
            chipEditorField.setCustomTargets(selection.parsed.toChipTargets(message("custom.target.badge.tag")))
        } finally {
            resettingEditor = false
        }
        refreshCustomYamlTargets()
        syncGuiToArgsField(preserveFocusText = false)
        updateChipError()
        updateRunnerSyncStatus()
    }

    private fun refreshCustomYamlTargets() {
        val resolved = resolvedEditorChipYamlPath()
        if (resolved.isEmpty()) {
            chipEditorField.setCustomTargets(emptyList())
            if (::customYamlBannerRow.isInitialized) {
                customYamlBannerRow.isVisible = false
            }
            return
        }
        val yamlFile = File(resolved)
        if (!yamlFile.isFile) {
            chipEditorField.setCustomTargets(emptyList())
            if (::customYamlBannerRow.isInitialized) {
                customYamlBadgeLabel.icon = AllIcons.General.Warning
                customYamlBadgeLabel.text = message("custom.target.banner.missing", yamlFile.name)
                customYamlBadgeLabel.toolTipText = yamlFile.path
                customYamlBannerRow.isVisible = true
            }
            return
        }
        val parsed = ProbeRsTargetYamlParser.parseFile(yamlFile)
        if (parsed != null) {
            chipEditorField.setCustomTargets(parsed.toChipTargets(message("custom.target.badge.tag")))
            if (::customYamlBannerRow.isInitialized) {
                val activeVariant = parsed.findVariant(chipEditorField.text)
                val warnings = parsed.warningsFor(activeVariant)
                customYamlBadgeLabel.icon = if (warnings.isEmpty()) ProbeIcons.Mcu else AllIcons.General.Warning
                customYamlBadgeLabel.text = if (parsed.variants.isNotEmpty()) {
                    message("custom.target.banner.loaded", yamlFile.name, parsed.variants.size)
                } else {
                    message("custom.target.banner.file", yamlFile.name)
                }
                customYamlBadgeLabel.toolTipText = buildString {
                    append(yamlFile.path)
                    if (warnings.isNotEmpty()) {
                        append(" — ")
                        append(warnings.joinToString(", "))
                    }
                }
                customYamlBannerRow.isVisible = true
            }
        } else {
            chipEditorField.setCustomTargets(emptyList())
            if (::customYamlBannerRow.isInitialized) {
                customYamlBadgeLabel.icon = AllIcons.General.Warning
                customYamlBadgeLabel.text = message("custom.target.banner.file", yamlFile.name)
                customYamlBadgeLabel.toolTipText = yamlFile.path
                customYamlBannerRow.isVisible = true
            }
        }
    }

    private fun onGuiOptionChanged() {
        if (syncingFromArgs || resettingEditor) return
        syncGuiToArgsField(preserveFocusText = false)
        updateRunnerSyncStatus()
    }

    private fun formatCurrentProbeRsArgs(): String = ProbeRsRunnerSync.formatEditorArguments(
        chip = chipEditorField.text,
        chipDescriptionPath = chipYamlField.text,
        probeSelector = probeSelection(),
        wireProtocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD,
        speedKhz = (speedSpinner.value as? Int) ?: ProbeRsRunnerSync.DEFAULT_SPEED_KHZ,
        isLaunch = modeCombo.selectedItem == DebugSessionMode.LAUNCH,
        flashingEnabled = flashCheck.isSelected,
        connectUnderReset = connectUnderResetCheck.isSelected,
        allowEraseAll = currentAllowEraseAll,
        flashEraseMode = (flashEraseModeCombo.selectedItem as? FlashEraseMode) ?: FlashEraseMode.SECTOR_ERASE,
        preverifyBeforeFlashing = preverifyCheck.isSelected,
        verifyAfterFlashing = verifyCheck.isSelected,
        catchHardfault = catchHardfaultCheck.isSelected,
        catchReset = catchResetCheck.isSelected,
        extraArgs = currentExtraArgs
    )

    /**
     * Projects the current GUI controls plus unmapped residual flags (`currentExtraArgs`) into
     * `probeRsArgsField`. Skips rewriting when the arguments box is actively focused during an
     * IDE Apply/reset cycle so user typing and caret position are never disrupted.
     */
    private fun syncGuiToArgsField(preserveFocusText: Boolean = false) {
        if (syncingFromArgs || resettingEditor) return
        if (preserveFocusText && probeRsArgsField.hasFocus()) return
        val formatted = formatCurrentProbeRsArgs()
        if (probeRsArgsField.text == formatted) return
        syncingFromGui = true
        try {
            probeRsArgsField.text = formatted
            probeRsArgsField.caretPosition = 0
        } finally {
            syncingFromGui = false
        }
    }

    /**
     * Parses live edits in `probeRsArgsField` and pushes recognized `probe-rs` flags back into
     * their corresponding GUI widgets while retaining unrecognized flags in `currentExtraArgs`.
     */
    private fun syncArgsFieldToGui() {
        if (syncingFromGui || resettingEditor) return
        val workPath = workDirField.text.trim().takeIf(String::isNotEmpty)?.let { Paths.get(it) }
        val parsed = ProbeRsRunnerSync.parseEditorArguments(probeRsArgsField.text, workPath)
        syncingFromArgs = true
        try {
            currentExtraArgs = parsed.extraArgs
            currentAllowEraseAll = parsed.allowEraseAll
            if (!parsed.hasChipFlag) {
                if (chipEditorField.text.isNotEmpty()) chipEditorField.setChip("")
            } else if (parsed.chip != null && chipEditorField.text != parsed.chip) {
                chipEditorField.setChip(parsed.chip)
            }
            if (!parsed.hasChipDescriptionFlag) {
                if (chipYamlField.text.isNotEmpty()) chipYamlField.text = ""
            } else if (parsed.chipDescriptionPath != null && chipYamlField.text != parsed.chipDescriptionPath) {
                chipYamlField.text = parsed.chipDescriptionPath
            }
            if (!parsed.hasProbeFlag) {
                if (probeSelection().isNotEmpty()) selectProbe("")
            } else if (parsed.probeSelector != null && probeSelection() != parsed.probeSelector) {
                selectProbe(parsed.probeSelector)
            }
            if (parsed.hasProtocolFlag && parsed.wireProtocol != null && protocolCombo.selectedItem != parsed.wireProtocol) {
                protocolCombo.selectedItem = parsed.wireProtocol
            }
            // Clamp to the spinner's model bounds so partial digits (e.g. `--speed 8` on the way to `8000`) do not throw.
            if (parsed.hasSpeedFlag && parsed.speedKhz != null && parsed.speedKhz in 50..50000 &&
                speedSpinner.value != parsed.speedKhz
            ) {
                speedSpinner.value = parsed.speedKhz
            }
            if (modeCombo.selectedItem == DebugSessionMode.LAUNCH && flashCheck.isSelected) {
                if (connectUnderResetCheck.isSelected != parsed.connectUnderReset) {
                    connectUnderResetCheck.isSelected = parsed.connectUnderReset
                }
                if (flashEraseModeCombo.selectedItem != parsed.flashEraseMode) {
                    flashEraseModeCombo.selectedItem = parsed.flashEraseMode
                }
                if (preverifyCheck.isSelected != parsed.preverifyBeforeFlashing) {
                    preverifyCheck.isSelected = parsed.preverifyBeforeFlashing
                }
                if (verifyCheck.isSelected != parsed.verifyAfterFlashing) {
                    verifyCheck.isSelected = parsed.verifyAfterFlashing
                }
            }
            if (catchHardfaultCheck.isSelected != parsed.catchHardfault) {
                catchHardfaultCheck.isSelected = parsed.catchHardfault
            }
            if (catchResetCheck.isSelected != parsed.catchReset) {
                catchResetCheck.isSelected = parsed.catchReset
            }
        } finally {
            syncingFromArgs = false
        }
        updateChipError()
        updateRunnerSyncStatus()
    }

    private fun updateRunnerSyncStatus() {
        if (!::runnerSyncActionLink.isInitialized) return
        val runner = detectedRunnerConfig
        val status = ProbeRsRunnerSync.classifyStatus(
            runner = runner,
            chip = chipEditorField.text,
            probeSelector = probeSelection(),
            wireProtocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD,
            speedKhz = (speedSpinner.value as? Int) ?: ProbeRsRunnerSync.DEFAULT_SPEED_KHZ,
            connectUnderReset = connectUnderResetCheck.isSelected,
            allowEraseAll = currentAllowEraseAll,
            flashEraseMode = (flashEraseModeCombo.selectedItem as? FlashEraseMode) ?: FlashEraseMode.SECTOR_ERASE,
            preverifyBeforeFlashing = preverifyCheck.isSelected,
            verifyAfterFlashing = verifyCheck.isSelected,
            catchHardfault = catchHardfaultCheck.isSelected,
            catchReset = catchResetCheck.isSelected,
            chipDescriptionPath = chipYamlField.text,
            probeRsExtraArgs = currentExtraArgs
        )
        when (status) {
            ProbeRsRunnerSync.SyncStatus.NONE -> {
                runnerSyncStatusLabel.text = message("cmd.runner.sync.none")
                runnerSyncStatusLabel.toolTipText = null
                runnerSyncActionLink.isVisible = false
            }
            ProbeRsRunnerSync.SyncStatus.SYNCED -> {
                runnerSyncStatusLabel.text = message("cmd.runner.sync.synced")
                runnerSyncStatusLabel.toolTipText = runner?.rawCommand
                runnerSyncActionLink.isVisible = false
            }
            ProbeRsRunnerSync.SyncStatus.OVERRIDDEN -> {
                runnerSyncStatusLabel.text = message("cmd.runner.sync.overridden")
                runnerSyncStatusLabel.toolTipText = runner?.rawCommand
                runnerSyncActionLink.isVisible = true
            }
        }
    }

    /** Applies a `.cargo/config.toml` `probe-rs` runner snapshot to all GUI widgets and the arguments box. */
    private fun applyRunnerConfigToEditor(runner: CargoProbeRsRunnerConfig?) {
        detectedRunnerConfig = runner
        resettingEditor = true
        try {
            if (runner != null) {
                runner.chip?.let { chipEditorField.setChip(it) }
                selectProbe(runner.probeSelector.orEmpty())
                protocolCombo.selectedItem = runner.wireProtocol ?: WireProtocol.SWD
                speedSpinner.value = runner.speedKhz ?: ProbeRsRunnerSync.DEFAULT_SPEED_KHZ
                connectUnderResetCheck.isSelected = runner.connectUnderReset ?: false
                currentAllowEraseAll = runner.allowEraseAll ?: false
                flashEraseModeCombo.selectedItem = runner.flashEraseMode ?: FlashEraseMode.SECTOR_ERASE
                preverifyCheck.isSelected = runner.preverifyBeforeFlashing ?: ProbeRsRunnerSync.DEFAULT_PREVERIFY
                verifyCheck.isSelected = runner.verifyAfterFlashing ?: false
                catchHardfaultCheck.isSelected = runner.catchHardfault ?: true
                catchResetCheck.isSelected = runner.catchReset ?: false
                chipYamlField.text = runner.chipDescriptionPath.orEmpty()
                currentExtraArgs = runner.extraArgs
                if (!runner.chipDescriptionPath.isNullOrBlank() || runner.extraArgs.isNotBlank()) {
                    setAdvancedExpanded(true)
                }
            } else {
                currentAllowEraseAll = false
                currentExtraArgs = ""
                chipYamlField.text = ""
            }
        } finally {
            resettingEditor = false
        }
        syncGuiToArgsField(preserveFocusText = false)
        updateChipError()
        updateRunnerSyncStatus()
    }

    private fun chipError(): String? {
        val customYaml = resolvedEditorChipYamlPath()
        if (customYaml.isNotEmpty()) {
            return if (!File(customYaml).isFile) message("chip.yaml.missing", customYaml) else null
        }
        val input = chipEditorField.text.trim()
        return if (currentCatalog && input.isNotEmpty() && ProbeRsCliService.canonicalChip(input, cachedChipTargets) == null)
            message("chip.unsupported", input) else null
    }

    private fun updateChipError() {
        val error = chipError()
        chipErrorLabel.text = error.orEmpty()
        chipErrorLabel.isVisible = error != null
        chipValidator.revalidate()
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
            innerField.emptyText.text = message("cmd.toolchain.path")
            probeExeField.toolTipText = probeExeField.text.trim().ifEmpty { null }
            innerField.toolTipText = probeExeField.toolTipText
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
                    if (status.exists) {
                        innerField.emptyText.text = formatCompactToolchainSummary(
                            status.versionText,
                            status.resolvedPath,
                            message("cmd.toolchain.ready")
                        )
                        val fullTip = "${status.versionText ?: message("cmd.toolchain.ready")} (${status.resolvedPath})"
                        probeExeField.toolTipText = fullTip
                        innerField.toolTipText = fullTip
                    } else {
                        innerField.emptyText.text = message("cmd.toolchain.missing")
                        probeExeField.toolTipText = message("cmd.toolchain.missing")
                        innerField.toolTipText = message("cmd.toolchain.missing")
                    }
                }
            }, "chipprobe-editor-toolchain-status").apply { isDaemon = true; start() }
        }
    }

    private fun selectEditorProbe(selector: String, exe: String, env: Map<String, String>,
                                  passParent: Boolean, workDir: File?): String? = try {
        ProbeLaunchGuard.select(project, com.probers.debug.model.ProbeRsLaunchSettings(
            probeSelector = selector, probeRsExecutable = exe, envVars = env,
            passParentEnvs = passParent, workingDirectory = workDir?.path.orEmpty()))?.probeSelector
    } catch (error: com.intellij.execution.ExecutionException) {
        Messages.showErrorDialog(project, error.message.orEmpty(), message("tier1.probe.select"))
        null
    }

    private fun triggerMcuSniffInEditor() {
        val chip = chipEditorField.text.trim()
        val probe = probeSelection()
        val protocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        val speed = (speedSpinner.value as? Int) ?: 4000
        val underReset = connectUnderResetCheck.isSelected
        val exeToken = currentProbeRsExecutable()
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = project.basePath?.let(::File)
        val binary = commandBinary()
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
        val customYaml = resolvedEditorChipYamlPath().takeIf(String::isNotEmpty)
        val selected = selectEditorProbe(probe, exeToken, env, passParent, workDir) ?: return
        ProbeRsHardwareDialogs.runMcuConnectionSnifferModal(
            project = project,
            chipName = chip,
            probeSelector = selected,
            protocol = protocol,
            speedKhz = speed,
            connectUnderReset = underReset,
            probeRsExecutable = exeToken,
            customEnv = env,
            passParentEnvs = passParent,
            workDir = workDir,
            chipDescriptionPath = customYaml
        )
    }

    private fun openStandaloneEraseDialogFromEditor() {
        val chip = chipEditorField.text.trim()
        val probe = probeSelection()
        val protocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        val speed = (speedSpinner.value as? Int) ?: 4000
        val underReset = connectUnderResetCheck.isSelected
        val exeToken = currentProbeRsExecutable()
        val workDir = workDirField.text.trim().ifEmpty { project.basePath.orEmpty() }
            .takeIf { it.isNotEmpty() }?.let(::File)
        val projectDir = project.basePath?.let(::File)
        val binary = commandBinary()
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
        val customYaml = resolvedEditorChipYamlPath().takeIf(String::isNotEmpty)
        val extraCliArgs = currentExtraArgs.trim()
        val verifyElf = elfPathField.text.trim().ifEmpty {
            editedConfiguration?.resolveEffectiveBinaryPath().orEmpty()
        }.takeIf(String::isNotBlank)
        val resolvedExe = ProbeRsCliService.resolveExecutable(exeToken, env, passParent, workDir)
        val initialProbe = projectProbe.effective(probe)
        val dialog = ProbeRsEraseAndDumpDialog(
            project = project,
            initialChip = chip,
            probeSelector = initialProbe,
            protocol = protocol,
            speedKhz = speed,
            initialConnectUnderReset = underReset,
            probeRsExecutable = resolvedExe,
            customEnv = env,
            passParentEnvs = passParent,
            workDir = workDir,
            chipDescriptionPath = customYaml,
            initialVerifyFirmware = verifyElf,
            extraCliArgs = extraCliArgs
        )
        if (!dialog.showAndGet()) return
        val action = dialog.selectedActionResult ?: return
        val tempCleanup = (action as? ProbeRsEraseAndDumpDialog.DialogActionResult.Erase)?.plan?.tempPayloadFile
        val selected = selectEditorProbe(probe, resolvedExe, env, passParent, workDir)
        if (selected == null) {
            tempCleanup?.delete()
            return
        }
        fun makeCmd(subArgs: List<String>): GeneralCommandLine {
            val guardedArgs = ProbeRsHardwareOps.withProbeSelector(subArgs, selected)
            val cmd = GeneralCommandLine(listOf(resolvedExe) + guardedArgs)
                .withCharset(StandardCharsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            cmd.environment.putAll(env)
            cmd.withEnvironment("CLICOLOR_FORCE", "1")
            if (workDir != null && workDir.isDirectory) {
                cmd.withWorkDirectory(workDir)
            }
            return cmd
        }
        when (action) {
            is ProbeRsEraseAndDumpDialog.DialogActionResult.FlashImages -> {
                try {
                    val runSteps = action.steps.map { step ->
                        ProbeRsCommandRun.Step(step.label, makeCmd(step.commandArgs))
                    }
                    ProbeRsCommandRun(action.title).startSequence(project, runSteps)
                } catch (t: Throwable) {
                    Messages.showErrorDialog(project, message("cmd.execution.failed", t.message.orEmpty()), "ChipProbe")
                }
            }
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Erase -> {
                try {
                    ProbeRsCommandRun(action.plan.title).start(project, makeCmd(action.plan.commandArgs), action.plan.tempPayloadFile)
                } catch (t: Throwable) {
                    action.plan.tempPayloadFile?.delete()
                    Messages.showErrorDialog(project, message("cmd.execution.failed", t.message.orEmpty()), "ChipProbe")
                }
            }
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Readback -> {
                try {
                    ProbeRsCommandRun(action.title).start(project, makeCmd(action.commandArgs))
                } catch (t: Throwable) {
                    Messages.showErrorDialog(project, message("cmd.execution.failed", t.message.orEmpty()), "ChipProbe")
                }
            }
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Verify -> {
                try {
                    ProbeRsCommandRun(action.title).start(project, makeCmd(action.commandArgs))
                } catch (t: Throwable) {
                    Messages.showErrorDialog(project, message("cmd.execution.failed", t.message.orEmpty()), "ChipProbe")
                }
            }
        }
    }

    private fun withEditorEnvironment(threadName: String, action: (String, Map<String, String>, Boolean) -> Unit) {
        val snapshot = editedConfiguration?.clone() as? ProbeRsRunConfiguration ?: return
        snapshot.workingDirectory = workDirField.text.trim()
        snapshot.programBinary = elfPathField.text.trim()
        snapshot.envData = envComponent.envData
        snapshot.envFilePaths = envComponent.envFilePaths.toList()
        val draft = commandField.text
        if (runCatching { FirmwareCargoCommand.arguments(draft) }.isSuccess) snapshot.cargoCommand = draft
        val exe = currentProbeRsExecutable()
        Thread({
            val env = snapshot.resolveEffectiveEnvironment()
            val parent = snapshot.envData.isPassParentEnvs
            val executable = ProbeRsCliService.resolveExecutable(exe, env, parent, snapshot.effectiveWorkingDirectory())
            action(executable, env, parent)
        }, threadName).apply { isDaemon = true; start() }
    }

    private fun loadChipCatalogAsync() {
        catalogTimer.stop()
        val seq = chipLoadSeq.incrementAndGet()
        withEditorEnvironment("chipprobe-chip-catalog-loader") { exe, effectiveEnv, passParent ->
            val chips = ProbeRsCliService.listChips(
                probeRsExecutable = exe,
                customEnv = effectiveEnv,
                passParentEnvs = passParent
            )
            runOnEdtModalSafe {
                if (seq != chipLoadSeq.get()) return@runOnEdtModalSafe
                currentCatalog = true
                cachedChipTargets = chips
                chipEditorField.setCatalog(chips)
                updateChipError()
            }
        }
    }

    private fun autoDetectFromWorkspace(anchor: Component) {
        val workDirText = workDirField.text.trim()
        val basePath = project.basePath.orEmpty()
        val searchRoots = listOf(workDirText, basePath).filter { it.isNotEmpty() }.distinct()
        if (searchRoots.isEmpty()) {
            Messages.showInfoMessage(project, message("cmd.directory.required"), message("cmd.autofill"))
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
                        message("cmd.autofill.none", searchRoots.first()) +
                            message("cmd.autofill.none.help"),
                        message("cmd.autofill.none.title")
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
                                append(message("cmd.autofill.default"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                            }
                            val chipLabel = c.cargoProject.chip ?: message("cmd.autofill.unknown")
                            append("   [$chipLabel]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                            c.cargoProject.targetTriple?.let {
                                append(" · $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                            }
                        }
                    }

                    JBPopupFactory.getInstance()
                        .createPopupChooserBuilder(candidates)
                        .setTitle(message("cmd.autofill.choose"))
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
        chipEditorField.setChip(chosen.chip.orEmpty())
        commandField.text = FirmwareCargoCommand.discovered(chosen.name, candidate.binaryName, chosen.targetTriple,
            chosen.binaryRequiredFeatures[candidate.binaryName].orEmpty())
        commandField.caretPosition = 0
        elfPathField.text = ""
        rttFormatCombo.selectedItem = if (chosen.usesDefmt) RttDataFormat.DEFMT else RttDataFormat.STRING
        svdPathField.text = chosen.svdCandidatePath.orEmpty()
        applyRunnerConfigToEditor(chosen.runnerConfig)
        if (chosen.chip.isNullOrBlank()) {
            Messages.showInfoMessage(
                project,
                message("cmd.autofill.select.chip", chosen.name, candidate.binaryName),
                message("cmd.autofill.select.title")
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

                val current = probeSelection()
                probeComboModel.removeAllElements()
                probeComboModel.addElement("")
                scannedProbes.forEach { probeComboModel.addElement(it.probeSelector) }
                selectProbe(current)
                probeCombo.repaint()

                if (userInitiated && probeCombo.isShowing) {
                    if (scanResult.errorMessage != null) {
                        Messages.showWarningDialog(
                            project,
                            message("cmd.probe.scan.failed", scanResult.resolvedExecutable, scanResult.errorMessage.orEmpty()),
                            message("cmd.probe.scan.title")
                        )
                    } else {
                        probeCombo.showPopup()
                    }
                }
            }
        }
    }

    override fun resetEditorFrom(s: ProbeRsRunConfiguration) {
        val switchingConfig = editedConfiguration !== s
        s.ensureLegacyBeforeRunTaskMigrated()
        detectedRunnerConfig = s.syncFromCargoRunner(force = false)
        resettingEditor = true
        try {
            modeCombo.selectedItem = s.sessionMode
            val rawExe = s.probeRsExecutable.trim()
            when {
                rawExe.isEmpty() || rawExe.equals("probe-rs", ignoreCase = true) || rawExe.equals("probe-rs.exe", ignoreCase = true) -> {
                    probeToolchainSourceCombo.selectedItem = EditorToolchainSource.FOLLOW_OR_AUTO
                    if (probeExeField.text != "") probeExeField.text = ""
                }
                rawExe.equals(ProbeRsToolchainManager.MANAGED_SENTINEL, ignoreCase = true) -> {
                    probeToolchainSourceCombo.selectedItem = EditorToolchainSource.IDE_MANAGED
                    if (probeExeField.text != "") probeExeField.text = ""
                }
                else -> {
                    probeToolchainSourceCombo.selectedItem = EditorToolchainSource.CUSTOM_BINARY
                    if (probeExeField.text != rawExe) probeExeField.text = rawExe
                }
            }
            updateProbeToolchainRowState()
            resetCargoFieldsFrom(s)
            chipEditorField.setChip(s.chip)
            selectProbe(s.probeSelector)
            protocolCombo.selectedItem = s.wireProtocol
            speedSpinner.value = s.speedKhz
            coreSpinner.value = s.coreIndex
            if (elfPathField.text != s.programBinary) elfPathField.text = s.programBinary
            if (svdPathField.text != s.svdFilePath) svdPathField.text = s.svdFilePath
            connectUnderResetCheck.isSelected = s.connectUnderReset
            currentAllowEraseAll = s.allowEraseAll
            flashCheck.isSelected = s.flashingEnabled
            flashEraseModeCombo.selectedItem = s.flashEraseMode
            preverifyCheck.isSelected = s.preverifyBeforeFlashing
            haltAfterResetCheck.isSelected = s.haltAfterReset
            verifyCheck.isSelected = s.verifyAfterFlashing
            catchHardfaultCheck.isSelected = s.catchHardfault
            catchResetCheck.isSelected = s.catchReset
            updateFlashControls()
            rttEnableCheck.isSelected = s.rttEnabled
            rttFormatCombo.selectedItem = s.rttDataFormat
            rttTimestampCheck.isSelected = s.rttShowTimestamps
            if (chipYamlField.text != s.chipDescriptionPath) chipYamlField.text = s.chipDescriptionPath
            currentExtraArgs = s.probeRsExtraArgs
            val hasAdvanced = s.chipDescriptionPath.isNotBlank() || s.probeRsExtraArgs.isNotBlank()
            if (hasAdvanced) {
                setAdvancedExpanded(true)
            } else if (switchingConfig) {
                setAdvancedExpanded(false)
            }
            updateRttControls()
        } finally {
            resettingEditor = false
        }
        syncGuiToArgsField(preserveFocusText = true)
        refreshCustomYamlTargets()
        updateChipError()
        updateRunnerSyncStatus()

        refreshProbeListAsync(userInitiated = false)
        loadChipCatalogAsync()
    }

    private fun updateRttControls() {
        val enabled = rttEnableCheck.isSelected
        rttFormatCombo.isEnabled = enabled
        rttTimestampCheck.isEnabled = enabled
    }

    private fun updateFlashControls() {
        val launch = modeCombo.selectedItem == DebugSessionMode.LAUNCH
        val reflash = launch && flashCheck.isSelected
        flashCheck.isEnabled = launch
        flashEraseModeCombo.isEnabled = reflash
        preverifyCheck.isEnabled = reflash
        verifyCheck.isEnabled = reflash
        openEraseDialogButton.isEnabled = launch
        haltAfterResetCheck.isEnabled = launch
        catchResetCheck.isEnabled = launch
        connectUnderResetCheck.isEnabled = launch
    }

    override fun applyEditorTo(s: ProbeRsRunConfiguration) {
        s.sessionMode = (modeCombo.selectedItem as? DebugSessionMode) ?: DebugSessionMode.LAUNCH
        s.probeRsExecutable = currentProbeRsExecutable()
        applyCargoFieldsTo(s)
        chipError()?.let { throw ConfigurationException(it) }
        s.chip = chipEditorField.text.trim()
        s.programBinary = elfPathField.text.trim()
        // The IDE also applies snapshots while typing. Never start a modal chip lookup here.
        if (currentCatalog && chipYamlField.text.trim().isEmpty()) {
            s.chip = ProbeRsCliService.canonicalChip(s.chip, cachedChipTargets) ?: s.chip
        }
        s.probeSelector = probeSelection()
        s.wireProtocol = (protocolCombo.selectedItem as? WireProtocol) ?: WireProtocol.SWD
        s.speedKhz = (speedSpinner.value as? Int) ?: 4000
        s.coreIndex = (coreSpinner.value as? Int) ?: 0
        s.svdFilePath = svdPathField.text.trim()
        s.chipDescriptionPath = chipYamlField.text.trim()
        s.probeRsExtraArgs = currentExtraArgs.trim()
        s.allowEraseAll = currentAllowEraseAll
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

    internal fun resetCargoFieldsFrom(s: ProbeRsRunConfiguration) {
        editedConfiguration = s
        if (workDirField.text != s.workingDirectory) workDirField.text = s.workingDirectory
        if (envComponent.envData != s.envData) envComponent.envData = s.envData
        if (envComponent.envFilePaths != s.envFilePaths) envComponent.envFilePaths = s.envFilePaths
        // Installing the IDE's env-file chooser also replaces its field's empty text.
        (envComponent.component.textField as? JBTextField)?.emptyText?.text = message("cmd.env.placeholder")
        if (commandField.text != s.cargoCommand) {
            commandField.text = s.cargoCommand
            commandField.caretPosition = 0
        }
        updatePreviewProfile(ExecutionTargetManager.getActiveTarget(project))
    }

    private fun applyCargoFieldsTo(s: ProbeRsRunConfiguration) {
        s.workingDirectory = workDirField.text.trim()
        s.envData = envComponent.envData
        s.envFilePaths = ArrayList(envComponent.envFilePaths)
        try {
            s.cargoCommand = commandField.text
        } catch (e: IllegalArgumentException) {
            throw ConfigurationException(e.message?.takeIf(String::isNotBlank) ?: message("cargo.command.invalid"))
        }
    }
}
