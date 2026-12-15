package com.probers.debug.xdebug

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DwarfInlineExitLocatorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun analyzesThumbBranchExitsPanicBlocksBridgesItBlocksAndReturns() {
        val base = 0x0800_1000L
        val noreturnPanic = 0x0800_1400L

        // Build a synthetic Thumb code buffer at base:
        // 0x1000..0x1014: inline range 1
        //   1000: movs r0, #1 (2001)
        //   1002: cmp r0, #0 (2800)
        //   1004: beq 0x1040 (cold panic at +0x38 => imm8 = 0x1c => d01c)
        //   1006: nop (46c0) * 6 -> 1006..1012 (12 bytes)
        // 0x1012..0x1014: 2-byte forward compiler-hoisted bridge (not in inlineRanges):
        //   1012: movs r1, #2 (2102)
        // 0x1014..0x101c: inline range 2
        //   1014: nop (46c0)
        //   1016: cmp r1, #0 (2900)
        //   1018: bne 0x1028 (real alt exit: 1018+4+0xc = 1028 => imm8 = 6 => d106)
        //   101a: b 0x1020 (unconditional branch to 1020, skipping dead 101c: 101a+4+2 = 1020 => e001)
        // 0x101c: dead block (skipped by unconditional b 0x1020)
        // 0x1020: real exit #1
        // 0x1028: real exit #2
        // 0x1040: cold panic block:
        //   1040: movs r0, #0 (2000)
        //   1042: bl 0x1400 (noreturnPanic)
        val mem = ByteArray(0x100)
        fun put16(addr: Long, hw: Int) {
            val off = (addr - base).toInt()
            mem[off] = (hw and 0xff).toByte()
            mem[off + 1] = ((hw ushr 8) and 0xff).toByte()
        }
        fun putBl(addr: Long, target: Long) {
            val rel = (target - (addr + 4)).toInt()
            val s = (rel ushr 24) and 1
            val i1 = (rel ushr 23) and 1
            val i2 = (rel ushr 22) and 1
            val j1 = (i1 xor 1) xor s
            val j2 = (i2 xor 1) xor s
            val imm10 = (rel ushr 12) and 0x3ff
            val imm11 = (rel ushr 1) and 0x7ff
            val hw1 = 0xf000 or (s shl 10) or imm10
            val hw2 = 0xd000 or (j1 shl 13) or (j2 shl 11) or imm11
            put16(addr, hw1)
            put16(addr + 2, hw2)
        }

        put16(0x0800_1000L, 0x2001) // movs r0, #1
        put16(0x0800_1002L, 0x2800) // cmp r0, #0
        put16(0x0800_1004L, 0xd01c) // beq 0x1040
        for (a in 0x0800_1006L until 0x0800_1012L step 2L) put16(a, 0x46c0)
        put16(0x0800_1012L, 0x2102) // forward bridge (not in inlineRanges)
        put16(0x0800_1014L, 0x46c0)
        put16(0x0800_1016L, 0x2900)
        put16(0x0800_1018L, 0xd106) // bne 0x1028
        put16(0x0800_101aL, 0xe001) // b 0x1020
        put16(0x0800_101cL, 0x46c0) // dead
        put16(0x0800_1020L, 0x46c0) // exit 1
        put16(0x0800_1022L, 0xe7fe) // b . (halt/stop so exit 1 does not fall through zero bytes into panic!)
        put16(0x0800_1028L, 0x46c0) // exit 2
        put16(0x0800_102aL, 0xe7fe) // b .
        put16(0x0800_1040L, 0x2000)
        putBl(0x0800_1042L, noreturnPanic)

        val reader = arrayCodeReader(base, mem)
        val ranges = listOf(
            DwarfInlineExitLocator.AddrRange(0x0800_1000L, 0x0800_1012L),
            DwarfInlineExitLocator.AddrRange(0x0800_1014L, 0x0800_101cL)
        )

        val plan = requireNotNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_1000L,
                inlineRanges = ranges,
                noreturnAddresses = setOf(noreturnPanic),
                callerReturnCandidate = null,
                maxTargets = 2
            )
        )
        assertEquals(setOf(0x0800_1020L, 0x0800_1028L), plan.targets.toSet())
        assertFalse(plan.requiresCallerReturn)

        // When maxTargets = 1, dual-exit inline safely refuses to guess a single breakpoint.
        assertNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_1000L,
                inlineRanges = ranges,
                noreturnAddresses = setOf(noreturnPanic),
                callerReturnCandidate = null,
                maxTargets = 1
            )
        )

        // Tiny 2-byte inline (e.g. wfi) returns null so normal `next` steps it directly.
        put16(0x0800_1060L, 0xbf30) // wfi
        assertNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_1060L,
                inlineRanges = listOf(DwarfInlineExitLocator.AddrRange(0x0800_1060L, 0x0800_1062L)),
                noreturnAddresses = emptySet(),
                callerReturnCandidate = null,
                maxTargets = 2
            )
        )

        // IT block with conditional BX lr + normal fallthrough uses verified Thumb caller return.
        // 0x1080..0x1092: 6 nops + it eq (bf08) + bx lr (4770) -> falls through to 0x1092
        for (a in 0x0800_1080L until 0x0800_108eL step 2L) put16(a, 0x46c0)
        put16(0x0800_108eL, 0xbf08) // it eq (1 predicated instruction)
        put16(0x0800_1090L, 0x4770) // bx lr (conditional return!)
        put16(0x0800_1092L, 0x46c0) // normal fallthrough exit
        // Verified caller site: bl at 0x10c0..0x10c4 -> caller return = 0x10c4
        putBl(0x0800_10c0L, 0x0800_1080L)
        val itRange = listOf(DwarfInlineExitLocator.AddrRange(0x0800_1080L, 0x0800_1092L))
        // Without a verified caller return, conditional return bails out safely.
        assertNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_1080L,
                inlineRanges = itRange,
                noreturnAddresses = emptySet(),
                callerReturnCandidate = null,
                maxTargets = 2
            )
        )
        // With verified caller return 0x10c4, returns BOTH fallthrough and caller return!
        val itPlan = requireNotNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_1080L,
                inlineRanges = itRange,
                noreturnAddresses = emptySet(),
                callerReturnCandidate = 0x0800_10c4L,
                maxTargets = 2
            )
        )
        assertEquals(setOf(0x0800_1092L, 0x0800_10c4L), itPlan.targets.toSet())
        assertTrue(itPlan.requiresCallerReturn)

        // Indirect branch BX r0 safely bails out.
        put16(0x0800_10a0L, 0x4700) // bx r0
        assertNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_10a0L,
                inlineRanges = listOf(DwarfInlineExitLocator.AddrRange(0x0800_10a0L, 0x0800_10b4L)),
                noreturnAddresses = emptySet(),
                callerReturnCandidate = 0x0800_10c4L,
                maxTargets = 2
            )
        )

        // Bounded ARMv6-M byte jump table (`lsrs r0, r0, #31` + `add r0, pc; ldrb r0, [r0, #4]; lsls r0, r0, #1; add pc, r0`)
        // 0x10d0: lsrs r0, r0, #31 (0fc0) -> 2 entries
        // 0x10d2: add r0, pc (4478)
        // 0x10d4: ldrb r0, [r0, #4] (7900) -> table at (0x10d2+4)+4 = 0x10da
        // 0x10d6: lsls r0, r0, #1 (0040)
        // 0x10d8: add pc, r0 (4487) -> basePc = 0x10dc
        // 0x10da: bytes [0x01, 0x03] -> targets 0x10dc+2 = 0x10de, 0x10dc+6 = 0x10e2
        // 0x10de: b 0x10e6 (e002)
        // 0x10e0: nop (46c0)
        // 0x10e2: nop (46c0), 0x10e4: nop (46c0) -> falls through to 0x10e6
        // 0x10e6: real exit (b .)
        put16(0x0800_10d0L, 0x0fc0) // lsrs r0, r0, #31 (count = 2)
        put16(0x0800_10d2L, 0x4478) // add r0, pc
        put16(0x0800_10d4L, 0x7900) // ldrb r0, [r0, #4]
        put16(0x0800_10d6L, 0x0040) // lsls r0, r0, #1
        put16(0x0800_10d8L, 0x4487) // add pc, r0
        put16(0x0800_10daL, 0x0301) // table entries: 0x01, 0x03
        put16(0x0800_10dcL, 0x0000) // padding
        put16(0x0800_10deL, 0xe002) // case 0: b 0x10e6
        put16(0x0800_10e0L, 0x46c0)
        put16(0x0800_10e2L, 0x46c0) // case 1: fall through to 0x10e6
        put16(0x0800_10e4L, 0x46c0)
        put16(0x0800_10e6L, 0xe7fe) // exit
        val jtPlan = requireNotNull(
            DwarfInlineExitLocator.analyzeThumbExits(
                reader = reader,
                pc = 0x0800_10d0L,
                inlineRanges = listOf(DwarfInlineExitLocator.AddrRange(0x0800_10d0L, 0x0800_10e6L)),
                noreturnAddresses = emptySet(),
                callerReturnCandidate = null,
                maxTargets = 2
            )
        )
        assertEquals(listOf(0x0800_10e6L), jtPlan.targets)
    }

    @Test
    fun parsesDwarf4AndDwarf5ArmElfDebugRangesEndToEnd() {
        val v4Elf = buildSyntheticArmElf(temporary.newFile("v4.elf"), dwarf5 = false)
        val v4Plan = requireNotNull(
            DwarfInlineExitLocator.findExitPlan(
                elfFile = v4Elf,
                pc = 0x0800_0100L,
                callLine = 22,
                targetInlineDepth = 1
            )
        )
        assertEquals(listOf(0x0800_0114L), v4Plan.targets)

        val v5Elf = buildSyntheticArmElf(temporary.newFile("v5.elf"), dwarf5 = true)
        val v5Plan = requireNotNull(
            DwarfInlineExitLocator.findExitPlan(
                elfFile = v5Elf,
                pc = 0x0800_0100L,
                callLine = 22,
                targetInlineDepth = 1
            )
        )
        assertEquals(listOf(0x0800_0114L), v5Plan.targets)
    }

    @Test
    fun locatesExactExitAddressesForRealLtoReleaseAppElf() {
        val appElf = File("/home/syz/projects/hbvjd/firmware/target/thumbv6m-none-eabi/release/app")
        assumeTrue("Real firmware ELF not present", appElf.isFile)
        DwarfInlineExitLocator.clearCache()

        // app.rs:22 embassy_stm32::init -> exact entry to app.rs:27 (Uart::new)
        val line22 = requireNotNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_012eL, callLine = 22, targetInlineDepth = 1))
        assertEquals(listOf(0x0800_0490L), line22.targets)

        // app.rs:27 Uart::new -> exact entry to app.rs:36 (set_baudrate)
        val line27 = requireNotNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_0490L, callLine = 27, targetInlineDepth = 1))
        assertEquals(listOf(0x0800_061cL), line27.targets)

        // app.rs:36 set_baudrate().unwrap() (two sibling inlines on line 36) -> exact exit 0x08000634
        val line36 = requireNotNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_061cL, callLine = 36, targetInlineDepth = 1))
        assertEquals(listOf(0x0800_0634L), line36.targets)

        // app.rs:40 into_ring_buffered -> exact entry to app.rs:42 (info!)
        val line40 = requireNotNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_0640L, callLine = 40, targetInlineDepth = 1))
        assertEquals(listOf(0x0800_069cL), line40.targets)

        // app.rs:45 wfi() (2 bytes) -> null (uses normal statement step)
        assertNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_06aaL, callLine = 45, targetInlineDepth = 1))

        // modem.rs:70 tx.blocking_write (ends with unconditional b 0x0800219a skipping dead 0x0800218a!)
        val line70 = requireNotNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_2160L, callLine = 70, targetInlineDepth = 1))
        assertEquals(listOf(0x0800_219aL), line70.targets)

        // modem.rs:71 while let Ok(byte) = Read::read(rx) -> BOTH loop backedge (0x08002160) AND Ok(byte) body (0x080022e6)
        val line71 = requireNotNull(DwarfInlineExitLocator.findExitPlan(appElf, 0x0800_219cL, callLine = 71, targetInlineDepth = 1))
        assertEquals(setOf(0x0800_2160L, 0x0800_22e6L), line71.targets.toSet())
    }

    private fun arrayCodeReader(base: Long, data: ByteArray) = object : DwarfInlineExitLocator.CodeReader {
        override fun readU16(addr: Long): Int? {
            val off = (addr - base).toInt()
            if (off < 0 || off + 2 > data.size || (addr and 1L) != 0L) return null
            return (data[off].toInt() and 0xff) or ((data[off + 1].toInt() and 0xff) shl 8)
        }

        override fun readBytes(addr: Long, count: Int): ByteArray? {
            val off = (addr - base).toInt()
            if (off < 0 || count <= 0 || off + count > data.size) return null
            return data.copyOfRange(off, off + count)
        }
    }

    private fun buildSyntheticArmElf(file: File, dwarf5: Boolean): File {
        // .text at 0x08000100: 10 NOPs (0x08000100..0x08000114) + 2 NOPs (0x08000114..0x08000118)
        val textBytes = ByteArray(24)
        for (i in 0 until 24 step 2) {
            textBytes[i] = 0xc0.toByte()
            textBytes[i + 1] = 0x46.toByte() // mov r8, r8 (Thumb NOP)
        }

        val abbrev = ByteArrayOutputStream().apply {
            // Code 1: DW_TAG_compile_unit (0x11), hasChildren=1
            write(1); write(0x11); write(1)
            write(0x11); write(0x01) // DW_AT_low_pc, DW_FORM_addr
            if (dwarf5) {
                write(0x74); write(0x17) // DW_AT_rnglists_base, DW_FORM_sec_offset
            }
            write(0); write(0)

            // Code 2: DW_TAG_subprogram (0x2e), hasChildren=1
            write(2); write(0x2e); write(1)
            write(0x11); write(0x01) // DW_AT_low_pc, DW_FORM_addr
            write(0x12); write(0x06) // DW_AT_high_pc, DW_FORM_data4 (offset)
            write(0); write(0)

            // Code 3: DW_TAG_inlined_subroutine (0x1d), hasChildren=0
            write(3); write(0x1d); write(0)
            if (dwarf5) {
                write(0x55); write(0x23) // DW_AT_ranges, DW_FORM_rnglistx
                write(0x58); write(0x21); write(7) // DW_AT_call_file, DW_FORM_implicit_const = 7
                write(0x59); write(0x21); write(22) // DW_AT_call_line, DW_FORM_implicit_const = 22
            } else {
                write(0x55); write(0x17) // DW_AT_ranges, DW_FORM_sec_offset
                write(0x58); write(0x0b) // DW_AT_call_file, DW_FORM_data1
                write(0x59); write(0x0b) // DW_AT_call_line, DW_FORM_data1
            }
            write(0); write(0)

            write(0) // end of abbrev table
        }.toByteArray()

        val rangesSectionName = if (dwarf5) ".debug_rnglists" else ".debug_ranges"
        val rangesBytes = if (dwarf5) {
            // Offset table at offset 0: entry 0 = relOffset 4 -> list starts at byte 4
            // DW_RLE_start_length (0x07): start=0x08000100, length=0x14 (20), DW_RLE_end_of_list (0x00)
            ByteArrayOutputStream().apply {
                writeLe32(4) // offset table[0]
                write(0x07) // DW_RLE_start_length
                writeLe32(0x0800_0100)
                write(0x14) // ULEB128(20)
                write(0x00) // DW_RLE_end_of_list
            }.toByteArray()
        } else {
            ByteArrayOutputStream().apply {
                writeLe32(0x0800_0100)
                writeLe32(0x0800_0114)
                writeLe32(0)
                writeLe32(0)
            }.toByteArray()
        }

        val cuBody = ByteArrayOutputStream().apply {
            if (dwarf5) {
                writeLe16(5) // version
                write(1) // DW_UT_compile
                write(4) // address_size
                writeLe32(0) // abbrev_offset
            } else {
                writeLe16(4) // version
                writeLe32(0) // abbrev_offset
                write(4) // address_size
            }
            // DIE 1: CU
            write(1)
            writeLe32(0) // DW_AT_low_pc = 0
            if (dwarf5) writeLe32(0) // DW_AT_rnglists_base = 0
            // DIE 2: Subprogram 0x08000100..0x08000118
            write(2)
            writeLe32(0x0800_0100)
            writeLe32(24)
            // DIE 3: Inlined subroutine
            write(3)
            if (dwarf5) {
                write(0) // rnglistx = 0
            } else {
                writeLe32(0) // .debug_ranges offset = 0
                write(7) // call_file
                write(22) // call_line
            }
            write(0) // end subprogram children
            write(0) // end CU children
        }.toByteArray()

        val infoBytes = ByteArrayOutputStream().apply {
            writeLe32(cuBody.size)
            write(cuBody)
        }.toByteArray()

        val shStrTab = ByteArrayOutputStream()
        fun addName(name: String): Int {
            val off = shStrTab.size()
            shStrTab.write(name.toByteArray(Charsets.US_ASCII))
            shStrTab.write(0)
            return off
        }
        addName("")
        val shStrName = addName(".shstrtab")
        val textName = addName(".text")
        val infoName = addName(".debug_info")
        val abbrevName = addName(".debug_abbrev")
        val rangesName = addName(rangesSectionName)
        val shStrBytes = shStrTab.toByteArray()

        // Layout: ELF32 header (52) | .shstrtab | .text | .debug_info | .debug_abbrev | ranges | section headers (6 * 40)
        val out = ByteArrayOutputStream()
        val headerPlaceholder = ByteArray(52)
        out.write(headerPlaceholder)

        data class SecSpec(val nameOff: Int, val type: Int, val flags: Int, val addr: Int, val data: ByteArray, var off: Int = 0)
        val secs = listOf(
            SecSpec(shStrName, 3 /* SHT_STRTAB */, 0, 0, shStrBytes),
            SecSpec(textName, 1 /* SHT_PROGBITS */, 6 /* ALLOC|EXEC */, 0x0800_0100, textBytes),
            SecSpec(infoName, 1, 0, 0, infoBytes),
            SecSpec(abbrevName, 1, 0, 0, abbrev),
            SecSpec(rangesName, 1, 0, 0, rangesBytes)
        )
        for (s in secs) {
            s.off = out.size()
            out.write(s.data)
        }
        val shOff = out.size()
        // Section 0 (null)
        out.write(ByteArray(40))
        for (s in secs) {
            val sh = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
            sh.putInt(0, s.nameOff)
            sh.putInt(4, s.type)
            sh.putInt(8, s.flags)
            sh.putInt(12, s.addr)
            sh.putInt(16, s.off)
            sh.putInt(20, s.data.size)
            out.write(sh.array())
        }

        val elfBytes = out.toByteArray()
        val eh = ByteBuffer.wrap(elfBytes, 0, 52).order(ByteOrder.LITTLE_ENDIAN)
        eh.putInt(0, 0x464c457f) // \x7fELF
        elfBytes[4] = 1 // ELFCLASS32
        elfBytes[5] = 1 // ELFDATA2LSB
        elfBytes[6] = 1 // EV_CURRENT
        eh.putShort(16, 2) // ET_EXEC
        eh.putShort(18, 40) // EM_ARM
        eh.putInt(20, 1) // EV_CURRENT
        eh.putInt(32, shOff) // e_shoff
        eh.putShort(40, 52) // e_ehsize
        eh.putShort(46, 40) // e_shentsize
        eh.putShort(48, (secs.size + 1).toShort()) // e_shnum
        eh.putShort(50, 1) // e_shstrndx (.shstrtab is section 1)

        file.writeBytes(elfBytes)
        return file
    }

    private fun ByteArrayOutputStream.writeLe16(v: Int) {
        write(v and 0xff)
        write((v ushr 8) and 0xff)
    }

    private fun ByteArrayOutputStream.writeLe32(v: Int) {
        write(v and 0xff)
        write((v ushr 8) and 0xff)
        write((v ushr 16) and 0xff)
        write((v ushr 24) and 0xff)
    }
}
