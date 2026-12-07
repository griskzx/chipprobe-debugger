package com.probers.debug.env

import com.intellij.execution.configurations.GeneralCommandLine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ChipProbeCargoRunEnvExtensionTest {
    @Test
    fun appendsProjectValuesAndPreservesCargoConfigurationAndArguments() {
        val cmd = GeneralCommandLine("cargo", "test", "--lib").withWorkDirectory(File("workspace"))
            .withEnvironment(mapOf("PATH" to "cargo-tools", "BUS" to "explicit", "EXISTING" to "1", "PROJECT" to "old"))
        val overlay = mapOf("Path" to "bad", "PATH" to "bad", "BUS" to "project", "PROJECT" to "new", "ADDED" to "value")
        appendCargoEnvironment(cmd, overlay, mapOf("BUS" to "explicit"))
        assertEquals(mapOf("PATH" to "cargo-tools", "BUS" to "explicit", "EXISTING" to "1", "PROJECT" to "new", "ADDED" to "value"), cmd.environment)
        assertEquals("cargo", cmd.exePath)
        assertEquals(listOf("test", "--lib"), cmd.parametersList.list)
        assertEquals(File("workspace"), cmd.workDirectory)
    }
}
