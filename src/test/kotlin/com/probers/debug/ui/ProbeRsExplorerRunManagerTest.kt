package com.probers.debug.ui

import com.intellij.execution.RunManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.i18n.ChipProbeLanguage
import com.probers.debug.i18n.ChipProbeLanguageSettings
import com.probers.debug.run.CargoImportTarget
import com.probers.debug.run.ChipProbeProjectProbeService
import com.probers.debug.run.FirmwareConfigurationImport
import java.io.File
import java.util.concurrent.TimeUnit
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.compound.CompoundRunConfigurationType
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ColoredTreeCellRenderer
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.EmbeddedCargoProject
import com.probers.debug.model.ProbeInfo
import com.probers.debug.project.ChipProbeProjectActivation
import com.probers.debug.run.ProbeRsCargoBuildBeforeRunTask
import com.probers.debug.run.ProbeRsConfigurationType
import com.probers.debug.run.ProbeRsRunConfiguration
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class ProbeRsExplorerRunManagerTest : BasePlatformTestCase() {
    private val manager get() = RunManager.getInstance(project)
    private val type get() = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java)
    private lateinit var panel: ProbeRsTargetExplorerPanel
    private lateinit var initialSettings: List<RunnerAndConfigurationSettings>
    private var initialActive: RunnerAndConfigurationSettings? = null
    private val calls = mutableListOf<Triple<ProbeRsExplorerAction, RunnerAndConfigurationSettings?, String?>>()

    override fun setUp() {
        super.setUp()
        initialSettings = manager.allSettings.toList()
        initialActive = manager.selectedConfiguration
        panel = ProbeRsTargetExplorerPanel(project, { error("unexpected probe scan") }) { action, settings, probe ->
            calls.add(Triple(action, settings, probe))
        }
        Disposer.register(testRootDisposable, panel)
    }

    override fun tearDown() {
        try {
            Disposer.dispose(panel)
            manager.allSettings.filterNot(initialSettings::contains).forEach(manager::removeConfiguration)
            manager.selectedConfiguration = initialActive
        } finally {
            super.tearDown()
        }
    }

    private fun create(name: String): RunnerAndConfigurationSettings {
        val settings = manager.createConfiguration(name, type.configurationFactories.first())
        (settings.configuration as ProbeRsRunConfiguration).apply {
            cargoBinaryName = "board"
            chip = "STM32G071GB"
        }
        manager.addConfiguration(settings)
        return settings
    }

    private fun group(index: Int) = (panel.tree.model.root as DefaultMutableTreeNode).getChildAt(index) as DefaultMutableTreeNode
    private fun rows() = group(1).children().asSequence().filterIsInstance<DefaultMutableTreeNode>().toList()
    private fun row(settings: RunnerAndConfigurationSettings) = rows().single { it.userObject === settings }
    private fun selected() = (panel.tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
    private fun select(node: DefaultMutableTreeNode) { panel.tree.selectionPath = TreePath(node.path) }
    private fun label(node: DefaultMutableTreeNode): String {
        val cell = panel.tree.cellRenderer.getTreeCellRendererComponent(panel.tree, node, false, true, node.isLeaf, 0, false)
        return (cell as ColoredTreeCellRenderer).getCharSequence(false).toString()
    }
    private fun click(key: String) {
        val title = message(key)
        val action = panel.contextActions().childActionsOrStubs.single { it.templatePresentation.text == title }
        action.actionPerformed(TestActionEvent.createTestEvent(action))
    }
    private fun flush() = PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

    fun testBackgroundActionUpdateFollowsSelectionAndClickRechecksRegistration() {
        val settings = create("firmware")
        manager.selectedConfiguration = settings
        flush()
        val build = panel.contextActions().childActionsOrStubs.single { it.templatePresentation.text == message("explorer.build") }
        assertEquals(ActionUpdateThread.BGT, build.getActionUpdateThread())
        fun isEnabledInBackground(): Boolean {
            val event = TestActionEvent.createTestEvent(build)
            return ApplicationManager.getApplication().executeOnPooledThread<Boolean> {
                build.update(event)
                event.presentation.isEnabled
            }.get(5, TimeUnit.SECONDS)
        }
        assertTrue(isEnabledInBackground())
        select(group(0))
        assertFalse(isEnabledInBackground())
        select(row(settings))
        assertTrue(isEnabledInBackground())
        manager.removeConfiguration(settings)
        build.actionPerformed(TestActionEvent.createTestEvent(build))
        assertTrue(calls.isEmpty())
        flush()
        assertFalse(isEnabledInBackground())
    }

    fun testRunManagerChangesAndTreeSelectionsStayInSyncAcrossConfigurationTypes() {
        assertTrue(label(group(0)).startsWith(message("explorer.probes")))
        assertTrue(label(group(1)).startsWith(message("explorer.configurations")))
        assertEquals(2, (panel.tree.model.root as DefaultMutableTreeNode).childCount)

        val standalone = create("Standalone")
        val ota = create("OTA")
        val foreign = manager.createConfiguration("Foreign", CompoundRunConfigurationType::class.java)
        manager.addConfiguration(foreign)
        manager.selectedConfiguration = ota
        flush()
        assertSame(ota, selected())
        assertFalse(rows().any { it.userObject === foreign })
        assertTrue(label(row(ota)).contains("[${message("explorer.active")}]"))

        select(row(standalone))
        assertSame(standalone, manager.selectedConfiguration)
        flush()
        assertTrue(label(row(standalone)).contains("[${message("explorer.active")}]"))
        assertFalse(label(row(ota)).contains("[${message("explorer.active")}]"))

        ota.name = "OTA release"
        manager.addConfiguration(ota)
        flush()
        assertTrue(label(row(ota)).startsWith("OTA release"))
        assertSame(standalone, selected())
        manager.selectedConfiguration = foreign
        flush()
        assertNull(selected())
        assertFalse(rows().any { label(it).contains("[${message("explorer.active")}]") })
        manager.removeConfiguration(ota)
        flush()
        assertFalse(rows().any { it.userObject === ota })
        assertSame(foreign, manager.selectedConfiguration)
    }

    fun testExistingConfigurationsStartSelectedAndPanelDisconnectsOnDisposal() {
        val active = create("Active at startup")
        manager.selectedConfiguration = active
        val second = ProbeRsTargetExplorerPanel(project, { emptyList() }) { _, _, _ -> }
        try {
            val root = second.tree.model.root as DefaultMutableTreeNode
            assertEquals(2, root.childCount)
            assertSame(active, (second.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject)
        } finally {
            Disposer.dispose(second)
        }
        val another = create("Added after disposal")
        manager.selectedConfiguration = another
        flush()
        assertSame(another, selected())
        assertSame(active, (second.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject)
    }

    fun testActionsDispatchExactVariantAndDuplicateIndependently() {
        create("Standalone")
        val ota = create("OTA")
        val config = ota.configuration as ProbeRsRunConfiguration
        config.apply {
            sessionMode = DebugSessionMode.ATTACH
            programBinary = "custom/board.elf"
            cargoExtraArgs = "-p fw --features ota"
            probeSelector = "explicit-ota-probe"
            envFilePaths = listOf("ota.env")
            envData = EnvironmentVariablesData.create(mapOf("BOARD" to "ota"), false)
            beforeRunTasks = listOf(ProbeRsCargoBuildBeforeRunTask().apply { isEnabled = false })
        }
        manager.selectedConfiguration = ota
        flush()
        for (text in listOf("OTA", "[${message("explorer.active")}]", "[STM32G071GB]", "ELF board.elf", "-p fw --features ota", "[${message("explorer.attach")}]")) {
            assertTrue(label(row(ota)), label(row(ota)).contains(text))
        }
        val rendered = panel.tree.cellRenderer.getTreeCellRendererComponent(panel.tree, row(ota), false, false, true, 0, false)
        assertTrue((rendered as ColoredTreeCellRenderer).toolTipText.contains("custom/board.elf"))
        val toolbarTitles = panel.toolbarActions().getChildren(null).mapNotNull { it.templatePresentation.text }
        assertTrue(message("explorer.debug") in toolbarTitles)
        assertFalse(message("explorer.attach") in toolbarTitles)
        assertTrue(message("explorer.attach.logs") in toolbarTitles)

        // Right-clicking past the end of a short configuration label must still hit that visual row.
        panel.tree.setSize(600, 400)
        panel.tree.doLayout()
        val otaPath = javax.swing.tree.TreePath(row(ota).path)
        val otaBounds = panel.tree.getPathBounds(otaPath)
        assertNotNull(otaBounds)
        assertEquals(otaPath, panel.rowPathAt(otaBounds!!.x + otaBounds.width + 150, otaBounds.y + otaBounds.height / 2))

        val actions = mapOf(
            "explorer.build" to ProbeRsExplorerAction.BUILD, "explorer.run" to ProbeRsExplorerAction.RUN,
            "explorer.debug" to ProbeRsExplorerAction.DEBUG, "explorer.attach" to ProbeRsExplorerAction.ATTACH,
            "explorer.attach.logs" to ProbeRsExplorerAction.ATTACH_LOGS,
            "explorer.flash" to ProbeRsExplorerAction.FLASH, "explorer.size" to ProbeRsExplorerAction.SIZE,
            "explorer.reset" to ProbeRsExplorerAction.RESET, "explorer.erase" to ProbeRsExplorerAction.FLASH_MANAGER,
            "explorer.sniff" to ProbeRsExplorerAction.SNIFF, "explorer.probeInfo" to ProbeRsExplorerAction.INFO
        )
        for ((title, action) in actions) {
            click(title)
            assertEquals(action, calls.last().first)
            assertSame(ota, calls.last().second)
            assertNull(calls.last().third)
        }
        config.sessionMode = DebugSessionMode.LAUNCH
        config.flashingEnabled = false
        assertTrue(label(row(ota)).contains("[${message("explorer.no.flash")}]"))
        config.sessionMode = DebugSessionMode.ATTACH
        config.flashingEnabled = true

        click("explorer.duplicate")
        flush()
        val copy = manager.selectedConfiguration!!
        val copiedConfig = copy.configuration as ProbeRsRunConfiguration
        assertSame(copy, selected())
        assertFalse(ota.name == copy.name)
        assertEquals(config.sessionMode, copiedConfig.sessionMode)
        assertEquals(config.programBinary, copiedConfig.programBinary)
        assertEquals(config.probeSelector, copiedConfig.probeSelector)
        assertEquals(config.envFilePaths, copiedConfig.envFilePaths)
        assertEquals(config.envData.envs, copiedConfig.envData.envs)
        assertEquals(config.cargoExtraArgs, copiedConfig.cargoExtraArgs)
        copiedConfig.beforeRunTasks.single().isEnabled = true
        assertFalse(config.beforeRunTasks.single().isEnabled)
        val oldDialog = TestDialogManager.setTestDialog(TestDialog.YES)
        try {
            click("explorer.delete")
        } finally {
            TestDialogManager.setTestDialog(oldDialog)
        }
        flush()
        assertFalse(manager.hasSettings(copy))
        assertTrue(manager.hasSettings(ota))
    }

    fun testSelectiveImportAndProbeRefreshPreserveExistingVariant() {
        val importer = FirmwareConfigurationImport(project)
        val crate = File(System.getProperty("java.io.tmpdir"), "workspace/device").absolutePath
        val cargo = EmbeddedCargoProject("device", crate, "$crate/Cargo.toml", "MCU", "thumb",
            listOf("board", "monitor", "boot"), null, false, defaultBinary = "board")
        val targets = CargoImportTarget.from(listOf(cargo))
        val existing = create("modified board")
        val saved = existing.configuration as ProbeRsRunConfiguration
        saved.workingDirectory = crate
        saved.cargoExtraArgs = "--features ota"
        saved.programBinary = "custom/ota.elf"
        val originalCommand = saved.cargoCommand
        manager.selectedConfiguration = existing
        flush()

        assertEquals(listOf("monitor","boot"), importer.available(targets).map { it.bin })
        val created = importer.importTargets(listOf(targets[0], targets[1], targets[1])).single()
        val config = created.configuration as ProbeRsRunConfiguration
        assertEquals("monitor", config.cargoBinaryName)
        assertEquals("MCU", config.chip)
        assertEquals(listOf("boot"), importer.available(targets).map { it.bin })
        assertTrue(importer.importTargets(listOf(targets[1])).isEmpty())

        val probe = ProbeInfo("Probe", "1", "2", "abc", "1:2:abc", "")
        panel.replaceProbes(listOf(probe))
        assertSame(existing, selected())
        select(group(0).firstChild as DefaultMutableTreeNode)
        val service = ChipProbeProjectProbeService.get(project)
        try {
            assertEquals(probe.probeSelector, service.selector)
            click("explorer.unpin")
            panel.replaceProbes(listOf(probe))
            assertEquals("", service.selector)
            click("explorer.pin")
            click("explorer.probeInfo")
            assertEquals(Triple(ProbeRsExplorerAction.INFO, null, probe.probeSelector), calls.last())
        } finally {
            service.select("")
        }
        assertEquals(originalCommand, saved.cargoCommand)
        assertEquals("custom/ota.elf", saved.programBinary)
    }

    fun testFirstOpenCreatesEachBinaryOnlyOnceAndRespectsSubsequentDeletions() {
        val props = PropertiesComponent.getInstance(project)
        val marker = "chipprobe.firmware.configurations.initialized"
        val old = props.getBoolean(marker)
        props.unsetValue(marker)
        try {
            val importer = FirmwareConfigurationImport(project)
            assertTrue(importer.shouldDiscoverOnOpen())
            val pkg = EmbeddedCargoProject("fw", File(System.getProperty("java.io.tmpdir")).absolutePath,
                "Cargo.toml", "MCU", "thumb", listOf("boot","app"), null, false, defaultBinary = "app")
            importer.finishFirstOpen(listOf(pkg))
            flush()
            val created = manager.getConfigurationSettingsList(type)
            assertEquals(setOf("boot","app"), created.map { (it.configuration as ProbeRsRunConfiguration).cargoBinaryName }.toSet())
            created.forEach(manager::removeConfiguration)
            assertFalse(importer.shouldDiscoverOnOpen())
            importer.finishFirstOpen(listOf(pkg))
            assertTrue(manager.getConfigurationSettingsList(type).isEmpty())
        } finally {
            props.setValue(marker, old)
        }
    }

    fun testBothGroupLabelsAndActionsFollowLanguageChanges() {
        val settings = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
        val old = settings.language
        try {
            settings.select(ChipProbeLanguage.SIMPLIFIED_CHINESE)
            assertTrue(label(group(0)).startsWith("调试探针"))
            assertTrue(label(group(1)).startsWith("固件配置"))
            assertTrue(panel.contextActions().childActionsOrStubs.any { it.templatePresentation.text == "从 Cargo 导入目标…" })
            settings.select(ChipProbeLanguage.ENGLISH)
            assertTrue(label(group(0)).startsWith("Debug Probes"))
            assertTrue(label(group(1)).startsWith("Run Configurations"))
            assertTrue(panel.contextActions().childActionsOrStubs.any { it.templatePresentation.text == "Import Cargo Targets…" })
        } finally {
            settings.select(old)
        }
    }

    fun testSidebarStaysDormantUntilUserInvokesAnAction() {
        ChipProbeProjectActivation.resetActivationForTest(project)
        try {
            assertFalse(ChipProbeProjectActivation.isActiveFast(project))
            click("explorer.reset")
            assertTrue(ChipProbeProjectActivation.isActiveFast(project))
            assertEquals(Triple(ProbeRsExplorerAction.RESET, null, null), calls.last())
        } finally {
            ChipProbeProjectActivation.resetActivationForTest(project)
        }
    }
}
