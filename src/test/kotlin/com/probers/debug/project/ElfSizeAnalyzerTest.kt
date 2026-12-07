package com.probers.debug.project

import com.probers.debug.model.ChipMemoryRegion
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
            assertTrue(message.contains("芯片总 RAM: 262144 B (256 KiB)"))
            address(1, 0x10000000) // code executing from CCM also occupies physical RAM
            image.writeBytes(bytes.array())
            assertEquals(mapOf(sram to 40L, ccm to 64L), ElfSizeAnalyzer.analyze(image, regions)!!.ramRegionUsage)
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
