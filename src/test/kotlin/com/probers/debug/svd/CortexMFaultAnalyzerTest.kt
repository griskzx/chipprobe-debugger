package com.probers.debug.svd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CortexMFaultAnalyzerTest {
    @Test
    fun decodesEachFaultInItsOwnRegister() {
        val cfsrBits = mapOf(
            0 to "IACCVIOL", 1 to "DACCVIOL", 3 to "MUNSTKERR", 4 to "MSTKERR", 5 to "MLSPERR",
            8 to "IBUSERR", 9 to "PRECISERR", 10 to "IMPRECISERR", 11 to "UNSTKERR", 12 to "STKERR",
            13 to "LSPERR", 16 to "UNDEFINSTR", 17 to "INVSTATE", 18 to "INVPC", 19 to "NOCP",
            20 to "STKOF", 24 to "UNALIGNED", 25 to "DIVBYZERO"
        )
        val hfsrBits = mapOf(1 to "VECTTBL", 30 to "FORCED", 31 to "DEBUGEVT")
        for ((register, bits) in mapOf("CFSR" to cfsrBits, "HFSR" to hfsrBits)) {
            for (bit in 0..31) {
                val mask = 1L shl bit
                val report = if (register == "CFSR") {
                    CortexMFaultAnalyzer.analyze(mask, 0)
                } else {
                    CortexMFaultAnalyzer.analyze(0, mask)
                }
                val name = bits[bit]
                assertEquals("$register bit $bit", listOfNotNull(name), report.activeFlags.map { it.bitName })
                if (name != null) {
                    val flag = report.activeFlags.single()
                    assertEquals(register, flag.registerName)
                    assertEquals(mask, flag.mask)
                    assertTrue(flag.title.isNotBlank() && flag.explanation.isNotBlank())
                }
            }
        }
    }

    @Test
    fun escalatedPreciseBusFaultIncludesValidZeroAddress() {
        val report = CortexMFaultAnalyzer.analyze(0x8200, 0x4000_0000, mmfar = 1234, bfar = 0)
        assertEquals(listOf("PRECISERR", "FORCED"), report.activeFlags.map { it.bitName })
        assertTrue(report.bfarValid)
        assertEquals(0L, report.bfar)
        assertFalse(report.mmfarValid)
        assertNull(report.mmfar)
        assertTrue(report.summary.contains("PRECISERR"))
        assertTrue(report.summary.contains("FORCED"))
    }

    @Test
    fun memoryAddressValidityIsIndependentFromBusFaultAndCapturedValues() {
        val report = CortexMFaultAnalyzer.analyze(0x82, 0, mmfar = 0x2000_0100, bfar = 42)
        assertEquals("DACCVIOL", report.activeFlags.single().bitName)
        assertTrue(report.mmfarValid)
        assertEquals(0x2000_0100L, report.mmfar)
        assertFalse(report.bfarValid)
        assertNull(report.bfar)

        val unread = CortexMFaultAnalyzer.analyze(0x8080, 0)
        assertTrue(unread.mmfarValid && unread.bfarValid)
        assertNull(unread.mmfar)
        assertNull(unread.bfar)
        assertTrue(unread.activeFlags.isEmpty())
    }

    @Test
    fun registerValuesRemainUnsigned32BitWords() {
        val report = CortexMFaultAnalyzer.analyze(0x1_0000_8080L, Int.MIN_VALUE.toLong(), -1, -16)
        assertEquals(0x8080L, report.cfsr)
        assertEquals(0x8000_0000L, report.hfsr)
        assertEquals(0xFFFF_FFFFL, report.mmfar)
        assertEquals(0xFFFF_FFF0L, report.bfar)
        assertEquals("DEBUGEVT", report.activeFlags.single().bitName)
    }
}
