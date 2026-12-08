package com.probers.debug.run

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

class ProbeRsCommandRunTest : BasePlatformTestCase() {
    fun testCommandGetsRegisteredRunTabAndCannotReplayWithoutConfirmation() {
        val run = ProbeRsCommandRun("ChipProbe command lifecycle test")
        val project = getProject()
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val env = ExecutionEnvironmentBuilder.create(project, executor, run).build()
        assertTrue("Expected the ChipProbe runner, got ${env.runner.runnerId}", env.runner is ProbeRsProgramRunner)
        assertNull(run.getState(executor, env))

        var descriptor: RunContentDescriptor? = null
        var exit: Int? = null
        project.messageBus.connect(testRootDisposable).subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processTerminated(
                executorId: String, env: ExecutionEnvironment, handler: ProcessHandler, exitCode: Int
            ) {
                if (env.runProfile === run) {
                    descriptor = env.contentToReuse
                    exit = exitCode
                }
            }
        })
        // A real short-lived command exercises the same runner and descriptor path as a readback.
        val payload = Files.createTempFile("chipprobe-command-test-", ".bin").toFile()
        try {
            run.start(project, GeneralCommandLine(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version"), payload)
            PlatformTestUtil.waitWithEventsDispatching("command did not exit", { exit != null }, 20)
            assertEquals(0, exit)
            assertEquals(run.name, descriptor?.displayName)
            assertNotNull(descriptor?.id)
            assertFalse("Temporary payload survived process termination", payload.exists())
            assertNull(run.getState(executor, env))
        } finally {
            payload.delete()
        }
    }
}
