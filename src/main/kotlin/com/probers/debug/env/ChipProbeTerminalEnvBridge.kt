package com.probers.debug.env

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.probers.debug.ui.ChipProbeSettingsConfigurable
import org.jetbrains.plugins.terminal.TerminalProjectOptionsProvider
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

class ChipProbeTerminalEnvBridge : ChipProbeEnvSyncTarget {
    override val targetId = "terminal"

    override fun sync(project: Project, merge: (Map<String, String>) -> Map<String, String>) {
        val options = TerminalProjectOptionsProvider.getInstance(project)
        val data = options.getEnvData()
        val merged = merge(data.envs)
        if (merged != data.envs) options.setEnvData(data.with(merged))
    }
}

class ChipProbeTerminalStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val sessions = project.getService(ChipProbeTerminalSessions::class.java)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.contentManagerIfCreated?.let(sessions::observe)
        }
    }
}

class ChipProbeTerminalWindowListener : ToolWindowManagerListener {
    override fun toolWindowShown(toolWindow: ToolWindow) {
        if (toolWindow.id == "Terminal") {
            toolWindow.project.getService(ChipProbeTerminalSessions::class.java).observe(toolWindow.contentManager)
        }
    }
}

@Service(Service.Level.PROJECT)
internal class ChipProbeTerminalSessions(private val project: Project) : Disposable {
    private val service = project.getService(ChipProbeProjectEnvService::class.java)
    private val seen = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))
    private var noticeShown = false
    private var contentManager: ContentManager? = null
    private val listener = object : ContentManagerListener {
        override fun contentAdded(event: ContentManagerEvent) = onTab(event.content)
    }

    init {
        TerminalToolWindowManager.getInstance(project).addNewTerminalSetupHandler(::onSession, this)
    }

    fun observe(manager: ContentManager) {
        if (contentManager === manager) return
        contentManager?.removeContentManagerListener(listener)
        contentManager = manager
        manager.addContentManagerListener(listener)
        manager.contents.forEach(::onTab)
    }

    private fun onTab(content: Content) {
        // Reworked terminals expose a tab, while classic tabs also fire the widget setup handler.
        onSession(TerminalToolWindowManager.findWidgetByContent(content) ?: content)
    }

    private fun onSession(session: Any) {
        if (!seen.add(session)) return
        service.refresh { guide ->
            if (!project.isDisposed && !noticeShown && service.showTerminalGuideNotice) {
                noticeShown = true
                showGuideNotification(guide)
            }
        }
    }

    override fun dispose() {
        contentManager?.removeContentManagerListener(listener)
        contentManager = null
    }

    private fun showGuideNotification(guide: File) {
        val keys = service.managedKeysForTarget("terminal")
        val shellName = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val example = keys.firstOrNull { it == "BUS_TAP_HOST" }
            ?: keys.firstOrNull { !it.equals("PATH", ignoreCase = true) && shellName.matches(it) }
        val message = if (keys.isEmpty()) {
            "当前已同步 0 项环境变量。可在工程 .env 文件或 ChipProbe 设置中添加变量。"
        } else {
            val verify = if (example == null) "可用 env 查看。" else "可用 echo \$$example 验证。"
            "已为新终端同步 ${keys.size} 项环境变量。$verify 已打开的终端请新建标签页，或在工程根目录执行 . ./.idea/chipprobe/chipprobe-env.sh。"
        }
        NotificationGroupManager.getInstance().getNotificationGroup("probe-rs.notifications")
            .createNotification(
                "ChipProbe 终端环境",
                message,
                NotificationType.INFORMATION
            )
            .addAction(NotificationAction.createSimpleExpiring("新建终端标签页") {
                if (!project.isDisposed) {
                    val manager = TerminalToolWindowManager.getInstance(project)
                    manager.createNewSession(manager.terminalRunner)
                }
            })
            .addAction(NotificationAction.createSimpleExpiring("查看终端环境说明") {
                if (!project.isDisposed) {
                    val file = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(guide)
                    if (file != null) OpenFileDescriptor(project, file).navigate(true)
                }
            })
            .addAction(NotificationAction.createSimpleExpiring("配置环境变量") {
                if (!project.isDisposed) {
                    ChipProbeSettingsConfigurable.openSettingsDialog(project)
                }
            })
            .notify(project)
    }
}
