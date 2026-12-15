package com.probers.debug.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.run.CargoImportTarget
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

internal class CargoTargetImportDialog(project: Project, targets: List<CargoImportTarget>) : DialogWrapper(project) {
    private val choices = targets.associateWith { target ->
        JBCheckBox("${target.pkg.name}  /  ${target.bin}" + target.pkg.chip?.let { "  [$it]" }.orEmpty(), true).apply {
            toolTipText = target.pkg.manifestPath
            addItemListener { isOKActionEnabled = selection.isNotEmpty() }
        }
    }
    val selection: List<CargoImportTarget> get() = choices.filterValues { it.isSelected }.keys.toList()

    init {
        title = message("explorer.import.title")
        setOKButtonText(message("explorer.import.ok"))
        setCancelButtonText(message("hw.cancel"))
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        val list = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6)
            choices.values.forEach(::add)
        }
        add(JBScrollPane(list).apply {
            preferredSize = Dimension(JBUI.scale(440), JBUI.scale((choices.size * 26 + 20).coerceIn(100, 360)))
        }, BorderLayout.CENTER)
        add(JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.emptyTop(6)
            listOf("explorer.import.all" to true, "explorer.import.none" to false).forEachIndexed { index, (label, checked) ->
                add(JButton(message(label)).apply {
                    addActionListener { choices.values.forEach { it.isSelected = checked } }
                }, GridBagConstraints().apply {
                    gridx = index
                    gridy = 0
                    anchor = GridBagConstraints.WEST
                    insets = JBUI.insetsLeft(if (index == 0) 0 else 6)
                })
            }
            add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply {
                gridx = 2
                gridy = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
            })
        }, BorderLayout.SOUTH)
    }
}
