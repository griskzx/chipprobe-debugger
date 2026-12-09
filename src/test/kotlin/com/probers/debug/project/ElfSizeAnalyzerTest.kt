package com.probers.debug.project

import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.i18n.ChipProbeBundle.message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ElfSizeAnalyzerTest {
    @get:Rule
    val folder = TemporaryFolder()

    // Allocate payload for text, rodata, data and debug; NOBITS only uses a section header.
    private fun elf(is64: Boolean, extendedCount: Boolean = false): ByteArray {
        val header = if (is64) 64 else 52
        val entry = if (is64) 64 else 40
        val table = 256
        val count = 6
        val bytes = ByteBuffer.allocate(table + entry * count).order(ByteOrder.LITTLE_ENDIAN)
        fun word(offset: Int, value: Long) {
            if (is64) bytes.putLong(offset, value) else bytes.putInt(offset, value.toInt())
        }
        bytes.putInt(0, 0x464c457f)
        bytes.put(4, if (is64) 2 else 1)
        bytes.put(5, 1)
        bytes.put(6, 1)
        bytes.putInt(20, 1)
        word(if (is64) 40 else 32, table.toLong())
        bytes.putShort(if (is64) 52 else 40, header.toShort())
        bytes.putShort(if (is64) 58 else 46, entry.toShort())
        bytes.putShort(if (is64) 60 else 48, if (extendedCount) 0 else count.toShort())

        val size = if (is64) 32 else 20
        if (extendedCount) word(table + size, count.toLong())
        fun section(index: Int, type: Int, flags: Long, start: Int, length: Long) {
            val pos = table + entry * index
            bytes.putInt(pos + 4, type)
            word(pos + 8, flags)
            word(pos + (if (is64) 24 else 16), (header + start).toLong())
            word(pos + size, length)
        }
        section(1, 1, 6, 0, 64)
        section(2, 1, 2, 64, 16)
        section(3, 1, 3, 80, 8)
        section(4, 8, 3, 88, 32)
        section(5, 1, 0, 88, 64)
        return bytes.array()
    }

    @Test
    fun computesSectionSizesForBothClassesAndExtendedSectionCounts() {
        val image = folder.newFile("app")
        for (is64 in listOf(false, true)) {
            for (extended in listOf(false, true)) {
                image.writeBytes(elf(is64, extended))
                val summary = ElfSizeAnalyzer.analyze(image)
                assertEquals(ElfSizeSummary(80, 8, 32), summary)
                assertEquals(88, summary!!.flashBytes)
                assertEquals(40, summary.ramBytes)
            }
        }
    }

    @Test
    fun reportsLinkedRamByAllocatedSectionAddressesInBothElfClasses() {
        val image = folder.newFile("firmware")
        val sram = ChipMemoryRegion("RAM", 0x20000000, 0x20030000, 196608, "192 KiB")
        val ccm = ChipMemoryRegion("RAM", 0x10000000, 0x10010000, 65536, "64 KiB")
        for (is64 in listOf(false, true)) {
            val bytes = ByteBuffer.wrap(elf(is64)).order(ByteOrder.LITTLE_ENDIAN)
            fun address(section: Int, value: Int) {
                if (is64) bytes.putLong(256 + section * 64 + 16, value.toLong())
                else bytes.putInt(256 + section * 40 + 12, value)
            }
            address(1, 0x08000000)
            address(2, 0x08000040)
            address(3, 0x20000000) // initialized data
            address(4, 0x20000008) // NOBITS
            image.writeBytes(bytes.array())
            val regions = listOf(sram, ccm)
            val summary = ElfSizeAnalyzer.analyze(image, regions)!!
            assertEquals(mapOf(sram to 40L, ccm to 0L), summary.ramRegionUsage)
            val message = summary.formatSummary(2097152, 262144)
            assertTrue(message.contains("40 / 196608 B"))
            assertTrue(message.contains(com.probers.debug.i18n.ChipProbeBundle.message("elf.total.ram", 262144, "256 KiB")))
            address(1, 0x10000000) // code executing from CCM also occupies physical RAM
            image.writeBytes(bytes.array())
            assertEquals(mapOf(sram to 40L, ccm to 64L), ElfSizeAnalyzer.analyze(image, regions)!!.ramRegionUsage)
        }
    }

    // Retain a gap before .data and place SP below the end of the linker region. Neither a
    // section address nor the initial stack pointer represents the two declared RAM limits.
    private fun firmwareWithLinkerSymbols(is64: Boolean, origin: Int, withEnd: Boolean): ByteArray {
        val stride = if (is64) 64 else 40
        val symSize = if (is64) 24 else 16
        val symOffset = 256 + 8 * stride
        val strOffset = symOffset + 4 * symSize
        val strings = "\u0000_ram_start\u0000_ram_end\u0000_stack_start\u0000"
        val buf = ByteBuffer.wrap(elf(is64).copyOf(strOffset + strings.length)).order(ByteOrder.LITTLE_ENDIAN)
        fun word(at: Int, value: Int) {
            if (is64) buf.putLong(at, value.toLong()) else buf.putInt(at, value)
        }
        buf.putShort(if (is64) 60 else 48, 8)
        fun section(index: Int, type: Int, fileOffset: Int, size: Int) {
            val at = 256 + index * stride
            buf.putInt(at + 4, type)
            word(at + if (is64) 24 else 16, fileOffset)
            word(at + if (is64) 32 else 20, size)
        }
        section(6, 2, symOffset, 4 * symSize)
        section(7, 3, strOffset, strings.length)
        buf.putInt(256 + 6 * stride + if (is64) 40 else 24, 7)
        word(256 + 6 * stride + if (is64) 56 else 36, symSize)
        buf.position(strOffset)
        buf.put(strings.toByteArray(Charsets.US_ASCII))
        fun symbol(index: Int, name: String, address: Int, defined: Boolean = true) {
            val pos = symOffset + index * symSize
            buf.putInt(pos, strings.indexOf(name))
            buf.put(pos + if (is64) 4 else 12, 0x10)
            buf.putShort(pos + if (is64) 6 else 14, if (defined) 0xfff1.toShort() else 0)
            word(pos + if (is64) 8 else 4, address)
        }
        symbol(1, "_stack_start", 0x20020000)
        symbol(2, "_ram_start", origin)
        symbol(3, "_ram_end", 0x20030000, withEnd)
        word(256 + 3 * stride + if (is64) 16 else 12, origin + 64)
        word(256 + 4 * stride + if (is64) 16 else 12, origin + 72)
        return buf.array()
    }

    @Test
    fun linkedRamFollowsFinalElfSymbolsAcrossFeaturesAndKeepsPhysicalChipCapacity() {
        val image = folder.newFile("same-bin")
        val physical = listOf(
            ChipMemoryRegion("RAM", 0x20000000, 0x20030000, 196608, "192 KiB"),
            ChipMemoryRegion("RAM", 0x10000000, 0x10010000, 65536, "64 KiB")
        )
        for (is64 in listOf(false, true)) {
            for (base in listOf(0x20000000, 0x20010000)) {
                image.writeBytes(firmwareWithLinkerSymbols(is64, base, withEnd = true))
                val summary = ElfSizeAnalyzer.analyze(image, physical)!!
                val capacity = (0x20030000 - base).toLong()
                assertEquals(physical[0].slice(base.toLong(), 0x20030000), summary.linkedRam)
                assertEquals(40L, summary.linkedRamBytes)
                val formatted = summary.formatSummary()
                assertTrue(formatted.contains(message("elf.linked.ram").format(base) + "40 / $capacity B"))
                assertTrue(formatted.contains(message("elf.total.ram", 262144, "256 KiB")))
                assertEquals(summary.linkedRam, ElfSizeAnalyzer.analyze(image)!!.linkedRam)
            }
            image.writeBytes(firmwareWithLinkerSymbols(is64, 0x20010000, withEnd = false))
            val partial = ElfSizeAnalyzer.analyze(image, physical)!!
            assertNull(partial.linkedRam)
            assertTrue(partial.formatSummary().contains(message("elf.bank.ram").format(0x20000000)))
        }
    }

    @Test
    fun readsLargeBssSizesWithoutAllocatingSectionContents() {
        val image = folder.newFile("sparse-bss")
        for (is64 in listOf(false, true)) {
            val buffer = ByteBuffer.wrap(elf(is64)).order(ByteOrder.LITTLE_ENDIAN)
            val size = if (is64) 0x1_0000_1234L else 0x8000_1234L
            if (is64) buffer.putLong(256 + 4 * 64 + 32, size)
            else buffer.putInt(256 + 4 * 40 + 20, size.toInt())
            image.writeBytes(buffer.array())
            assertEquals(size, ElfSizeAnalyzer.analyze(image)!!.bssBytes)
        }
    }

    @Test
    fun rejectsInvalidEncodingTruncatedTablesAndImpossibleSizes() {
        val image = folder.newFile("malformed")
        val valid = elf(true)
        for (bytes in listOf(
            valid.copyOf().apply { this[0] = 0 },
            valid.copyOf().apply { this[4] = 3 },
            valid.copyOf().apply { this[5] = 2 },
            valid.copyOf(20), valid.copyOf(valid.size - 1),
            valid.copyOf().apply { ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putLong(40, Long.MAX_VALUE) },
            valid.copyOf().apply {
                ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putLong(256 + 64 + 32, Long.MAX_VALUE)
            },
            valid.copyOf().apply {
                ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putLong(256 + 4 * 64 + 32, Long.MAX_VALUE)
            }
        )) {
            image.writeBytes(bytes)
            assertNull(ElfSizeAnalyzer.analyze(image))
        }
        assertNull(ElfSizeAnalyzer.analyze(folder.root.resolve("missing")))
    }

    @Test
    fun formatsCapacitiesIndependentlyInBytes() {
        val summary = ElfSizeSummary(80, 8, 32)
        assertEquals("Flash 88 / 160 B (55.0%) | RAM 40 / 80 B (50.0%) (text 80 B, data 8 B, bss 32 B)",
            summary.formatSummary(160, 80))
        assertEquals("Flash 88 B | RAM 40 B (text 80 B, data 8 B, bss 32 B)", summary.formatSummary(null, 0))
    }
}
