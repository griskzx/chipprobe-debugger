package com.probers.debug.project

import com.probers.debug.model.ChipMemoryRegion
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class ElfSizeSummary @JvmOverloads constructor(
    val textBytes: Long, val dataBytes: Long, val bssBytes: Long,
    val ramRegionUsage: Map<ChipMemoryRegion, Long> = emptyMap()
) {
    val flashBytes: Long get() = textBytes + dataBytes
    val ramBytes: Long get() = dataBytes + bssBytes

    fun formatSummary(flashCapacityBytes: Long? = null, ramCapacityBytes: Long? = null): String {
        fun usage(bytes: Long, capacity: Long?): String {
            if (capacity == null || capacity <= 0) return "$bytes B"
            return String.format(Locale.ROOT, "%d / %d B (%.1f%%)", bytes, capacity, 100.0 * bytes / capacity)
        }
        val sections = "(text $textBytes B, data $dataBytes B, bss $bssBytes B)"
        if (ramRegionUsage.isEmpty()) {
            return "Flash ${usage(flashBytes, flashCapacityBytes)} | RAM ${usage(ramBytes, ramCapacityBytes)} $sections"
        }
        val usedRegions = ramRegionUsage.filterValues { it > 0L }
        return buildString {
            append("Flash ${usage(flashBytes, flashCapacityBytes)} $sections")
            for ((region, used) in usedRegions) {
                append("\n链接 RAM @ 0x%08X: ".format(region.startAddress))
                append(usage(used, region.sizeBytes))
                append(" [${region.displaySize}]")
            }
            if (usedRegions.isEmpty()) append("\nELF 在已知 RAM 区域内的分配量: 0 B")
            val total = ramRegionUsage.keys.sumOf { it.sizeBytes }
            append("\n芯片总 RAM: $total B (${ChipMemoryRegion.formatSize(total)})")
        }
    }
}

object ElfSizeAnalyzer {
    @JvmOverloads
    fun analyze(elfFile: File, ramRegions: List<ChipMemoryRegion> = emptyList()): ElfSizeSummary? = try {
        RandomAccessFile(elfFile, "r").use { readSections(it, ramRegions) }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: ArithmeticException) {
        null // The section sizes or their totals do not fit in a signed Long.
    }

    private fun readSections(file: RandomAccessFile, ramRegions: List<ChipMemoryRegion>): ElfSizeSummary? {
        val buffer = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val bytes = buffer.array()
        file.readFully(bytes, 0, 16)
        if (buffer.getInt(0) != 0x464c457f || bytes[5].toInt() != 1 || bytes[6].toInt() != 1) return null
        val is64 = when (bytes[4].toInt()) {
            1 -> false
            2 -> true
            else -> return null
        }
        val headerSize = if (is64) 64 else 52
        val sectionSize = if (is64) 64 else 40
        file.readFully(bytes, 16, headerSize - 16)
        if (buffer.getInt(20) != 1) return null
        fun word(offset: Int): Long =
            if (is64) buffer.getLong(offset) else Integer.toUnsignedLong(buffer.getInt(offset))

        val sectionOffset = word(if (is64) 40 else 32)
        val entrySize = buffer.getShort(if (is64) 58 else 46).toInt() and 0xffff
        var count = (buffer.getShort(if (is64) 60 else 48).toInt() and 0xffff).toLong()
        val fileSize = file.length()
        if (entrySize < sectionSize || sectionOffset < headerSize || sectionOffset > fileSize - entrySize) return null
        val sizeOffset = if (is64) 32 else 20
        if (count == 0L) {
            // ELF extended numbering stores the actual count in section zero's sh_size.
            file.seek(sectionOffset)
            file.readFully(bytes, 0, sectionSize)
            count = word(sizeOffset)
        }
        if (count <= 0 || count > (fileSize - sectionOffset) / entrySize) return null

        var text = 0L
        var data = 0L
        var bss = 0L
        val ramUsage = ramRegions.associateWith { 0L }.toMutableMap()
        for (index in 1 until count) {
            file.seek(sectionOffset + index * entrySize)
            file.readFully(bytes, 0, sectionSize)
            val type = buffer.getInt(4)
            val flags = word(8)
            if (type == 0 || flags and 2L == 0L) continue // Skip unused slots and sections without SHF_ALLOC.
            val size = word(sizeOffset)
            if (size < 0) return null
            if (size > 0 && ramRegions.isNotEmpty()) {
                // sh_addr is the run-time VMA, including for initialized data copied from Flash.
                val start = word(if (is64) 16 else 12)
                if (start >= 0) {
                    val end = Math.addExact(start, size)
                    for (region in ramRegions) {
                        val overlap = minOf(end, region.endAddress) - maxOf(start, region.startAddress)
                        if (overlap > 0) ramUsage[region] = Math.addExact(ramUsage.getValue(region), overlap)
                    }
                }
            }
            if (type == 8) { // SHT_NOBITS occupies RAM only.
                bss = Math.addExact(bss, size)
                continue
            }
            val offset = word(if (is64) 24 else 16)
            if (offset < 0 || offset > fileSize || size > fileSize - offset) return null
            if (flags and 1L != 0L && flags and 4L == 0L) {
                data = Math.addExact(data, size)
            } else {
                text = Math.addExact(text, size) // Executable code, vectors, read-only data, etc.
            }
        }
        Math.addExact(text, data)
        Math.addExact(data, bss)
        return ElfSizeSummary(text, data, bss, ramUsage)
    }
}
