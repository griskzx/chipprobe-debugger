package com.probers.debug.project

import com.probers.debug.model.ChipMemoryRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Builds a realistic 32-bit embedded ELF with PT_LOAD segments (distinct LMA/VMA for .data) and flip-link symbols. */
    private fun embeddedFlipLinkElf(flashOrigin: Int, ramOrigin: Int, ramLength: Int): ByteArray {
        val ehdrSize = 52
        val phdrSize = 32
        val phCount = 3 // PT_LOAD #0: text+rodata in FLASH; #1: .data (VMA=RAM top, LMA=FLASH); #2: .bss (VMA=RAM top)
        val phOffset = ehdrSize
        val payloadOffset = phOffset + phCount * phdrSize // 52 + 96 = 148
        val textSize = 1400
        val dataSize = 24
        val bssSize = 108

        val dataLma = flashOrigin + textSize
        val dataVma = ramOrigin + ramLength - dataSize - bssSize
        val bssVma = dataVma + dataSize

        val shCount = 7 // 0=NULL, 1=.text, 2=.data, 3=.bss, 4=.debug_info, 5=.symtab, 6=.strtab
        val shdrSize = 40
        val symSize = 16
        val strings = "\u0000_stack_end\u0000_stack_start\u0000_ram_end\u0000__sdata\u0000__sbss\u0000"
        val symCount = 6
        val symOffset = payloadOffset + textSize + dataSize
        val strOffset = symOffset + symCount * symSize
        val shOffset = ((strOffset + strings.length + 3) / 4) * 4
        val totalSize = shOffset + shCount * shdrSize

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0, 0x464c457f)
        buf.put(4, 1) // 32-bit
        buf.put(5, 1) // little-endian
        buf.put(6, 1) // ELF version
        buf.putInt(20, 1)
        buf.putInt(28, phOffset)
        buf.putInt(32, shOffset)
        buf.putShort(40, ehdrSize.toShort())
        buf.putShort(42, phdrSize.toShort())
        buf.putShort(44, phCount.toShort())
        buf.putShort(46, shdrSize.toShort())
        buf.putShort(48, shCount.toShort())

        fun phdr(idx: Int, off: Int, vaddr: Int, paddr: Int, fileSz: Int, memSz: Int) {
            val p = phOffset + idx * phdrSize
            buf.putInt(p + 0, 1) // PT_LOAD
            buf.putInt(p + 4, off)
            buf.putInt(p + 8, vaddr)
            buf.putInt(p + 12, paddr)
            buf.putInt(p + 16, fileSz)
            buf.putInt(p + 20, memSz)
        }
        phdr(0, payloadOffset, flashOrigin, flashOrigin, textSize, textSize)
        phdr(1, payloadOffset + textSize, dataVma, dataLma, dataSize, dataSize)
        phdr(2, payloadOffset + textSize + dataSize, bssVma, bssVma, 0, bssSize)

        fun shdr(idx: Int, type: Int, flags: Int, addr: Int, off: Int, size: Int, link: Int = 0, entsize: Int = 0) {
            val p = shOffset + idx * shdrSize
            buf.putInt(p + 4, type)
            buf.putInt(p + 8, flags)
            buf.putInt(p + 12, addr)
            buf.putInt(p + 16, off)
            buf.putInt(p + 20, size)
            buf.putInt(p + 24, link)
            buf.putInt(p + 36, entsize)
        }
        shdr(1, 1, 6, flashOrigin, payloadOffset, textSize) // .text (SHF_ALLOC | SHF_EXECINSTR)
        shdr(2, 1, 3, dataVma, payloadOffset + textSize, dataSize) // .data (SHF_WRITE | SHF_ALLOC)
        shdr(3, 8, 3, bssVma, payloadOffset + textSize + dataSize, bssSize) // .bss (SHT_NOBITS)
        shdr(4, 1, 0, 0, payloadOffset, 16) // non-alloc debug section
        shdr(5, 2, 0, 0, symOffset, symCount * symSize, link = 6, entsize = symSize)
        shdr(6, 3, 0, 0, strOffset, strings.length)

        buf.position(strOffset)
        buf.put(strings.toByteArray(Charsets.US_ASCII))

        fun sym(idx: Int, name: String, value: Int, shndx: Int) {
            val p = symOffset + idx * symSize
            buf.putInt(p + 0, strings.indexOf(name))
            buf.putInt(p + 4, value)
            buf.put(p + 12, 0x10) // STB_GLOBAL
            buf.putShort(p + 14, shndx.toShort())
        }
        sym(1, "_stack_end", ramOrigin, 0xfff1)
        sym(2, "_stack_start", dataVma, 0xfff1)
        sym(3, "_ram_end", ramOrigin + ramLength, 0xfff1)
        sym(4, "__sdata", dataVma, 2)
        sym(5, "__sbss", bssVma, 3)

        return buf.array()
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
            val formatted = summary.formatSummary(2097152, 262144)
            assertTrue(formatted.contains("0x20000000"))
            assertTrue(formatted.contains("40 B"))
            assertTrue(formatted.contains("196608 B (192 KiB)"))
            assertTrue(formatted.contains("262144 B (256 KiB)"))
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
                assertTrue(formatted.contains("RAM (ELF)"))
                assertTrue(formatted.contains(String.format("0x%08X", base)))
                assertTrue(formatted.contains("$capacity B"))
                assertTrue(formatted.contains("262144 B (256 KiB)"))
                assertEquals(summary.linkedRam, ElfSizeAnalyzer.analyze(image)!!.linkedRam)
            }
            image.writeBytes(firmwareWithLinkerSymbols(is64, 0x20010000, withEnd = false))
            val partial = ElfSizeAnalyzer.analyze(image, physical)!!
            assertNull(partial.linkedRam)
            val partialFormatted = partial.formatSummary()
            assertTrue(partialFormatted.contains("0x20000000"))
            assertTrue(partialFormatted.contains("196608 B (192 KiB)"))
        }
    }

    @Test
    fun validatesPartitionedLinkerScriptAndHandlesFlipLinkLmaAndSymbols() {
        val image = folder.newFile("app-partitioned")
        image.writeBytes(embeddedFlipLinkElf(flashOrigin = 0x0800_6800, ramOrigin = 0x2000_0000, ramLength = 36 * 1024))
        val physicalRam = listOf(ChipMemoryRegion("RAM", 0x2000_0000, 0x2000_9000, 36864, "36 KiB"))

        val staleBootLayout = LinkerScriptLayout(
            "link/boot/memory.x",
            listOf(
                LinkerMemoryRegion("FLASH", "", 0x0800_0000, 26 * 1024),
                LinkerMemoryRegion("RAM", "", 0x2000_0000, 36 * 1024)
            )
        )
        val appLayout = LinkerScriptLayout(
            "link/app/memory.x",
            listOf(
                LinkerMemoryRegion("FLASH", "", 0x0800_6800, 84 * 1024),
                LinkerMemoryRegion("RAM", "", 0x2000_0000, 36 * 1024)
            )
        )

        // Even if the boot layout appears first, ELF address validation rejects it and selects link/app/memory.x!
        val summary = ElfSizeAnalyzer.analyze(image, physicalRam, listOf(staleBootLayout, appLayout))!!
        assertEquals("link/app/memory.x", summary.linkerSourceLabel)
        assertEquals(1424L, summary.linkerRegionUsage[appLayout.regions[0]]) // text 1400 + .data LMA 24
        assertEquals(132L, summary.linkerRegionUsage[appLayout.regions[1]])  // .data VMA 24 + .bss 108
        // Also detects flip-link RAM bounds directly from ELF symbols (_stack_end .. _ram_end).
        assertEquals(ChipMemoryRegion("RAM", 0x2000_0000, 0x2000_9000, 36864, "36 KiB"), summary.linkedRam)
        assertEquals(132L, summary.linkedRamBytes)

        val table = summary.formatSummary(flashCapacityBytes = 131072, ramCapacityBytes = 36864)
        assertTrue(table.startsWith("Region"))
        assertFalse(table.contains("link/app/memory.x"))
        assertTrue(table.contains("0x08006800"))
        assertTrue(table.contains("1424 B"))
        assertTrue(table.contains("86016 B (84 KiB)"))
        assertTrue(table.contains("1.7%")) // 1424 / 86016 = 1.655% -> 1.7% (NOT 1.1% of 128 KiB!)
        assertTrue(table.contains("132 B"))
        assertTrue(table.contains("36864 B (36 KiB)"))
        assertTrue(table.contains("0.4%"))
        assertTrue(table.contains("Sections: text 1400 B, data 24 B, bss 108 B"))
        assertTrue(table.contains("Chip physical: Flash 131072 B (128 KiB), RAM 36864 B (36 KiB)"))

        // Verify monospace table rows (header, separators, FLASH, RAM) share identical width with wider spacing.
        val nonBlankTableLines = table.lines().takeWhile { !it.startsWith("Sections:") }.filter { it.isNotEmpty() }
        assertEquals(5, nonBlankTableLines.size)
        assertTrue(nonBlankTableLines.map { it.length }.distinct().size == 1)
        assertTrue(nonBlankTableLines[0].contains("    "))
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
    fun formatsMonospaceTableWithOrWithoutCapacities() {
        val summary = ElfSizeSummary(80, 8, 32)
        val withCap = summary.formatSummary(160, 80)
        assertTrue(withCap.contains("FLASH"))
        assertTrue(withCap.contains("88 B"))
        assertTrue(withCap.contains("160 B"))
        assertTrue(withCap.contains("55.0%"))
        assertTrue(withCap.contains("RAM"))
        assertTrue(withCap.contains("40 B"))
        assertTrue(withCap.contains("80 B"))
        assertTrue(withCap.contains("50.0%"))
        assertTrue(withCap.contains("Sections: text 80 B, data 8 B, bss 32 B"))
        assertTrue(withCap.contains("Chip physical: Flash 160 B, RAM 80 B"))

        val withoutCap = summary.formatSummary(null, 0)
        assertTrue(withoutCap.contains("88 B"))
        assertTrue(withoutCap.contains("40 B"))
        assertTrue(withoutCap.contains("-"))
    }
}
