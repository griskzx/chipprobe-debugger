package com.probers.debug.project

import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

internal object ElfChipCompatibilityChecker {
    fun problem(elf: File, chip: ChipTargetMemoryInfo, coreIndex: Int): String? {
        return try {
            RandomAccessFile(elf, "r").use { input ->
                val ident = input.readBytesAt(0, 16)
                require(ident.getInt(0) == 0x464c457f && ident.get(6).toInt() == 1)
                val wide = when (ident.get(4).toInt()) { 1 -> false; 2 -> true; else -> error("ELF class") }
                val order = when (ident.get(5).toInt()) {
                    1 -> ByteOrder.LITTLE_ENDIAN
                    2 -> ByteOrder.BIG_ENDIAN
                    else -> error("ELF byte order")
                }
                val header = input.readBytesAt(0, if (wide) 64 else 52, order)
                val machine = header.getShort(18).toInt() and 0xffff
                val core = chip.cores.getOrNull(coreIndex)
                if (core == null && chip.cores.isNotEmpty()) return message("tier1.elf.core", coreIndex, chip.chipName)
                val cpu = core?.substringAfterLast('(')?.trimEnd(')')?.lowercase(Locale.ROOT).orEmpty()
                val attributes = if (machine == 40 && !wide) armAttributes(input, header, order) else ArmAttributes()
                val hasFpu = attributes.fp || (machine == 40 && !wide && header.getInt(36) and 0x400 != 0)
                val arch = attributes.arch
                val firmware = when (machine) {
                    40 -> listOfNotNull("ARM", when (arch) {
                        11, 12 -> "Armv6-M"
                        13 -> "Armv7E-M"
                        16 -> "Armv8-M Baseline"
                        17 -> "Armv8-M Mainline"
                        21 -> "Armv8.1-M"
                        10 -> "Armv7"
                        else -> null
                    }, "FPU".takeIf { hasFpu }).joinToString(" / ")
                    243 -> "RISC-V"
                    94 -> "Xtensa"
                    183 -> "AArch64"
                    3, 62 -> "x86"
                    else -> "ELF e_machine=$machine"
                }
                val violatesCore = when {
                    cpu.startsWith("arm") && machine != 40 -> true
                    cpu.startsWith("riscv") && machine != 243 -> true
                    cpu.startsWith("xtensa") && machine != 94 -> true
                    cpu == "armv6m" -> (arch != null && arch !in 0..4 && arch !in setOf(9, 11, 12)) || hasFpu
                    cpu == "armv7m" -> (arch != null && arch >= 10 && arch !in setOf(10, 11, 12)) || hasFpu
                    cpu == "armv7em" -> arch in setOf(16, 17, 18, 19, 20, 21, 22)
                    else -> false
                }
                if (violatesCore) return message("tier1.elf.arch", firmware, chip.chipName, core.orEmpty())

                val start = header.address(if (wide) 32 else 28, wide)
                val entry = header.getShort(if (wide) 54 else 42).toInt() and 0xffff
                val count = header.getShort(if (wide) 56 else 44).toInt() and 0xffff
                val minSize = if (wide) 56 else 32
                require(count > 0 && entry >= minSize)
                val known = chip.programFlashExtents + chip.mappedRamRegions
                var loads = 0
                repeat(count) { index ->
                    val ph = input.readBytesAt(Math.addExact(start, index.toLong() * entry), minSize, order)
                    if (ph.getInt(0) != 1) return@repeat
                    loads++
                    val offset = ph.address(if (wide) 8 else 4, wide)
                    val fileSize = ph.address(if (wide) 32 else 16, wide)
                    val memSize = ph.address(if (wide) 40 else 20, wide)
                    require(fileSize <= memSize && (fileSize == 0L || offset <= input.length() - fileSize))
                    val physical = ph.address(if (wide) 24 else 12, wide)
                    val virtual = ph.address(if (wide) 16 else 8, wide)
                    if (known.isNotEmpty() && !fits(physical, fileSize, known)) {
                        return message("tier1.elf.load", chip.chipName, hex(physical), hex(Math.addExact(physical, fileSize)))
                    }
                    if (known.isNotEmpty() && !fits(virtual, memSize, known)) {
                        return message("tier1.elf.memory", chip.chipName, hex(virtual), hex(Math.addExact(virtual, memSize)))
                    }
                }
                require(loads > 0)
                null
            }
        } catch (_: IOException) {
            message("tier1.elf.invalid", elf.path)
        } catch (_: RuntimeException) {
            message("tier1.elf.invalid", elf.path)
        }
    }

    private fun fits(start: Long, length: Long, regions: List<ChipMemoryRegion>): Boolean {
        if (length == 0L) return true
        val end = Math.addExact(start, length)
        var covered = start
        for (region in regions.sortedBy { it.startAddress }) {
            if (region.startAddress > covered) break
            covered = maxOf(covered, region.endAddress)
            if (covered >= end) return true
        }
        return false
    }

    private fun hex(value: Long) = "0x" + value.toString(16).uppercase(Locale.ROOT)

    private fun RandomAccessFile.readBytesAt(offset: Long, size: Int,
                                            order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteBuffer {
        require(offset >= 0 && offset <= length() - size)
        seek(offset)
        return ByteBuffer.wrap(ByteArray(size).also(::readFully)).order(order)
    }

    private fun ByteBuffer.address(offset: Int, wide: Boolean): Long =
        (if (wide) getLong(offset) else Integer.toUnsignedLong(getInt(offset))).also { require(it >= 0) }

    private data class ArmAttributes(val arch: Int? = null, val fp: Boolean = false)

    private fun armAttributes(input: RandomAccessFile, header: ByteBuffer, order: ByteOrder): ArmAttributes {
        val start = header.address(32, false)
        val stride = header.getShort(46).toInt() and 0xffff
        val count = header.getShort(48).toInt() and 0xffff
        if (start == 0L || count == 0) return ArmAttributes()
        require(stride >= 40)
        for (index in 1 until count) {
            val section = input.readBytesAt(start + index.toLong() * stride, 40, order)
            if (section.getInt(4) != 0x70000003) continue
            val size = section.getInt(20)
            require(size in 1..1_048_576)
            return parseAttributes(input.readBytesAt(section.address(16, false), size, order))
        }
        return ArmAttributes()
    }

    private fun parseAttributes(data: ByteBuffer): ArmAttributes {
        require(data.get().toInt() == 'A'.code)
        var arch: Int? = null
        var fp = false
        while (data.hasRemaining()) {
            val end = boundedEnd(data)
            val vendorStart = data.position()
            skipString(data, end)
            val vendor = String(data.array(), vendorStart, data.position() - vendorStart - 1, Charsets.US_ASCII)
            while (vendor == "aeabi" && data.position() < end) {
                val start = data.position()
                val tag = uleb(data, end)
                val size = data.int
                require(size >= data.position() - start && size <= end - start)
                val limit = start + size
                if (tag == 1) while (data.position() < limit) {
                    when (val attribute = uleb(data, limit)) {
                        4, 5, 65, 67 -> skipString(data, limit)
                        32 -> { uleb(data, limit); skipString(data, limit) }
                        else -> if (attribute >= 32 && attribute % 2 == 1) skipString(data, limit) else {
                            val value = uleb(data, limit)
                            if (attribute == 6) arch = value
                            if (attribute in setOf(10, 27, 28) && value == 1) fp = true
                            if (attribute == 10 && value > 0) fp = true
                        }
                    }
                }
                data.position(limit)
            }
            data.position(end)
        }
        return ArmAttributes(arch, fp)
    }

    private fun boundedEnd(data: ByteBuffer): Int {
        val start = data.position()
        val size = data.int
        require(size in 5..(data.limit() - start))
        return start + size
    }

    private fun skipString(data: ByteBuffer, end: Int) {
        while (data.position() < end) if (data.get().toInt() == 0) return
        error("Unterminated string")
    }

    private fun uleb(data: ByteBuffer, end: Int): Int {
        var value = 0
        for (shift in 0..28 step 7) {
            require(data.position() < end)
            val b = data.get().toInt() and 0xff
            value = value or ((b and 0x7f) shl shift)
            if (b < 128) return value
        }
        error("Invalid ULEB128")
    }
}
