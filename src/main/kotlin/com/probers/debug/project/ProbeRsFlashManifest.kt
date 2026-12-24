package com.probers.debug.project

import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin parser, path resolver, validator, and starter template generator for
 * ChipProbe declarative Flash manifests (`chipprobe-flash.toml`).
 *
 * Relative image paths resolve against the manifest's parent directory first, falling back to
 * the active working directory when not found next to the manifest; absolute paths are used as-is.
 */
object ProbeRsFlashManifest {

    val DEFAULT_MANIFEST_CANDIDATES = listOf(
        "chipprobe-flash.toml",
        "flash.toml",
        ".chipprobe/flash.toml"
    )

    enum class FlashImageFormat(
        val cliValue: String?,
        val requiresBaseAddress: Boolean,
        private val labelKey: String
    ) {
        AUTO(null, false, "hw.flash.format.auto"),
        BIN("bin", true, "hw.flash.format.bin"),
        HEX("hex", false, "hw.flash.format.hex"),
        ELF("elf", false, "hw.flash.format.elf"),
        UF2("uf2", false, "hw.flash.format.uf2");

        val displayName: String get() = message(labelKey)

        override fun toString(): String = displayName

        companion object {
            fun fromManifestToken(raw: String): FlashImageFormat? = when (raw.trim().lowercase(Locale.ROOT)) {
                "", "auto", "target" -> AUTO
                "bin", "binary", "raw" -> BIN
                "hex", "ihex" -> HEX
                "elf", "axf" -> ELF
                "uf2" -> UF2
                else -> null
            }

            fun resolveEffective(configured: FlashImageFormat, filePath: String): FlashImageFormat {
                if (configured != AUTO) return configured
                val name = File(filePath.trim()).name.lowercase(Locale.ROOT)
                return when {
                    name.endsWith(".bin") -> BIN
                    name.endsWith(".hex") || name.endsWith(".ihex") -> HEX
                    name.endsWith(".uf2") -> UF2
                    else -> ELF
                }
            }
        }
    }

    data class ManifestDefaults(
        val chip: String? = null,
        val resetAfter: Boolean? = null,
        val chipErase: Boolean? = null,
        val restoreUnwritten: Boolean? = null,
        val preverify: Boolean? = null,
        val verify: Boolean? = null,
        val allowEraseAll: Boolean? = null
    )

    data class FlashImageEntry(
        val name: String,
        val rawPath: String,
        val resolvedFile: File,
        val format: FlashImageFormat = FlashImageFormat.AUTO,
        val baseAddress: Long? = null,
        val maxSizeBytes: Long? = null,
        val skipBytes: Long = 0L,
        val enabled: Boolean = true
    ) {
        val effectiveFormat: FlashImageFormat
            get() = FlashImageFormat.resolveEffective(format, resolvedFile.name.ifEmpty { rawPath })

        val displayName: String
            get() = name.ifBlank { resolvedFile.name.ifEmpty { rawPath } }
    }

    data class ParsedManifest(
        val sourceFile: File?,
        val defaults: ManifestDefaults,
        val images: List<FlashImageEntry>
    )

    data class ItemValidation(
        val entry: FlashImageEntry,
        val payloadBytes: Long?,
        val endAddressExclusive: Long?,
        val error: String? = null,
        val warning: String? = null
    )

    data class PlanValidation(
        val items: List<ItemValidation>,
        val blockingErrors: List<String>,
        val warnings: List<String>
    ) {
        val hasErrors: Boolean get() = blockingErrors.isNotEmpty()
        val hasWarnings: Boolean get() = warnings.isNotEmpty()
    }

    /**
     * Resolves an image path with relative-path priority:
     * 1. Absolute path -> normalized as-is.
     * 2. Relative path -> checked relative to [manifestDir] first; if missing there and [workDir]
     *    differs, falls back to [workDir]; otherwise retains the manifest-relative path for clear errors.
     */
    fun resolveImagePath(rawPath: String, manifestDir: File?, workDir: File? = null): File {
        val trimmed = rawPath.trim()
        // Normalize Windows-style backslashes in manifest paths so cross-platform TOML manifests resolve on POSIX.
        val platformPath = if (File.separatorChar == '/') trimmed.replace('\\', '/') else trimmed
        val direct = File(platformPath)
        if (direct.isAbsolute) return direct.normalize()
        if (manifestDir != null) {
            val fromManifest = manifestDir.resolve(platformPath).normalize()
            if (fromManifest.isFile || workDir == null) return fromManifest
            val fromWork = workDir.resolve(platformPath).normalize()
            if (fromWork.isFile) return fromWork
            return fromManifest
        }
        return if (workDir != null) workDir.resolve(platformPath).normalize() else direct.normalize()
    }

    /**
     * Converts [targetFile] to a forward-slash relative path when inside [baseDir], otherwise
     * returns the absolute path. Useful when generating manifests or storing concise references.
     */
    fun preferRelativePath(targetFile: File, baseDir: File?): String {
        val normalizedTarget = targetFile.absoluteFile.normalize().toPath()
        if (baseDir != null) {
            val normalizedBase = baseDir.absoluteFile.normalize().toPath()
            if (normalizedTarget.startsWith(normalizedBase)) {
                val rel = normalizedBase.relativize(normalizedTarget).toString().replace('\\', '/')
                if (rel.isNotEmpty()) return rel
            }
        }
        return normalizedTarget.toString()
    }

    fun discoverDefaultManifest(workDir: File?, projectBaseDir: File? = null): File? {
        val dirs = buildList {
            if (workDir != null && workDir.isDirectory) add(workDir.absoluteFile.normalize())
            if (projectBaseDir != null && projectBaseDir.isDirectory) {
                val norm = projectBaseDir.absoluteFile.normalize()
                if (none { it.path.equals(norm.path, ignoreCase = true) }) add(norm)
            }
        }
        for (dir in dirs) {
            for (rel in DEFAULT_MANIFEST_CANDIDATES) {
                val candidate = dir.resolve(rel).normalize()
                if (candidate.isFile) return candidate
            }
        }
        return null
    }

    fun parseFile(manifestFile: File, workDir: File? = null): ParsedManifest {
        require(manifestFile.isFile) { message("hw.flash.manifest.missing", manifestFile.path) }
        val text = manifestFile.readText(StandardCharsets.UTF_8)
        return parse(text, manifestDir = manifestFile.absoluteFile.parentFile, workDir = workDir, sourceFile = manifestFile)
    }

    fun parse(
        content: String,
        manifestDir: File? = null,
        workDir: File? = null,
        sourceFile: File? = null
    ): ParsedManifest {
        val normalized = content.removePrefix("\uFEFF")
        var chip: String? = null
        var resetAfter: Boolean? = null
        var chipErase: Boolean? = null
        var restoreUnwritten: Boolean? = null
        var preverify: Boolean? = null
        var verify: Boolean? = null
        var allowEraseAll: Boolean? = null

        class RawImage(val startLine: Int) {
            var name: String? = null
            var path: String? = null
            var format: FlashImageFormat = FlashImageFormat.AUTO
            var baseAddress: Long? = null
            var endAddress: Long? = null
            var maxSizeBytes: Long? = null
            var skipBytes: Long = 0L
            var enabled: Boolean = true
        }

        val rawImages = mutableListOf<RawImage>()
        var currentImage: RawImage? = null
        var activeSection = ""

        normalized.lines().forEachIndexed { idx, rawLine ->
            val lineNo = idx + 1
            val line = stripTomlComment(rawLine).trim()
            if (line.isEmpty()) return@forEachIndexed

            if (line.startsWith("[[") && line.endsWith("]]")) {
                val sectionName = line.substring(2, line.length - 2).trim().lowercase(Locale.ROOT)
                activeSection = sectionName
                if (sectionName == "image" || sectionName == "images") {
                    currentImage = RawImage(lineNo).also(rawImages::add)
                } else {
                    currentImage = null
                }
                return@forEachIndexed
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                activeSection = line.substring(1, line.length - 1).trim().lowercase(Locale.ROOT)
                currentImage = null
                return@forEachIndexed
            }

            val eq = findKeyValueSeparator(line)
            if (eq <= 0) {
                throw IllegalArgumentException(message("hw.flash.manifest.syntax", lineNo, line))
            }
            val key = line.substring(0, eq).trim().lowercase(Locale.ROOT)
            val rawVal = line.substring(eq + 1).trim()

            val img = currentImage
            if (img == null) {
                if (activeSection.isEmpty() || activeSection == "defaults" || activeSection == "flash") {
                    when (key) {
                        "chip" -> chip = parseTomlString(rawVal, lineNo, key)
                        "reset_after", "reset" -> resetAfter = parseTomlBoolean(rawVal, lineNo, key)
                        "chip_erase" -> chipErase = parseTomlBoolean(rawVal, lineNo, key)
                        "restore_unwritten" -> restoreUnwritten = parseTomlBoolean(rawVal, lineNo, key)
                        "preverify" -> preverify = parseTomlBoolean(rawVal, lineNo, key)
                        "verify" -> verify = parseTomlBoolean(rawVal, lineNo, key)
                        "allow_erase_all" -> allowEraseAll = parseTomlBoolean(rawVal, lineNo, key)
                    }
                }
            } else {
                when (key) {
                    "name", "label" -> img.name = parseTomlString(rawVal, lineNo, key)
                    "path", "file" -> img.path = parseTomlString(rawVal, lineNo, key)
                    "format", "binary_format" -> {
                        val token = parseTomlString(rawVal, lineNo, key)
                        img.format = FlashImageFormat.fromManifestToken(token)
                            ?: throw IllegalArgumentException(message("hw.flash.manifest.bad.format", lineNo, token))
                    }
                    "address", "base_address", "start", "start_address" -> {
                        img.baseAddress = parseTomlAddressOrSize(rawVal, lineNo, key)
                    }
                    "end", "end_address" -> {
                        img.endAddress = parseTomlAddressOrSize(rawVal, lineNo, key)
                    }
                    "max_size", "size" -> {
                        img.maxSizeBytes = parseTomlAddressOrSize(rawVal, lineNo, key)
                    }
                    "range" -> {
                        val rangeText = parseTomlString(rawVal, lineNo, key)
                        val (start, maxSize) = parseAddressRange(rangeText, lineNo)
                        img.baseAddress = start
                        img.maxSizeBytes = maxSize
                    }
                    "skip", "skip_bytes" -> {
                        img.skipBytes = parseTomlAddressOrSize(rawVal, lineNo, key)
                    }
                    "enabled" -> {
                        img.enabled = parseTomlBoolean(rawVal, lineNo, key)
                    }
                }
            }
        }

        if (rawImages.isEmpty()) {
            throw IllegalArgumentException(message("hw.flash.manifest.no.images"))
        }

        val entries = rawImages.map { raw ->
            val pathStr = raw.path?.trim().orEmpty()
            if (pathStr.isEmpty()) {
                throw IllegalArgumentException(message("hw.flash.manifest.missing.path", raw.startLine))
            }
            val resolvedFile = resolveImagePath(pathStr, manifestDir, workDir)
            val maxSize = when {
                raw.maxSizeBytes != null -> raw.maxSizeBytes
                raw.endAddress != null -> {
                    val start = raw.baseAddress
                        ?: throw IllegalArgumentException(message("hw.flash.manifest.end.needs.start", raw.startLine))
                    val diff = raw.endAddress!! - start
                    if (diff <= 0L) {
                        throw IllegalArgumentException(message("hw.flash.manifest.invalid.range", raw.startLine))
                    }
                    diff
                }
                else -> null
            }
            FlashImageEntry(
                name = raw.name?.trim().orEmpty().ifBlank { resolvedFile.name.ifEmpty { pathStr } },
                rawPath = pathStr,
                resolvedFile = resolvedFile,
                format = raw.format,
                baseAddress = raw.baseAddress,
                maxSizeBytes = maxSize,
                skipBytes = raw.skipBytes,
                enabled = raw.enabled
            )
        }

        return ParsedManifest(
            sourceFile = sourceFile,
            defaults = ManifestDefaults(
                chip = chip?.takeIf(String::isNotBlank),
                resetAfter = resetAfter,
                chipErase = chipErase,
                restoreUnwritten = restoreUnwritten,
                preverify = preverify,
                verify = verify,
                allowEraseAll = allowEraseAll
            ),
            images = entries
        )
    }

    /**
     * Validates all entries for file existence, `.bin` address/skip/max_size bounds, inter-image
     * address overlaps, and chip NVM range coverage (non-blocking warning for custom/external Flash).
     */
    fun validatePlan(
        entries: List<FlashImageEntry>,
        memoryInfo: ChipTargetMemoryInfo? = null
    ): PlanValidation {
        val blockingErrors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val diagnostics = mutableListOf<ItemValidation>()

        val mergedNvmExtents = mergeContiguousRegions(memoryInfo?.nvmRegions.orEmpty())
        data class PlacedBin(val entry: FlashImageEntry, val start: Long, val end: Long)
        val placedBins = mutableListOf<PlacedBin>()

        val enabledEntries = entries.filter { it.enabled }
        if (enabledEntries.isEmpty()) {
            blockingErrors.add(message("hw.flash.none.selected"))
        }

        for (entry in entries) {
            val file = entry.resolvedFile
            val effFormat = entry.effectiveFormat
            var itemErr: String? = null
            var itemWarn: String? = null
            var payloadBytes: Long? = null
            var endExclusive: Long? = null

            if (!file.isFile) {
                itemErr = message("hw.flash.file.missing", file.path)
            } else {
                val fileSize = file.length()
                if (fileSize <= 0L) {
                    itemErr = message("hw.flash.file.empty", file.name)
                } else if (effFormat == FlashImageFormat.BIN) {
                    val base = entry.baseAddress
                    if (base == null || base < 0L) {
                        itemErr = message("hw.flash.bin.address.required", entry.displayName)
                    } else if (entry.skipBytes < 0L || entry.skipBytes >= fileSize) {
                        itemErr = message("hw.flash.bin.skip.invalid", entry.displayName, entry.skipBytes, fileSize)
                    } else {
                        val payload = fileSize - entry.skipBytes
                        payloadBytes = payload
                        if (base > Long.MAX_VALUE - payload) {
                            itemErr = message("hw.flash.bin.address.overflow", entry.displayName)
                        } else {
                            val end = base + payload
                            endExclusive = end
                            val limit = entry.maxSizeBytes
                            if (limit != null && limit <= 0L) {
                                itemErr = message("hw.flash.bin.maxsize.invalid", entry.displayName)
                            } else if (limit != null && payload > limit) {
                                itemErr = message(
                                    "hw.flash.bin.maxsize.exceeded",
                                    entry.displayName,
                                    ProbeRsHardwareOps.formatByteSize(payload),
                                    ProbeRsHardwareOps.formatByteSize(limit)
                                )
                            } else {
                                if (entry.enabled) {
                                    placedBins.add(PlacedBin(entry, base, end))
                                }
                                if (mergedNvmExtents.isNotEmpty() && !isCoveredByAnyRegion(base, end, mergedNvmExtents)) {
                                    itemWarn = message(
                                        "hw.flash.bin.outside.nvm",
                                        entry.displayName,
                                        "0x%08X..0x%08X".format(base, end)
                                    )
                                }
                            }
                        }
                    }
                } else {
                    payloadBytes = fileSize
                }
            }

            if (entry.enabled) {
                if (itemErr != null) blockingErrors.add(itemErr)
                if (itemWarn != null) warnings.add(itemWarn)
            }

            diagnostics.add(
                ItemValidation(
                    entry = entry,
                    payloadBytes = payloadBytes,
                    endAddressExclusive = endExclusive,
                    error = itemErr,
                    warning = itemWarn
                )
            )
        }

        // Check pairwise overlaps among enabled BIN placements.
        val sortedBins = placedBins.sortedBy { it.start }
        for (i in 0 until sortedBins.size - 1) {
            val a = sortedBins[i]
            val b = sortedBins[i + 1]
            if (a.end > b.start) {
                blockingErrors.add(
                    message(
                        "hw.flash.bin.overlap",
                        a.entry.displayName,
                        "0x%08X..0x%08X".format(a.start, a.end),
                        b.entry.displayName,
                        "0x%08X..0x%08X".format(b.start, b.end)
                    )
                )
            }
        }

        return PlanValidation(
            items = diagnostics,
            blockingErrors = blockingErrors.distinct(),
            warnings = warnings.distinct()
        )
    }

    fun renderSampleManifest(
        chipName: String? = null,
        primaryFlashStart: Long? = null,
        primaryFlashSize: Long? = null
    ): String {
        val base = primaryFlashStart ?: 0x08000000L
        val appOffset = if (primaryFlashSize != null && primaryFlashSize >= 0x20000L) 0x10000L else 0x4000L
        val fixtureOffset = if (primaryFlashSize != null && primaryFlashSize >= 0x80000L) 0x60000L else appOffset * 2
        val chipComment = chipName?.trim()?.takeIf(String::isNotEmpty)?.let { "# Target chip: $it\n" }.orEmpty()
        return buildString {
            appendLine("# ChipProbe Debugger Flash Manifest (chipprobe-flash.toml)")
            append(chipComment)
            appendLine("# Relative paths resolve against this manifest file's directory first (absolute paths are also supported).")
            appendLine()
            appendLine("reset_after = true")
            appendLine("restore_unwritten = true")
            appendLine("verify = true")
            appendLine("# preverify = false")
            appendLine("# chip_erase = false")
            appendLine()
            appendLine("[[image]]")
            appendLine("name = \"Bootloader\"")
            appendLine("path = \"firmware/bootloader.bin\"")
            appendLine("address = 0x%08X".format(base))
            appendLine("max_size = \"%s\"".format(ProbeRsHardwareOps.formatByteSize(appOffset).replace(" ", "")))
            appendLine("enabled = true")
            appendLine()
            appendLine("[[image]]")
            appendLine("name = \"Application (Packed)\"")
            appendLine("path = \"firmware/app.bin\"")
            appendLine("address = 0x%08X".format(base + appOffset))
            appendLine("# skip = 0")
            appendLine("enabled = true")
            appendLine()
            appendLine("[[image]]")
            appendLine("name = \"Test Fixture / NVS Data\"")
            appendLine("path = \"fixtures/test_data.bin\"")
            appendLine("address = 0x%08X".format(base + fixtureOffset))
            appendLine("max_size = \"16KiB\"")
            appendLine("enabled = false")
        }
    }

    private fun mergeContiguousRegions(regions: List<ChipMemoryRegion>): List<Pair<Long, Long>> {
        if (regions.isEmpty()) return emptyList()
        val sorted = regions.sortedBy { it.startAddress }
        val merged = mutableListOf<Pair<Long, Long>>()
        var curStart = sorted[0].startAddress
        var curEnd = sorted[0].endAddress
        for (i in 1 until sorted.size) {
            val r = sorted[i]
            if (r.startAddress <= curEnd) {
                curEnd = maxOf(curEnd, r.endAddress)
            } else {
                merged.add(curStart to curEnd)
                curStart = r.startAddress
                curEnd = r.endAddress
            }
        }
        merged.add(curStart to curEnd)
        return merged
    }

    private fun isCoveredByAnyRegion(start: Long, end: Long, extents: List<Pair<Long, Long>>): Boolean =
        extents.any { (rStart, rEnd) -> start >= rStart && end <= rEnd }

    private fun stripTomlComment(line: String): String {
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (i in line.indices) {
            val c = line[i]
            when {
                inDouble -> {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inDouble = false
                    }
                }
                inSingle -> {
                    if (c == '\'') inSingle = false
                }
                else -> when (c) {
                    '"' -> inDouble = true
                    '\'' -> inSingle = true
                    '#' -> return line.substring(0, i)
                }
            }
        }
        return line
    }

    private fun findKeyValueSeparator(line: String): Int {
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (i in line.indices) {
            val c = line[i]
            when {
                inDouble -> {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inDouble = false
                }
                inSingle -> if (c == '\'') inSingle = false
                else -> when (c) {
                    '"' -> inDouble = true
                    '\'' -> inSingle = true
                    '=' -> return i
                }
            }
        }
        return -1
    }

    private fun parseTomlString(raw: String, lineNo: Int, key: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
            val inner = trimmed.substring(1, trimmed.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                if (c == '\\' && i + 1 < inner.length) {
                    when (val next = inner[i + 1]) {
                        '\\' -> sb.append('\\')
                        '"' -> sb.append('"')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> {
                            sb.append('\\').append(next)
                        }
                    }
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }
        if (trimmed.length >= 2 && trimmed.startsWith('\'') && trimmed.endsWith('\'')) {
            return trimmed.substring(1, trimmed.length - 1)
        }
        throw IllegalArgumentException(message("hw.flash.manifest.bad.string", lineNo, key, trimmed))
    }

    private fun parseTomlBoolean(raw: String, lineNo: Int, key: String): Boolean = when (raw.trim().lowercase(Locale.ROOT)) {
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException(message("hw.flash.manifest.bad.bool", lineNo, key, raw))
    }

    private fun parseTomlAddressOrSize(raw: String, lineNo: Int, key: String): Long {
        val trimmed = raw.trim()
        val unquoted = if (
            trimmed.length >= 2 &&
            ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith('\'') && trimmed.endsWith('\'')))
        ) {
            parseTomlString(trimmed, lineNo, key)
        } else {
            trimmed
        }
        val parsed = ProbeRsHardwareOps.parseHexOrSizeNumber(unquoted)
            ?: throw IllegalArgumentException(message("hw.flash.manifest.bad.number", lineNo, key, raw))
        if (parsed < 0L) {
            throw IllegalArgumentException(message("hw.flash.manifest.bad.number", lineNo, key, raw))
        }
        return parsed
    }

    private fun parseAddressRange(rangeText: String, lineNo: Int): Pair<Long, Long> {
        val inclusive = rangeText.contains("..=")
        val parts = if (inclusive) rangeText.split("..=", limit = 2) else rangeText.split("..", limit = 2)
        if (parts.size != 2) {
            throw IllegalArgumentException(message("hw.flash.manifest.invalid.range", lineNo))
        }
        val start = ProbeRsHardwareOps.parseHexOrSizeNumber(parts[0])
            ?: throw IllegalArgumentException(message("hw.flash.manifest.invalid.range", lineNo))
        val endRaw = ProbeRsHardwareOps.parseHexOrSizeNumber(parts[1])
            ?: throw IllegalArgumentException(message("hw.flash.manifest.invalid.range", lineNo))
        val endExclusive = if (inclusive) endRaw + 1L else endRaw
        val size = endExclusive - start
        if (start < 0L || size <= 0L) {
            throw IllegalArgumentException(message("hw.flash.manifest.invalid.range", lineNo))
        }
        return start to size
    }
}
