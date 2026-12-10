package com.probers.debug.run

import com.intellij.execution.ExecutionException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.probers.debug.model.ProbeInfo
import javax.swing.JList
import com.intellij.ui.ColoredListCellRenderer

class ProbeLaunchGuardTest : BasePlatformTestCase() {
    private val st = ProbeInfo("STLink V2-1", "0483", "374b", "ST", "0483:374b:ST", "")
    private val jlink = ProbeInfo("J-Link", "1366", "0101", "JL", "1366:0101:JL", "")

    fun testSelectionAndProjectDefault() {
        val service = ChipProbeProjectProbeService.get(project)
        val original = service.state
        var changes = 0
        service.subscribe(testRootDisposable) { changes++ }
        try {
            assertEquals(st.probeSelector, ProbeLaunchGuard.choose(listOf(st)) { error("Unexpected prompt") })
            assertNull(ProbeLaunchGuard.choose(listOf(st, jlink)) { null })
            val chosen = ProbeLaunchGuard.choose(listOf(st, jlink)) { jlink.probeSelector }
            service.select(requireNotNull(chosen))
            assertEquals(1, changes)
            repeat(3) { assertEquals(jlink.probeSelector, service.effective("")) }
            assertEquals(st.probeSelector, service.effective(st.probeSelector))
            val saved = service.state
            service.select("")
            service.loadState(saved)
            assertEquals(jlink.probeSelector, service.selector)
            try {
                ProbeLaunchGuard.choose(emptyList()) { error("Unexpected prompt") }
                fail("A missing probe must stop launch")
            } catch (_: ExecutionException) {
            }
        } finally {
            service.loadState(original)
        }
    }

    fun testProbeRendererKeepsLabelAndSelectorInClosedCombo() {
        val renderer = object : ColoredListCellRenderer<ProbeInfo>() {
            override fun customizeCellRenderer(list: JList<out ProbeInfo>, value: ProbeInfo?, index: Int,
                                               selected: Boolean, hasFocus: Boolean) {
                value?.let(::appendProbe)
            }
        }
        val list = JList(arrayOf(st))
        renderer.getListCellRendererComponent(list, st, -1, false, false)
        assertEquals("STLink V2-1  [0483:374b:ST]", renderer.getCharSequence(false).toString())
    }
}
