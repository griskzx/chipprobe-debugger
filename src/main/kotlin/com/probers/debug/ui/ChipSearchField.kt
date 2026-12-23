package com.probers.debug.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.fields.ExtendableTextComponent
import com.intellij.ui.components.fields.ExtendableTextField
import com.intellij.util.ui.JBUI
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.ProbeChipTarget
import java.awt.Dimension
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

/** The list never owns the editor's selection, even when a catalog arrives mid-keystroke. */
internal class ChipSearchField(private val reload: () -> Unit = {}) : ExtendableTextField() {
    private var popup: JBPopup? = null
    private var catalog = emptyList<ProbeChipTarget>()
    private var customTargets = emptyList<ProbeChipTarget>()
    private var loading = true
    private var updating = false
    private var browseAll = false
    private val results = JBList<ProbeChipTarget>().apply {
        isFocusable = false
        fixedCellHeight = JBUI.scale(25)
        cellRenderer = object : ColoredListCellRenderer<ProbeChipTarget>() {
            override fun customizeCellRenderer(list: JList<out ProbeChipTarget>, value: ProbeChipTarget?,
                                               index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value == null) return
                icon = ProbeIcons.Mcu
                append(value.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append("   ${value.series}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val row = locationToIndex(e.point)
                if (SwingUtilities.isLeftMouseButton(e) && row >= 0 && getCellBounds(row, row).contains(e.point)) {
                    choose(model.getElementAt(row))
                }
            }
        })
    }

    init {
        emptyText.text = message("cmd.chip.placeholder")
        addExtension(ExtendableTextComponent.Extension.create(AllIcons.General.ChevronDown, message("cmd.chip.search.tip")) {
            requestFocusInWindow()
            SwingUtilities.invokeLater { if (isShowing && hasFocus()) browse() }
        })
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (updating) return
                browseAll = false
                if (hasFocus()) showResults()
            }
        })
        addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) = dismiss()
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val open = popup?.isVisible == true
                when (e.keyCode) {
                    KeyEvent.VK_DOWN, KeyEvent.VK_UP -> {
                        if (!open) browse()
                        else if (results.model.size > 0) {
                            val step = if (e.keyCode == KeyEvent.VK_DOWN) 1 else -1
                            results.selectedIndex = (results.selectedIndex + step).coerceIn(0, results.model.size - 1)
                            results.ensureIndexIsVisible(results.selectedIndex)
                        }
                    }
                    KeyEvent.VK_ENTER -> if (open) choose(results.selectedValue ?: return) else return
                    KeyEvent.VK_ESCAPE -> if (open) dismiss() else return
                    else -> return
                }
                e.consume()
            }
        })
    }

    fun setCatalog(chips: List<ProbeChipTarget>) {
        loading = false
        catalog = chips
        if (popup?.isVisible == true) showResults()
    }

    /**
     * Prepends variants parsed from an active custom target YAML ahead of the built-in catalog so
     * custom chip names are immediately searchable and selectable from the normal Target Chip box.
     */
    fun setCustomTargets(chips: List<ProbeChipTarget>) {
        customTargets = chips
        if (chips.isNotEmpty()) loading = false
        if (popup?.isVisible == true) showResults()
    }

    private fun combinedCatalog(): List<ProbeChipTarget> {
        if (customTargets.isEmpty()) return catalog
        if (catalog.isEmpty()) return customTargets
        val customNames = customTargets.mapTo(HashSet()) { it.name.lowercase() }
        return customTargets + catalog.filterNot { it.name.lowercase() in customNames }
    }

    internal fun matches(): List<ProbeChipTarget> {
        val all = combinedCatalog()
        return if (browseAll) all else ProbeRsCliService.searchChipTargets(text, all, limit = 0)
    }

    private fun browse() {
        val all = combinedCatalog()
        browseAll = text.isBlank() || ProbeRsCliService.canonicalChip(text, all) != null || matches().isEmpty()
        if (all.isEmpty()) {
            loading = true
            reload()
        }
        showResults()
    }

    private fun showResults() {
        if (!isShowing || !hasFocus()) return
        val all = combinedCatalog()
        val chips = matches()
        results.emptyText.text = message(when {
            loading -> "chip.loading"
            all.isEmpty() -> "cmd.chip.unavailable"
            else -> "cmd.chip.no.matches"
        })
        results.fixedCellWidth = width.coerceAtLeast(JBUI.scale(320)) - JBUI.scale(24)
        results.setListData(chips.toTypedArray())
        if (chips.isNotEmpty()) {
            results.selectedIndex = chips.indexOfFirst { it.name.equals(text, true) }.coerceAtLeast(0)
        }
        if (popup?.isVisible != true) {
            val scroll = JBScrollPane(results).apply {
                preferredSize = Dimension(this@ChipSearchField.width.coerceAtLeast(JBUI.scale(320)), results.fixedCellHeight * 9)
            }
            popup = JBPopupFactory.getInstance().createComponentPopupBuilder(scroll, null)
                .setFocusable(false).setRequestFocus(false).createPopup()
            popup?.showUnderneathOf(this)
        }
        if (chips.isNotEmpty()) results.ensureIndexIsVisible(results.selectedIndex)
    }

    internal fun choose(chip: ProbeChipTarget) {
        setChip(chip.name)
        caretPosition = text.length
    }

    fun setChip(value: String) {
        dismiss()
        if (text == value) return
        updating = true
        try {
            text = value
        } finally {
            updating = false
        }
    }

    fun dismiss() {
        popup?.cancel()
        popup = null
        browseAll = false
    }
}
