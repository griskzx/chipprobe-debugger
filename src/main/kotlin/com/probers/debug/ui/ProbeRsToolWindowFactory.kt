package com.probers.debug.ui

import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunContentExecutor
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerEx
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.EditConfigurationsDialog
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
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
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.env.ChipProbeProjectEnvService
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.WireProtocol
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.DefmtLogParser
import com.probers.debug.project.ElfSizeAnalyzer
import com.probers.debug.run.ProbeRsCargoBuildBeforeRunTaskProvider
import com.probers.debug.run.ProbeRsCargoBuildRunner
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

    private data class ToolEnvironmentContext(
        val probeRsExecutable: String,
        val env: Map<String, String>,
        val passParentEnvs: Boolean,
        val workDir: File?
    )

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
                        if (detectedProjects.isNotEmpty()) {
                            append("  (${detectedProjects.size})", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                    ExplorerNode.EmptyTargetsHint -> {
                        icon = AllIcons.General.Warning
                        append("未识别到嵌入式 Rust 固件工程 (.cargo/config.toml / Embed.toml)", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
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
                        val defaultBin = defaultBinaryOf(uo.cargoProject)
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

    private fun defaultBinaryOf(proj: EmbeddedCargoProject): String =
        proj.defaultBinary ?: proj.binaryTargets.firstOrNull() ?: proj.name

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
            add(targetAction("仅烧录固件 (Flash Download)", "编译固件 (展示于 Build 窗口) 并按配置的擦除/校验策略烧录芯片", ProbeIcons.Flash) { proj, bin ->
                runFlashDownloadInConsole(proj, bin)
            })
            add(object : DumbAwareAction("硬件复位 (Reset MCU)", "通过探针向目标芯片发送硬件复位信号", ProbeIcons.HardwareReset) {
                override fun actionPerformed(e: AnActionEvent) = runHardwareReset()
            })
            add(object : DumbAwareAction("Flash 擦除与回读管理...", "支持全片擦除、前半区/后半区 50% 擦除、指定地址区间擦除及片上 Flash 回读导出", ProbeIcons.ChipErase) {
                override fun actionPerformed(e: AnActionEvent) = openFlashEraseAndDumpDialog()
            })
            add(object : DumbAwareAction("嗅探 MCU 连接状态", "检测 USB 调试探针与目标 MCU 芯片是否物理连接并响应 SWD/JTAG", ProbeIcons.UsbProbe) {
                override fun actionPerformed(e: AnActionEvent) = runMcuConnectionSniffer()
            })
            add(targetAction("固件 Flash/RAM 体积分析", "分析编译生成的 ELF 段表与目标芯片 Flash / RAM 占用百分比", ProbeIcons.MemoryMatrix) { proj, bin ->
                showFirmwareSizeReport(proj, bin)
            })
            add(object : DumbAwareAction("探针与 SWD 总线诊断", "在底部控制台运行 probe-rs info --verbose 检查 DP/AP 拓扑", AllIcons.General.Information) {
                override fun actionPerformed(e: AnActionEvent) = runProbeInfoInConsole()
            })
            addSeparator()
            add(object : DumbAwareAction("全局环境与 probe-rs 工具链设置...", "配置全局 IDE/终端环境变量对齐 (.env / 手动) 与 IDE 受管 probe-rs 下载", AllIcons.Actions.Properties) {
                override fun actionPerformed(e: AnActionEvent) {
                    ChipProbeSettingsConfigurable.openSettingsDialog(project)
                }
            })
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
            add(object : DumbAwareAction("固件体积分析 '$bin' (Flash / RAM)", null, ProbeIcons.MemoryMatrix) {
                override fun actionPerformed(e: AnActionEvent) = showFirmwareSizeReport(proj, bin)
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
        add(object : DumbAwareAction("嗅探 MCU 连接状态...", null, ProbeIcons.UsbProbe) {
            override fun actionPerformed(e: AnActionEvent) = runMcuConnectionSniffer()
        })
        add(object : DumbAwareAction("Reset MCU", null, ProbeIcons.HardwareReset) {
            override fun actionPerformed(e: AnActionEvent) = runHardwareReset()
        })
        add(object : DumbAwareAction("Flash 擦除与回读管理...", null, ProbeIcons.ChipErase) {
            override fun actionPerformed(e: AnActionEvent) = openFlashEraseAndDumpDialog()
        })
        add(object : DumbAwareAction("SWD Bus Info (probe-rs info)", null, AllIcons.General.Information) {
            override fun actionPerformed(e: AnActionEvent) = runProbeInfoInConsole()
        })
        addSeparator()
        add(object : DumbAwareAction("全局环境与 probe-rs 工具链设置...", null, AllIcons.Actions.Properties) {
            override fun actionPerformed(e: AnActionEvent) {
                ChipProbeSettingsConfigurable.openSettingsDialog(project)
            }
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
            is ExplorerNode.CargoPackageItem -> uo.cargoProject to defaultBinaryOf(uo.cargoProject)
            else -> null
        }
    }

    private fun fallbackDefaultTarget(): Pair<EmbeddedCargoProject, String>? {
        val first = detectedProjects.firstOrNull() ?: return null
        return first to defaultBinaryOf(first)
    }

    private fun activeProbeSelector(): String? =
        pinnedProbeSelector ?: if (connectedProbes.size > 1) connectedProbes.firstOrNull()?.probeSelector else null

    private fun findMatchingRunConfiguration(proj: EmbeddedCargoProject, bin: String): ProbeRsRunConfiguration? {
        val runManager = RunManager.getInstance(project)
        val configType = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
        val projNorm = runCatching { Paths.get(proj.projectDir).toAbsolutePath().normalize() }.getOrNull()
        val configs = runManager.getConfigurationSettingsList(configType)
            .mapNotNull { it.configuration as? ProbeRsRunConfiguration }
        return configs.firstOrNull { cfg ->
            cfg.sessionMode != DebugSessionMode.ATTACH &&
                cfg.cargoBinaryName == bin &&
                runCatching { Paths.get(cfg.workingDirectory).toAbsolutePath().normalize() }.getOrNull() == projNorm
        } ?: configs.firstOrNull { cfg ->
            cfg.cargoBinaryName == bin &&
                runCatching { Paths.get(cfg.workingDirectory).toAbsolutePath().normalize() }.getOrNull() == projNorm
        }
    }

    private fun toolConfigurationSnapshot(
        target: Pair<EmbeddedCargoProject, String>? = null,
        useSelected: Boolean = true
    ): ProbeRsRunConfiguration? {
        val matching = target?.let { (proj, bin) -> findMatchingRunConfiguration(proj, bin) }
        val cfg = matching ?: if (useSelected) {
            RunManager.getInstance(project).selectedConfiguration?.configuration as? ProbeRsRunConfiguration
        } else null
        return cfg?.clone() as? ProbeRsRunConfiguration
    }

    private fun resolveToolContext(
        matchingCfg: ProbeRsRunConfiguration?,
        target: EmbeddedCargoProject? = null
    ): ToolEnvironmentContext {
        if (matchingCfg != null) {
            val workDir = matchingCfg.workingDirectory.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
                ?: project.basePath?.let(::File)
            val env = matchingCfg.resolveEffectiveEnvironment()
            val exe = ProbeRsCliService.resolveExecutable(
                matchingCfg.probeRsExecutable.ifBlank { "probe-rs" },
                env,
                matchingCfg.envData.isPassParentEnvs,
                workDir
            )
            return ToolEnvironmentContext(exe, env, matchingCfg.envData.isPassParentEnvs, workDir)
        }
        val projectDir = project.basePath?.let(::File)
        val workDir = target?.projectDir?.let(::File) ?: projectDir
        val wsDir = target?.workspaceRoot?.let(::File) ?: projectDir
        val globalSvc = runCatching { project.getService(ChipProbeProjectEnvService::class.java) }.getOrNull()
        val env = ProbeRsCliService.resolveProjectEnvironment(
            baseDir = workDir,
            projectDir = wsDir,
            binaryName = target?.defaultBinary.orEmpty(),
            ignoreDotEnvDiscovery = globalSvc?.isIgnoringDotEnv() == true,
            globalIdeOverlay = globalSvc?.resolveIdeOverlay(wsDir, workDir).orEmpty()
        )
        val exe = ProbeRsCliService.resolveExecutable("probe-rs", env, true, workDir)
        return ToolEnvironmentContext(exe, env, true, workDir)
    }

    private fun refreshAll() {
        val configuration = toolConfigurationSnapshot()
        val target = (resolveSelectedTarget() ?: fallbackDefaultTarget())?.first
        Thread({
            val toolCtx = resolveToolContext(configuration, target)
            val probes = ProbeRsCliService.scanProbes(
                probeRsExecutable = toolCtx.probeRsExecutable,
                customEnv = toolCtx.env,
                passParentEnvs = toolCtx.passParentEnvs
            ).probes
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
        var preferredSelectionPath: TreePath? = null
        if (detectedProjects.isEmpty()) {
            targetsGroup.add(DefaultMutableTreeNode(ExplorerNode.EmptyTargetsHint))
        } else {
            for (proj in detectedProjects) {
                val pkgNode = DefaultMutableTreeNode(ExplorerNode.CargoPackageItem(proj))
                val defaultBin = defaultBinaryOf(proj)
                val bins = proj.binaryTargets.ifEmpty { listOf(proj.name) }
                for (bin in bins) {
                    val isDef = bin == defaultBin
                    val binNode = DefaultMutableTreeNode(ExplorerNode.BinaryTargetItem(proj, bin, isDefault = isDef))
                    pkgNode.add(binNode)
                    if (preferredSelectionPath == null && isDef) {
                        preferredSelectionPath = TreePath(arrayOf(rootNode, targetsGroup, pkgNode, binNode))
                    }
                }
                if (preferredSelectionPath == null && pkgNode.childCount > 0) {
                    val firstChild = pkgNode.firstChild as DefaultMutableTreeNode
                    preferredSelectionPath = TreePath(arrayOf(rootNode, targetsGroup, pkgNode, firstChild))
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
        if (tree.selectionPath == null && preferredSelectionPath != null) {
            tree.selectionPath = preferredSelectionPath
        }
    }

    private fun launchTarget(proj: EmbeddedCargoProject, bin: String, mode: LaunchKind) {
        val runManager = RunManager.getInstance(project)
        val runManagerEx = RunManagerEx.getInstanceEx(project)
        val configType = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
        val factory = configType.configurationFactories.first()
        val suffix = if (mode == LaunchKind.ATTACH) " [Attach]" else ""
        val configName = "${proj.name}: $bin$suffix"

        val existing = runManager.findConfigurationByTypeAndName(configType.id, configName)
        val isNewConfig = existing == null
        val settings = existing ?: runManager.createConfiguration(configName, factory).also {
            runManager.addConfiguration(it)
        }

        val cfg = settings.configuration as ProbeRsRunConfiguration
        if (isNewConfig) {
            cfg.applyDetectedProject(proj, bin)
            cfg.haltAfterReset = false
            val shouldBuild = mode != LaunchKind.ATTACH
            val tasks = runManagerEx.getBeforeRunTasks(cfg).toMutableList()
            val cargoBuildTasks = tasks.filter { it.providerId == ProbeRsCargoBuildBeforeRunTaskProvider.ID }
            if (shouldBuild && cargoBuildTasks.isEmpty()) {
                BeforeRunTaskProvider.getProvider(project, ProbeRsCargoBuildBeforeRunTaskProvider.ID)
                    ?.createTask(cfg)
                    ?.let {
                        it.isEnabled = true
                        tasks.add(0, it)
                    }
            } else {
                cargoBuildTasks.forEach { it.isEnabled = shouldBuild }
            }
            runManagerEx.setBeforeRunTasks(cfg, tasks)
        } else {
            cfg.ensureLegacyBeforeRunTaskMigrated()
            if (cfg.chip.isBlank() && !proj.chip.isNullOrBlank()) {
                cfg.chip = proj.chip
            }
        }

        pinnedProbeSelector?.let { cfg.probeSelector = it }
            ?: if (isNewConfig) { cfg.probeSelector = activeProbeSelector().orEmpty() } else Unit
        cfg.sessionMode = if (mode == LaunchKind.ATTACH) DebugSessionMode.ATTACH else DebugSessionMode.LAUNCH

        runManager.selectedConfiguration = settings
        val executor = if (mode == LaunchKind.RUN) {
            DefaultRunExecutor.getRunExecutorInstance()
        } else {
            DefaultDebugExecutor.getDebugExecutorInstance()
        }
        ProgramRunnerUtil.executeConfiguration(settings, executor)
    }

    private fun runFlashDownloadInConsole(proj: EmbeddedCargoProject, bin: String) {
        val matchingCfg = toolConfigurationSnapshot(proj to bin, useSelected = false)
        val chip = matchingCfg?.chip?.takeIf { it.isNotBlank() } ?: proj.chip ?: run {
            Messages.showWarningDialog(project, "工程 ${proj.name} 未指定芯片型号 (--chip)，请先在运行配置中选择目标芯片。", "无法烧录")
            return
        }
        val capturedProbe = pinnedProbeSelector
            ?: matchingCfg?.probeSelector?.takeIf { it.isNotBlank() }
            ?: activeProbeSelector()
        val workDirStr = matchingCfg?.workingDirectory?.takeIf { it.isNotBlank() } ?: proj.projectDir
        val targetTriple = matchingCfg?.cargoTargetTriple?.takeIf { it.isNotBlank() } ?: proj.targetTriple.orEmpty()
        val releaseBuild = matchingCfg?.cargoReleaseBuild ?: false
        val cargoProfile = matchingCfg?.effectiveCargoProfileName().orEmpty()
        val extraArgs = matchingCfg?.cargoExtraArgs.orEmpty()
        val explicitProgramBinary = matchingCfg?.programBinary?.takeIf { it.isNotBlank() }
        val protocol = matchingCfg?.wireProtocol ?: WireProtocol.SWD
        val speedKhz = matchingCfg?.speedKhz ?: 4000
        val connectUnderReset = matchingCfg?.connectUnderReset ?: false
        val eraseMode = matchingCfg?.flashEraseMode ?: FlashEraseMode.SECTOR_ERASE
        val preverify = matchingCfg?.preverifyBeforeFlashing ?: false
        val verify = matchingCfg?.verifyAfterFlashing ?: true
        val allowEraseAll = matchingCfg?.allowEraseAll ?: false

        Thread({
            val toolCtx = resolveToolContext(matchingCfg, proj)
            val memInfo = ProbeRsHardwareOps.getChipMemoryInfo(
                chipName = chip,
                probeRsExecutable = toolCtx.probeRsExecutable,
                customEnv = toolCtx.env,
                passParentEnvs = toolCtx.passParentEnvs,
                baseDir = toolCtx.workDir
            )
            var builtExe: String? = null
            if (explicitProgramBinary == null) {
                val buildRes = ProbeRsCargoBuildRunner.runCargoBuild(
                    project,
                    ProbeRsCargoBuildRunner.CargoBuildRequest(
                        title = "Cargo Build (${proj.name}: $bin)",
                        workingDirectory = workDirStr,
                        cargoBinaryName = bin,
                        cargoTargetTriple = targetTriple,
                        cargoReleaseBuild = releaseBuild,
                        cargoExtraArgs = extraArgs,
                        effectiveEnv = toolCtx.env,
                        passParentEnvs = toolCtx.passParentEnvs,
                        executionEnvironment = null,
                        cargoProfile = cargoProfile,
                        flashCapacityBytes = memInfo?.totalFlashBytes?.takeIf { it > 0 },
                        ramCapacityBytes = memInfo?.totalRamBytes?.takeIf { it > 0 }
                    ),
                    memInfo?.mappedRamRegions.orEmpty()
                )
                if (!buildRes.success) return@Thread
                builtExe = buildRes.executablePath
            }

            val elfPath = explicitProgramBinary
                ?: builtExe
                ?: matchingCfg?.resolveEffectiveBinaryPath()
                ?: run {
                    val targetDir = proj.targetDirectory?.let { Paths.get(it) }
                        ?: runCatching { CargoEmbeddedDetector.resolveTargetDirectory(Paths.get(workDirStr)) }
                            .getOrElse { Paths.get(workDirStr, "target") }
                    val profile = when (cargoProfile) {
                        "", "dev", "test", "bench" -> if (releaseBuild) "release" else "debug"
                        else -> cargoProfile
                    }
                    if (targetTriple.isNotBlank()) {
                        targetDir.resolve(targetTriple).resolve(profile).resolve(bin).toString()
                    } else {
                        targetDir.resolve(profile).resolve(bin).toString()
                    }
                }

            val args = ProbeRsHardwareOps.buildFlashDownloadArgs(
                chip = chip,
                elfPath = elfPath,
                probeSelector = capturedProbe,
                protocol = protocol,
                speedKhz = speedKhz,
                connectUnderReset = connectUnderReset,
                eraseMode = eraseMode,
                preverify = preverify,
                verify = verify,
                allowEraseAll = allowEraseAll
            )
            runColoredCliInRunToolWindow("Flash: $bin ($chip)", args) { toolCtx }
        }, "probe-rs-flash-task").apply { isDaemon = true; start() }
    }

    private fun runHardwareReset() {
        val sel = resolveSelectedTarget() ?: fallbackDefaultTarget()
        val matchingCfg = toolConfigurationSnapshot(sel)
        val chip = matchingCfg?.chip?.takeIf { it.isNotBlank() } ?: sel?.first?.chip
        val capturedProbe = pinnedProbeSelector
            ?: matchingCfg?.probeSelector?.takeIf { it.isNotBlank() }
            ?: activeProbeSelector()
        Thread({
            val toolCtx = resolveToolContext(matchingCfg, sel?.first)
            val cmdArgs = buildList {
                add(toolCtx.probeRsExecutable); add("reset")
                if (!chip.isNullOrBlank()) { add("--chip"); add(chip) }
                if (!capturedProbe.isNullOrBlank()) { add("--probe"); add(capturedProbe) }
            }
            val res = ProbeRsCliService.runCommand(
                cmdArgs,
                workingDir = toolCtx.workDir,
                env = toolCtx.env,
                timeoutSeconds = 15,
                passParentEnvs = toolCtx.passParentEnvs
            )
            ApplicationManager.getApplication().invokeLater {
                if (res.isSuccess) {
                    notifyBalloon("MCU 硬件复位完成 (${chip ?: "auto"})", NotificationType.INFORMATION)
                } else {
                    notifyBalloon("复位失败: ${DefmtLogParser.stripAnsi(res.combinedOutput)}", NotificationType.WARNING)
                }
            }
        }, "probe-rs-reset-task").apply { isDaemon = true; start() }
    }

    private fun runMcuConnectionSniffer() {
        val sel = resolveSelectedTarget() ?: fallbackDefaultTarget()
        val matchingCfg = toolConfigurationSnapshot(sel)
        val chip = matchingCfg?.chip?.takeIf { it.isNotBlank() } ?: sel?.first?.chip.orEmpty()
        val capturedProbe = pinnedProbeSelector
            ?: matchingCfg?.probeSelector?.takeIf { it.isNotBlank() }
            ?: activeProbeSelector().orEmpty()
        val protocol = matchingCfg?.wireProtocol ?: WireProtocol.SWD
        val speedKhz = matchingCfg?.speedKhz ?: 4000
        val underReset = matchingCfg?.connectUnderReset ?: false
        val toolCtx = resolveToolContext(matchingCfg, sel?.first)
        ProbeRsHardwareDialogs.runMcuConnectionSnifferModal(
            project = project,
            chipName = chip,
            probeSelector = capturedProbe,
            protocol = protocol,
            speedKhz = speedKhz,
            connectUnderReset = underReset,
            probeRsExecutable = toolCtx.probeRsExecutable,
            customEnv = toolCtx.env,
            passParentEnvs = toolCtx.passParentEnvs,
            workDir = toolCtx.workDir
        )
    }

    private fun openFlashEraseAndDumpDialog() {
        val sel = resolveSelectedTarget() ?: fallbackDefaultTarget()
        val matchingCfg = toolConfigurationSnapshot(sel)
        val chip = matchingCfg?.chip?.takeIf { it.isNotBlank() } ?: sel?.first?.chip.orEmpty()
        val capturedProbe = pinnedProbeSelector
            ?: matchingCfg?.probeSelector?.takeIf { it.isNotBlank() }
            ?: activeProbeSelector()
        val protocol = matchingCfg?.wireProtocol ?: WireProtocol.SWD
        val speedKhz = matchingCfg?.speedKhz ?: 4000
        val underReset = matchingCfg?.connectUnderReset ?: false
        val toolCtx = resolveToolContext(matchingCfg, sel?.first)
        val dialog = ProbeRsEraseAndDumpDialog(
            project = project,
            initialChip = chip,
            probeSelector = capturedProbe,
            protocol = protocol,
            speedKhz = speedKhz,
            initialConnectUnderReset = underReset,
            probeRsExecutable = toolCtx.probeRsExecutable,
            customEnv = toolCtx.env,
            passParentEnvs = toolCtx.passParentEnvs,
            workDir = toolCtx.workDir
        )
        if (!dialog.showAndGet()) return
        when (val action = dialog.selectedActionResult ?: return) {
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Erase -> {
                runColoredCliInRunToolWindow(
                    tabTitle = action.plan.title,
                    args = action.plan.commandArgs,
                    tempCleanupFile = action.plan.tempPayloadFile
                ) { toolCtx }
            }
            is ProbeRsEraseAndDumpDialog.DialogActionResult.Readback -> {
                runColoredCliInRunToolWindow(
                    tabTitle = action.title,
                    args = action.commandArgs
                ) { toolCtx }
            }
        }
    }

    private fun showFirmwareSizeReport(proj: EmbeddedCargoProject, bin: String) {
        val matchingCfg = toolConfigurationSnapshot(proj to bin, useSelected = false)
        val chip = matchingCfg?.chip?.takeIf { it.isNotBlank() } ?: proj.chip.orEmpty()
        val elfPath = matchingCfg?.resolveEffectiveBinaryPath()?.takeIf { it.isNotBlank() }
            ?: proj.defaultElfPath.orEmpty()
        val elfFile = elfPath.takeIf { it.isNotBlank() }?.let(::File)
        if (elfFile == null || !elfFile.isFile) {
            Messages.showInfoMessage(
                project,
                "尚未找到目标 '$bin' 的已编译固件 ELF 文件：\n${elfPath.ifBlank { "(未生成)" }}\n\n请先点击右上角构建图标或运行一次构建。",
                "固件体积分析"
            )
            return
        }
        Thread({
            val toolCtx = resolveToolContext(matchingCfg, proj)
            val memInfo = if (chip.isNotBlank()) {
                ProbeRsHardwareOps.getChipMemoryInfo(chip, toolCtx.probeRsExecutable, toolCtx.env, toolCtx.passParentEnvs, toolCtx.workDir)
            } else null
            val summary = ElfSizeAnalyzer.analyze(elfFile, memInfo?.mappedRamRegions.orEmpty())
            ApplicationManager.getApplication().invokeLater {
                if (summary == null) {
                    Messages.showWarningDialog(project, "无法解析 ELF 段表: ${elfFile.absolutePath}", "固件体积分析")
                } else {
                    val formatted = summary.formatSummary(
                        flashCapacityBytes = memInfo?.totalFlashBytes?.takeIf { it > 0 },
                        ramCapacityBytes = memInfo?.totalRamBytes?.takeIf { it > 0 }
                    )
                    Messages.showInfoMessage(
                        project,
                        "目标固件: $bin ${if (chip.isNotBlank()) "($chip)" else ""}\n" +
                            "ELF 文件: ${elfFile.absolutePath}\n\n" +
                            formatted,
                        "固件 Flash / RAM 体积分析"
                    )
                }
            }
        }, "chipprobe-elf-size-report").apply { isDaemon = true; start() }
    }

    private fun runProbeInfoInConsole() {
        val sel = resolveSelectedTarget() ?: fallbackDefaultTarget()
        val matchingCfg = toolConfigurationSnapshot(sel)
        val capturedProbe = pinnedProbeSelector
            ?: matchingCfg?.probeSelector?.takeIf { it.isNotBlank() }
            ?: activeProbeSelector()
        val args = buildList {
            add("info"); add("--verbose"); add("--protocol"); add("swd")
            capturedProbe?.takeIf { it.isNotBlank() }?.let { add("--probe"); add(it) }
        }
        runColoredCliInRunToolWindow("probe-rs SWD Info", args) { resolveToolContext(matchingCfg, sel?.first) }
    }

    private fun runColoredCliInRunToolWindow(
        tabTitle: String,
        args: List<String>,
        tempCleanupFile: File? = null,
        context: () -> ToolEnvironmentContext
    ) {
        Thread({
            try {
                val toolCtx = context()
                val workDir = toolCtx.workDir
                val cmd = GeneralCommandLine(listOf(toolCtx.probeRsExecutable) + args)
                    .withCharset(StandardCharsets.UTF_8)
                    .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
                cmd.environment.putAll(toolCtx.env)
                cmd.withEnvironment("CLICOLOR_FORCE", "1")
                if (workDir != null && workDir.isDirectory) {
                    cmd.withWorkDirectory(workDir)
                }
                val handler = KillableColoredProcessHandler(cmd)
                if (tempCleanupFile != null) {
                    handler.addProcessListener(object : ProcessListener {
                        override fun processTerminated(event: ProcessEvent) {
                            runCatching { tempCleanupFile.delete() }
                        }
                    })
                }
                ProcessTerminatedListener.attach(handler)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) {
                        handler.destroyProcess()
                        tempCleanupFile?.delete()
                        return@invokeLater
                    }
                    RunContentExecutor(project, handler)
                        .withTitle(tabTitle)
                        .withActivateToolWindow(true)
                        .run()
                }
            } catch (t: Throwable) {
                tempCleanupFile?.delete()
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
