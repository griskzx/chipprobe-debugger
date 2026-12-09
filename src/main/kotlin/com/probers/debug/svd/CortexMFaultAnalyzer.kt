package com.probers.debug.svd

import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.CortexMFaultFlag
import com.probers.debug.model.CortexMFaultReport

object CortexMFaultAnalyzer {
    private const val WORD_MASK = 0xFFFF_FFFFL
    private const val MMARVALID = 0x0080L
    private const val BFARVALID = 0x8000L

    private data class Flag(val register: String, val bit: Int, val name: String) {
        val mask: Long get() = 1L shl bit
        fun describe() = CortexMFaultFlag(register, name, mask, message("fault.$name.title"), message("fault.$name.detail"))
    }

    // Masks use the bit positions in the full 32-bit CFSR for all three subregisters.
    private val cfsrFlags = listOf(
        Flag("CFSR", 0, "IACCVIOL"),
        Flag("CFSR", 1, "DACCVIOL"),
        Flag("CFSR", 3, "MUNSTKERR"),
        Flag("CFSR", 4, "MSTKERR"),
        Flag("CFSR", 5, "MLSPERR"),
        Flag("CFSR", 8, "IBUSERR"),
        Flag("CFSR", 9, "PRECISERR"),
        Flag("CFSR", 10, "IMPRECISERR"),
        Flag("CFSR", 11, "UNSTKERR"),
        Flag("CFSR", 12, "STKERR"),
        Flag("CFSR", 13, "LSPERR"),
        Flag("CFSR", 16, "UNDEFINSTR"),
        Flag("CFSR", 17, "INVSTATE"),
        Flag("CFSR", 18, "INVPC"),
        Flag("CFSR", 19, "NOCP"),
        Flag("CFSR", 20, "STKOF"),
        Flag("CFSR", 24, "UNALIGNED"),
        Flag("CFSR", 25, "DIVBYZERO")
    )

    private val hfsrFlags = listOf(
        Flag("HFSR", 1, "VECTTBL"),
        Flag("HFSR", 30, "FORCED"),
        Flag("HFSR", 31, "DEBUGEVT")
    )

    fun analyze(cfsr: Long, hfsr: Long, mmfar: Long? = null, bfar: Long? = null): CortexMFaultReport {
        val mmfarValid = cfsr and MMARVALID != 0L
        val bfarValid = cfsr and BFARVALID != 0L
        val activeFlags = (cfsrFlags.filter { cfsr and it.mask != 0L } +
            hfsrFlags.filter { hfsr and it.mask != 0L }).map(Flag::describe)
        val summary = if (activeFlags.isEmpty()) {
            message("fault.none")
        } else {
            activeFlags.joinToString(", ") { "${it.bitName} (${it.title})" }
        }
        return CortexMFaultReport(
            cfsr = cfsr and WORD_MASK,
            hfsr = hfsr and WORD_MASK,
            mmfar = if (mmfarValid) mmfar?.and(WORD_MASK) else null,
            bfar = if (bfarValid) bfar?.and(WORD_MASK) else null,
            mmfarValid = mmfarValid,
            bfarValid = bfarValid,
            activeFlags = activeFlags,
            summary = summary
        )
    }
}
