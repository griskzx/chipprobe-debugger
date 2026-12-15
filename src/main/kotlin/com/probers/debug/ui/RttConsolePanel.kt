package com.probers.debug.ui

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.probers.debug.console.TerminalTextFilter
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.model.DefmtLogLevel
import com.probers.debug.model.ParsedLogLine
import com.probers.debug.project.DefmtLogParser
import java.awt.BorderLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class RttConsolePanel(
    private val project: Project,
    private val dapClient: ProbeRsDapClient,
    private val workingDirectory: String = ""
) : JPanel(BorderLayout()) {

    private val tabbedPane = JBTabbedPane().apply {
        tabComponentInsets = JBUI.emptyInsets()
    }
    private val channelViews = ConcurrentHashMap<Int, SingleRttChannelView>()

    init {
        border = JBUI.Borders.empty()
        add(tabbedPane, BorderLayout.CENTER)
        ensureChannelTab(0, "defmt", "Defmt")
    }

    fun ensureChannelTab(channelNumber: Int, channelName: String, dataFormat: String) {
        ApplicationManager.getApplication().invokeLater {
            val existing = channelViews[channelNumber]
            if (existing != null) {
                val idx = tabbedPane.indexOfComponent(existing)
                if (idx >= 0) {
                    tabbedPane.setTitleAt(idx, message("rtt.named.channel", channelNumber, channelName))
                }
                return@invokeLater
            }
            val view = SingleRttChannelView(project, dapClient, channelNumber, workingDirectory)
            channelViews[channelNumber] = view
            tabbedPane.addTab(message("rtt.named.channel", channelNumber, channelName), view)
        }
    }

    fun appendChannelData(channelNumber: Int, textChunk: String) {
        ApplicationManager.getApplication().invokeLater {
            val view = channelViews.computeIfAbsent(channelNumber) { ch ->
                val created = SingleRttChannelView(project, dapClient, ch, workingDirectory)
                tabbedPane.addTab(message("rtt.channel", ch), created)
                created
            }
            view.appendChunk(textChunk)
        }
    }
}

private class SingleRttChannelView(
    private val project: Project,
    private val dapClient: ProbeRsDapClient,
    private val channelNumber: Int,
    private val workingDirectory: String
) : SimpleToolWindowPanel(false, true) {

    private val allEntries = ArrayList<ParsedLogLine>(1024)
    private val filteredModel = DefaultListModel<ParsedLogLine>()
    private val logList = JBList(filteredModel)
    private val terminalFilter = TerminalTextFilter()
    private var trailingPartialLine: String = ""
    private var lastNonLocationLevel: DefmtLogLevel = DefmtLogLevel.INFO
    private var autoScroll: Boolean = true

    private val levelFilterCombo = ComboBox(
        arrayOf(message("rtt.level.all"), "DEBUG+", "INFO+", "WARN+", message("rtt.level.errors"))
    )
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = message("rtt.search")
    }
    private val inputField = JBTextField().apply {
        emptyText.text = message("rtt.send", channelNumber)
    }
    private val navigationStatus = JBLabel().apply { isVisible = false }
    private var navigationRequest = 0L

    init {
        // Left vertical JetBrains ActionToolbar (just like IntelliJ Run/Debug Console!)
        val leftActions = DefaultActionGroup().apply {
            add(object : ToggleAction(message("rtt.scroll"), message("rtt.scroll.hint"), AllIcons.RunConfigurations.Scroll_down) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = autoScroll
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    autoScroll = state
                }
            })
            add(object : DumbAwareAction(message("rtt.clear"), message("rtt.clear.hint"), AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) {
                    allEntries.clear()
                    trailingPartialLine = ""
                    filteredModel.clear()
                }
            })
        }
        val actionToolbar = ActionManager.getInstance().createActionToolbar("ProbeRsRttToolbar", leftActions, false)
        actionToolbar.targetComponent = logList
        setToolbar(actionToolbar.component)

        val filterHeader = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(3, 8)
            )
            val left = JPanel(GridBagLayout()).apply {
                border = JBUI.Borders.empty()
                add(JBLabel(message("rtt.level")), GridBagConstraints().apply {
                    gridx = 0; gridy = 0; anchor = GridBagConstraints.WEST
                })
                add(levelFilterCombo, GridBagConstraints().apply {
                    gridx = 1; gridy = 0; anchor = GridBagConstraints.WEST; insets = JBUI.insetsLeft(6)
                })
            }
            add(left, BorderLayout.WEST)
            add(searchField, BorderLayout.CENTER)
        }

        logList.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        logList.emptyText.text = message("rtt.waiting")
        logList.cellRenderer = object : ColoredListCellRenderer<ParsedLogLine>() {
            override fun customizeCellRenderer(
                list: JList<out ParsedLogLine>,
                value: ParsedLogLine?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                if (value == null) return
                value.timestamp?.let {
                    append("$it ", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
                if (value.level != DefmtLogLevel.UNKNOWN) {
                    append("[${value.level.name.padEnd(5)}] ", levelAttributes(value.level))
                }
                val isLocationOnly = value.message.trimStart().startsWith("└─")
                if (isLocationOnly && value.sourceFile != null && value.sourceLine != null) {
                    append("  └─ ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    value.modulePath?.let { append("$it @ ", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
                    append("${value.sourceFile}:${value.sourceLine}", SimpleTextAttributes.LINK_ATTRIBUTES)
                } else {
                    append(value.message, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (value.sourceFile != null && value.sourceLine != null) {
                        append("  (", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        append("${value.sourceFile}:${value.sourceLine}", SimpleTextAttributes.LINK_ATTRIBUTES)
                        append(")", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            }
        }

        logList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val idx = logList.locationToIndex(e.point)
                if (idx < 0 || idx >= filteredModel.size()) return
                if (logList.getCellBounds(idx, idx)?.contains(e.point) != true) return
                val entry = filteredModel.getElementAt(idx)
                if (entry.sourceFile != null && entry.sourceLine != null) {
                    navigateToSource(entry.sourceFile, entry.sourceLine)
                }
            }
        })

        val bottomInputBar = JPanel(BorderLayout(6, 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(3, 6)
            )
            add(JBLabel(AllIcons.Debugger.Console), BorderLayout.WEST)
            add(inputField, BorderLayout.CENTER)
            add(navigationStatus, BorderLayout.SOUTH)
        }
        inputField.addActionListener { sendDownInput() }

        levelFilterCombo.addActionListener { rebuildFilteredList() }
        searchField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = rebuildFilteredList()
            override fun removeUpdate(e: DocumentEvent?) = rebuildFilteredList()
            override fun changedUpdate(e: DocumentEvent?) = rebuildFilteredList()
        })

        val centerWrapper = JPanel(BorderLayout()).apply {
            add(filterHeader, BorderLayout.NORTH)
            add(JBScrollPane(logList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            add(bottomInputBar, BorderLayout.SOUTH)
        }
        setContent(centerWrapper)
    }

    fun appendChunk(chunk: String) {
        if (chunk.isEmpty()) return
        val combined = trailingPartialLine + terminalFilter.accept(chunk)
        val parts = combined.split('\n')
        trailingPartialLine = parts.last()
        val completeLines = parts.dropLast(1)
        if (completeLines.isEmpty()) return

        for (line in completeLines) {
            val rawLine = line.trimEnd('\r').substringAfterLast('\r')
            var parsed = DefmtLogParser.parseLine(rawLine)
            if (parsed.level != DefmtLogLevel.UNKNOWN) {
                lastNonLocationLevel = parsed.level
            } else if (parsed.sourceFile != null) {
                parsed = parsed.copy(level = lastNonLocationLevel)
            }
            if (allEntries.size >= 10_000) {
                allEntries.removeAt(0)
            }
            allEntries.add(parsed)
            if (matchesFilter(parsed)) {
                if (filteredModel.size() >= 10_000) {
                    filteredModel.remove(0)
                }
                filteredModel.addElement(parsed)
            }
        }
        if (autoScroll && filteredModel.size() > 0) {
            logList.ensureIndexIsVisible(filteredModel.size() - 1)
        }
    }

    private fun rebuildFilteredList() {
        filteredModel.clear()
        for (entry in allEntries) {
            if (matchesFilter(entry)) {
                filteredModel.addElement(entry)
            }
        }
        if (autoScroll && filteredModel.size() > 0) {
            logList.ensureIndexIsVisible(filteredModel.size() - 1)
        }
    }

    private fun matchesFilter(entry: ParsedLogLine): Boolean {
        val minRank = when (levelFilterCombo.selectedIndex) {
            1 -> 1
            2 -> 2
            3 -> 3
            4 -> 4
            else -> 0
        }
        val entryRank = when (entry.level) {
            DefmtLogLevel.TRACE, DefmtLogLevel.UNKNOWN -> 0
            DefmtLogLevel.DEBUG -> 1
            DefmtLogLevel.INFO -> 2
            DefmtLogLevel.WARN -> 3
            DefmtLogLevel.ERROR -> 4
        }
        if (minRank > 0 && entryRank < minRank) return false
        val needle = searchField.text.trim()
        if (needle.isNotEmpty() && !entry.rawText.contains(needle, ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun sendDownInput() {
        val text = inputField.text.trimEnd('\r', '\n')
        if (text.isEmpty()) return
        dapClient.sendRttDownData(channelNumber, text).whenComplete { _, err ->
            ApplicationManager.getApplication().invokeLater {
                if (err == null) {
                    inputField.text = ""
                }
            }
        }
    }

    private fun navigateToSource(rawSourceFile: String, oneBasedLine: Int) {
        val request = ++navigationRequest
        navigationStatus.isVisible = false
        val base = project.basePath?.let(::File)
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val file = resolveRttSource(rawSourceFile, workingDirectory, base)
            val virtualFile = file?.let { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) }
            app.invokeLater {
                if (project.isDisposed || request != navigationRequest) return@invokeLater
                val doc = virtualFile?.let { FileDocumentManager.getInstance().getDocument(it) }
                if (virtualFile != null && doc != null && oneBasedLine in 1..doc.lineCount) {
                    OpenFileDescriptor(project, virtualFile, oneBasedLine - 1, 0).navigate(true)
                } else {
                    navigationStatus.text = message("rtt.source.missing", rawSourceFile, oneBasedLine)
                    navigationStatus.isVisible = true
                }
            }
        }
    }

    private fun levelAttributes(level: DefmtLogLevel): SimpleTextAttributes = when (level) {
        DefmtLogLevel.ERROR -> SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor.RED)
        DefmtLogLevel.WARN -> SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xD97706, 0xFBBF24))
        DefmtLogLevel.INFO -> SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x16A34A, 0x4ADE80))
        DefmtLogLevel.DEBUG -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(0x2563EB, 0x60A5FA))
        DefmtLogLevel.TRACE, DefmtLogLevel.UNKNOWN -> SimpleTextAttributes.GRAYED_ATTRIBUTES
    }
}

internal fun resolveRttSource(raw: String, workingDirectory: String, projectRoot: File?): File? {
    val path = raw.replace('\\', '/').let {
        when {
            it.startsWith("//?/UNC/", true) -> "//" + it.substring(8)
            else -> it.removePrefix("//?/")
        }
    }
    val source = File(path)
    if (source.isAbsolute) return source.takeIf { it.isFile }
    val roots = listOfNotNull(workingDirectory.takeIf { it.isNotBlank() }?.let(::File), projectRoot).distinct()
    roots.firstNotNullOfOrNull { File(it, path).takeIf(File::isFile) }?.let { return it }
    // Cargo workspace launches can report member-relative paths. Avoid opening an unrelated crate.
    return projectRoot?.listFiles()?.asSequence()?.filter(File::isDirectory)
        ?.map { File(it, path) }?.filter(File::isFile)?.take(2)?.singleOrNull()
}
