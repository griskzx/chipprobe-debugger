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
    val textBytes: Long,
    val dataBytes: Long,
    val bssBytes: Long,
    val ramRegionUsage: Map<ChipMemoryRegion, Long> = emptyMap(),
    val linkedRam: ChipMemoryRegion? = null,
    val linkedRamBytes: Long = 0,
    val linkedFlash: ChipMemoryRegion? = null,
    val linkedFlashBytes: Long = 0,
    val linkerSourceLabel: String? = null,
    val linkerRegionUsage: Map<LinkerMemoryRegion, Long> = emptyMap()
) {
    val flashBytes: Long get() = textBytes + dataBytes
    val ramBytes: Long get() = dataBytes + bssBytes

    private data class TableRow(
        val region: String,
        val origin: String,
        val used: String,
        val size: String,
        val usage: String
    )

    @JvmOverloads
    fun formatSummary(
        flashCapacityBytes: Long? = null,
        ramCapacityBytes: Long? = null,
        flashRegions: List<ChipMemoryRegion> = emptyList()
    ): String {
        val rows = buildList {
            if (linkerRegionUsage.isNotEmpty()) {
                for ((region, used) in linkerRegionUsage) {
                    add(
                        TableRow(
                            region = region.name,
                            origin = formatAddress(region.startAddress),
                            used = "$used B",
                            size = formatCapacity(region.sizeBytes),
                            usage = formatPercent(used, region.sizeBytes)
                        )
                    )
                }
            } else {
                val primaryFlash = linkedFlash ?: flashRegions.firstOrNull()
                val flashUsed = if (linkedFlash != null) linkedFlashBytes else flashBytes
                val flashCap = linkedFlash?.sizeBytes ?: flashCapacityBytes
                add(
                    TableRow(
                        region = if (linkedFlash != null) "FLASH (ELF)" else "FLASH",
                        origin = primaryFlash?.let { formatAddress(it.startAddress) } ?: "-",
                        used = "$flashUsed B",
                        size = formatCapacity(flashCap),
                        usage = formatPercent(flashUsed, flashCap)
                    )
                )

                val usedPhysicalRams = ramRegionUsage.filterValues { it > 0L }
                if (linkedRam != null) {
                    add(
                        TableRow(
                            region = "RAM (ELF)",
                            origin = formatAddress(linkedRam.startAddress),
                            used = "$linkedRamBytes B",
                            size = formatCapacity(linkedRam.sizeBytes),
                            usage = formatPercent(linkedRamBytes, linkedRam.sizeBytes)
                        )
                    )
                }
                for ((region, used) in usedPhysicalRams) {
                    if (linkedRam != null && linkedRam.startAddress >= region.startAddress &&
                        linkedRam.endAddress <= region.endAddress && used == linkedRamBytes
                    ) continue
                    add(
                        TableRow(
                            region = "RAM",
                            origin = formatAddress(region.startAddress),
                            used = "$used B",
                            size = formatCapacity(region.sizeBytes),
                            usage = formatPercent(used, region.sizeBytes)
                        )
                    )
                }
                if (usedPhysicalRams.isEmpty() && linkedRam == null) {
                    val fallbackRam = ramRegionUsage.keys.firstOrNull()
                    val ramUsed = if (ramRegionUsage.isEmpty()) ramBytes else 0L
                    val ramCap = fallbackRam?.sizeBytes ?: ramCapacityBytes
                    add(
                        TableRow(
                            region = "RAM",
                            origin = fallbackRam?.let { formatAddress(it.startAddress) } ?: "-",
                            used = "$ramUsed B",
                            size = formatCapacity(ramCap),
                            usage = formatPercent(ramUsed, ramCap)
                        )
                    )
                }
            }
        }

        val headerTitle = when {
            linkerRegionUsage.isNotEmpty() ->
                message("elf.table.title.linker", linkerSourceLabel ?: "memory.x")
            linkedRam != null || linkedFlash != null ->
                message("elf.table.title.elf")
            else ->
                message("elf.table.title.chip")
        }

        val header = TableRow("Region", "Origin", "Used", "Size", "Usage")
        val allRows = listOf(header) + rows
        val wRegion = allRows.maxOf { it.region.length }.coerceAtLeast(10)
        val wOrigin = allRows.maxOf { it.origin.length }.coerceAtLeast(10)
        val wUsed = allRows.maxOf { it.used.length }.coerceAtLeast(8)
        val wSize = allRows.maxOf { it.size.length }.coerceAtLeast(10)
        val wUsage = allRows.maxOf { it.usage.length }.coerceAtLeast(6)

        fun formatRow(r: TableRow): String = buildString {
            append(r.region.padEnd(wRegion))
            append("  ")
            append(r.origin.padStart(wOrigin))
            append("  ")
            append(r.used.padStart(wUsed))
            append("  ")
            append(r.size.padStart(wSize))
            append("  ")
            append(r.usage.padStart(wUsage))
        }

        val sepWidth = wRegion + wOrigin + wUsed + wSize + wUsage + 8
        val separator = "-".repeat(sepWidth)

        val totalChipRam = if (ramRegionUsage.isEmpty()) ramCapacityBytes else ramRegionUsage.keys.sumOf { it.sizeBytes }
        val physicalParts = buildList {
            if (flashCapacityBytes != null && flashCapacityBytes > 0) {
                add("Flash ${formatCapacity(flashCapacityBytes)}")
            }
            if (totalChipRam != null && totalChipRam > 0) {
                add("RAM ${formatCapacity(totalChipRam)}")
            }
        }

        return buildString {
            appendLine(headerTitle)
            appendLine(formatRow(header))
            appendLine(separator)
            for (row in rows) {
                appendLine(formatRow(row))
            }
            appendLine(separator)
            append(message("elf.table.sections", textBytes, dataBytes, bssBytes))
            if (physicalParts.isNotEmpty()) {
                append('\n')
                append(message("elf.table.physical", physicalParts.joinToString(", ")))
            }
        }
    }

    private fun formatAddress(address: Long): String =
        if (address > 0xffff_ffffL) String.format(Locale.ROOT, "0x%016X", address)
        else String.format(Locale.ROOT, "0x%08X", address)

    private fun formatCapacity(capacity: Long?): String {
        if (capacity == null || capacity <= 0L) return "-"
        val human = ChipMemoryRegion.formatSize(capacity)
        return if (human == "$capacity B") human else "$capacity B ($human)"
    }

    private fun formatPercent(used: Long, capacity: Long?): String {
        if (capacity == null || capacity <= 0L) return "-"
        return String.format(Locale.ROOT, "%.1f%%", 100.0 * used / capacity)
    }
}

object ElfSizeAnalyzer {
    private data class LoadSegment(
        val offset: Long,
        val vaddr: Long,
        val paddr: Long,
        val fileSize: Long,
        val memSize: Long
    )

    private data class AllocatedSection(
        val vma: Long,
        val lma: Long,
        val size: Long,
        val isNobits: Boolean
    )

    private data class ElfLinkerBounds(
        val ram: ChipMemoryRegion? = null,
        val flash: ChipMemoryRegion? = null
    )

    @JvmOverloads
    fun analyze(
        elfFile: File,
        ramRegions: List<ChipMemoryRegion> = emptyList(),
        candidateLayouts: List<LinkerScriptLayout> = emptyList()
    ): ElfSizeSummary? = try {
        RandomAccessFile(elfFile, "r").use { readSections(it, ramRegions, candidateLayouts) }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: ArithmeticException) {
        null // The section sizes or their totals do not fit in a signed Long.
    }

    private fun readSections(
        file: RandomAccessFile,
        ramRegions: List<ChipMemoryRegion>,
        candidateLayouts: List<LinkerScriptLayout>
    ): ElfSizeSummary? {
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

        val phOffset = word(if (is64) 32 else 28)
        val phEntrySize = buffer.getShort(if (is64) 54 else 42).toInt() and 0xffff
        val phCount = buffer.getShort(if (is64) 56 else 44).toInt() and 0xffff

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

        val loadSegments = readLoadSegments(file, is64, phOffset, phEntrySize, phCount, fileSize)

        var text = 0L
        var data = 0L
        var bss = 0L
        val allocatedSections = mutableListOf<AllocatedSection>()

        val linkerBounds = readLinkerBounds(file, is64, sectionOffset, entrySize, count)
        val linkedRam = linkerBounds.ram
        val linkedFlash = linkerBounds.flash
        val ramUsage = (ramRegions + listOfNotNull(linkedRam)).associateWith { 0L }.toMutableMap()
        var linkedFlashUsed = 0L

        for (index in 1 until count) {
            file.seek(sectionOffset + index * entrySize)
            file.readFully(bytes, 0, sectionSize)
            val type = buffer.getInt(4)
            val flags = word(8)
            if (type == 0 || flags and 2L == 0L) continue // Skip unused slots and sections without SHF_ALLOC.
            val size = word(sizeOffset)
            if (size < 0) return null
            val vma = word(if (is64) 16 else 12)
            val isNobits = (type == 8)

            val lma = if (isNobits) {
                vma
            } else {
                val offset = word(if (is64) 24 else 16)
                if (offset < 0 || offset > fileSize || size > fileSize - offset) return null
                resolveSectionLma(loadSegments, offset, vma, size)
            }

            if (size > 0 && vma >= 0) {
                val end = Math.addExact(vma, size)
                allocatedSections.add(AllocatedSection(vma, lma, size, isNobits))
                if (ramUsage.isNotEmpty()) {
                    // sh_addr is the run-time VMA, including for initialized data copied from Flash.
                    for (region in ramUsage.keys) {
                        val overlap = minOf(end, region.endAddress) - maxOf(vma, region.startAddress)
                        if (overlap > 0) ramUsage[region] = Math.addExact(ramUsage.getValue(region), overlap)
                    }
                }
                if (linkedFlash != null && !isNobits && lma >= 0) {
                    val lmaEnd = Math.addExact(lma, size)
                    val overlap = minOf(lmaEnd, linkedFlash.endAddress) - maxOf(lma, linkedFlash.startAddress)
                    if (overlap > 0) linkedFlashUsed = Math.addExact(linkedFlashUsed, overlap)
                }
            }

            if (isNobits) { // SHT_NOBITS occupies RAM only.
                bss = Math.addExact(bss, size)
                continue
            }
            if (flags and 1L != 0L && flags and 4L == 0L) {
                data = Math.addExact(data, size)
            } else {
                text = Math.addExact(text, size) // Executable code, vectors, read-only data, etc.
            }
        }
        Math.addExact(text, data)
        Math.addExact(data, bss)

        // Pick the first candidate linker script whose MEMORY regions match the ELF's real allocated addresses.
        val matchedLayout = candidateLayouts.firstOrNull { layoutMatchesElf(it, allocatedSections) }
        val linkerRegionUsage = if (matchedLayout != null) {
            computeLinkerRegionUsage(matchedLayout.regions, allocatedSections)
        } else {
            emptyMap()
        }

        return ElfSizeSummary(
            textBytes = text,
            dataBytes = data,
            bssBytes = bss,
            ramRegionUsage = ramRegions.associateWith(ramUsage::getValue),
            linkedRam = linkedRam,
            linkedRamBytes = linkedRam?.let(ramUsage::getValue) ?: 0,
            linkedFlash = linkedFlash,
            linkedFlashBytes = if (linkedFlash != null) linkedFlashUsed else 0,
            linkerSourceLabel = matchedLayout?.sourceLabel,
            linkerRegionUsage = linkerRegionUsage
        )
    }

    private fun readLoadSegments(
        file: RandomAccessFile,
        is64: Boolean,
        phOffset: Long,
        phEntrySize: Int,
        phCount: Int,
        fileSize: Long
    ): List<LoadSegment> {
        val minSize = if (is64) 56 else 32
        if (phCount <= 0 || phEntrySize < minSize || phOffset <= 0 || phOffset > fileSize) return emptyList()
        val total = try {
            Math.multiplyExact(phCount.toLong(), phEntrySize.toLong())
        } catch (_: ArithmeticException) {
            return emptyList()
        }
        if (total > fileSize - phOffset) return emptyList()

        val buf = ByteBuffer.allocate(minSize).order(ByteOrder.LITTLE_ENDIAN)
        val arr = buf.array()
        fun word(off: Int): Long = if (is64) buf.getLong(off) else Integer.toUnsignedLong(buf.getInt(off))

        return buildList {
            for (i in 0 until phCount) {
                file.seek(phOffset + i.toLong() * phEntrySize)
                file.readFully(arr, 0, minSize)
                val pType = buf.getInt(0)
                if (pType != 1) continue // PT_LOAD
                val pOffset = word(if (is64) 8 else 4)
                val pVaddr = word(if (is64) 16 else 8)
                val pPaddr = word(if (is64) 24 else 12)
                val pFileSz = word(if (is64) 32 else 16)
                val pMemSz = word(if (is64) 40 else 20)
                if (pOffset >= 0 && pVaddr >= 0 && pPaddr >= 0 && pFileSz >= 0 && pMemSz >= 0) {
                    add(LoadSegment(pOffset, pVaddr, pPaddr, pFileSz, pMemSz))
                }
            }
        }
    }

    private fun resolveSectionLma(segments: List<LoadSegment>, shOffset: Long, shAddr: Long, shSize: Long): Long {
        if (segments.isEmpty()) return shAddr
        for (seg in segments) {
            if (seg.fileSize <= 0) continue
            val segFileEnd = try { Math.addExact(seg.offset, seg.fileSize) } catch (_: ArithmeticException) { continue }
            val segMemEnd = try { Math.addExact(seg.vaddr, seg.memSize) } catch (_: ArithmeticException) { continue }
            val secFileEnd = try { Math.addExact(shOffset, shSize) } catch (_: ArithmeticException) { continue }
            val secMemEnd = try { Math.addExact(shAddr, shSize) } catch (_: ArithmeticException) { continue }
            if (shOffset >= seg.offset && secFileEnd <= segFileEnd && shAddr >= seg.vaddr && secMemEnd <= segMemEnd) {
                return try {
                    Math.addExact(seg.paddr, shOffset - seg.offset)
                } catch (_: ArithmeticException) {
                    shAddr
                }
            }
        }
        return shAddr
    }

    private fun layoutMatchesElf(layout: LinkerScriptLayout, sections: List<AllocatedSection>): Boolean {
        if (layout.regions.isEmpty() || sections.isEmpty()) return false
        fun covered(start: Long, size: Long): Boolean {
            if (start < 0 || size <= 0) return true
            val end = try { Math.addExact(start, size) } catch (_: ArithmeticException) { return false }
            return layout.regions.any { r -> start >= r.startAddress && end <= r.endAddress }
        }
        for (sec in sections) {
            if (!covered(sec.vma, sec.size)) return false
            if (!sec.isNobits && sec.lma != sec.vma && !covered(sec.lma, sec.size)) return false
        }
        return true
    }

    private fun computeLinkerRegionUsage(
        regions: List<LinkerMemoryRegion>,
        sections: List<AllocatedSection>
    ): Map<LinkerMemoryRegion, Long> {
        val usage = LinkedHashMap<LinkerMemoryRegion, Long>(regions.size)
        for (region in regions) usage[region] = 0L

        fun addOverlap(start: Long, size: Long) {
            if (start < 0 || size <= 0) return
            val end = Math.addExact(start, size)
            for (region in regions) {
                val overlap = minOf(end, region.endAddress) - maxOf(start, region.startAddress)
                if (overlap > 0) {
                    usage[region] = Math.addExact(usage.getValue(region), overlap)
                }
            }
        }

        for (sec in sections) {
            addOverlap(sec.vma, sec.size)
            // Initialized RAM/ITCM sections (.data, .ramfunc) occupy both VMA (runtime) and LMA (Flash load image).
            if (!sec.isNobits && sec.lma != sec.vma) {
                addOverlap(sec.lma, sec.size)
            }
        }
        return usage
    }

    /**
     * Reads linker boundary symbols embedded directly in the ELF:
     * - Standard cortex-m-rt `_ram_start` .. `_ram_end`
     * - `flip-link` flipped layout (`_stack_end` .. `_ram_end` when stack is placed below `.data`/`.bss`)
     * - Optional custom `_flash_start` .. `_flash_end`
     */
    private fun readLinkerBounds(
        file: RandomAccessFile,
        is64: Boolean,
        sections: Long,
        stride: Int,
        count: Long
    ): ElfLinkerBounds {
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

            // Read in bounded blocks so large symbol tables never inflate IDE memory.
            val block = ByteBuffer.allocate(512 * entrySize).order(ByteOrder.LITTLE_ENDIAN)
            val nameBytes = ByteArray("_flash_start".length + 2)
            var ramStart: Long? = null
            var ramEnd: Long? = null
            var stackEnd: Long? = null
            var stackStart: Long? = null
            var sdata: Long? = null
            var sbss: Long? = null
            var flashStart: Long? = null
            var flashEnd: Long? = null
            var offset = 0L
            while (offset < length) {
                val bytes = minOf(block.capacity().toLong(), length - offset).toInt()
                file.seek(symbols + offset)
                file.readFully(block.array(), 0, bytes)
                offset += bytes
                for (pos in 0 until bytes step entrySize) {
                    val sectionIndex = block.getShort(pos + if (is64) 6 else 14).toInt() and 0xffff
                    val binding = (block.get(pos + if (is64) 4 else 12).toInt() and 0xff) ushr 4
                    if (sectionIndex == 0 || binding !in 1..2) continue // Skip UNDEF and LOCAL
                    val isAbs = (sectionIndex == 0xfff1) // SHN_ABS
                    val nameOffset = Integer.toUnsignedLong(block.getInt(pos))
                    if (nameOffset >= namesLength) continue
                    val nameSize = minOf(nameBytes.size.toLong(), namesLength - nameOffset).toInt()
                    file.seek(names + nameOffset)
                    file.readFully(nameBytes, 0, nameSize)
                    val nul = (0 until nameSize).firstOrNull { nameBytes[it] == 0.toByte() } ?: continue
                    val value = if (is64) block.getLong(pos + 8) else Integer.toUnsignedLong(block.getInt(pos + 4))
                    val symName = String(nameBytes, 0, nul, Charsets.US_ASCII)
                    if (isAbs) {
                        when (symName) {
                            "_ram_start" -> ramStart = value
                            "_ram_end" -> ramEnd = value
                            "_stack_end" -> stackEnd = value
                            "_stack_start" -> stackStart = value
                            "_flash_start", "__flash_start" -> flashStart = value
                            "_flash_end", "__flash_end" -> flashEnd = value
                        }
                    } else {
                        when (symName) {
                            "__sdata" -> sdata = value
                            "__sbss" -> sbss = value
                        }
                    }
                }
            }

            val resolvedRamStart = when {
                ramStart != null && ramEnd != null && ramStart >= 0 && ramEnd > ramStart -> ramStart
                // flip-link places the stack below .data/.bss (`_stack_end` at ORIGIN(RAM), `_stack_start` <= `__sdata`/`__sbss`).
                ramStart == null && stackEnd != null && ramEnd != null && stackStart != null &&
                    stackEnd >= 0 && stackEnd < stackStart && stackStart < ramEnd &&
                    listOfNotNull(sdata, sbss).let { dataStarts ->
                        dataStarts.isNotEmpty() && dataStarts.all { it in stackStart..ramEnd }
                    } -> stackEnd
                else -> null
            }
            val ramRegion = if (resolvedRamStart != null && ramEnd != null && ramEnd > resolvedRamStart) {
                val sz = ramEnd - resolvedRamStart
                ChipMemoryRegion("RAM", resolvedRamStart, ramEnd, sz, ChipMemoryRegion.formatSize(sz))
            } else null

            val flashRegion = if (flashStart != null && flashEnd != null && flashStart >= 0 && flashEnd > flashStart) {
                val sz = flashEnd - flashStart
                ChipMemoryRegion("NVM", flashStart, flashEnd, sz, ChipMemoryRegion.formatSize(sz))
            } else null

            if (ramRegion != null || flashRegion != null) {
                return ElfLinkerBounds(ram = ramRegion, flash = flashRegion)
            }
        }
        return ElfLinkerBounds()
    }
}
