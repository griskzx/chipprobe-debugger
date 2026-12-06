package com.probers.debug.ui

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunContentExecutor
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.EditConfigurationsDialog
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.SimpleTree
import com.intellij.util.ui.JBUI
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.ProbeInfo
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.DefmtLogParser
import com.probers.debug.run.ProbeRsConfigurationType
import com.probers.debug.run.ProbeRsRunConfiguration
import java.awt.Component
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * Right-sidebar `probe-rs` Target & Probe Explorer modeled directly after
 * RustRover's native `Cargo` tool window and CLion / Android Studio's Device Manager.
 */
class ProbeRsToolWindowFactory : ToolWindowFactory {

    override fun shouldBeAvailable(project: Project): Boolean = true

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val explorer = ProbeRsTargetExplorerPanel(project)
        val content = ContentFactory.getInstance().createContent(explorer, null, false)
        toolWindow.contentManager.addContent(content)
    }
}

private class ProbeRsTargetExplorerPanel(private val project: Project) : SimpleToolWindowPanel(true, true) {

    private sealed interface ExplorerNode {
        data object ProbesGroup : ExplorerNode
        data object EmptyProbesHint : ExplorerNode
        data class ProbeItem(val probe: ProbeInfo, val isSelected: Boolean) : ExplorerNode
        data object TargetsGroup : ExplorerNode
        data object EmptyTargetsHint : ExplorerNode
        data class CargoPackageItem(val cargoProject: EmbeddedCargoProject) : ExplorerNode
        data class BinaryTargetItem(
            val cargoProject: EmbeddedCargoProject,
            val binaryName: String,
            val isDefault: Boolean
        ) : ExplorerNode
    }

    private var connectedProbes: List<ProbeInfo> = emptyList()
    private var pinnedProbeSelector: String? = null
    private var detectedProjects: List<EmbeddedCargoProject> = emptyList()

    private val rootNode = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(rootNode)
    private val tree = SimpleTree(treeModel)

    init {
        setupTree()
        setToolbar(buildActionToolbar().component)
        setContent(JBScrollPane(tree).apply { border = JBUI.Borders.empty() })
        refreshAll()
    }

    private fun setupTree() {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.emptyText.text = "正在扫描探针与嵌入式 Cargo 目标..."
        TreeSpeedSearch.installOn(tree, true) { path ->
            when (val uo = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is ExplorerNode.ProbeItem -> "${uo.probe.identifier} ${uo.probe.probeSelector}"
                is ExplorerNode.CargoPackageItem -> "${uo.cargoProject.name} ${uo.cargoProject.chip.orEmpty()}"
                is ExplorerNode.BinaryTargetItem -> uo.binaryName
                else -> ""
            }
        }

        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree,
                value: Any?,
                selected: Boolean,
                expanded: Boolean,
                leaf: Boolean,
                row: Int,
                hasFocus: Boolean
            ) {
                val node = value as? DefaultMutableTreeNode ?: return
                when (val item = node.userObject as? ExplorerNode) {
                    ExplorerNode.ProbesGroup -> {
                        icon = ProbeIcons.UsbProbe
                        append("Debug Probes", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append("  (${connectedProbes.size})", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    }
                    ExplorerNode.EmptyProbesHint -> {
                        icon = AllIcons.General.Information
                        append("未检测到 USB 调试探针 (点击上方刷新重试)", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                    is ExplorerNode.ProbeItem -> {
                        icon = if (item.isSelected) AllIcons.General.InspectionsOK else ProbeIcons.UsbProbe
                        append(item.probe.identifier, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        append("  ${item.probe.probeSelector}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        if (item.isSelected) {
                            append("  [当前绑定]", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                        }
                    }
                    ExplorerNode.TargetsGroup -> {
                        icon = ProbeIcons.Mcu
                        append("Embedded Targets", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    }
                    ExplorerNode.EmptyTargetsHint -> {
                        icon = AllIcons.General.Warning
                        append("未识别到含 .cargo/config.toml 或 Embed.toml 的固件工程", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                    is ExplorerNode.CargoPackageItem -> {
                        icon = ProbeIcons.Mcu
                        append(item.cargoProject.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        val chipLabel = item.cargoProject.chip ?: "未配置芯片"
                        append("  [$chipLabel]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        item.cargoProject.targetTriple?.let {
                            append(" · $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                    is ExplorerNode.BinaryTargetItem -> {
                        icon = AllIcons.RunConfigurations.Application
                        append(item.binaryName, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        if (item.isDefault) {
                            append("  default", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                    null -> Unit
                }
            }
        }

        // Double-click: toggle probe pinning on ProbeItem, or launch Debug on BinaryTargetItem (just like Cargo window!)
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val path = tree.getPathForLocation(e.x, e.y) ?: return
                val uo = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ExplorerNode ?: return
                when (uo) {
                    is ExplorerNode.ProbeItem -> {
                        pinnedProbeSelector = if (pinnedProbeSelector == uo.probe.probeSelector) null else uo.probe.probeSelector
                        rebuildTreeModel()
                    }
                    is ExplorerNode.BinaryTargetItem -> launchTarget(uo.cargoProject, uo.binaryName, mode = LaunchKind.DEBUG)
                    is ExplorerNode.CargoPackageItem -> {
                        val defaultBin = uo.cargoProject.binaryTargets.firstOrNull() ?: uo.cargoProject.name
                        launchTarget(uo.cargoProject, defaultBin, mode = LaunchKind.DEBUG)
                    }
                    else -> Unit
                }
            }
        })

        // Right-click native JetBrains context menu
        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val path = tree.getPathForLocation(x, y)
                if (path != null) {
                    tree.selectionPath = path
                }
                val popupGroup = createContextMenuActionGroup()
                val menu = ActionManager.getInstance().createActionPopupMenu("ProbeRsExplorerPopup", popupGroup)
                menu.component.show(comp, x, y)
            }
        })
    }

    private enum class LaunchKind { DEBUG, RUN, ATTACH }

    private fun buildActionToolbar() = ActionManager.getInstance().createActionToolbar(
        "ProbeRsExplorerToolbar",
        DefaultActionGroup().apply {
            add(object : DumbAwareAction("刷新探针与目标", "重新扫描 USB 调试探针与工作区嵌入式 Cargo 工程", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refreshAll()
            })
            addSeparator()
            add(targetAction("运行目标 (probe-rs run)", "编译并烧录运行当前选中的固件目标", AllIcons.Actions.Execute) { proj, bin ->
                launchTarget(proj, bin, LaunchKind.RUN)
            })
            add(targetAction("调试目标 (Debug)", "启动 probe-rs 可视化断点、SVD 寄存器与 RTT 调试会话", AllIcons.Actions.StartDebugger) { proj, bin ->
                launchTarget(proj, bin, LaunchKind.DEBUG)
            })
            add(targetAction("热挂载运行中芯片 (Attach)", "不擦除、不复位，直接挂载到正在运行的 MCU 排查现场", AllIcons.Debugger.AttachToProcess) { proj, bin ->
                launchTarget(proj, bin, LaunchKind.ATTACH)
            })
            addSeparator()
            add(targetAction("仅烧录固件 (Flash Download)", "编译并在底部彩色控制台执行 probe-rs download --verify", ProbeIcons.Flash) { proj, bin ->
                runFlashDownloadInConsole(proj, bin)
            })
            add(object : DumbAwareAction("硬件复位 (Reset MCU)", "通过探针向目标芯片发送硬件复位信号", ProbeIcons.HardwareReset) {
                override fun actionPerformed(e: AnActionEvent) = runHardwareReset()
            })
            add(object : DumbAwareAction("全片擦除 (Chip Erase)", "擦除目标芯片全部非易失性 Flash (需二次确认)", ProbeIcons.ChipErase) {
                override fun actionPerformed(e: AnActionEvent) = runChipEraseInConsole()
            })
            add(object : DumbAwareAction("探针与 SWD 总线诊断", "在底部控制台运行 probe-rs info --verbose 检查 DP/AP 拓扑", AllIcons.General.Information) {
                override fun actionPerformed(e: AnActionEvent) = runProbeInfoInConsole()
            })
            addSeparator()
            add(object : DumbAwareAction("编辑运行/调试配置...", "打开标准 JetBrains Run/Debug Configurations 设置窗口", AllIcons.General.Settings) {
                override fun actionPerformed(e: AnActionEvent) {
                    EditConfigurationsDialog(project).show()
                }
            })
        },
        true
    ).apply {
        targetComponent = tree
    }

    private fun createContextMenuActionGroup(): DefaultActionGroup = DefaultActionGroup().apply {
        val sel = resolveSelectedTarget()
        if (sel != null) {
            val (proj, bin) = sel
            add(object : DumbAwareAction("Debug '$bin'", null, AllIcons.Actions.StartDebugger) {
                override fun actionPerformed(e: AnActionEvent) = launchTarget(proj, bin, LaunchKind.DEBUG)
            })
            add(object : DumbAwareAction("Run '$bin'", null, AllIcons.Actions.Execute) {
                override fun actionPerformed(e: AnActionEvent) = launchTarget(proj, bin, LaunchKind.RUN)
            })
            add(object : DumbAwareAction("Attach to '$bin' (不擦除热挂载)", null, AllIcons.Debugger.AttachToProcess) {
                override fun actionPerformed(e: AnActionEvent) = launchTarget(proj, bin, LaunchKind.ATTACH)
            })
            addSeparator()
            add(object : DumbAwareAction("Flash Download '$bin'", null, ProbeIcons.Flash) {
                override fun actionPerformed(e: AnActionEvent) = runFlashDownloadInConsole(proj, bin)
            })
        }
        val selNode = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ExplorerNode
        if (selNode is ExplorerNode.ProbeItem) {
            val toggleText = if (selNode.isSelected) "取消固定此探针 (恢复自动选择)" else "固定使用此探针 (${selNode.probe.probeSelector})"
            add(object : DumbAwareAction(toggleText, null, ProbeIcons.UsbProbe) {
                override fun actionPerformed(e: AnActionEvent) {
                    pinnedProbeSelector = if (selNode.isSelected) null else selNode.probe.probeSelector
                    rebuildTreeModel()
                }
            })
        }
        addSeparator()
        add(object : DumbAwareAction("Reset MCU", null, ProbeIcons.HardwareReset) {
            override fun actionPerformed(e: AnActionEvent) = runHardwareReset()
        })
        add(object : DumbAwareAction("Chip Erase...", null, ProbeIcons.ChipErase) {
            override fun actionPerformed(e: AnActionEvent) = runChipEraseInConsole()
        })
        add(object : DumbAwareAction("SWD Bus Info (probe-rs info)", null, AllIcons.General.Information) {
            override fun actionPerformed(e: AnActionEvent) = runProbeInfoInConsole()
        })
        add(object : DumbAwareAction("Edit Configurations...", null, AllIcons.General.Settings) {
            override fun actionPerformed(e: AnActionEvent) {
                EditConfigurationsDialog(project).show()
            }
        })
    }

    private fun targetAction(
        title: String,
        description: String,
        icon: javax.swing.Icon,
        handler: (EmbeddedCargoProject, String) -> Unit
    ): AnAction = object : DumbAwareAction(title, description, icon) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = resolveSelectedTarget() != null || detectedProjects.isNotEmpty()
        }

        override fun actionPerformed(e: AnActionEvent) {
            val (proj, bin) = resolveSelectedTarget() ?: fallbackDefaultTarget() ?: return
            handler(proj, bin)
        }
    }

    private fun resolveSelectedTarget(): Pair<EmbeddedCargoProject, String>? {
        val uo = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ExplorerNode ?: return null
        return when (uo) {
            is ExplorerNode.BinaryTargetItem -> uo.cargoProject to uo.binaryName
            is ExplorerNode.CargoPackageItem -> {
                val defaultBin = uo.cargoProject.binaryTargets.firstOrNull() ?: uo.cargoProject.name
                uo.cargoProject to defaultBin
            }
            else -> null
        }
    }

    private fun fallbackDefaultTarget(): Pair<EmbeddedCargoProject, String>? {
        val first = detectedProjects.firstOrNull() ?: return null
        return first to (first.binaryTargets.firstOrNull() ?: first.name)
    }

    private fun activeProbeSelector(): String? =
        pinnedProbeSelector ?: if (connectedProbes.size > 1) connectedProbes.firstOrNull()?.probeSelector else null

    private fun refreshAll() {
        Thread({
            val probes = ProbeRsCliService.listProbes()
            val projects = project.basePath?.let { CargoEmbeddedDetector.detectProjects(Paths.get(it)) }.orEmpty()
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                connectedProbes = probes
                if (pinnedProbeSelector != null && probes.none { it.probeSelector == pinnedProbeSelector }) {
                    pinnedProbeSelector = null
                }
                detectedProjects = projects
                rebuildTreeModel()
            }
        }, "probe-rs-explorer-refresh").apply { isDaemon = true; start() }
    }

    private fun rebuildTreeModel() {
        rootNode.removeAllChildren()

        val probesGroup = DefaultMutableTreeNode(ExplorerNode.ProbesGroup)
        if (connectedProbes.isEmpty()) {
            probesGroup.add(DefaultMutableTreeNode(ExplorerNode.EmptyProbesHint))
        } else {
            for (p in connectedProbes) {
                probesGroup.add(DefaultMutableTreeNode(ExplorerNode.ProbeItem(p, p.probeSelector == pinnedProbeSelector)))
            }
        }
        rootNode.add(probesGroup)

        val targetsGroup = DefaultMutableTreeNode(ExplorerNode.TargetsGroup)
        var firstBinPath: TreePath? = null
        if (detectedProjects.isEmpty()) {
            targetsGroup.add(DefaultMutableTreeNode(ExplorerNode.EmptyTargetsHint))
        } else {
            for (proj in detectedProjects) {
                val pkgNode = DefaultMutableTreeNode(ExplorerNode.CargoPackageItem(proj))
                val bins = proj.binaryTargets.ifEmpty { listOf(proj.name) }
                bins.forEachIndexed { idx, bin ->
                    val binNode = DefaultMutableTreeNode(ExplorerNode.BinaryTargetItem(proj, bin, isDefault = idx == 0))
                    pkgNode.add(binNode)
                    if (firstBinPath == null) {
                        firstBinPath = TreePath(arrayOf(rootNode, targetsGroup, pkgNode, binNode))
                    }
                }
                targetsGroup.add(pkgNode)
            }
        }
        rootNode.add(targetsGroup)
        treeModel.reload()

        // Expand all top-level groups & packages cleanly
        for (i in 0 until tree.rowCount) {
            tree.expandRow(i)
        }
        if (tree.selectionPath == null && firstBinPath != null) {
            tree.selectionPath = firstBinPath
        }
    }

    private fun launchTarget(proj: EmbeddedCargoProject, bin: String, mode: LaunchKind) {
        val runManager = RunManager.getInstance(project)
        val configType = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
        val factory = configType.configurationFactories.first()
        val suffix = if (mode == LaunchKind.ATTACH) " [Attach]" else ""
        val configName = "${proj.name}: $bin$suffix"

        val settings = runManager.findConfigurationByTypeAndName(configType.id, configName)
            ?: runManager.createConfiguration(configName, factory).also { runManager.addConfiguration(it) }

        val cfg = settings.configuration as ProbeRsRunConfiguration
        cfg.applyDetectedProject(proj, bin)
        cfg.probeSelector = activeProbeSelector().orEmpty()
        cfg.sessionMode = if (mode == LaunchKind.ATTACH) DebugSessionMode.ATTACH else DebugSessionMode.LAUNCH
        cfg.haltAfterReset = false

        runManager.selectedConfiguration = settings
        val executor = if (mode == LaunchKind.RUN) {
            DefaultRunExecutor.getRunExecutorInstance()
        } else {
            DefaultDebugExecutor.getDebugExecutorInstance()
        }
        ProgramRunnerUtil.executeConfiguration(settings, executor)
    }

    private fun runFlashDownloadInConsole(proj: EmbeddedCargoProject, bin: String) {
        val chip = proj.chip ?: run {
            Messages.showWarningDialog(project, "工程 ${proj.name} 未指定芯片型号 (--chip)", "无法烧录")
            return
        }
        Thread({
            val buildCmd = buildList {
                add("cargo"); add("build"); add("--bin"); add(bin)
                proj.targetTriple?.let { add("--target"); add(it) }
            }
            val buildRes = ProbeRsCliService.runCommand(buildCmd, File(proj.projectDir), timeoutSeconds = 300)
            if (!buildRes.isSuccess) {
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, DefmtLogParser.stripAnsi(buildRes.combinedOutput), "cargo build 失败")
                }
                return@Thread
            }
            val elfPath = if (!proj.targetTriple.isNullOrBlank()) {
                Paths.get(proj.projectDir, "target", proj.targetTriple, "debug", bin).toString()
            } else {
                Paths.get(proj.projectDir, "target", "debug", bin).toString()
            }
            val args = buildList {
                add("probe-rs"); add("download"); add("--chip"); add(chip); add("--verify")
                activeProbeSelector()?.let { add("--probe"); add(it) }
                add(elfPath)
            }
            runColoredCliInRunToolWindow("Flash: $bin ($chip)", args, File(proj.projectDir))
        }, "probe-rs-flash-task").apply { isDaemon = true; start() }
    }

    private fun runHardwareReset() {
        val chip = (resolveSelectedTarget() ?: fallbackDefaultTarget())?.first?.chip
        val selector = activeProbeSelector()
        Thread({
            val res = ProbeRsCliService.resetTarget(chip = chip, probeSelector = selector, connectUnderReset = false)
            ApplicationManager.getApplication().invokeLater {
                if (res.isSuccess) {
                    notifyBalloon("MCU 硬件复位完成 (${chip ?: "auto"})", NotificationType.INFORMATION)
                } else {
                    notifyBalloon("复位失败: ${DefmtLogParser.stripAnsi(res.combinedOutput)}", NotificationType.WARNING)
                }
            }
        }, "probe-rs-reset-task").apply { isDaemon = true; start() }
    }

    private fun runChipEraseInConsole() {
        val chip = (resolveSelectedTarget() ?: fallbackDefaultTarget())?.first?.chip ?: run {
            Messages.showWarningDialog(project, "请先在列表中选中含芯片型号的嵌入式目标", "提示")
            return
        }
        val ok = Messages.showYesNoDialog(
            project,
            "确定要全片擦除目标芯片 $chip 的全部 Flash 存储器吗？",
            "确认全片擦除 ($chip)",
            Messages.getWarningIcon()
        )
        if (ok != Messages.YES) return
        val args = buildList {
            add("probe-rs"); add("erase"); add("--chip"); add(chip)
            activeProbeSelector()?.let { add("--probe"); add(it) }
        }
        runColoredCliInRunToolWindow("Erase: $chip", args, project.basePath?.let(::File))
    }

    private fun runProbeInfoInConsole() {
        val args = buildList {
            add("probe-rs"); add("info"); add("--verbose"); add("--protocol"); add("swd")
            activeProbeSelector()?.let { add("--probe"); add(it) }
        }
        runColoredCliInRunToolWindow("probe-rs SWD Info", args, project.basePath?.let(::File))
    }

    private fun runColoredCliInRunToolWindow(tabTitle: String, args: List<String>, workDir: File?) {
        Thread({
            try {
                val cmd = GeneralCommandLine(args)
                    .withCharset(StandardCharsets.UTF_8)
                    .withEnvironment("CLICOLOR_FORCE", "1")
                if (workDir != null && workDir.isDirectory) {
                    cmd.withWorkDirectory(workDir)
                }
                val handler = KillableColoredProcessHandler(cmd)
                ProcessTerminatedListener.attach(handler)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) {
                        handler.destroyProcess()
                        return@invokeLater
                    }
                    RunContentExecutor(project, handler)
                        .withTitle(tabTitle)
                        .withActivateToolWindow(true)
                        .run()
                }
            } catch (t: Throwable) {
                ApplicationManager.getApplication().invokeLater {
                    notifyBalloon("启动命令失败: ${t.message}", NotificationType.ERROR)
                }
            }
        }, "chipprobe-cli-spawn").apply { isDaemon = true; start() }
    }

    private fun notifyBalloon(content: String, type: NotificationType) {
        runCatching {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("probe-rs.notifications")
                .createNotification("ChipProbe", content, type)
                .notify(project)
        }
    }
}
