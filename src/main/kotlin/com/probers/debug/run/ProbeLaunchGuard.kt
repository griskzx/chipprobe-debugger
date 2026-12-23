package com.probers.debug.run

import com.intellij.execution.ExecutionException
import com.intellij.openapi.project.Project
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.cli.ProbeScanResult
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.ProbeInfo
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.project.ElfChipCompatibilityChecker
import java.awt.BorderLayout
import java.io.File
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal object ProbeLaunchGuard {
    /** Called before spawning probe-rs, from a background launch task. */
    fun select(project: Project, settings: ProbeRsLaunchSettings): ProbeRsLaunchSettings? {
        val service = ChipProbeProjectProbeService.get(project)
        val preset = service.effective(settings.probeSelector)
        if (preset.isNotBlank()) return settings.copy(probeSelector = preset)
        val scan = ThrowableComputable<ProbeScanResult, RuntimeException> {
            ProbeRsCliService.scanProbes(settings.probeRsExecutable, settings.envVars,
                settings.passParentEnvs, workingDir = directory(settings))
        }
        val result = if (SwingUtilities.isEventDispatchThread()) ProgressManager.getInstance()
            .runProcessWithProgressSynchronously(scan, message("tier1.probe.select"), true, project)
        else scan.compute()
        if (result.errorMessage != null) throw ExecutionException(message("tier1.probe.scan", result.errorMessage))
        val options = result.probes.distinctBy { it.probeSelector }
        val selector = choose(options) {
            var selected: String? = null
            val ask = Runnable {
                if (!project.isDisposed) {
                    val dialog = ProbeSelectionDialog(project, options)
                    if (dialog.showAndGet()) {
                        selected = dialog.selector
                        if (dialog.makeDefault.isSelected) service.select(dialog.selector)
                    }
                }
            }
            if (SwingUtilities.isEventDispatchThread()) ask.run() else SwingUtilities.invokeAndWait(ask)
            selected
        }
        return selector?.let { settings.copy(probeSelector = it) }
    }

    internal fun choose(probes: List<ProbeInfo>, prompt: () -> String?): String? = when (probes.size) {
        0 -> throw ExecutionException(message("tier1.probe.none"))
        1 -> probes.single().probeSelector
        else -> prompt()
    }

    fun validateFirmware(settings: ProbeRsLaunchSettings) {
        val elf = File(settings.programBinary)
        val baseDir = directory(settings)
        val customYaml = ProbeRsHardwareOps.resolveCustomYamlFile(
            chipDescriptionPath = settings.chipDescriptionPath,
            customEnv = settings.envVars,
            baseDir = baseDir
        )
        val chip = ProbeRsHardwareOps.getChipMemoryInfo(
            chipName = settings.chip,
            probeRsExecutable = settings.probeRsExecutable,
            customEnv = settings.envVars,
            passParentEnvs = settings.passParentEnvs,
            baseDir = baseDir,
            chipDescriptionPath = settings.chipDescriptionPath
        )
        if (chip == null) {
            // When a valid custom target YAML file is supplied but does not expose a standard
            // variant/memory map (or uses non-standard formatting), defer validation to probe-rs
            // instead of blocking launch on `probe-rs chip info` (which only checks built-in chips).
            if (customYaml != null) return
            throw ExecutionException(message("tier1.chip.info", settings.chip))
        }
        ElfChipCompatibilityChecker.problem(elf, chip, settings.coreIndex)?.let { throw ExecutionException(it) }
    }

    private fun directory(settings: ProbeRsLaunchSettings) =
        settings.workingDirectory.takeIf(String::isNotBlank)?.let(::File)
}

private class ProbeSelectionDialog(project: Project, probes: List<ProbeInfo>) : DialogWrapper(project) {
    private val probesBox = ComboBox(probes.toTypedArray()).apply {
        renderer = object : ColoredListCellRenderer<ProbeInfo>() {
            override fun customizeCellRenderer(list: JList<out ProbeInfo>, value: ProbeInfo?, index: Int,
                                               selected: Boolean, hasFocus: Boolean) {
                if (value != null) appendProbe(value)
            }
        }
    }
    val makeDefault = JBCheckBox(message("tier1.probe.remember"), true)
    val selector: String get() = (probesBox.selectedItem as ProbeInfo).probeSelector

    init {
        title = message("tier1.probe.select")
        init()
    }

    override fun createCenterPanel() = JPanel(BorderLayout(0, 8)).apply {
        add(probesBox, BorderLayout.CENTER)
        add(makeDefault, BorderLayout.SOUTH)
    }
}

internal fun ColoredListCellRenderer<*>.appendProbe(probe: ProbeInfo) {
    append(probe.identifier, SimpleTextAttributes.REGULAR_ATTRIBUTES)
    append("  [${probe.probeSelector}]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
}
