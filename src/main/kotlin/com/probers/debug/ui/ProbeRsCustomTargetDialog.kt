package com.probers.debug.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.probers.debug.cli.ProbeRsCustomTargetManager
import com.probers.debug.cli.ProbeRsCustomTargetManager.CustomTargetEntry
import com.probers.debug.cli.ProbeRsCustomTargetManager.StorageLocation
import com.probers.debug.cli.ProbeRsCustomTargetManager.TargetScope
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.project.ProbeRsTargetYamlParser
import com.probers.debug.project.ProbeRsTargetYamlParser.CustomCoreArchitecture
import com.probers.debug.project.ProbeRsTargetYamlParser.CustomTargetVariant
import com.probers.debug.project.ProbeRsTargetYamlParser.ExtractedFlmAlgorithm
import com.probers.debug.project.ProbeRsTargetYamlParser.ParsedCustomTargetYaml
import com.probers.debug.project.ProbeRsTargetYamlParser.WarningKind
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/**
 * Unified dialog for managing custom `probe-rs` target descriptions (non-built-in MCUs) via:
 * 1. Existing YAML files & saved Project/Global custom target collection,
 * 2. CMSIS-Pack (`.pack` archive or extracted directory) conversion via `target-gen pack`, and
 * 3. Standalone `.FLM` / flash-algorithm ELF synthesis via `target-gen elf`.
 *
 * Confirming the dialog returns a [Selection] that populates both the normal Target Chip field
 * and the Advanced `--chip-description-path` YAML path.
 */
class ProbeRsCustomTargetDialog(
    private val project: Project,
    private val workDir: File?,
    private val initialChipName: String,
    private val initialYamlPath: String,
    private val customEnv: Map<String, String>,
    private val passParentEnvs: Boolean
) : DialogWrapper(project, true) {

    data class Selection(
        val chipName: String,
        val yamlFile: File,
        val parsed: ParsedCustomTargetYaml
    )

    var selectedTarget: Selection? = null
        private set

    private val closed = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val tabs = JBTabbedPane()

    // --- Tab 1: Existing YAML & Collection ---
    private val collectionModel = DefaultListModel<CustomTargetEntry>()
    private val collectionList = JBList(collectionModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : ColoredListCellRenderer<CustomTargetEntry>() {
            override fun customizeCellRenderer(
                list: JList<out CustomTargetEntry>,
                value: CustomTargetEntry?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                if (value == null) return
                icon = ProbeIcons.Mcu
                val title = value.parsed.familyName.ifBlank { value.file.nameWithoutExtension }
                append(title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("  (${value.parsed.variants.size})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                val scopeLabel = when (value.scope) {
                    TargetScope.ACTIVE -> message("custom.target.scope.active")
                    TargetScope.PROJECT -> message("custom.target.scope.project")
                    TargetScope.GLOBAL -> message("custom.target.scope.global")
                }
                append("  [$scopeLabel]", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                append("  ${value.file.name}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
    }
    private val variantFilterField = JBTextField().apply {
        emptyText.text = message("custom.target.variant.filter")
    }
    private val variantModel = DefaultListModel<CustomTargetVariant>()
    private val variantList = JBList(variantModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : ColoredListCellRenderer<CustomTargetVariant>() {
            override fun customizeCellRenderer(
                list: JList<out CustomTargetVariant>,
                value: CustomTargetVariant?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                if (value == null) return
                icon = ProbeIcons.Mcu
                append(value.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                val core = value.cores.firstOrNull()?.coreType
                if (!core.isNullOrBlank()) {
                    append("  ($core)", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
            }
        }
    }
    private val manualChipNameField = JBTextField().apply {
        emptyText.text = message("custom.target.chip.override.placeholder")
    }
    private val yamlSummaryLabel = JBLabel(message("custom.target.select.prompt")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }
    private val yamlWarningLabel = JBLabel().apply {
        icon = AllIcons.General.Warning
        foreground = JBColor(0x9A6700, 0xE2B74B)
        isVisible = false
    }
    private val extraYamlPaths = LinkedHashSet<String>()
    private var currentVariants: List<CustomTargetVariant> = emptyList()
    private var updatingVariantSelection = false

    // --- Shared target-gen status state (synced across Tab 2 & Tab 3) ---
    @Volatile
    private var resolvedTargetGenPath: String? = null
    private val packTargetGenStatusLabel = JBLabel()
    private val flmTargetGenStatusLabel = JBLabel()
    private val packInstallButton = JButton(message("custom.target.tg.install"), AllIcons.Actions.Download)
    private val flmInstallButton = JButton(message("custom.target.tg.install"), AllIcons.Actions.Download)
    private val packCopyInstallButton = JButton(message("custom.target.tg.copy"), AllIcons.Actions.Copy)
    private val flmCopyInstallButton = JButton(message("custom.target.tg.copy"), AllIcons.Actions.Copy)

    // --- Tab 2: CMSIS-Pack (.pack / folder) ---
    private val packInputField = TextFieldWithBrowseButton().apply {
        // Non-deprecated public FileChooserDescriptor allowing both .pack archive files and unpacked directories.
        val descriptor = FileChooserDescriptor(true, true, false, true, false, false)
            .withTitle(message("custom.target.pack.browse"))
        addBrowseFolderListener(project, descriptor)
        (textField as? JBTextField)?.emptyText?.text = message("custom.target.pack.placeholder")
    }
    private val packStorageCombo = ComboBox(StorageLocation.entries.toTypedArray()).apply {
        renderer = storageLocationRenderer()
    }
    private val packCustomDirField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle(message("custom.target.outdir.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("custom.target.outdir.placeholder")
        isEnabled = false
    }
    private val packGenerateButton = JButton(message("custom.target.pack.generate"), AllIcons.Actions.Execute)
    private val packLogArea = createLogArea()

    // --- Tab 3: Standalone .FLM / Flash Algo ELF ---
    private val flmInputField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(message("custom.target.flm.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("custom.target.flm.placeholder")
    }
    private val flmInspectButton = JButton(message("custom.target.flm.inspect"), AllIcons.Actions.Find)
    private val flmChipNameField = JBTextField().apply {
        emptyText.text = message("custom.target.flm.chip.placeholder")
    }
    private val flmFamilyNameField = JBTextField().apply {
        emptyText.text = message("custom.target.flm.family.placeholder")
    }
    private val flmCoreCombo = ComboBox(CustomCoreArchitecture.entries.toTypedArray())
    private val flmFlashStartField = JBTextField("0x08000000")
    private val flmFlashSizeField = JBTextField("64KiB")
    private val flmRamStartField = JBTextField("0x20000000")
    private val flmRamSizeField = JBTextField("20KiB")
    private val flmStorageCombo = ComboBox(StorageLocation.entries.toTypedArray()).apply {
        renderer = storageLocationRenderer()
    }
    private val flmCustomDirField = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle(message("custom.target.outdir.browse"))
        )
        (textField as? JBTextField)?.emptyText?.text = message("custom.target.outdir.placeholder")
        isEnabled = false
    }
    private val flmGenerateButton = JButton(message("custom.target.flm.generate"), AllIcons.Actions.Execute)
    private val flmLogArea = createLogArea()
    @Volatile
    private var inspectedFlmPath: String = ""
    @Volatile
    private var inspectedFlmAlgo: ExtractedFlmAlgorithm? = null

    init {
        title = message("custom.target.dialog.title")
        setOKButtonText(message("custom.target.apply"))
        if (initialYamlPath.isNotBlank()) {
            extraYamlPaths.add(initialYamlPath.trim())
        }
        if (initialChipName.isNotBlank()) {
            manualChipNameField.text = initialChipName.trim()
            flmChipNameField.text = initialChipName.trim()
        }

        collectionList.addListSelectionListener {
            if (!it.valueIsAdjusting) {
                onYamlEntrySelected(collectionList.selectedValue, preferredChipName = null)
            }
        }
        variantFilterField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refilterVariants(preferredChipName = null)
        })
        variantList.addListSelectionListener {
            if (!it.valueIsAdjusting && !updatingVariantSelection) {
                val variant = variantList.selectedValue
                if (variant != null) {
                    manualChipNameField.text = variant.name
                }
                updateSelectionInspector()
            }
        }

        packStorageCombo.addActionListener {
            packCustomDirField.isEnabled = packStorageCombo.selectedItem == StorageLocation.CUSTOM
        }
        flmStorageCombo.addActionListener {
            flmCustomDirField.isEnabled = flmStorageCombo.selectedItem == StorageLocation.CUSTOM
        }
        packInstallButton.addActionListener { installTargetGenAsync(packLogArea) }
        flmInstallButton.addActionListener { installTargetGenAsync(flmLogArea) }
        val copyInstallCmd = {
            CopyPasteManager.getInstance().setContents(StringSelection(ProbeRsCustomTargetManager.TARGET_GEN_INSTALL_COMMAND))
            appendLog(packLogArea, message("custom.target.tg.copied", ProbeRsCustomTargetManager.TARGET_GEN_INSTALL_COMMAND))
            appendLog(flmLogArea, message("custom.target.tg.copied", ProbeRsCustomTargetManager.TARGET_GEN_INSTALL_COMMAND))
        }
        packCopyInstallButton.addActionListener { copyInstallCmd() }
        flmCopyInstallButton.addActionListener { copyInstallCmd() }
        packGenerateButton.addActionListener { runPackGenerationAsync() }
        flmInspectButton.addActionListener { runFlmInspectionAsync() }
        flmGenerateButton.addActionListener { runFlmGenerationAsync() }

        init()
        reloadCollectionAsync(selectYamlPath = initialYamlPath.takeIf { it.isNotBlank() }, preferredChip = initialChipName)
        refreshTargetGenStatusAsync()
    }

    override fun createCenterPanel(): JComponent {
        tabs.addTab(message("custom.target.tab.yaml"), ProbeIcons.Mcu, buildYamlCollectionTab())
        tabs.addTab(message("custom.target.tab.pack"), AllIcons.FileTypes.Archive, buildCmsisPackTab())
        tabs.addTab(message("custom.target.tab.flm"), AllIcons.FileTypes.Custom, buildFlmTab())
        return JPanel(BorderLayout()).apply {
            preferredSize = Dimension(JBUI.scale(740), JBUI.scale(520))
            add(tabs, BorderLayout.CENTER)
        }
    }

    private fun buildYamlCollectionTab(): JComponent {
        val browseButton = JButton(message("custom.target.browse.yaml"), AllIcons.Actions.MenuOpen).apply {
            addActionListener {
                val descriptor = FileChooserDescriptorFactory.singleFile()
                    .withTitle(message("cmd.advanced.yaml.browse"))
                val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return@addActionListener
                val path = chosen.path
                extraYamlPaths.add(path)
                reloadCollectionAsync(selectYamlPath = path, preferredChip = null)
            }
        }
        val refreshButton = JButton(message("custom.target.refresh"), AllIcons.Actions.Refresh).apply {
            addActionListener {
                val currentPath = collectionList.selectedValue?.file?.path
                reloadCollectionAsync(selectYamlPath = currentPath, preferredChip = manualChipNameField.text.trim())
            }
        }
        val topActions = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.emptyBottom(6)
            add(
                JBLabel(message("custom.target.collection.hint")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER
            )
            add(
                JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                    add(browseButton)
                    add(refreshButton)
                },
                BorderLayout.EAST
            )
        }

        val leftPane = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(JBLabel(message("custom.target.yaml.list.label")), BorderLayout.NORTH)
            add(JBScrollPane(collectionList), BorderLayout.CENTER)
        }

        val rightTop = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(JBLabel(message("custom.target.variant.list.label")), BorderLayout.NORTH)
            add(variantFilterField, BorderLayout.SOUTH)
        }
        val rightPane = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(rightTop, BorderLayout.NORTH)
            add(JBScrollPane(variantList), BorderLayout.CENTER)
            add(
                FormBuilder.createFormBuilder()
                    .addLabeledComponent(message("custom.target.chip.override.label"), manualChipNameField)
                    .panel,
                BorderLayout.SOUTH
            )
        }

        val split = JBSplitter(false, 0.48f).apply {
            firstComponent = leftPane
            secondComponent = rightPane
            border = JBUI.Borders.empty()
        }

        val footer = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.emptyTop(8)
            add(yamlSummaryLabel, BorderLayout.NORTH)
            add(yamlWarningLabel, BorderLayout.SOUTH)
        }

        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(8)
            add(topActions, BorderLayout.NORTH)
            add(split, BorderLayout.CENTER)
            add(footer, BorderLayout.SOUTH)
        }
    }

    private fun buildCmsisPackTab(): JComponent {
        val statusBar = buildTargetGenStatusBar(packTargetGenStatusLabel, packInstallButton, packCopyInstallButton)
        val storageRow = buildStorageRow(packStorageCombo, packCustomDirField)
        val form = FormBuilder.createFormBuilder()
            .addComponent(statusBar)
            .addComponent(TitledSeparator(message("custom.target.pack.section")))
            .addLabeledComponent(message("custom.target.pack.input"), packInputField)
            .addLabeledComponent(message("custom.target.storage.label"), storageRow)
            .addComponent(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    add(
                        JBLabel(message("custom.target.pack.hint")).apply {
                            foreground = UIUtil.getContextHelpForeground()
                        },
                        BorderLayout.CENTER
                    )
                    add(packGenerateButton, BorderLayout.EAST)
                }
            )
            .panel

        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(8)
            add(form, BorderLayout.NORTH)
            add(JBScrollPane(packLogArea), BorderLayout.CENTER)
        }
    }

    private fun buildFlmTab(): JComponent {
        val statusBar = buildTargetGenStatusBar(flmTargetGenStatusLabel, flmInstallButton, flmCopyInstallButton)
        val flmFileRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(flmInputField, BorderLayout.CENTER)
            add(flmInspectButton, BorderLayout.EAST)
        }
        val flashRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(flmFlashStartField, BorderLayout.CENTER)
            add(
                JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    add(JBLabel(message("custom.target.flm.size.label")), BorderLayout.WEST)
                    add(flmFlashSizeField.apply { columns = 10 }, BorderLayout.CENTER)
                },
                BorderLayout.EAST
            )
        }
        val ramRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(flmRamStartField, BorderLayout.CENTER)
            add(
                JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    add(JBLabel(message("custom.target.flm.size.label")), BorderLayout.WEST)
                    add(flmRamSizeField.apply { columns = 10 }, BorderLayout.CENTER)
                },
                BorderLayout.EAST
            )
        }
        val storageRow = buildStorageRow(flmStorageCombo, flmCustomDirField)
        val form = FormBuilder.createFormBuilder()
            .addComponent(statusBar)
            .addComponent(TitledSeparator(message("custom.target.flm.section")))
            .addLabeledComponent(message("custom.target.flm.input"), flmFileRow)
            .addLabeledComponent(message("custom.target.flm.chip.label"), flmChipNameField)
            .addLabeledComponent(message("custom.target.flm.family.label"), flmFamilyNameField)
            .addLabeledComponent(message("custom.target.flm.core.label"), flmCoreCombo)
            .addLabeledComponent(message("custom.target.flm.flash.label"), flashRow)
            .addLabeledComponent(message("custom.target.flm.ram.label"), ramRow)
            .addLabeledComponent(message("custom.target.storage.label"), storageRow)
            .addComponent(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    add(
                        JBLabel(message("custom.target.flm.hint")).apply {
                            foreground = UIUtil.getContextHelpForeground()
                        },
                        BorderLayout.CENTER
                    )
                    add(flmGenerateButton, BorderLayout.EAST)
                }
            )
            .panel

        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(8)
            add(form, BorderLayout.NORTH)
            add(JBScrollPane(flmLogArea), BorderLayout.CENTER)
        }
    }

    private fun buildTargetGenStatusBar(
        statusLabel: JBLabel,
        installButton: JButton,
        copyButton: JButton
    ): JPanel = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.emptyBottom(4)
        add(statusLabel, BorderLayout.CENTER)
        add(
            JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                add(installButton)
                add(copyButton)
            },
            BorderLayout.EAST
        )
    }

    private fun buildStorageRow(combo: ComboBox<StorageLocation>, customDirField: TextFieldWithBrowseButton): JPanel =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(combo, BorderLayout.WEST)
            add(customDirField, BorderLayout.CENTER)
        }

    private fun storageLocationRenderer() = object : ColoredListCellRenderer<StorageLocation>() {
        override fun customizeCellRenderer(
            list: JList<out StorageLocation>,
            value: StorageLocation?,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean
        ) {
            when (value) {
                StorageLocation.PROJECT -> append(message("custom.target.storage.project"))
                StorageLocation.GLOBAL -> append(message("custom.target.storage.global"))
                StorageLocation.CUSTOM -> append(message("custom.target.storage.custom"))
                null -> Unit
            }
        }
    }

    private fun createLogArea(): JBTextArea = JBTextArea(7, 60).apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f))
        lineWrap = true
        wrapStyleWord = true
    }

    private fun reloadCollectionAsync(selectYamlPath: String?, preferredChip: String?) {
        val extras = extraYamlPaths.toList()
        val projectPath = project.basePath
        ApplicationManager.getApplication().executeOnPooledThread {
            val entries = ProbeRsCustomTargetManager.discoverCollection(projectPath, extras)
            runOnEdt {
                collectionModel.removeAllElements()
                entries.forEach(collectionModel::addElement)
                val targetIdx = selectYamlPath?.let { wanted ->
                    val wantedCanon = runCatching { resolveFile(wanted).canonicalPath }.getOrDefault(wanted)
                    entries.indexOfFirst { entry ->
                        runCatching { entry.file.canonicalPath }.getOrDefault(entry.file.path) == wantedCanon
                    }
                } ?: -1
                if (targetIdx >= 0) {
                    collectionList.selectedIndex = targetIdx
                    collectionList.ensureIndexIsVisible(targetIdx)
                    onYamlEntrySelected(entries[targetIdx], preferredChip)
                } else if (entries.isNotEmpty()) {
                    collectionList.selectedIndex = 0
                    onYamlEntrySelected(entries.first(), preferredChip)
                } else {
                    onYamlEntrySelected(null, preferredChip)
                }
            }
        }
    }

    private fun onYamlEntrySelected(entry: CustomTargetEntry?, preferredChipName: String?) {
        currentVariants = entry?.parsed?.variants.orEmpty()
        refilterVariants(preferredChipName)
        updateSelectionInspector()
    }

    private fun refilterVariants(preferredChipName: String?) {
        val query = variantFilterField.text.trim().lowercase(Locale.ROOT)
        val filtered = if (query.isEmpty()) currentVariants
        else currentVariants.filter { it.name.lowercase(Locale.ROOT).contains(query) }
        updatingVariantSelection = true
        try {
            variantModel.removeAllElements()
            filtered.forEach(variantModel::addElement)
            val wanted = preferredChipName?.trim()?.takeIf { it.isNotEmpty() }
                ?: manualChipNameField.text.trim().takeIf { it.isNotEmpty() }
            val matchIdx = wanted?.let { name ->
                filtered.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            } ?: -1
            if (matchIdx >= 0) {
                variantList.selectedIndex = matchIdx
                variantList.ensureIndexIsVisible(matchIdx)
                manualChipNameField.text = filtered[matchIdx].name
            } else if (filtered.isNotEmpty()) {
                variantList.selectedIndex = 0
                manualChipNameField.text = filtered.first().name
            }
        } finally {
            updatingVariantSelection = false
        }
        updateSelectionInspector()
    }

    private fun updateSelectionInspector() {
        val entry = collectionList.selectedValue
        if (entry == null) {
            yamlSummaryLabel.text = message("custom.target.select.prompt")
            yamlWarningLabel.isVisible = false
            return
        }
        val variant = variantList.selectedValue ?: entry.parsed.findVariant(manualChipNameField.text)
        val coreText = variant?.cores?.joinToString(", ") { "${it.name}:${it.coreType}" }
            ?.takeIf { it.isNotEmpty() } ?: message("custom.target.summary.none")
        val flashText = variant?.nvmRegions?.joinToString(", ") { it.formattedRange }
            ?.takeIf { it.isNotEmpty() } ?: message("custom.target.summary.none")
        val ramText = variant?.ramRegions?.joinToString(", ") { it.formattedRange }
            ?.takeIf { it.isNotEmpty() } ?: message("custom.target.summary.none")
        val algoCount = entry.parsed.flashAlgorithms.count { it.hasInstructions }
        yamlSummaryLabel.text = message("custom.target.summary", coreText, flashText, ramText, algoCount)
        yamlSummaryLabel.toolTipText = "${entry.file.path} — ${yamlSummaryLabel.text}"

        val warnings = entry.parsed.warningsFor(variant)
        if (warnings.isNotEmpty()) {
            yamlWarningLabel.text = warnings.joinToString(" · ") { formatWarning(it) }
            yamlWarningLabel.toolTipText = yamlWarningLabel.text
            yamlWarningLabel.isVisible = true
        } else {
            yamlWarningLabel.isVisible = false
        }
    }

    private fun formatWarning(kind: WarningKind): String = when (kind) {
        WarningKind.NO_VARIANTS -> message("custom.target.warn.no.variants")
        WarningKind.MISSING_CORES -> message("custom.target.warn.no.cores")
        WarningKind.MISSING_RAM -> message("custom.target.warn.no.ram")
        WarningKind.MISSING_NVM -> message("custom.target.warn.no.nvm")
        WarningKind.MISSING_FLASH_ALGORITHM -> message("custom.target.warn.no.algo")
    }

    private fun refreshTargetGenStatusAsync() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val resolved = ProbeRsCustomTargetManager.resolveTargetGenExecutable(customEnv, passParentEnvs, workDir)
            resolvedTargetGenPath = resolved
            runOnEdt { updateTargetGenUi() }
        }
    }

    private fun updateTargetGenUi() {
        val exe = resolvedTargetGenPath
        val isBusy = busy.get()
        val ready = exe != null
        val text = if (ready) message("custom.target.tg.ready", exe) else message("custom.target.tg.missing")
        val icon = if (ready) AllIcons.General.InspectionsOK else AllIcons.General.Warning
        for (label in listOf(packTargetGenStatusLabel, flmTargetGenStatusLabel)) {
            label.text = text
            label.icon = icon
            label.toolTipText = text
        }
        packInstallButton.isVisible = !ready
        flmInstallButton.isVisible = !ready
        packCopyInstallButton.isVisible = !ready
        flmCopyInstallButton.isVisible = !ready
        packInstallButton.isEnabled = !isBusy
        flmInstallButton.isEnabled = !isBusy
        packGenerateButton.isEnabled = ready && !isBusy
        flmInspectButton.isEnabled = ready && !isBusy
        flmGenerateButton.isEnabled = ready && !isBusy
    }

    private fun installTargetGenAsync(logArea: JBTextArea) {
        if (!busy.compareAndSet(false, true)) return
        updateTargetGenUi()
        logArea.text = message("custom.target.tg.installing", ProbeRsCustomTargetManager.TARGET_GEN_INSTALL_COMMAND) + "\n"
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = ProbeRsCustomTargetManager.installTargetGen(
                customEnv = customEnv,
                passParentEnvs = passParentEnvs,
                baseDir = workDir,
                onOutputLine = { line -> runOnEdt { appendLog(logArea, line) } },
                isCancelled = { closed.get() }
            )
            val resolved = ProbeRsCustomTargetManager.resolveTargetGenExecutable(customEnv, passParentEnvs, workDir)
            resolvedTargetGenPath = resolved
            busy.set(false)
            runOnEdt {
                updateTargetGenUi()
                if (result.exitCode == 0 && resolved != null) {
                    appendLog(logArea, message("custom.target.tg.installed", resolved))
                } else {
                    appendLog(logArea, message("custom.target.tg.install.failed", result.errorMessage ?: "exit=${result.exitCode}"))
                }
            }
        }
    }

    private fun resolveOutputDirectory(
        location: StorageLocation,
        customDirField: TextFieldWithBrowseButton
    ): Pair<File, TargetScope>? {
        return when (location) {
            StorageLocation.PROJECT -> {
                val dir = ProbeRsCustomTargetManager.projectTargetsDir(project.basePath)
                    ?: workDir?.let { File(it, ".idea/chipprobe/targets") }
                if (dir == null) {
                    Messages.showErrorDialog(project, message("custom.target.outdir.missing"), title)
                    null
                } else dir to TargetScope.PROJECT
            }
            StorageLocation.GLOBAL -> ProbeRsCustomTargetManager.globalTargetsDir() to TargetScope.GLOBAL
            StorageLocation.CUSTOM -> {
                val raw = customDirField.text.trim()
                if (raw.isEmpty()) {
                    Messages.showErrorDialog(project, message("custom.target.outdir.missing"), title)
                    null
                } else resolveFile(raw) to TargetScope.ACTIVE
            }
        }
    }

    private fun runPackGenerationAsync() {
        val targetGen = resolvedTargetGenPath ?: return
        val rawInput = packInputField.text.trim()
        if (rawInput.isEmpty()) {
            Messages.showErrorDialog(project, message("custom.target.pack.required"), title)
            return
        }
        val inputFile = resolveFile(rawInput)
        val storage = (packStorageCombo.selectedItem as? StorageLocation) ?: StorageLocation.PROJECT
        val (outDir, scope) = resolveOutputDirectory(storage, packCustomDirField) ?: return
        if (!busy.compareAndSet(false, true)) return
        updateTargetGenUi()
        packLogArea.text = message("custom.target.pack.running", inputFile.name) + "\n"
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = ProbeRsCustomTargetManager.generateFromCmsisPack(
                packOrDir = inputFile,
                outputDir = outDir,
                scope = scope,
                targetGenExecutable = targetGen,
                customEnv = customEnv,
                passParentEnvs = passParentEnvs,
                baseDir = workDir,
                onOutputLine = { line -> runOnEdt { appendLog(packLogArea, line) } },
                isCancelled = { closed.get() }
            )
            busy.set(false)
            runOnEdt {
                updateTargetGenUi()
                if (result.success && result.generatedEntries.isNotEmpty()) {
                    result.generatedEntries.forEach { extraYamlPaths.add(it.file.path) }
                    val first = result.generatedEntries.first()
                    appendLog(packLogArea, message("custom.target.pack.done", result.generatedEntries.size, outDir.path))
                    reloadCollectionAsync(first.file.path, first.parsed.variants.firstOrNull()?.name)
                    tabs.selectedIndex = 0
                } else {
                    appendLog(packLogArea, message("custom.target.generate.failed", result.errorMessage ?: "unknown"))
                }
            }
        }
    }

    private fun runFlmInspectionAsync() {
        val targetGen = resolvedTargetGenPath ?: return
        val rawFlm = flmInputField.text.trim()
        if (rawFlm.isEmpty()) {
            Messages.showErrorDialog(project, message("custom.target.flm.required"), title)
            return
        }
        val flmFile = resolveFile(rawFlm)
        if (!busy.compareAndSet(false, true)) return
        updateTargetGenUi()
        flmLogArea.text = message("custom.target.flm.inspecting", flmFile.name) + "\n"
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = ProbeRsCustomTargetManager.inspectFlmAlgorithm(
                flmFile = flmFile,
                targetGenExecutable = targetGen,
                customEnv = customEnv,
                passParentEnvs = passParentEnvs,
                baseDir = workDir
            )
            busy.set(false)
            runOnEdt {
                updateTargetGenUi()
                val algo = result.algorithm
                if (algo != null) {
                    inspectedFlmPath = flmFile.absolutePath
                    inspectedFlmAlgo = algo
                    if (flmChipNameField.text.trim().isEmpty()) {
                        flmChipNameField.text = algo.name
                    }
                    algo.startAddress?.let { flmFlashStartField.text = "0x%08X".format(it) }
                    algo.sizeBytes?.let { flmFlashSizeField.text = ProbeRsHardwareOps.formatByteSize(it).replace(" ", "") }
                    appendLog(
                        flmLogArea,
                        message(
                            "custom.target.flm.inspected",
                            algo.name,
                            algo.startAddress?.let { "0x%08X".format(it) } ?: "?",
                            algo.sizeBytes?.let(ProbeRsHardwareOps::formatByteSize) ?: "?"
                        )
                    )
                } else {
                    appendLog(flmLogArea, message("custom.target.generate.failed", result.errorMessage ?: result.rawOutput))
                }
            }
        }
    }

    private fun runFlmGenerationAsync() {
        val targetGen = resolvedTargetGenPath ?: return
        val rawFlm = flmInputField.text.trim()
        if (rawFlm.isEmpty()) {
            Messages.showErrorDialog(project, message("custom.target.flm.required"), title)
            return
        }
        val chipName = flmChipNameField.text.trim()
        if (chipName.isEmpty()) {
            Messages.showErrorDialog(project, message("chip.required"), title)
            return
        }
        val flashStart = ProbeRsHardwareOps.parseHexOrSizeNumber(flmFlashStartField.text)
        val flashSize = ProbeRsHardwareOps.parseHexOrSizeNumber(flmFlashSizeField.text)
        val ramStart = ProbeRsHardwareOps.parseHexOrSizeNumber(flmRamStartField.text)
        val ramSize = ProbeRsHardwareOps.parseHexOrSizeNumber(flmRamSizeField.text)
        if (flashStart == null || flashStart < 0L || flashSize == null || flashSize <= 0L ||
            ramStart == null || ramStart < 0L || ramSize == null || ramSize <= 0L
        ) {
            Messages.showErrorDialog(project, message("custom.target.flm.memory.invalid"), title)
            return
        }
        val flmFile = resolveFile(rawFlm)
        val storage = (flmStorageCombo.selectedItem as? StorageLocation) ?: StorageLocation.PROJECT
        val (outDir, scope) = resolveOutputDirectory(storage, flmCustomDirField) ?: return
        val familyName = flmFamilyNameField.text.trim().ifEmpty { chipName }
        val coreArch = (flmCoreCombo.selectedItem as? CustomCoreArchitecture) ?: CustomCoreArchitecture.ARMV7EM
        val cachedAlgo = inspectedFlmAlgo?.takeIf { inspectedFlmPath == flmFile.absolutePath }

        if (!busy.compareAndSet(false, true)) return
        updateTargetGenUi()
        flmLogArea.text = message("custom.target.flm.generating", chipName) + "\n"
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = ProbeRsCustomTargetManager.generateFromFlm(
                flmFile = flmFile,
                outputDir = outDir,
                scope = scope,
                chipName = chipName,
                familyName = familyName,
                coreArch = coreArch,
                flashStart = flashStart,
                flashSizeBytes = flashSize,
                ramStart = ramStart,
                ramSizeBytes = ramSize,
                targetGenExecutable = targetGen,
                cachedAlgorithm = cachedAlgo,
                customEnv = customEnv,
                passParentEnvs = passParentEnvs,
                baseDir = workDir
            )
            busy.set(false)
            runOnEdt {
                updateTargetGenUi()
                if (result.success && result.generatedEntries.isNotEmpty()) {
                    val created = result.generatedEntries.first()
                    extraYamlPaths.add(created.file.path)
                    appendLog(flmLogArea, message("custom.target.flm.done", created.file.path))
                    reloadCollectionAsync(created.file.path, chipName)
                    tabs.selectedIndex = 0
                } else {
                    appendLog(flmLogArea, message("custom.target.generate.failed", result.errorMessage ?: "unknown"))
                }
            }
        }
    }

    override fun doValidate(): ValidationInfo? {
        val entry = collectionList.selectedValue
            ?: return ValidationInfo(message("custom.target.select.yaml.required"), collectionList)
        val chipName = manualChipNameField.text.trim().ifEmpty { variantList.selectedValue?.name.orEmpty() }
        if (chipName.isEmpty()) {
            return ValidationInfo(message("chip.required"), manualChipNameField)
        }
        if (!entry.file.isFile) {
            return ValidationInfo(message("chip.yaml.missing", entry.file.path), collectionList)
        }
        return null
    }

    override fun doOKAction() {
        doValidate()?.let {
            setErrorText(it.message, it.component)
            tabs.selectedIndex = 0
            startTrackingValidation()
            return
        }
        val entry = collectionList.selectedValue ?: return
        val chipName = manualChipNameField.text.trim().ifEmpty { variantList.selectedValue?.name.orEmpty() }
        selectedTarget = Selection(chipName = chipName, yamlFile = entry.file, parsed = entry.parsed)
        super.doOKAction()
    }

    override fun dispose() {
        closed.set(true)
        super.dispose()
    }

    private fun resolveFile(raw: String): File {
        val candidate = File(raw)
        return if (candidate.isAbsolute || workDir == null) candidate else workDir.resolve(raw).normalize()
    }

    private fun appendLog(area: JBTextArea, line: String) {
        area.append(line + "\n")
        area.caretPosition = area.document.length
    }

    private fun runOnEdt(action: () -> Unit) {
        if (closed.get() || project.isDisposed) return
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            if (!closed.get() && !project.isDisposed) action()
        } else {
            app.invokeLater({
                if (!closed.get() && !project.isDisposed) action()
            }, ModalityState.any())
        }
    }
}
