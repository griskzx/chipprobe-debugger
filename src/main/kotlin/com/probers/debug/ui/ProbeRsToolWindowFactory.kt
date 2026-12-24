package com.probers.debug.ui

import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.impl.EditConfigurationsDialog
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.SimpleTree
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.ui.JBUI
import com.probers.debug.i18n.ChipProbeBundle
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.run.CargoImportTarget
import com.probers.debug.run.FirmwareConfigurationImport
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.ProbeInfo
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.ChipProbeProjectActivation
import com.probers.debug.run.ProbeRsCargoBuildRunner
import com.probers.debug.run.ProbeRsConfigurationType
import com.probers.debug.run.ProbeRsRunConfiguration
import java.awt.Component
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

class ProbeRsToolWindowFactory : ToolWindowFactory {
    override fun shouldBeAvailable(project: Project): Boolean = true

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val operations = ProbeRsExplorerOperations(project)
        val explorer = ProbeRsTargetExplorerPanel(
            project, operations::scanProbes, project.messageBus.connect(toolWindow.disposable), operations::perform
        )
        val content = ContentFactory.getInstance().createContent(explorer, null, false)
        content.setDisposer(explorer)
        toolWindow.contentManager.addContent(content)
        // Merely opening/misclicking the sidebar on a non-embedded project must stay dormant
        // (no automatic USB probe scan and no project activation) until the user invokes an action.
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            if (ChipProbeProjectActivation.isActiveInBackground(project)) {
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) explorer.refreshAll()
                }
            }
        }
    }
}

internal class ProbeRsTargetExplorerPanel(
    private val project: Project,
    private val scanProbes: (ProbeRsRunConfiguration?) -> List<ProbeInfo>,
    connection: MessageBusConnection? = null,
    private val perform: (ProbeRsExplorerAction, RunnerAndConfigurationSettings?, String?) -> Unit
) : SimpleToolWindowPanel(true, true), Disposable {
    private enum class Group(val titleKey: String, val icon: Icon, val emptyKey: String) {
        PROBES("explorer.probes", ProbeIcons.UsbProbe, "explorer.probes.empty"),
        CONFIGURATIONS("explorer.configurations", AllIcons.RunConfigurations.Application, "explorer.configurations.empty")
    }

    private val manager = RunManager.getInstance(project)
    private val type = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
    private val root = DefaultMutableTreeNode()
    private val groups = Group.entries.associateWith { DefaultMutableTreeNode(it).also(root::add) }
    private val model = DefaultTreeModel(root)
    internal val tree = SimpleTree(model)
    private val syncPending = AtomicBoolean()
    private val subscription = connection ?: project.messageBus.connect(this)
    private var lastActive: RunnerAndConfigurationSettings? = null
    private var rebuilding = false
    private var disposed = false
    private var importing = false
    private var scanGeneration = 0
    private val probeService = com.probers.debug.run.ChipProbeProjectProbeService.get(project)
    private val pinnedProbe get() = probeService.selector
    private data class ActionState(val hasConfiguration: Boolean, val canImport: Boolean)
    @Volatile private var actionState = ActionState(false, false)

    init {
        setupTree()
        setContent(JBScrollPane(tree).apply { border = JBUI.Borders.empty() })
        val toolbar = ActionManager.getInstance().createActionToolbar("ProbeRsExplorerToolbar", toolbarActions(), true)
        toolbar.targetComponent = tree
        setToolbar(toolbar.component)
        replaceProbes(emptyList())
        synchronizeConfigurations()
        tree.expandPath(TreePath(groups.getValue(Group.PROBES).path))
        tree.expandPath(TreePath(groups.getValue(Group.CONFIGURATIONS).path))
        ChipProbeBundle.subscribe(this) {
            root.depthFirstEnumeration().asSequence().forEach(model::nodeChanged)
            toolbar.updateActionsAsync()
        }
        probeService.subscribe(this) { tree.repaint() }
        subscription.subscribe(RunManagerListener.TOPIC, object : RunManagerListener {
            override fun runConfigurationSelected(settings: RunnerAndConfigurationSettings?) = scheduleSync()
            override fun runConfigurationAdded(settings: RunnerAndConfigurationSettings) = scheduleSync()
            override fun runConfigurationRemoved(settings: RunnerAndConfigurationSettings) = scheduleSync()
            override fun runConfigurationChanged(settings: RunnerAndConfigurationSettings) = scheduleSync()
            override fun stateLoaded(manager: RunManager, isFirstLoad: Boolean) = scheduleSync()
        })
        subscription.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any(::isCargoConfigEvent)) syncRunnersFromCargoConfigAsync()
            }
        })
    }

    private fun isCargoConfigEvent(event: VFileEvent): Boolean {
        val normalized = event.path.replace('\\', '/')
        return normalized.endsWith("/.cargo/config.toml") || normalized.endsWith("/.cargo/config")
    }

    /**
     * Reads updated `.cargo/config.toml` runners on a pooled thread and applies one-way sync onto
     * saved IDE configurations on a write-safe EDT turn, refreshing the sidebar if any summary changed.
     */
    private fun syncRunnersFromCargoConfigAsync() {
        val app = ApplicationManager.getApplication()
        val configs = manager.getConfigurationSettingsList(type)
            .mapNotNull { it.configuration as? ProbeRsRunConfiguration }
        if (configs.isEmpty()) return
        app.executeOnPooledThread {
            if (project.isDisposed || disposed) return@executeOnPooledThread
            val detected = configs.map { it to it.detectCargoRunnerConfig() }
            app.invokeLater({
                if (project.isDisposed || disposed) return@invokeLater
                var updated = false
                for ((cfg, runner) in detected) {
                    val beforeChip = cfg.chip
                    val beforeExtra = cfg.probeRsExtraArgs
                    val beforeYaml = cfg.chipDescriptionPath
                    val beforeSpeed = cfg.speedKhz
                    cfg.syncFromCargoRunner(force = false, detected = runner)
                    if (beforeChip != cfg.chip || beforeExtra != cfg.probeRsExtraArgs ||
                        beforeYaml != cfg.chipDescriptionPath || beforeSpeed != cfg.speedKhz
                    ) {
                        updated = true
                    }
                }
                if (updated) scheduleSync()
            }, ProbeRsCargoBuildRunner.writeSafeModality())
        }
    }

    override fun dispose() {
        disposed = true
        subscription.disconnect()
        ToolTipManager.sharedInstance().unregisterComponent(tree)
    }

    private fun scheduleSync() {
        if (!syncPending.compareAndSet(false, true)) return
        ApplicationManager.getApplication().invokeLater {
            syncPending.set(false)
            if (!project.isDisposed && !disposed) synchronizeConfigurations()
        }
    }

    private fun synchronizeConfigurations() {
        val group = groups.getValue(Group.CONFIGURATIONS)
        val active = manager.selectedConfiguration?.takeIf { it.configuration is ProbeRsRunConfiguration }
        val previous = selection()
        val changed = lastActive !== active
        lastActive = active
        rebuilding = true
        try {
            replaceChildren(group, manager.getConfigurationSettingsList(type).map(::DefaultMutableTreeNode))
            val selected = when {
                changed && active != null -> active
                previous is RunnerAndConfigurationSettings -> active
                else -> null
            }
            if (selected != null) {
                val row = group.children().asSequence().filterIsInstance<DefaultMutableTreeNode>()
                    .firstOrNull { it.userObject === selected }
                if (row != null) tree.selectionPath = TreePath(row.path)
            } else if (previous is RunnerAndConfigurationSettings) {
                tree.clearSelection()
            }
        } finally {
            rebuilding = false
            actionState = readActionState()
        }
    }

    private fun replaceChildren(group: DefaultMutableTreeNode, children: List<DefaultMutableTreeNode>) {
        val path = TreePath(group.path)
        val expanded = tree.isExpanded(path)
        group.removeAllChildren()
        children.forEach(group::add)
        if (children.isEmpty()) group.add(DefaultMutableTreeNode((group.userObject as Group).emptyKey))
        model.nodeStructureChanged(group)
        if (expanded) tree.expandPath(path)
    }

    internal fun refreshAll() {
        synchronizeConfigurations()
        val generation = ++scanGeneration
        val snapshot = (manager.selectedConfiguration?.configuration as? ProbeRsRunConfiguration)?.clone() as? ProbeRsRunConfiguration
        ApplicationManager.getApplication().executeOnPooledThread {
            val probes = scanProbes(snapshot)
            ApplicationManager.getApplication().invokeLater {
                if (generation == scanGeneration && !project.isDisposed && !disposed) {
                    replaceProbes(probes)
                }
            }
        }
    }

    internal fun replaceProbes(probes: List<ProbeInfo>) {
        val oldProbe = selection() as? ProbeInfo
        val group = groups.getValue(Group.PROBES)
        val rows = probes.map(::DefaultMutableTreeNode)
        rebuilding = true
        try {
            replaceChildren(group, rows)
            if (oldProbe != null) {
                tree.selectionPath = rows.firstOrNull { (it.userObject as ProbeInfo).probeSelector == oldProbe.probeSelector }
                    ?.let { TreePath(it.path) }
            }
        } finally {
            rebuilding = false
            actionState = readActionState()
        }
    }

    private fun importTargets() {
        val dir = project.basePath?.let(Path::of) ?: return
        if (importing) return
        importing = true
        actionState = readActionState()
        object : Task.Backgroundable(project, message("explorer.import.title"), false) {
            private var targets = emptyList<CargoImportTarget>()
            override fun run(indicator: ProgressIndicator) {
                targets = CargoImportTarget.from(CargoEmbeddedDetector.detectProjects(dir))
            }

            override fun onSuccess() {
                if (this@ProbeRsTargetExplorerPanel.project.isDisposed || disposed) return
                val project = this@ProbeRsTargetExplorerPanel.project
                val importer = FirmwareConfigurationImport(project)
                val available = importer.available(targets)
                if (available.isEmpty()) {
                    Messages.showInfoMessage(project, message("explorer.import.empty"), message("explorer.import.title"))
                } else {
                    val dialog = CargoTargetImportDialog(project, available)
                    if (dialog.showAndGet()) {
                        importer.importTargets(dialog.selection).firstOrNull()?.let { manager.selectedConfiguration = it }
                    }
                }
            }

            override fun onFinished() {
                importing = false
                if (!this@ProbeRsTargetExplorerPanel.project.isDisposed && !disposed) actionState = readActionState()
            }
        }.queue()
    }

    private fun setupTree() {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        TreeSpeedSearch.installOn(tree, true) { path ->
            when (val item = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is RunnerAndConfigurationSettings -> "${item.name} ${configurationDetails(item)}"
                is ProbeInfo -> "${item.identifier} ${item.probeSelector}"
                is Group -> message(item.titleKey)
                else -> ""
            }
        }
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                toolTipText = null
                val node = value as? DefaultMutableTreeNode ?: return
                when (val item = node.userObject) {
                    is Group -> {
                        icon = item.icon
                        append(message(item.titleKey), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        val count = if (node.childCount == 0 || (node.firstChild as DefaultMutableTreeNode).userObject is String) 0 else node.childCount
                        append("  ($count)", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    }
                    is RunnerAndConfigurationSettings -> {
                        icon = ProbeIcons.Mcu
                        append(item.name)
                        if (item === lastActive) append("  [${message("explorer.active")}]", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                        append("  ${configurationDetails(item, compact = true)}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        toolTipText = "${item.name} · ${configurationDetails(item)}"
                    }
                    is ProbeInfo -> {
                        icon = ProbeIcons.UsbProbe
                        append(item.identifier)
                        append("  ${item.probeSelector}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        if (item.probeSelector == pinnedProbe) append("  [${message("explorer.pinned")}]", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                    }
                    is String -> {
                        icon = AllIcons.General.Information
                        append(message(item), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                }
            }
        }
        ToolTipManager.sharedInstance().registerComponent(tree)
        tree.addTreeSelectionListener {
            if (rebuilding) return@addTreeSelectionListener
            actionState = readActionState()
            val probe = selection() as? ProbeInfo
            if (probe != null) probeService.select(probe.probeSelector)
            val settings = selection() as? RunnerAndConfigurationSettings ?: return@addTreeSelectionListener
            if (manager.hasSettings(settings) && manager.selectedConfiguration !== settings) {
                manager.selectedConfiguration = settings
            }
        }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val path = rowPathAt(e.x, e.y) ?: return
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                tree.selectionPath = path
                when (selection()) {
                    is RunnerAndConfigurationSettings -> dispatch(ProbeRsExplorerAction.DEBUG)
                }
            }
        })
        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                // Match the full visual row width, not just the text bounds returned by getPathForLocation.
                val path = rowPathAt(x, y)
                if (path != null) {
                    tree.selectionPath = path
                }
                ActionManager.getInstance().createActionPopupMenu("ProbeRsExplorerPopup", contextActions()).component.show(comp, x, y)
            }
        })
    }

    /**
     * Resolves the tree path whose visual row covers vertical coordinate `y` across the full panel
     * width, avoiding `getPathForLocation` returning `null` when right-clicking past a short label.
     */
    internal fun rowPathAt(x: Int, y: Int): TreePath? {
        tree.getPathForLocation(x, y)?.let { return it }
        val closest = tree.getClosestPathForLocation(x, y) ?: return null
        val bounds = tree.getPathBounds(closest) ?: return null
        return closest.takeIf { y in bounds.y until (bounds.y + bounds.height) }
    }

    private fun selection() = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject

    private fun togglePin(probe: ProbeInfo) {
        probeService.select(if (pinnedProbe == probe.probeSelector) "" else probe.probeSelector)
        tree.repaint()
    }

    // Resolve Swing selection and registration on the EDT, once per state change.
    private fun readActionState() = ActionState(
        (selection() as? RunnerAndConfigurationSettings)?.let(manager::hasSettings) == true,
        !importing && project.basePath != null
    )

    private fun action(
        key: String,
        icon: Icon,
        enabled: (ActionState) -> Boolean = { true },
        tipKey: String? = null,
        activatesProject: Boolean = true,
        handler: () -> Unit
    ): AnAction =
        object : DumbAwareAction(message(key), tipKey?.let(::message), icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(e: AnActionEvent) {
                e.presentation.text = message(key)
                if (tipKey != null) e.presentation.description = message(tipKey)
                e.presentation.isEnabled = enabled(actionState)
            }
            override fun actionPerformed(e: AnActionEvent) {
                if (!disposed && !project.isDisposed && enabled(readActionState())) {
                    if (activatesProject) {
                        ChipProbeProjectActivation.markUserActivated(project)
                    }
                    handler()
                }
            }
        }

    private fun DefaultActionGroup.addConfigurationActions() {
        add(action("explorer.new", AllIcons.General.Add) {
            EditConfigurationsDialog(project, type.configurationFactories.first()).show()
        })
        add(action("explorer.duplicate", AllIcons.Actions.Copy, ActionState::hasConfiguration) { duplicateSelection() })
        add(action("explorer.edit", AllIcons.Actions.Edit, ActionState::hasConfiguration) {
            manager.selectedConfiguration = selection() as RunnerAndConfigurationSettings
            EditConfigurationsDialog(project).show()
        })
        add(action("explorer.delete", AllIcons.General.Remove, ActionState::hasConfiguration) {
            val settings = selection() as RunnerAndConfigurationSettings
            if (Messages.showYesNoDialog(project, message("explorer.delete.confirm", settings.name), message("explorer.delete"),
                    Messages.getQuestionIcon()) == Messages.YES) manager.removeConfiguration(settings)
        })
    }

    internal fun toolbarActions() = DefaultActionGroup().apply {
        add(action("explorer.refresh", AllIcons.Actions.Refresh, handler = ::refreshAll))
        addConfigurationActions()
        addImportAction()
        addSeparator()
        // Keep a single smart Debug button on the toolbar; live non-resetting attach remains in the context menu.
        addFirmwareActions(includeAttachDebug = false)
        add(object : DefaultActionGroup(message("explorer.hardware"), true) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.text = message("explorer.hardware")
            }
        }.apply {
            templatePresentation.icon = ProbeIcons.UsbProbe
            addHardwareActions()
        })
        addSettings()
    }

    internal fun contextActions() = DefaultActionGroup().apply {
        val selected = selection()
        addImportAction()
        if (selected is RunnerAndConfigurationSettings || selected == Group.CONFIGURATIONS ||
            selected == Group.CONFIGURATIONS.emptyKey) {
            addConfigurationActions()
        }
        if (selected is RunnerAndConfigurationSettings) {
            addSeparator()
            addFirmwareActions(includeAttachDebug = true)
        }
        if (selected is ProbeInfo) {
            add(action(if (selected.probeSelector == pinnedProbe) "explorer.unpin" else "explorer.pin", ProbeIcons.UsbProbe) {
                (selection() as? ProbeInfo)?.let(::togglePin)
            })
        }
        addSeparator()
        addHardwareActions()
        addSettings()
    }

    private fun DefaultActionGroup.addImportAction() {
        add(action("explorer.import", AllIcons.Actions.Download, ActionState::canImport, handler = ::importTargets))
    }

    private fun DefaultActionGroup.addSettings() {
        // Opening Settings alone is read-only inspection; saving changes marks activation in the env service.
        add(action("explorer.settings", AllIcons.Actions.Properties, activatesProject = false) {
            ChipProbeSettingsConfigurable.openSettingsDialog(project)
        })
    }

    private fun DefaultActionGroup.addFirmwareActions(includeAttachDebug: Boolean) {
        add(operation("explorer.build", AllIcons.Toolwindows.ToolWindowBuild, ProbeRsExplorerAction.BUILD))
        add(operation("explorer.run", AllIcons.Actions.Execute, ProbeRsExplorerAction.RUN))
        add(operation("explorer.debug", AllIcons.Actions.StartDebugger, ProbeRsExplorerAction.DEBUG, tipKey = "explorer.debug.tip"))
        if (includeAttachDebug) {
            add(operation("explorer.attach", AllIcons.Debugger.AttachToProcess, ProbeRsExplorerAction.ATTACH, tipKey = "explorer.attach.tip"))
        }
        add(operation("explorer.attach.logs", ProbeIcons.RttTerminal, ProbeRsExplorerAction.ATTACH_LOGS, tipKey = "explorer.attach.logs.tip"))
        add(operation("explorer.flash", ProbeIcons.Flash, ProbeRsExplorerAction.FLASH))
        add(operation("explorer.size", ProbeIcons.MemoryMatrix, ProbeRsExplorerAction.SIZE))
    }

    private fun DefaultActionGroup.addHardwareActions() {
        add(operation("explorer.reset", ProbeIcons.HardwareReset, ProbeRsExplorerAction.RESET, hardware = true))
        add(operation("explorer.flash.image", ProbeIcons.Flash, ProbeRsExplorerAction.FLASH_IMAGE, hardware = true))
        add(operation("explorer.erase", ProbeIcons.ChipErase, ProbeRsExplorerAction.FLASH_MANAGER, hardware = true))
        add(operation("explorer.sniff", ProbeIcons.UsbProbe, ProbeRsExplorerAction.SNIFF, hardware = true))
        add(operation("explorer.probeInfo", AllIcons.General.Information, ProbeRsExplorerAction.INFO, hardware = true))
    }

    private fun operation(
        title: String,
        icon: Icon,
        kind: ProbeRsExplorerAction,
        hardware: Boolean = false,
        tipKey: String? = null
    ) = action(title, icon, { state -> hardware || state.hasConfiguration }, tipKey) { dispatch(kind) }

    private fun dispatch(kind: ProbeRsExplorerAction) {
        ChipProbeProjectActivation.markUserActivated(project)
        when (val item = selection()) {
            is RunnerAndConfigurationSettings -> if (manager.hasSettings(item)) perform(kind, item, null)
            else -> perform(kind, null, (item as? ProbeInfo)?.probeSelector)
        }
    }

    private fun duplicateSelection() {
        val original = selection() as? RunnerAndConfigurationSettings ?: return
        val copy = original.createFactory().create()
        copy.name = manager.suggestUniqueName(original.name, type)
        copy.folderName = original.folderName
        copy.isEditBeforeRun = original.isEditBeforeRun
        copy.isActivateToolWindowBeforeRun = original.isActivateToolWindowBeforeRun
        val config = copy.configuration as ProbeRsRunConfiguration
        config.beforeRunTasks = original.configuration.beforeRunTasks.map { it.clone() }
        manager.addConfiguration(copy)
        manager.selectedConfiguration = copy
    }

    private fun configurationDetails(settings: RunnerAndConfigurationSettings, compact: Boolean = false): String {
        val config = settings.configuration as ProbeRsRunConfiguration
        val elf = config.programBinary.takeIf(String::isNotBlank)
        val binary = if (elf == null) config.cargoBinaryName else {
            "ELF ${if (compact) elf.substringAfterLast('/').substringAfterLast('\\') else elf}"
        }
        return listOfNotNull(
            config.chip.takeIf(String::isNotBlank)?.let { "[$it]" },
            when {
                config.sessionMode == DebugSessionMode.ATTACH -> "[${message("explorer.attach")}]"
                !config.flashingEnabled -> "[${message("explorer.no.flash")}]"
                else -> null
            },
            binary.takeIf(String::isNotBlank),
            config.cargoExtraArgs.trim().takeIf(String::isNotEmpty)?.let {
                if (compact && it.length > 46) it.take(45) + "…" else it
            }
        ).joinToString(" · ")
    }
}
