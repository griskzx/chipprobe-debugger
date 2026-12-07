package com.probers.debug.env

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ChipProbeTerminalNoticeTest {
    @Test
    fun anEmptyUnchangedEnvironmentIsSilentAndChangesStillNotify() {
        assertNull(terminalGuideMessage(emptyList(), emptyList()))
        assertNotNull(terminalGuideMessage(emptyList(), listOf("DEFMT_LOG")))
        assertNotNull(terminalGuideMessage(listOf("DEFMT_LOG"), emptyList()))
    }
}
