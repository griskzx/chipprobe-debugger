package com.probers.debug.env

import com.probers.debug.i18n.ChipProbeBundle.message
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
import com.probers.debug.project.ChipProbeProjectActivation
import com.probers.debug.ui.ChipProbeSettingsConfigurable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        val active = withContext(Dispatchers.IO) { ChipProbeProjectActivation.isActiveInBackground(project) }
        if (!active) return
        val sessions = project.getService(ChipProbeTerminalSessions::class.java)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.contentManagerIfCreated?.let(sessions::observe)
        }
    }
}

class ChipProbeTerminalWindowListener : ToolWindowManagerListener {
    override fun toolWindowShown(toolWindow: ToolWindow) {
        if (toolWindow.id == "Terminal" && ChipProbeProjectActivation.isActiveFast(toolWindow.project)) {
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
        if (!ChipProbeProjectActivation.isActiveFast(project)) return
        if (!seen.add(session)) return
        val previousKeys = service.managedKeysForTarget("terminal")
        service.refresh { guide ->
            if (!project.isDisposed && !noticeShown && service.showTerminalGuideNotice) {
                val message = terminalGuideMessage(previousKeys, service.managedKeysForTarget("terminal")) ?: return@refresh
                noticeShown = true
                showGuideNotification(guide, message)
            }
        }
    }

    override fun dispose() {
        contentManager?.removeContentManagerListener(listener)
        contentManager = null
    }

    private fun showGuideNotification(guide: File, message: String) {
        NotificationGroupManager.getInstance().getNotificationGroup("probe-rs.notifications")
            .createNotification(
                message("terminal.title"),
                message,
                NotificationType.INFORMATION
            )
            .addAction(NotificationAction.createSimpleExpiring(message("terminal.new")) {
                if (!project.isDisposed) {
                    val manager = TerminalToolWindowManager.getInstance(project)
                    manager.createNewSession(manager.terminalRunner)
                }
            })
            .addAction(NotificationAction.createSimpleExpiring(message("terminal.view.guide")) {
                if (!project.isDisposed) {
                    val file = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(guide)
                    if (file != null) OpenFileDescriptor(project, file).navigate(true)
                }
            })
            .addAction(NotificationAction.createSimpleExpiring(message("terminal.configure")) {
                if (!project.isDisposed) {
                    ChipProbeSettingsConfigurable.openSettingsDialog(project)
                }
            })
            .notify(project)
    }
}

internal fun terminalGuideMessage(previousKeys: Collection<String>, currentKeys: Collection<String>): String? = when {
    currentKeys.isNotEmpty() -> message("terminal.synced", currentKeys.size)
    previousKeys.isNotEmpty() -> message("terminal.removed", previousKeys.size)
    else -> null
}
