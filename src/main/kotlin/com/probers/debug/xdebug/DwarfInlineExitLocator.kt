package com.probers.debug.xdebug

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class InlineExitPlan(
    val targets: List<Long>,
    val requiresCallerReturn: Boolean = false
)

/**
 * Pure-Kotlin, low-footprint DWARF v2-v5 + ARM/Thumb control-flow exit analyzer.
 *
 * When Step Over (F8) encounters a heavily LTO-inlined external call (such as an Embassy HAL
 * `init()` or `Uart::new()`), sequential DAP statement stepping can take dozens of round trips
 * or stall inside loops. This locator reads only the ELF's DWARF subprogram/inlined-subroutine
 * ranges, `DW_AT_noreturn` targets, and Thumb instruction encodings to compute the exact, sound
 * set of control-flow exit addresses leaving the current inlined call on the user's source line.
 */
internal object DwarfInlineExitLocator {
    private const val EM_ARM = 40
    private const val SHF_ALLOC = 0x2L
    private const val SHF_EXECINSTR = 0x4L
    private const val SHF_COMPRESSED = 0x800L
    private const val SHT_PROGBITS = 1
    private const val MAX_DEBUG_SECTION_BYTES = 64L * 1024 * 1024
    private const val MAX_INLINE_EXEC_SLICE_BYTES = 2 * 1024 * 1024
    private const val MAX_CACHE_ENTRIES = 2
    private const val MAX_BFS_INSTRUCTIONS = 1024
    private const val MAX_PANIC_WALK_INSTRUCTIONS = 24
    private const val MAX_PANIC_WALK_HOPS = 4
    private const val MIN_INLINE_BYTES = 16L

    // DWARF tags
    private const val DW_TAG_COMPILE_UNIT = 0x11
    private const val DW_TAG_INLINED_SUBROUTINE = 0x1d
    private const val DW_TAG_SUBPROGRAM = 0x2e

    // DWARF attributes
    private const val DW_AT_LOW_PC = 0x11
    private const val DW_AT_HIGH_PC = 0x12
    private const val DW_AT_ABSTRACT_ORIGIN = 0x31
    private const val DW_AT_RANGES = 0x55
    private const val DW_AT_CALL_FILE = 0x58
    private const val DW_AT_CALL_LINE = 0x59
    private const val DW_AT_ADDR_BASE = 0x73
    private const val DW_AT_RNGLISTS_BASE = 0x74
    private const val DW_AT_NORETURN = 0x87

    // DWARF forms
    private const val DW_FORM_ADDR = 0x01
    private const val DW_FORM_BLOCK2 = 0x03
    private const val DW_FORM_BLOCK4 = 0x04
    private const val DW_FORM_DATA2 = 0x05
    private const val DW_FORM_DATA4 = 0x06
    private const val DW_FORM_DATA8 = 0x07
    private const val DW_FORM_STRING = 0x08
    private const val DW_FORM_BLOCK = 0x09
    private const val DW_FORM_BLOCK1 = 0x0a
    private const val DW_FORM_DATA1 = 0x0b
    private const val DW_FORM_FLAG = 0x0c
    private const val DW_FORM_SDATA = 0x0d
    private const val DW_FORM_STRP = 0x0e
    private const val DW_FORM_UDATA = 0x0f
    private const val DW_FORM_REF_ADDR = 0x10
    private const val DW_FORM_REF1 = 0x11
    private const val DW_FORM_REF2 = 0x12
    private const val DW_FORM_REF4 = 0x13
    private const val DW_FORM_REF8 = 0x14
    private const val DW_FORM_REF_UDATA = 0x15
    private const val DW_FORM_INDIRECT = 0x16
    private const val DW_FORM_SEC_OFFSET = 0x17
    private const val DW_FORM_EXPRLOC = 0x18
    private const val DW_FORM_FLAG_PRESENT = 0x19
    private const val DW_FORM_STRX = 0x1a
    private const val DW_FORM_ADDRX = 0x1b
    private const val DW_FORM_REF_SUP4 = 0x1c
    private const val DW_FORM_STRP_SUP = 0x1d
    private const val DW_FORM_DATA16 = 0x1e
    private const val DW_FORM_LINE_STRP = 0x1f
    private const val DW_FORM_REF_SIG8 = 0x20
    private const val DW_FORM_IMPLICIT_CONST = 0x21
    private const val DW_FORM_LOCLISTX = 0x22
    private const val DW_FORM_RNGLISTX = 0x23
    private const val DW_FORM_REF_SUP8 = 0x24
    private const val DW_FORM_STRX1 = 0x25
    private const val DW_FORM_STRX2 = 0x26
    private const val DW_FORM_STRX3 = 0x27
    private const val DW_FORM_STRX4 = 0x28
    private const val DW_FORM_ADDRX1 = 0x29
    private const val DW_FORM_ADDRX2 = 0x2a
    private const val DW_FORM_ADDRX3 = 0x2b
    private const val DW_FORM_ADDRX4 = 0x2c

    // DWARF v5 range list entry kinds
    private const val DW_RLE_END_OF_LIST = 0x00
    private const val DW_RLE_BASE_ADDRESSX = 0x01
    private const val DW_RLE_STARTX_ENDX = 0x02
    private const val DW_RLE_STARTX_LENGTH = 0x03
    private const val DW_RLE_OFFSET_PAIR = 0x04
    private const val DW_RLE_BASE_ADDRESS = 0x05
    private const val DW_RLE_START_END = 0x06
    private const val DW_RLE_START_LENGTH = 0x07

    private data class CacheKey(val path: String, val lastModified: Long, val length: Long)

    internal data class AddrRange(val start: Long, val end: Long) {
        operator fun contains(addr: Long): Boolean = addr in start until end
    }

    private data class ExecSection(val vma: Long, val fileOffset: Long, val size: Long) {
        val endVma: Long get() = vma + size
    }

    private data class SectionSlice(val offset: Long, val size: Long)

    private data class InlinedCall(
        val id: Int,
        val parentId: Int,
        val inlineDepth: Int,
        val callFile: Int,
        val callLine: Int,
        val ranges: List<AddrRange>
    )

    private data class SubprogramEntry(
        val ranges: List<AddrRange>,
        val spanSize: Long,
        val inlines: List<InlinedCall>
    )

    private data class ElfDebugIndex(
        val isArm: Boolean,
        val execSections: List<ExecSection>,
        val noreturnAddresses: Set<Long>,
        val subprograms: List<SubprogramEntry>
    )

    private data class AbbrevAttr(val name: Int, val form: Int, val implicitConst: Long)

    private data class AbbrevDecl(
        val tag: Int,
        val hasChildren: Boolean,
        val attrs: List<AbbrevAttr>
    )

    private class SubprogramBuilder(
        val ranges: List<AddrRange>
    ) {
        val inlines = mutableListOf<InlinedCall>()
        val inlineStack = ArrayDeque<Int>()
    }

    private data class DieScope(
        val subprogram: SubprogramBuilder?,
        val pushedInline: Boolean
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<CacheKey, ElfDebugIndex>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, ElfDebugIndex>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    fun findExitPlan(
        elfFile: File,
        pc: Long,
        callLine: Int,
        targetInlineDepth: Int = 1,
        callerReturnCandidate: Long? = null,
        maxTargets: Int = 2
    ): InlineExitPlan? {
        if (callLine < 1 || targetInlineDepth < 1 || maxTargets < 1 || !elfFile.isFile) return null
        val alignedPc = pc and -2L
        if (alignedPc <= 0L) return null
        val index = loadIndex(elfFile) ?: return null
        if (!index.isArm || index.execSections.isEmpty()) return null

        val subprogram = index.subprograms
            .filter { sub -> sub.ranges.any { alignedPc in it } }
            .minByOrNull { it.spanSize }
            ?: return null

        val primary = subprogram.inlines.firstOrNull { inline ->
            inline.inlineDepth == targetInlineDepth &&
                inline.callLine == callLine &&
                inline.ranges.any { alignedPc in it }
        } ?: return null

        val matchingRanges = subprogram.inlines
            .asSequence()
            .filter { inline ->
                inline.parentId == primary.parentId &&
                    inline.inlineDepth == primary.inlineDepth &&
                    inline.callLine == primary.callLine &&
                    (primary.callFile <= 0 || inline.callFile == primary.callFile)
            }
            .flatMap { it.ranges.asSequence() }
            .toList()
        val inlineRanges = mergeRanges(matchingRanges)
        if (inlineRanges.isEmpty()) return null

        val execSection = index.execSections.firstOrNull { alignedPc in it.vma until it.endVma } ?: return null
        return try {
            RandomAccessFile(elfFile, "r").use { raf ->
                val reader = ElfCodeReader(raf, index.execSections, execSection)
                analyzeThumbExits(
                    reader = reader,
                    pc = alignedPc,
                    inlineRanges = inlineRanges,
                    noreturnAddresses = index.noreturnAddresses,
                    callerReturnCandidate = callerReturnCandidate,
                    maxTargets = maxTargets
                )
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun loadIndex(elfFile: File): ElfDebugIndex? {
        val key = try {
            CacheKey(elfFile.canonicalPath, elfFile.lastModified(), elfFile.length())
        } catch (_: IOException) {
            CacheKey(elfFile.absolutePath, elfFile.lastModified(), elfFile.length())
        }
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }
        val parsed = parseElfDebugIndex(elfFile) ?: return null
        synchronized(cacheLock) {
            cache[key] = parsed
        }
        return parsed
    }

    private fun parseElfDebugIndex(elfFile: File): ElfDebugIndex? = try {
        RandomAccessFile(elfFile, "r").use { raf ->
            val fileSize = raf.length()
            if (fileSize < 52) return null
            val header = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            val bytes = header.array()
            raf.readFully(bytes, 0, 16)
            if (header.getInt(0) != 0x464c457f || bytes[5].toInt() != 1 || bytes[6].toInt() != 1) return null
            val is64 = when (bytes[4].toInt()) {
                1 -> false
                2 -> true
                else -> return null
            }
            val headerSize = if (is64) 64 else 52
            val sectionSize = if (is64) 64 else 40
            if (fileSize < headerSize) return null
            raf.readFully(bytes, 16, headerSize - 16)
            val machine = header.getShort(18).toInt() and 0xffff
            if (machine != EM_ARM) {
                return ElfDebugIndex(false, emptyList(), emptySet(), emptyList())
            }
            fun word(off: Int): Long =
                if (is64) header.getLong(off) else Integer.toUnsignedLong(header.getInt(off))

            val sectionOffset = word(if (is64) 40 else 32)
            val entrySize = header.getShort(if (is64) 58 else 46).toInt() and 0xffff
            var shCount = (header.getShort(if (is64) 60 else 48).toInt() and 0xffff).toLong()
            var shStrIndex = (header.getShort(if (is64) 62 else 50).toInt() and 0xffff).toLong()
            if (entrySize < sectionSize || sectionOffset < headerSize || sectionOffset > fileSize - entrySize) return null

            val shBuf = ByteBuffer.allocate(sectionSize).order(ByteOrder.LITTLE_ENDIAN)
            val shArr = shBuf.array()
            fun shWord(off: Int): Long =
                if (is64) shBuf.getLong(off) else Integer.toUnsignedLong(shBuf.getInt(off))
            fun readSh(index: Long) {
                raf.seek(sectionOffset + index * entrySize)
                raf.readFully(shArr, 0, sectionSize)
            }

            if (shCount == 0L || shStrIndex == 0xffffL) {
                readSh(0)
                if (shCount == 0L) shCount = shWord(if (is64) 32 else 20)
                if (shStrIndex == 0xffffL) shStrIndex = Integer.toUnsignedLong(shBuf.getInt(if (is64) 40 else 24))
            }
            if (shCount <= 1 || shCount > (fileSize - sectionOffset) / entrySize) return null
            if (shStrIndex !in 1 until shCount) return null

            readSh(shStrIndex)
            val shStrOff = shWord(if (is64) 24 else 16)
            val shStrSize = shWord(if (is64) 32 else 20)
            if (shStrOff < 0 || shStrSize <= 0 || shStrSize > MAX_DEBUG_SECTION_BYTES || shStrOff > fileSize - shStrSize) {
                return null
            }
            val shStrBytes = ByteArray(shStrSize.toInt())
            raf.seek(shStrOff)
            raf.readFully(shStrBytes)

            fun readSectionName(nameOff: Int): String {
                if (nameOff < 0 || nameOff >= shStrBytes.size) return ""
                var end = nameOff
                while (end < shStrBytes.size && shStrBytes[end] != 0.toByte()) end++
                return String(shStrBytes, nameOff, end - nameOff, Charsets.US_ASCII)
            }

            var debugInfo: SectionSlice? = null
            var debugAbbrev: SectionSlice? = null
            var debugRanges: SectionSlice? = null
            var debugRnglists: SectionSlice? = null
            var debugAddr: SectionSlice? = null
            val execSections = mutableListOf<ExecSection>()

            for (i in 1 until shCount) {
                readSh(i)
                val shType = shBuf.getInt(4)
                val shFlags = shWord(8)
                val shAddr = shWord(if (is64) 16 else 12)
                val shOff = shWord(if (is64) 24 else 16)
                val shSize = shWord(if (is64) 32 else 20)
                if (shType != SHT_PROGBITS || shSize <= 0 || shOff < 0 || shOff > fileSize - shSize) continue

                if ((shFlags and (SHF_ALLOC or SHF_EXECINSTR)) == (SHF_ALLOC or SHF_EXECINSTR) && shAddr >= 0) {
                    execSections.add(ExecSection(shAddr, shOff, shSize))
                }
                if ((shFlags and SHF_COMPRESSED) != 0L || shSize > MAX_DEBUG_SECTION_BYTES) continue
                val name = readSectionName(shBuf.getInt(0))
                when (name) {
                    ".debug_info" -> debugInfo = SectionSlice(shOff, shSize)
                    ".debug_abbrev" -> debugAbbrev = SectionSlice(shOff, shSize)
                    ".debug_ranges" -> debugRanges = SectionSlice(shOff, shSize)
                    ".debug_rnglists" -> debugRnglists = SectionSlice(shOff, shSize)
                    ".debug_addr" -> debugAddr = SectionSlice(shOff, shSize)
                }
            }

            execSections.sortBy { it.vma }
            if (debugInfo == null || debugAbbrev == null) {
                return ElfDebugIndex(true, execSections, emptySet(), emptyList())
            }

            fun readSlice(slice: SectionSlice?): ByteArray {
                if (slice == null) return ByteArray(0)
                val data = ByteArray(slice.size.toInt())
                raf.seek(slice.offset)
                raf.readFully(data)
                return data
            }

            val infoBytes = readSlice(debugInfo)
            val abbrevBytes = readSlice(debugAbbrev)
            val rangesBytes = readSlice(debugRanges)
            val rnglistsBytes = readSlice(debugRnglists)
            val addrBytes = readSlice(debugAddr)

            parseDwarfIndex(execSections, infoBytes, abbrevBytes, rangesBytes, rnglistsBytes, addrBytes)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parseDwarfIndex(
        execSections: List<ExecSection>,
        infoBytes: ByteArray,
        abbrevBytes: ByteArray,
        rangesBytes: ByteArray,
        rnglistsBytes: ByteArray,
        addrBytes: ByteArray
    ): ElfDebugIndex {
        val info = Cursor(infoBytes)
        val abbrevCache = HashMap<Long, Map<Int, AbbrevDecl>>()
        val noreturnAddresses = HashSet<Long>()
        val noreturnDieOffsets = HashSet<Long>()
        val pendingAbstractNoreturn = mutableListOf<Pair<Long, Long>>()
        val subprograms = mutableListOf<SubprogramEntry>()

        while (info.remaining >= 4) {
            val cuStart = info.pos.toLong()
            val firstWord = info.readU32()
            val dwarf64 = firstWord == 0xffff_ffffL
            val unitLength = if (dwarf64) {
                if (info.remaining < 8) break
                info.readU64()
            } else {
                firstWord
            }
            if (unitLength <= 0 || unitLength > info.remaining) break
            val cuEnd = info.pos + unitLength.toInt()
            val offsetSize = if (dwarf64) 8 else 4

            if (info.pos + 2 > cuEnd) {
                info.pos = cuEnd
                continue
            }
            val version = info.readU16()
            if (version !in 2..5) {
                info.pos = cuEnd
                continue
            }

            val addressSize: Int
            val abbrevOffset: Long
            if (version == 5) {
                if (info.pos + 2 + offsetSize > cuEnd) {
                    info.pos = cuEnd
                    continue
                }
                val unitType = info.readU8()
                addressSize = info.readU8()
                abbrevOffset = info.readOffset(offsetSize)
                val extraHeaderBytes = when (unitType) {
                    0x02, 0x06 -> 8 + offsetSize // DW_UT_type, DW_UT_split_type
                    0x04, 0x05 -> 8 // DW_UT_skeleton, DW_UT_split_compile
                    else -> 0
                }
                if (info.pos + extraHeaderBytes > cuEnd) {
                    info.pos = cuEnd
                    continue
                }
                info.pos += extraHeaderBytes
            } else {
                if (info.pos + offsetSize + 1 > cuEnd) {
                    info.pos = cuEnd
                    continue
                }
                abbrevOffset = info.readOffset(offsetSize)
                addressSize = info.readU8()
            }

            if (addressSize != 4 && addressSize != 8) {
                info.pos = cuEnd
                continue
            }

            val abbrevTable = abbrevCache.getOrPut(abbrevOffset) {
                parseAbbrevTable(abbrevBytes, abbrevOffset)
            }
            if (abbrevTable.isEmpty()) {
                info.pos = cuEnd
                continue
            }

            parseCompilationUnit(
                info = info,
                cuStart = cuStart,
                cuEnd = cuEnd,
                version = version,
                offsetSize = offsetSize,
                addressSize = addressSize,
                abbrevTable = abbrevTable,
                rangesBytes = rangesBytes,
                rnglistsBytes = rnglistsBytes,
                addrBytes = addrBytes,
                noreturnAddresses = noreturnAddresses,
                noreturnDieOffsets = noreturnDieOffsets,
                pendingAbstractNoreturn = pendingAbstractNoreturn,
                subprograms = subprograms
            )
            info.pos = cuEnd
        }

        for ((originOff, codeAddr) in pendingAbstractNoreturn) {
            if (originOff in noreturnDieOffsets) {
                noreturnAddresses.add(codeAddr)
            }
        }

        return ElfDebugIndex(
            isArm = true,
            execSections = execSections,
            noreturnAddresses = noreturnAddresses,
            subprograms = subprograms
        )
    }

    private fun parseAbbrevTable(abbrevBytes: ByteArray, offset: Long): Map<Int, AbbrevDecl> {
        if (offset < 0 || offset >= abbrevBytes.size) return emptyMap()
        val cursor = Cursor(abbrevBytes, offset.toInt())
        val map = HashMap<Int, AbbrevDecl>()
        while (cursor.remaining > 0) {
            val code = cursor.readUleb128().toInt()
            if (code == 0) break
            val tag = cursor.readUleb128().toInt()
            if (cursor.remaining <= 0) break
            val hasChildren = cursor.readU8() != 0
            val attrs = mutableListOf<AbbrevAttr>()
            while (cursor.remaining > 0) {
                val attrName = cursor.readUleb128().toInt()
                val attrForm = cursor.readUleb128().toInt()
                if (attrName == 0 && attrForm == 0) break
                val implicitConst = if (attrForm == DW_FORM_IMPLICIT_CONST) cursor.readSleb128() else 0L
                attrs.add(AbbrevAttr(attrName, attrForm, implicitConst))
            }
            map[code] = AbbrevDecl(tag, hasChildren, attrs)
        }
        return map
    }

    private fun parseCompilationUnit(
        info: Cursor,
        cuStart: Long,
        cuEnd: Int,
        version: Int,
        offsetSize: Int,
        addressSize: Int,
        abbrevTable: Map<Int, AbbrevDecl>,
        rangesBytes: ByteArray,
        rnglistsBytes: ByteArray,
        addrBytes: ByteArray,
        noreturnAddresses: MutableSet<Long>,
        noreturnDieOffsets: MutableSet<Long>,
        pendingAbstractNoreturn: MutableList<Pair<Long, Long>>,
        subprograms: MutableList<SubprogramEntry>
    ) {
        var cuBaseAddress = 0L
        var addrBase = 0L
        var rnglistsBase = 0L

        val dieStack = ArrayDeque<DieScope>()
        val subprogramStack = ArrayDeque<SubprogramBuilder>()

        fun readAddrByIndex(index: Long): Long? {
            if (index < 0 || addrBytes.isEmpty()) return null
            val off = addrBase + index * addressSize
            if (off < 0 || off + addressSize > addrBytes.size) return null
            val c = Cursor(addrBytes, off.toInt())
            return c.readAddress(addressSize)
        }

        fun resolveRanges(
            lowPc: Long?,
            highPcValue: Long?,
            highPcIsAbsolute: Boolean,
            rangesOffset: Long?,
            rangesIsIndex: Boolean
        ): List<AddrRange> {
            val raw = mutableListOf<AddrRange>()
            if (rangesOffset != null) {
                if (version >= 5 && rnglistsBytes.isNotEmpty()) {
                    readDwarf5RangeList(
                        rnglistsBytes = rnglistsBytes,
                        offsetOrIndex = rangesOffset,
                        isIndex = rangesIsIndex,
                        rnglistsBase = rnglistsBase,
                        offsetSize = offsetSize,
                        addressSize = addressSize,
                        cuBaseAddress = cuBaseAddress,
                        readAddrByIndex = ::readAddrByIndex,
                        out = raw
                    )
                } else if (rangesBytes.isNotEmpty() && !rangesIsIndex) {
                    readDwarf4RangeList(
                        rangesBytes = rangesBytes,
                        offset = rangesOffset,
                        addressSize = addressSize,
                        cuBaseAddress = cuBaseAddress,
                        out = raw
                    )
                }
            } else if (lowPc != null && highPcValue != null) {
                val end = if (highPcIsAbsolute) highPcValue else lowPc + highPcValue
                if (isValidRange(lowPc, end)) {
                    raw.add(AddrRange(lowPc and -2L, end and -2L))
                }
            }
            return raw.filter { isValidRange(it.start, it.end) }
        }

        fun finishSubprogram(builder: SubprogramBuilder) {
            if (builder.inlines.isNotEmpty() && builder.ranges.isNotEmpty()) {
                val merged = mergeRanges(builder.ranges)
                val span = merged.sumOf { it.end - it.start }
                subprograms.add(SubprogramEntry(merged, span, builder.inlines))
            }
        }

        while (info.pos < cuEnd) {
            val dieOffset = info.pos.toLong()
            val code = info.readUleb128().toInt()
            if (code == 0) {
                val closed = dieStack.removeLastOrNull() ?: break
                if (closed.pushedInline) {
                    subprogramStack.lastOrNull()?.inlineStack?.removeLastOrNull()
                }
                if (closed.subprogram != null) {
                    val finished = subprogramStack.removeLastOrNull()
                    if (finished != null) finishSubprogram(finished)
                }
                if (dieStack.isEmpty()) break
                continue
            }

            val decl = abbrevTable[code] ?: return
            val isCu = decl.tag == DW_TAG_COMPILE_UNIT
            val isSubprogram = decl.tag == DW_TAG_SUBPROGRAM
            val isInline = decl.tag == DW_TAG_INLINED_SUBROUTINE
            val interested = isCu || isSubprogram || isInline

            var lowPc: Long? = null
            var highPcValue: Long? = null
            var highPcIsAbsolute = false
            var rangesOffset: Long? = null
            var rangesIsIndex = false
            var callFile = 0
            var callLine = 0
            var isNoreturn = false
            var abstractOriginOff: Long? = null

            for (attr in decl.attrs) {
                var form = attr.form
                if (form == DW_FORM_INDIRECT) {
                    form = info.readUleb128().toInt()
                }
                if (!interested) {
                    if (!skipFormValue(info, cuEnd, form, version, offsetSize, addressSize)) return
                    continue
                }
                val wantedAttr = when {
                    isCu -> attr.name == DW_AT_LOW_PC || attr.name == DW_AT_ADDR_BASE || attr.name == DW_AT_RNGLISTS_BASE
                    isSubprogram -> attr.name == DW_AT_LOW_PC || attr.name == DW_AT_HIGH_PC ||
                        attr.name == DW_AT_RANGES || attr.name == DW_AT_NORETURN || attr.name == DW_AT_ABSTRACT_ORIGIN
                    isInline -> attr.name == DW_AT_LOW_PC || attr.name == DW_AT_HIGH_PC ||
                        attr.name == DW_AT_RANGES || attr.name == DW_AT_CALL_FILE || attr.name == DW_AT_CALL_LINE
                    else -> false
                }
                if (!wantedAttr) {
                    if (!skipFormValue(info, cuEnd, form, version, offsetSize, addressSize)) return
                    continue
                }

                if (attr.name == DW_AT_ABSTRACT_ORIGIN) {
                    abstractOriginOff = readDieRef(info, cuStart, cuEnd, form, version, offsetSize, addressSize) ?: return
                    continue
                }

                val value = readNumericForm(info, cuEnd, form, attr.implicitConst, version, offsetSize, addressSize, ::readAddrByIndex)
                    ?: return
                when (attr.name) {
                    DW_AT_LOW_PC -> {
                        if (isCu) cuBaseAddress = value else lowPc = value
                    }
                    DW_AT_HIGH_PC -> {
                        highPcValue = value
                        highPcIsAbsolute = isAddressForm(form)
                    }
                    DW_AT_RANGES -> {
                        rangesOffset = value
                        rangesIsIndex = form == DW_FORM_RNGLISTX
                    }
                    DW_AT_CALL_FILE -> callFile = value.toInt()
                    DW_AT_CALL_LINE -> callLine = value.toInt()
                    DW_AT_ADDR_BASE -> addrBase = value
                    DW_AT_RNGLISTS_BASE -> rnglistsBase = value
                    DW_AT_NORETURN -> isNoreturn = value != 0L
                }
            }

            var pushedSub: SubprogramBuilder? = null
            var pushedInline = false

            if (isSubprogram) {
                val ranges = resolveRanges(lowPc, highPcValue, highPcIsAbsolute, rangesOffset, rangesIsIndex)
                if (isNoreturn) {
                    noreturnDieOffsets.add(dieOffset)
                    if (lowPc != null && lowPc > 0L && lowPc < 0xffff_fffeL) {
                        noreturnAddresses.add(lowPc and -2L)
                    }
                    for (r in ranges) noreturnAddresses.add(r.start and -2L)
                } else if (abstractOriginOff != null) {
                    val entry = lowPc?.takeIf { it > 0L && it < 0xffff_fffeL } ?: ranges.firstOrNull()?.start
                    if (entry != null) {
                        pendingAbstractNoreturn.add(abstractOriginOff to (entry and -2L))
                    }
                }
                if (ranges.isNotEmpty() && decl.hasChildren) {
                    pushedSub = SubprogramBuilder(ranges)
                    subprogramStack.addLast(pushedSub)
                }
            } else if (isInline) {
                val activeSub = subprogramStack.lastOrNull()
                if (activeSub != null) {
                    val ranges = resolveRanges(lowPc, highPcValue, highPcIsAbsolute, rangesOffset, rangesIsIndex)
                    val inlineId = activeSub.inlines.size
                    val parentId = activeSub.inlineStack.lastOrNull() ?: -1
                    val inlineDepth = activeSub.inlineStack.size + 1
                    activeSub.inlines.add(
                        InlinedCall(
                            id = inlineId,
                            parentId = parentId,
                            inlineDepth = inlineDepth,
                            callFile = callFile,
                            callLine = callLine,
                            ranges = ranges
                        )
                    )
                    if (decl.hasChildren) {
                        activeSub.inlineStack.addLast(inlineId)
                        pushedInline = true
                    }
                }
            }

            if (decl.hasChildren) {
                dieStack.addLast(DieScope(pushedSub, pushedInline))
            }
        }

        while (subprogramStack.isNotEmpty()) {
            finishSubprogram(subprogramStack.removeLast())
        }
    }

    private fun isAddressForm(form: Int): Boolean = when (form) {
        DW_FORM_ADDR, DW_FORM_ADDRX, DW_FORM_ADDRX1, DW_FORM_ADDRX2, DW_FORM_ADDRX3, DW_FORM_ADDRX4 -> true
        else -> false
    }

    private fun readDieRef(
        info: Cursor,
        cuStart: Long,
        cuEnd: Int,
        form: Int,
        version: Int,
        offsetSize: Int,
        addressSize: Int
    ): Long? = when (form) {
        DW_FORM_REF1 -> if (info.pos + 1 <= cuEnd) cuStart + info.readU8() else null
        DW_FORM_REF2 -> if (info.pos + 2 <= cuEnd) cuStart + info.readU16() else null
        DW_FORM_REF4 -> if (info.pos + 4 <= cuEnd) cuStart + info.readU32() else null
        DW_FORM_REF8 -> if (info.pos + 8 <= cuEnd) cuStart + info.readU64() else null
        DW_FORM_REF_UDATA -> cuStart + info.readUleb128()
        DW_FORM_REF_ADDR -> {
            val sz = if (version == 2) addressSize else offsetSize
            if (info.pos + sz <= cuEnd) info.readOffset(sz) else null
        }
        else -> if (skipFormValue(info, cuEnd, form, version, offsetSize, addressSize)) -1L else null
    }

    private fun readNumericForm(
        info: Cursor,
        cuEnd: Int,
        form: Int,
        implicitConst: Long,
        version: Int,
        offsetSize: Int,
        addressSize: Int,
        readAddrByIndex: (Long) -> Long?
    ): Long? {
        return when (form) {
            DW_FORM_ADDR -> if (info.pos + addressSize <= cuEnd) info.readAddress(addressSize) else null
            DW_FORM_DATA1, DW_FORM_FLAG -> if (info.pos + 1 <= cuEnd) info.readU8().toLong() else null
            DW_FORM_DATA2 -> if (info.pos + 2 <= cuEnd) info.readU16().toLong() else null
            DW_FORM_DATA4 -> if (info.pos + 4 <= cuEnd) info.readU32() else null
            DW_FORM_DATA8 -> if (info.pos + 8 <= cuEnd) info.readU64() else null
            DW_FORM_UDATA, DW_FORM_RNGLISTX -> info.readUleb128()
            DW_FORM_SDATA -> info.readSleb128()
            DW_FORM_SEC_OFFSET -> if (info.pos + offsetSize <= cuEnd) info.readOffset(offsetSize) else null
            DW_FORM_FLAG_PRESENT -> 1L
            DW_FORM_IMPLICIT_CONST -> implicitConst
            DW_FORM_ADDRX -> readAddrByIndex(info.readUleb128()) ?: 0L
            DW_FORM_ADDRX1 -> if (info.pos + 1 <= cuEnd) readAddrByIndex(info.readU8().toLong()) ?: 0L else null
            DW_FORM_ADDRX2 -> if (info.pos + 2 <= cuEnd) readAddrByIndex(info.readU16().toLong()) ?: 0L else null
            DW_FORM_ADDRX3 -> if (info.pos + 3 <= cuEnd) readAddrByIndex(info.readU24().toLong()) ?: 0L else null
            DW_FORM_ADDRX4 -> if (info.pos + 4 <= cuEnd) readAddrByIndex(info.readU32()) ?: 0L else null
            else -> {
                if (!skipFormValue(info, cuEnd, form, version, offsetSize, addressSize)) null else 0L
            }
        }
    }

    private fun skipFormValue(
        info: Cursor,
        cuEnd: Int,
        form: Int,
        version: Int,
        offsetSize: Int,
        addressSize: Int
    ): Boolean {
        val bytesToSkip: Long = when (form) {
            DW_FORM_ADDR -> addressSize.toLong()
            DW_FORM_DATA1, DW_FORM_FLAG, DW_FORM_REF1, DW_FORM_STRX1, DW_FORM_ADDRX1 -> 1L
            DW_FORM_DATA2, DW_FORM_REF2, DW_FORM_STRX2, DW_FORM_ADDRX2 -> 2L
            DW_FORM_STRX3, DW_FORM_ADDRX3 -> 3L
            DW_FORM_DATA4, DW_FORM_REF4, DW_FORM_REF_SUP4, DW_FORM_STRX4, DW_FORM_ADDRX4 -> 4L
            DW_FORM_DATA8, DW_FORM_REF8, DW_FORM_REF_SIG8, DW_FORM_REF_SUP8 -> 8L
            DW_FORM_DATA16 -> 16L
            DW_FORM_STRP, DW_FORM_SEC_OFFSET, DW_FORM_STRP_SUP, DW_FORM_LINE_STRP -> offsetSize.toLong()
            DW_FORM_REF_ADDR -> (if (version == 2) addressSize else offsetSize).toLong()
            DW_FORM_FLAG_PRESENT, DW_FORM_IMPLICIT_CONST -> 0L
            DW_FORM_UDATA, DW_FORM_REF_UDATA, DW_FORM_STRX, DW_FORM_ADDRX, DW_FORM_LOCLISTX, DW_FORM_RNGLISTX -> {
                info.readUleb128()
                return info.pos <= cuEnd
            }
            DW_FORM_SDATA -> {
                info.readSleb128()
                return info.pos <= cuEnd
            }
            DW_FORM_STRING -> {
                while (info.pos < cuEnd && info.bytes[info.pos] != 0.toByte()) info.pos++
                if (info.pos >= cuEnd) return false
                info.pos++
                return true
            }
            DW_FORM_BLOCK1 -> {
                if (info.pos + 1 > cuEnd) return false
                info.readU8().toLong()
            }
            DW_FORM_BLOCK2 -> {
                if (info.pos + 2 > cuEnd) return false
                info.readU16().toLong()
            }
            DW_FORM_BLOCK4 -> {
                if (info.pos + 4 > cuEnd) return false
                info.readU32()
            }
            DW_FORM_BLOCK, DW_FORM_EXPRLOC -> info.readUleb128()
            DW_FORM_INDIRECT -> {
                val nested = info.readUleb128().toInt()
                return skipFormValue(info, cuEnd, nested, version, offsetSize, addressSize)
            }
            else -> return false
        }
        if (bytesToSkip < 0 || bytesToSkip > (cuEnd - info.pos)) return false
        info.pos += bytesToSkip.toInt()
        return true
    }

    private fun readDwarf4RangeList(
        rangesBytes: ByteArray,
        offset: Long,
        addressSize: Int,
        cuBaseAddress: Long,
        out: MutableList<AddrRange>
    ) {
        if (offset < 0 || offset >= rangesBytes.size) return
        val cursor = Cursor(rangesBytes, offset.toInt())
        val baseSelector = if (addressSize == 4) 0xffff_ffffL else -1L
        var base = cuBaseAddress
        while (cursor.remaining >= addressSize * 2) {
            val start = cursor.readAddress(addressSize)
            val end = cursor.readAddress(addressSize)
            if (start == 0L && end == 0L) break
            if (start == baseSelector) {
                base = end
                continue
            }
            val absStart = base + start
            val absEnd = base + end
            if (isValidRange(absStart, absEnd)) {
                out.add(AddrRange(absStart and -2L, absEnd and -2L))
            }
        }
    }

    private fun readDwarf5RangeList(
        rnglistsBytes: ByteArray,
        offsetOrIndex: Long,
        isIndex: Boolean,
        rnglistsBase: Long,
        offsetSize: Int,
        addressSize: Int,
        cuBaseAddress: Long,
        readAddrByIndex: (Long) -> Long?,
        out: MutableList<AddrRange>
    ) {
        val listStart = if (isIndex) {
            val tableOff = rnglistsBase + offsetOrIndex * offsetSize
            if (tableOff < 0 || tableOff + offsetSize > rnglistsBytes.size) return
            val rel = Cursor(rnglistsBytes, tableOff.toInt()).readOffset(offsetSize)
            rnglistsBase + rel
        } else {
            offsetOrIndex
        }
        if (listStart < 0 || listStart >= rnglistsBytes.size) return
        val cursor = Cursor(rnglistsBytes, listStart.toInt())
        var base = cuBaseAddress
        while (cursor.remaining > 0) {
            when (cursor.readU8()) {
                DW_RLE_END_OF_LIST -> break
                DW_RLE_BASE_ADDRESSX -> {
                    base = readAddrByIndex(cursor.readUleb128()) ?: break
                }
                DW_RLE_STARTX_ENDX -> {
                    val s = readAddrByIndex(cursor.readUleb128()) ?: break
                    val e = readAddrByIndex(cursor.readUleb128()) ?: break
                    if (isValidRange(s, e)) out.add(AddrRange(s and -2L, e and -2L))
                }
                DW_RLE_STARTX_LENGTH -> {
                    val s = readAddrByIndex(cursor.readUleb128()) ?: break
                    val len = cursor.readUleb128()
                    if (isValidRange(s, s + len)) out.add(AddrRange(s and -2L, (s + len) and -2L))
                }
                DW_RLE_OFFSET_PAIR -> {
                    val s = base + cursor.readUleb128()
                    val e = base + cursor.readUleb128()
                    if (isValidRange(s, e)) out.add(AddrRange(s and -2L, e and -2L))
                }
                DW_RLE_BASE_ADDRESS -> {
                    if (cursor.remaining < addressSize) break
                    base = cursor.readAddress(addressSize)
                }
                DW_RLE_START_END -> {
                    if (cursor.remaining < addressSize * 2) break
                    val s = cursor.readAddress(addressSize)
                    val e = cursor.readAddress(addressSize)
                    if (isValidRange(s, e)) out.add(AddrRange(s and -2L, e and -2L))
                }
                DW_RLE_START_LENGTH -> {
                    if (cursor.remaining < addressSize) break
                    val s = cursor.readAddress(addressSize)
                    val len = cursor.readUleb128()
                    if (isValidRange(s, s + len)) out.add(AddrRange(s and -2L, (s + len) and -2L))
                }
                else -> break
            }
        }
    }

    private fun isValidRange(start: Long, end: Long): Boolean =
        start > 0L && end > start && start < 0xffff_fffeL && (end - start) <= 16L * 1024 * 1024

    internal fun mergeRanges(ranges: List<AddrRange>): List<AddrRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedWith(compareBy<AddrRange> { it.start }.thenBy { it.end })
        val merged = ArrayList<AddrRange>(sorted.size)
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.start <= cur.end) {
                if (next.end > cur.end) cur = AddrRange(cur.start, next.end)
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged
    }

    // --- Thumb / Thumb-2 Control-Flow Exit Analysis ---

    private sealed class DecodedThumb {
        abstract val size: Int

        data class Normal(override val size: Int) : DecodedThumb()
        data class Call(override val size: Int, val target: Long?) : DecodedThumb()
        data class Branch(override val size: Int, val target: Long, val conditional: Boolean) : DecodedThumb()
        data class TableBranch(override val size: Int, val targets: List<Long>) : DecodedThumb()
        data class ItBlock(override val size: Int, val count: Int) : DecodedThumb()
        data class Return(override val size: Int) : DecodedThumb()
        data class DeadEnd(override val size: Int) : DecodedThumb()
        data class Unknown(override val size: Int) : DecodedThumb()
    }

    internal fun analyzeThumbExits(
        reader: CodeReader,
        pc: Long,
        inlineRanges: List<AddrRange>,
        noreturnAddresses: Set<Long>,
        callerReturnCandidate: Long?,
        maxTargets: Int
    ): InlineExitPlan? {
        val maxInlineEnd = inlineRanges.maxOfOrNull { it.end } ?: return null
        fun inInline(addr: Long): Boolean = inlineRanges.any { addr in it }
        if (!inInline(pc)) return null

        val verifiedCallerReturn: Long? by lazy {
            val candidate = callerReturnCandidate?.takeIf { it >= 4 && it % 2 == 0L } ?: return@lazy null
            val bytes = reader.readBytes(candidate - 4, 4) ?: return@lazy null
            candidate.takeIf { StepOutPlan.followsThumbCall(bytes) }
        }

        fun leadsToNoreturn(startAddr: Long): Boolean {
            var cur = startAddr
            var hops = 0
            for (step in 0 until MAX_PANIC_WALK_INSTRUCTIONS) {
                val insn = decodeThumb(reader, cur) ?: return false
                when (insn) {
                    is DecodedThumb.DeadEnd -> return true
                    is DecodedThumb.Call -> {
                        if (insn.target != null && insn.target in noreturnAddresses) return true
                        cur += insn.size
                    }
                    is DecodedThumb.Branch -> {
                        if (insn.conditional) return false
                        if (++hops > MAX_PANIC_WALK_HOPS) return false
                        cur = insn.target
                    }
                    is DecodedThumb.Normal -> cur += insn.size
                    is DecodedThumb.TableBranch, is DecodedThumb.ItBlock,
                    is DecodedThumb.Return, is DecodedThumb.Unknown -> return false
                }
            }
            return false
        }

        fun isForwardBridgeToInline(fromAddr: Long, targetAddr: Long): Boolean {
            if (targetAddr <= fromAddr || targetAddr >= maxInlineEnd) return false
            var cur = targetAddr
            var totalBytes = 0
            for (step in 0 until 2) {
                val insn = decodeThumb(reader, cur) ?: return false
                if (insn !is DecodedThumb.Normal) return false
                totalBytes += insn.size
                if (totalBytes > 6) return false
                cur += insn.size
                if (inInline(cur)) return true
            }
            return false
        }

        val visited = HashSet<Long>()
        val exits = LinkedHashSet<Long>()
        val queue = ArrayDeque<Long>()
        queue.addLast(pc)
        var visitedBytes = 0L
        var hasFunctionCall = false
        var usedCallerReturn = false

        fun handleEdge(fromAddr: Long, target: Long): Boolean {
            val aligned = target and -2L
            if (inInline(aligned) || isForwardBridgeToInline(fromAddr, aligned)) {
                if (aligned !in visited) queue.addLast(aligned)
                return true
            }
            if (leadsToNoreturn(aligned)) return true
            if (aligned == pc) return false
            exits.add(aligned)
            return exits.size <= maxTargets
        }

        fun handleReturn(): Boolean {
            val ret = verifiedCallerReturn ?: return false
            if (ret == pc) return false
            usedCallerReturn = true
            exits.add(ret)
            return exits.size <= maxTargets
        }

        while (queue.isNotEmpty()) {
            val addr = queue.removeFirst()
            if (!visited.add(addr)) continue
            if (visited.size > MAX_BFS_INSTRUCTIONS) return null

            val insn = decodeThumb(reader, addr) ?: return null
            visitedBytes += insn.size
            val nextAddr = addr + insn.size

            when (insn) {
                is DecodedThumb.Normal -> {
                    if (!handleEdge(addr, nextAddr)) return null
                }
                is DecodedThumb.Call -> {
                    if (insn.target != null && insn.target in noreturnAddresses) {
                        // Dead-end panic / noreturn call.
                    } else {
                        hasFunctionCall = true
                        if (!handleEdge(addr, nextAddr)) return null
                    }
                }
                is DecodedThumb.Branch -> {
                    if (!handleEdge(addr, insn.target)) return null
                    if (insn.conditional) {
                        if (!handleEdge(addr, nextAddr)) return null
                    }
                }
                is DecodedThumb.TableBranch -> {
                    for (t in insn.targets) {
                        if (!handleEdge(addr, t)) return null
                    }
                }
                is DecodedThumb.ItBlock -> {
                    // Execute the 1..4 predicated instructions in the IT block as conditional steps.
                    var itCur = nextAddr
                    for (i in 0 until insn.count) {
                        val pred = decodeThumb(reader, itCur) ?: return null
                        visitedBytes += pred.size
                        val predNext = itCur + pred.size
                        when (pred) {
                            is DecodedThumb.Normal -> Unit
                            is DecodedThumb.Call -> {
                                if (pred.target == null || pred.target !in noreturnAddresses) {
                                    hasFunctionCall = true
                                }
                            }
                            is DecodedThumb.Branch -> {
                                if (!handleEdge(itCur, pred.target)) return null
                            }
                            is DecodedThumb.Return -> {
                                if (!handleReturn()) return null
                            }
                            is DecodedThumb.DeadEnd -> Unit // Conditional trap/UDF may fall through.
                            is DecodedThumb.TableBranch, is DecodedThumb.ItBlock, is DecodedThumb.Unknown -> return null
                        }
                        itCur = predNext
                    }
                    if (!handleEdge(addr, itCur)) return null
                }
                is DecodedThumb.Return -> {
                    if (!handleReturn()) return null
                }
                is DecodedThumb.DeadEnd -> Unit
                is DecodedThumb.Unknown -> return null
            }
        }

        if (exits.isEmpty()) return null
        if (visitedBytes < MIN_INLINE_BYTES && !hasFunctionCall) return null
        return InlineExitPlan(exits.toList(), requiresCallerReturn = usedCallerReturn)
    }

    private fun decodeThumb(reader: CodeReader, addr: Long): DecodedThumb? {
        val hw1 = reader.readU16(addr) ?: return null
        val is32 = (hw1 ushr 11) in 0x1d..0x1f
        if (!is32) {
            return decodeThumb16(reader, addr, hw1)
        }
        val hw2 = reader.readU16(addr + 2) ?: return null
        return decodeThumb32(reader, addr, hw1, hw2)
    }

    private fun decodeThumb16(reader: CodeReader, addr: Long, hw1: Int): DecodedThumb {
        // Conditional branch B<c> (1101 cccc imm8), UDF (cccc == 1110), SVC (cccc == 1111)
        if ((hw1 and 0xf000) == 0xd000) {
            val cond = (hw1 ushr 8) and 0x0f
            return when (cond) {
                0x0e -> DecodedThumb.DeadEnd(2) // UDF
                0x0f -> DecodedThumb.Normal(2) // SVC returns to next instruction
                else -> {
                    val imm8 = (hw1 and 0xff).toByte().toInt()
                    DecodedThumb.Branch(2, addr + 4 + (imm8 shl 1), conditional = true)
                }
            }
        }
        // Unconditional branch B (1110 0 imm11)
        if ((hw1 and 0xf800) == 0xe000) {
            val raw = hw1 and 0x07ff
            val signed = if ((raw and 0x0400) != 0) raw or -0x0800 else raw
            return DecodedThumb.Branch(2, addr + 4 + (signed shl 1), conditional = false)
        }
        // CBZ / CBNZ (1011 x0i1 imm5 Rn)
        if ((hw1 and 0xf500) == 0xb100) {
            val i = (hw1 ushr 9) and 1
            val imm5 = (hw1 ushr 3) and 0x1f
            val offset = (i shl 6) or (imm5 shl 1)
            return DecodedThumb.Branch(2, addr + 4 + offset, conditional = true)
        }
        // BKPT (1011 1110 imm8)
        if ((hw1 and 0xff00) == 0xbe00) {
            return DecodedThumb.DeadEnd(2)
        }
        // IT block (1011 1111 firstcond mask), mask != 0
        if ((hw1 and 0xff00) == 0xbf00 && (hw1 and 0x000f) != 0) {
            val count = 4 - Integer.numberOfTrailingZeros(hw1 and 0x000f)
            return DecodedThumb.ItBlock(2, count)
        }
        // POP {..., pc} (1011 1101 reglist)
        if ((hw1 and 0xff00) == 0xbd00) {
            return DecodedThumb.Return(2)
        }
        // BX Rm (0100 0111 0 Rm 000)
        if ((hw1 and 0xff87) == 0x4700) {
            val rm = (hw1 ushr 3) and 0x0f
            return if (rm == 14) DecodedThumb.Return(2) else DecodedThumb.Unknown(2)
        }
        // BLX Rm (0100 0111 1 Rm 000)
        if ((hw1 and 0xff87) == 0x4780) {
            return DecodedThumb.Call(2, target = null)
        }
        // MOV pc, Rm (0100 0110 1 Rm 111)
        if ((hw1 and 0xff87) == 0x4687) {
            val rm = (hw1 ushr 3) and 0x0f
            return if (rm == 14) DecodedThumb.Return(2) else DecodedThumb.Unknown(2)
        }
        // ADD pc, Rm (0100 0100 1 Rm 111)
        if ((hw1 and 0xff87) == 0x4487) {
            val rm = (hw1 ushr 3) and 0x0f
            val targets = decodeThumb1ByteJumpTable(reader, addr, rm)
            return if (targets != null) DecodedThumb.TableBranch(2, targets) else DecodedThumb.Unknown(2)
        }
        return DecodedThumb.Normal(2)
    }

    private fun decodeThumb32(reader: CodeReader, addr: Long, hw1: Int, hw2: Int): DecodedThumb {
        // 32-bit branches & miscellaneous control (hw1 = 1111 0..., hw2[15] = 1)
        if ((hw1 and 0xf800) == 0xf000 && (hw2 and 0x8000) != 0) {
            val bit14 = (hw2 ushr 14) and 1
            val bit12 = (hw2 ushr 12) and 1
            if (bit14 == 1 && bit12 == 1) {
                // BL <label>
                val target = decodeThumb32UncondTarget(addr, hw1, hw2)
                return DecodedThumb.Call(4, target = target)
            }
            if (bit14 == 1 && bit12 == 0) {
                // BLX <label>
                return DecodedThumb.Call(4, target = null)
            }
            if (bit14 == 0 && bit12 == 1) {
                // B.W <label>
                val target = decodeThumb32UncondTarget(addr, hw1, hw2)
                return DecodedThumb.Branch(4, target, conditional = false)
            }
            // bit14 == 0 && bit12 == 0: either B<c>.W, UDF.W, or system instruction (DMB/DSB/ISB/MSR/MRS/NOP.W)
            val cond = (hw1 ushr 6) and 0x0f
            if (cond in 0..13) {
                val s = (hw1 ushr 10) and 1
                val j1 = (hw2 ushr 13) and 1
                val j2 = (hw2 ushr 11) and 1
                val imm6 = hw1 and 0x003f
                val imm11 = hw2 and 0x07ff
                val raw = (s shl 20) or (j2 shl 19) or (j1 shl 18) or (imm6 shl 12) or (imm11 shl 1)
                val signed = if (s != 0) raw or -0x0020_0000 else raw
                return DecodedThumb.Branch(4, addr + 4 + signed, conditional = true)
            }
            if ((hw1 and 0xfff0) == 0xf7f0 && (hw2 and 0xf000) == 0xa000) {
                return DecodedThumb.DeadEnd(4) // UDF.W
            }
            return DecodedThumb.Normal(4)
        }
        // LDM.W / POP.W loading PC (hw1 = 1110 100x x0x1 Rn, hw2[15] = 1)
        if ((hw1 and 0xfe50) == 0xe810 && (hw2 and 0x8000) != 0) {
            val rn = hw1 and 0x000f
            return if (rn == 13) DecodedThumb.Return(4) else DecodedThumb.Unknown(4)
        }
        // TBB / TBH table branch (hw1 = 1110 1000 1101 Rn, hw2 = 1111 0000 000x Rm)
        if ((hw1 and 0xfff0) == 0xe8d0 && (hw2 and 0xffe0) == 0xf000) {
            val rn = hw1 and 0x000f
            val isHalfword = (hw2 and 0x0010) != 0
            val rm = hw2 and 0x000f
            if (rn == 15) {
                val targets = decodeThumb2TableBranch(reader, addr, rm, isHalfword)
                if (targets != null) return DecodedThumb.TableBranch(4, targets)
            }
            return DecodedThumb.Unknown(4)
        }
        // LDR.W pc, [...] (hw1 = 1111 1000 x101 Rn, hw2[15:12] == 1111)
        if ((hw1 and 0xff70) == 0xf850 && ((hw2 ushr 12) and 0x0f) == 15) {
            val rn = hw1 and 0x000f
            // Single-register POP.W {pc} encodes as LDR pc, [sp], #4 (0xf85d 0xfb04)
            return if (rn == 13 && hw2 == 0xfb04) DecodedThumb.Return(4) else DecodedThumb.Unknown(4)
        }
        return DecodedThumb.Normal(4)
    }

    /**
     * Resolves LLVM's standard ARMv6-M byte jump-table idiom:
     *   add  rn, pc              (0x4478 | rn)
     *   ldrb rn, [rn, #imm5]     (0x7800 | (imm5 << 6) | (rn << 3) | rn)
     *   lsls rn, rn, #1          (0x0040 | (rn << 3) | rn)
     *   add  pc, rn              (0x4487 | (rn << 3))
     * Only resolves when an exact upper bound `count in 1..64` on `rn` is proven immediately prior.
     */
    private fun decodeThumb1ByteJumpTable(reader: CodeReader, addPcAddr: Long, rn: Int): List<Long>? {
        if (rn !in 0..7 || addPcAddr < 8L) return null
        val prevLsl = reader.readU16(addPcAddr - 2) ?: return null
        if (prevLsl != (0x0040 or (rn shl 3) or rn)) return null
        val prevLdrb = reader.readU16(addPcAddr - 4) ?: return null
        if ((prevLdrb and 0xf83f) != (0x7800 or (rn shl 3) or rn)) return null
        val imm5 = (prevLdrb ushr 6) and 0x1f
        val prevAddPc = reader.readU16(addPcAddr - 6) ?: return null
        if (prevAddPc != (0x4478 or rn)) return null

        val count = findIndexUpperBound(reader, addPcAddr - 6, rn) ?: return null
        val tableStart = (addPcAddr - 6) + 4L + imm5
        val tableEnd = tableStart + count
        val bytes = reader.readBytes(tableStart, count) ?: return null
        val basePc = addPcAddr + 4L
        val targets = ArrayList<Long>(count)
        for (b in bytes) {
            val target = basePc + ((b.toInt() and 0xff) shl 1)
            if (target < tableEnd || reader.readU16(target) == null) return null
            targets.add(target)
        }
        return targets
    }

    /** Resolves ARMv7-M/ARMv8-M PC-relative `TBB [pc, rm]` and `TBH [pc, rm, lsl #1]`. */
    private fun decodeThumb2TableBranch(
        reader: CodeReader,
        tbAddr: Long,
        rm: Int,
        isHalfword: Boolean
    ): List<Long>? {
        if (rm !in 0..7) return null
        val count = findIndexUpperBound(reader, tbAddr, rm) ?: return null
        val tableStart = tbAddr + 4L
        val entryBytes = if (isHalfword) 2 else 1
        val tableEnd = tableStart + count * entryBytes
        val bytes = reader.readBytes(tableStart, count * entryBytes) ?: return null
        val targets = ArrayList<Long>(count)
        for (i in 0 until count) {
            val raw = if (isHalfword) {
                (bytes[i * 2].toInt() and 0xff) or ((bytes[i * 2 + 1].toInt() and 0xff) shl 8)
            } else {
                bytes[i].toInt() and 0xff
            }
            val target = tableStart + (raw shl 1)
            if (target < tableEnd || reader.readU16(target) == null) return null
            targets.add(target)
        }
        return targets
    }

    /**
     * Proves an exact small entry count `1..64` for jump-table index register [reg] by inspecting
     * the preceding 16-bit instructions (bitfield `lsrs reg, rx, #shift` or `cmp reg, #imm` + `bhs`/`bhi`).
     */
    private fun findIndexUpperBound(reader: CodeReader, beforeAddr: Long, reg: Int): Int? {
        var sawBhs = false
        var sawBhi = false
        var scan = beforeAddr - 2L
        for (step in 0 until 6) {
            if (scan < 2L) break
            val hw = reader.readU16(scan) ?: break
            // Conditional branch BHS (cond=2) / BHI (cond=8) preceding the table jump
            if ((hw and 0xf000) == 0xd000) {
                val cond = (hw ushr 8) and 0x0f
                if (cond == 0x2) sawBhs = true
                if (cond == 0x8) sawBhi = true
                scan -= 2L
                continue
            }
            // CMP reg, #imm8 (0010 1 reg imm8)
            if ((hw and 0xf800) == 0x2800 && ((hw ushr 8) and 7) == reg) {
                val imm8 = hw and 0xff
                val bound = when {
                    sawBhs -> imm8
                    sawBhi -> imm8 + 1
                    else -> null
                }
                if (bound != null && bound in 1..64) return bound
            }
            // LSRS reg, rm, #shift (0000 1 imm5 rm reg) -> value fits in (32 - shift) bits
            if ((hw and 0xf800) == 0x0800 && (hw and 7) == reg) {
                val shift = (hw ushr 6) and 0x1f
                if (shift in 26..31) {
                    return 1 shl (32 - shift)
                }
                return null
            }
            // Check 32-bit UBFX reg, rn, #lsb, #width (hw1 = 1111 0011 1100 rn, hw2 = 0 imm3 rd imm2 0 widthm1)
            if (scan >= 2L) {
                val prevHw = reader.readU16(scan - 2L)
                if (prevHw != null && (prevHw and 0xfff0) == 0xf3c0 && ((hw ushr 8) and 0x0f) == reg && (hw and 0x8020) == 0) {
                    val width = (hw and 0x1f) + 1
                    if (width in 1..6) return 1 shl width
                    return null
                }
            }
            scan -= 2L
        }
        return null
    }

    private fun decodeThumb32UncondTarget(addr: Long, hw1: Int, hw2: Int): Long {
        val s = (hw1 ushr 10) and 1
        val j1 = (hw2 ushr 13) and 1
        val j2 = (hw2 ushr 11) and 1
        val i1 = (j1 xor s) xor 1
        val i2 = (j2 xor s) xor 1
        val imm10 = hw1 and 0x03ff
        val imm11 = hw2 and 0x07ff
        val raw = (s shl 24) or (i1 shl 23) or (i2 shl 22) or (imm10 shl 12) or (imm11 shl 1)
        val signed = if (s != 0) raw or -0x0200_0000 else raw
        return addr + 4 + signed
    }

    internal interface CodeReader {
        fun readU16(addr: Long): Int?
        fun readBytes(addr: Long, count: Int): ByteArray?
    }

    private class ElfCodeReader(
        private val raf: RandomAccessFile,
        private val execSections: List<ExecSection>,
        private val primarySection: ExecSection
    ) : CodeReader {
        private val primaryBytes: ByteArray? = if (primarySection.size <= MAX_INLINE_EXEC_SLICE_BYTES) {
            ByteArray(primarySection.size.toInt()).also {
                raf.seek(primarySection.fileOffset)
                raf.readFully(it)
            }
        } else {
            null
        }

        override fun readU16(addr: Long): Int? {
            if (addr < 0 || (addr and 1L) != 0L) return null
            val local = primaryBytes
            if (local != null && addr >= primarySection.vma && addr + 2 <= primarySection.endVma) {
                val off = (addr - primarySection.vma).toInt()
                return (local[off].toInt() and 0xff) or ((local[off + 1].toInt() and 0xff) shl 8)
            }
            val bytes = readBytes(addr, 2) ?: return null
            return (bytes[0].toInt() and 0xff) or ((bytes[1].toInt() and 0xff) shl 8)
        }

        override fun readBytes(addr: Long, count: Int): ByteArray? {
            if (addr < 0 || count <= 0) return null
            val local = primaryBytes
            if (local != null && addr >= primarySection.vma && addr + count <= primarySection.endVma) {
                val off = (addr - primarySection.vma).toInt()
                return local.copyOfRange(off, off + count)
            }
            val sec = execSections.firstOrNull { addr >= it.vma && addr + count <= it.endVma } ?: return null
            val out = ByteArray(count)
            raf.seek(sec.fileOffset + (addr - sec.vma))
            raf.readFully(out)
            return out
        }
    }

    private class Cursor(val bytes: ByteArray, var pos: Int = 0) {
        val remaining: Int get() = bytes.size - pos

        fun readU8(): Int = bytes[pos++].toInt() and 0xff

        fun readU16(): Int {
            val b0 = bytes[pos++].toInt() and 0xff
            val b1 = bytes[pos++].toInt() and 0xff
            return b0 or (b1 shl 8)
        }

        fun readU24(): Int {
            val b0 = bytes[pos++].toInt() and 0xff
            val b1 = bytes[pos++].toInt() and 0xff
            val b2 = bytes[pos++].toInt() and 0xff
            return b0 or (b1 shl 8) or (b2 shl 16)
        }

        fun readU32(): Long {
            val b0 = bytes[pos++].toLong() and 0xff
            val b1 = bytes[pos++].toLong() and 0xff
            val b2 = bytes[pos++].toLong() and 0xff
            val b3 = bytes[pos++].toLong() and 0xff
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readU64(): Long {
            val lo = readU32()
            val hi = readU32()
            return lo or (hi shl 32)
        }

        fun readOffset(offsetSize: Int): Long = if (offsetSize == 8) readU64() else readU32()

        fun readAddress(addressSize: Int): Long = if (addressSize == 8) readU64() else readU32()

        fun readUleb128(): Long {
            var result = 0L
            var shift = 0
            while (pos < bytes.size) {
                val b = bytes[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
                if (shift >= 64) break
            }
            return result
        }

        fun readSleb128(): Long {
            var result = 0L
            var shift = 0
            var b = 0
            while (pos < bytes.size) {
                b = bytes[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                shift += 7
                if ((b and 0x80) == 0) break
                if (shift >= 64) break
            }
            if (shift < 64 && (b and 0x40) != 0) {
                result = result or (-1L shl shift)
            }
            return result
        }
    }
}
