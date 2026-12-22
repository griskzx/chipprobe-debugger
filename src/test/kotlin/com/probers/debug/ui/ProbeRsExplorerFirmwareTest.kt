package com.probers.debug.ui

import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.RunManager
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.util.Key
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.WireProtocol
import com.probers.debug.run.ProbeRsConfigurationType
import com.probers.debug.run.ProbeRsRunConfiguration
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class ProbeRsExplorerFirmwareTest : BasePlatformTestCase() {
    private class Generate(val step: String, val shouldSucceed: Boolean = true) : BeforeRunTask<Generate>(ID) {
        init { isEnabled = true }
        companion object { val ID = Key.create<Generate>("ChipProbe.TestCustomFirmwareCommand") }
    }

    fun testCustomBeforeLaunchCommandsAndCustomElfOutsideCargoProject() {
        val directory = Files.createTempDirectory("external firmware").toFile()
        val elf = directory.resolve("artifacts/custom image.elf")
        val order = CopyOnWriteArrayList<String>()
        val manager = RunManager.getInstance(project)
        val factory = ConfigurationTypeUtil.findConfigurationType(ProbeRsConfigurationType::class.java).configurationFactories.single()
        val settings = manager.createConfiguration("custom build", factory)
        val config = settings.configuration as ProbeRsRunConfiguration
        try {
            config.apply {
                workingDirectory = directory.path
                programBinary = "artifacts/custom image.elf"
                cargoBinaryName = "not-a-cargo-project"
                cargoExtraArgs = "-p fw --features trace"
                chip = "STM32F439ZI"
                probeSelector = "0483:374b:variant"
                wireProtocol = WireProtocol.JTAG
                speedKhz = 780
                verifyAfterFlashing = true
                flashEraseMode = FlashEraseMode.RESTORE_UNWRITTEN
                envData = EnvironmentVariablesData.create(mapOf("LAYOUT" to "alternate"), false)
                beforeRunTaskMigrated = true
            }
            manager.addConfiguration(settings)
            val provider = object : BeforeRunTaskProvider<Generate>() {
                override fun getId() = Generate.ID
                override fun getName() = "Generate external firmware"
                override fun createTask(configuration: RunConfiguration) = Generate("default")
                override fun executeTask(context: DataContext, configuration: RunConfiguration,
                                         env: ExecutionEnvironment, task: Generate): Boolean {
                    if (configuration !== config || env.runnerAndConfigurationSettings !== settings) return false
                    order.add(task.step)
                    if (task.step == "link") {
                        elf.parentFile.mkdirs()
                        elf.writeText("external linker output")
                    }
                    return task.shouldSucceed
                }
            }
            @Suppress("UNCHECKED_CAST")
            val extension = provider as BeforeRunTaskProvider<BeforeRunTask<*>>
            BeforeRunTaskProvider.EP_NAME.getPoint(project).registerExtension(extension, testRootDisposable)
            val operations = ProbeRsExplorerOperations(project)
            fun build(): Boolean {
                val result = AtomicReference<Boolean?>()
                operations.build(settings) { success, _ -> result.set(success) }
                PlatformTestUtil.waitWithEventsDispatching("firmware preparation did not complete", { result.get() != null }, 15)
                return result.get() == true
            }
            config.beforeRunTasks = listOf(Generate("compile"), Generate("link"))
            assertTrue(build())
            assertEquals(listOf("compile", "link"), order.toList())
            assertTrue(elf.isFile)
            val firmware = ProbeRsExplorerOperations.preparedFirmware(config, null)
            assertEquals(elf.path, firmware.programBinary)
            assertEquals(directory.path, firmware.workingDirectory)
            assertEquals("-p fw --features trace", firmware.cargoExtraArgs)
            assertEquals("alternate", firmware.envVars["LAYOUT"])
            assertEquals(listOf("download", "--chip", "STM32F439ZI", "--protocol", "jtag", "--speed", "780",
                "--probe", "0483:374b:variant", "--restore-unwritten", "--preverify", "--verify", elf.path),
                ProbeRsExplorerOperations.flashDownloadArguments(firmware))

            order.clear()
            config.beforeRunTasks = listOf(Generate("fail", false), Generate("link"))
            assertFalse(build())
            assertEquals(listOf("fail"), order.toList())

            // No Cargo.toml, no before-launch tasks: use this configuration's prebuilt ELF as-is.
            config.beforeRunTasks = emptyList()
            assertTrue(build())
            assertEquals(listOf("fail"), order.toList())
            assertEquals("artifacts/custom image.elf", config.programBinary)
        } finally {
            manager.removeConfiguration(settings)
            directory.deleteRecursively()
        }
    }
}
