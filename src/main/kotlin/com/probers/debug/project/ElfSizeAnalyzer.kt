package com.probers.debug.project

import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.ChipMemoryRegion
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class ElfSizeSummary @JvmOverloads constructor(
    val textBytes: Long, val dataBytes: Long, val bssBytes: Long,
    val ramRegionUsage: Map<ChipMemoryRegion, Long> = emptyMap(),
    val linkedRam: ChipMemoryRegion? = null,
    val linkedRamBytes: Long = 0
) {
    val flashBytes: Long get() = textBytes + dataBytes
    val ramBytes: Long get() = dataBytes + bssBytes

    fun formatSummary(flashCapacityBytes: Long? = null, ramCapacityBytes: Long? = null): String {
        fun usage(bytes: Long, capacity: Long?): String {
            if (capacity == null || capacity <= 0) return "$bytes B"
            return String.format(Locale.ROOT, "%d / %d B (%.1f%%)", bytes, capacity, 100.0 * bytes / capacity)
        }
        val sections = "(text $textBytes B, data $dataBytes B, bss $bssBytes B)"
        if (ramRegionUsage.isEmpty() && linkedRam == null) {
            return "Flash ${usage(flashBytes, flashCapacityBytes)} | RAM ${usage(ramBytes, ramCapacityBytes)} $sections"
        }
        val usedRegions = ramRegionUsage.filterValues { it > 0L }
        return buildString {
            append("Flash ${usage(flashBytes, flashCapacityBytes)} $sections")
            if (linkedRam != null) {
                append(message("elf.linked.ram").format(linkedRam.startAddress))
                append(usage(linkedRamBytes, linkedRam.sizeBytes))
                append(" [${linkedRam.displaySize}]")
            }
            for ((region, used) in usedRegions) {
                if (linkedRam != null && linkedRam.startAddress >= region.startAddress &&
                    linkedRam.endAddress <= region.endAddress && used == linkedRamBytes) continue
                append(message("elf.bank.ram").format(region.startAddress))
                append(usage(used, region.sizeBytes))
                append(" [${region.displaySize}]")
            }
            if (usedRegions.isEmpty() && linkedRam == null) append(message("elf.no.ram"))
            val total = if (ramRegionUsage.isEmpty()) ramCapacityBytes else ramRegionUsage.keys.sumOf { it.sizeBytes }
            if (total != null && total > 0) append(message("elf.total.ram", total, ChipMemoryRegion.formatSize(total)))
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
        // A physical SRAM bank can contain a smaller linker MEMORY range. Section VMAs alone
        // cannot distinguish reserved space at the start/end of a bank from unused space.
        val linkedRam = readLinkedRamBounds(file, is64, sectionOffset, entrySize, count)
        val ramUsage = (ramRegions + listOfNotNull(linkedRam)).associateWith { 0L }.toMutableMap()
        for (index in 1 until count) {
            file.seek(sectionOffset + index * entrySize)
            file.readFully(bytes, 0, sectionSize)
            val type = buffer.getInt(4)
            val flags = word(8)
            if (type == 0 || flags and 2L == 0L) continue // Skip unused slots and sections without SHF_ALLOC.
            val size = word(sizeOffset)
            if (size < 0) return null
            if (size > 0 && ramUsage.isNotEmpty()) {
                // sh_addr is the run-time VMA, including for initialized data copied from Flash.
                val start = word(if (is64) 16 else 12)
                if (start >= 0) {
                    val end = Math.addExact(start, size)
                    for (region in ramUsage.keys) {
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
        return ElfSizeSummary(text, data, bss, ramRegions.associateWith(ramUsage::getValue),
            linkedRam, linkedRam?.let(ramUsage::getValue) ?: 0)
    }

    /** cortex-m-rt linker symbols, when present, travel with the exact ELF (including custom ELFs). */
    private fun readLinkedRamBounds(file: RandomAccessFile, is64: Boolean, sections: Long, stride: Int, count: Long): ChipMemoryRegion? {
        val header = ByteBuffer.allocate(if (is64) 64 else 40).order(ByteOrder.LITTLE_ENDIAN)
        val entrySize = if (is64) 24 else 16
        val offsetField = if (is64) 24 else 16
        val sizeField = if (is64) 32 else 20
        fun word(field: Int) = if (is64) header.getLong(field) else Integer.toUnsignedLong(header.getInt(field))
        fun readHeader(index: Long) {
            file.seek(sections + index * stride)
            file.readFully(header.array())
        }
        val fileSize = file.length()
        fun inFile(offset: Long, size: Long) = offset >= 0 && size >= 0 && offset <= fileSize && size <= fileSize - offset

        for (index in 1 until count) {
            readHeader(index)
            if (header.getInt(4) != 2 || word(if (is64) 56 else 36) != entrySize.toLong()) continue // SHT_SYMTAB
            val symbols = word(offsetField)
            val length = word(sizeField)
            val namesIndex = Integer.toUnsignedLong(header.getInt(if (is64) 40 else 24))
            if (!inFile(symbols, length) || length % entrySize != 0L || namesIndex !in 1 until count) continue
            readHeader(namesIndex)
            val names = word(offsetField)
            val namesLength = word(sizeField)
            if (header.getInt(4) != 3 || !inFile(names, namesLength)) continue // SHT_STRTAB

            // Read in bounded blocks. Only global absolute symbols can declare these linker limits.
            val block = ByteBuffer.allocate(512 * entrySize).order(ByteOrder.LITTLE_ENDIAN)
            val nameBytes = ByteArray("_ram_start".length + 1)
            var start: Long? = null
            var end: Long? = null
            var offset = 0L
            while (offset < length) {
                val bytes = minOf(block.capacity().toLong(), length - offset).toInt()
                file.seek(symbols + offset)
                file.readFully(block.array(), 0, bytes)
                offset += bytes
                for (pos in 0 until bytes step entrySize) {
                    val sectionIndex = block.getShort(pos + if (is64) 6 else 14).toInt() and 0xffff
                    val binding = (block.get(pos + if (is64) 4 else 12).toInt() and 0xff) ushr 4
                    if (sectionIndex != 0xfff1 || binding !in 1..2) continue // SHN_ABS, GLOBAL or WEAK
                    val nameOffset = Integer.toUnsignedLong(block.getInt(pos))
                    if (nameOffset >= namesLength) continue
                    val nameSize = minOf(nameBytes.size.toLong(), namesLength - nameOffset).toInt()
                    file.seek(names + nameOffset)
                    file.readFully(nameBytes, 0, nameSize)
                    val nul = (0 until nameSize).firstOrNull { nameBytes[it] == 0.toByte() } ?: continue
                    val value = if (is64) block.getLong(pos + 8) else Integer.toUnsignedLong(block.getInt(pos + 4))
                    when (String(nameBytes, 0, nul, Charsets.US_ASCII)) {
                        "_ram_start" -> start = value
                        "_ram_end" -> end = value
                    }
                }
            }
            if (start != null && end != null && start >= 0 && end > start) {
                return ChipMemoryRegion("RAM", start, end, end - start, ChipMemoryRegion.formatSize(end - start))
            }
        }
        return null
    }
}
