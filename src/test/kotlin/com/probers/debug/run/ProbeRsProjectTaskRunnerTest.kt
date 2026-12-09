package com.probers.debug.run

import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfile
import com.intellij.openapi.project.Project
import com.intellij.task.ExecuteRunConfigurationTask
import com.intellij.task.ModuleBuildTask
import com.intellij.task.ProjectModelBuildTask
import com.intellij.task.ProjectTask
import com.intellij.task.ProjectTaskContext
import com.probers.debug.model.DebugSessionMode
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class ProbeRsProjectTaskRunnerTest {
    private val chipProbe = ProbeRsRunConfiguration(stub<Project>(), ProbeRsConfigurationFactory(stub<ConfigurationType>()), "boot")
    private val other = stub<RunConfiguration>()

    @Test
    fun explicitTaskContextDispatchDoesNotRequireAToolbarSelection() {
        val runner = ProbeRsProjectTaskRunner()
        val task = stub<ModuleBuildTask>()
        assertTrue(runner.canRun(chipProbe.project, task, ProjectTaskContext(null, chipProbe)))
        assertFalse(runner.canRun(chipProbe.project, task, ProjectTaskContext(null, other)))
        assertFalse(runner.canRun(chipProbe.project, task, ProjectTaskContext(123L, chipProbe)))
    }

    @Test
    fun moduleAndModelTasksUseTheExplicitConfigurationBeforeTheToolbarSelection() {
        for (task in listOf(stub<ModuleBuildTask>(), stub<ProjectModelBuildTask<*>>())) {
            assertSame(chipProbe, ProbeRsProjectTaskRunner.targetConfiguration(task, chipProbe) { other })
            assertNull(ProbeRsProjectTaskRunner.targetConfiguration(task, other) { chipProbe })
            assertSame(chipProbe, ProbeRsProjectTaskRunner.targetConfiguration(task, null) { chipProbe })
            assertNull(ProbeRsProjectTaskRunner.targetConfiguration(task, null) { other })
            assertNull(ProbeRsProjectTaskRunner.targetConfiguration(task, null) { null })
        }
    }

    @Test
    fun explicitBuildIncludesAttachAndLeavesUnrelatedOrForeignTasksAlone() {
        chipProbe.sessionMode = DebugSessionMode.ATTACH
        assertSame(chipProbe, ProbeRsProjectTaskRunner.targetConfiguration(stub<ModuleBuildTask>(), null) { chipProbe })
        assertNull(ProbeRsProjectTaskRunner.targetConfiguration(stub<ProjectTask>(), null) { chipProbe })
        assertSame(chipProbe, ProbeRsProjectTaskRunner.targetConfiguration(execute(chipProbe), null) { chipProbe })
        assertNull(ProbeRsProjectTaskRunner.targetConfiguration(execute(other), null) { chipProbe })
        assertNull(ProbeRsProjectTaskRunner.targetConfiguration(execute(chipProbe), null) { other })
    }

    private fun execute(profile: RunProfile) = object : ExecuteRunConfigurationTask by stub<ExecuteRunConfigurationTask>() {
        override fun getRunProfile(): RunProfile = profile
    }

    // Selection only needs the SDK interface types. It should never call a project service or start a build.
    private inline fun <reified T> stub(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> T::class.java.simpleName
            else -> error("Unexpected call to ${method.name}")
        }
    } as T
}
