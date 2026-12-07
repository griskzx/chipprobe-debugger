package com.probers.debug.cli

import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.model.ChipTargetMemoryInfo
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeTargetSniffResult
import com.probers.debug.model.WireProtocol
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Hardware operations backed by `probe-rs` CLI:
 * - Chip NVM/RAM memory map inspection (`probe-rs chip info <CHIP>`)
 * - Two-stage MCU target connection sniffer (USB probe check + SWD/JTAG bus & target memory read)
 * - Multi-mode Flash Erase (Full Chip, First/Second Half 50%, Custom Address Range `[start, start+len)`, Sector/Restore)
 * - Non-destructive Flash Readback / Firmware Dump (`probe-rs read --output ...`)
 */
object ProbeRsHardwareOps {

    enum class StandaloneEraseKind(val displayName: String) {
        FULL_CHIP("全片擦除 (Full Chip Erase)"),
        FIRST_HALF("前半区擦除 (前 50% 主 Flash)"),
        SECOND_HALF("后半区擦除 (后 50% 主 Flash)"),
        CUSTOM_RANGE("指定地址区间擦除 (Custom Range)");

        override fun toString(): String = displayName
    }

    enum class ReadbackDumpFormat(val cliFormat: String, val extension: String, val displayName: String) {
        BINARY("binary", "bin", "原始二进制 (.bin)"),
        INTEL_HEX("ihex", "hex", "Intel HEX (.hex)");

        override fun toString(): String = displayName
    }

    data class EraseExecutionPlan(
        val title: String,
        val commandArgs: List<String>,
        val tempPayloadFile: File? = null,
        val description: String
    )

    private data class CliExecOutcome(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false
    )

    private val chipMemoryCache = ConcurrentHashMap<String, ChipTargetMemoryInfo>()
    private val MEMORY_REGION_REGEX = Regex(
        """^\s*(NVM|RAM)\s*:\s*0x([0-9a-fA-F_]+)\.\.0x([0-9a-fA-F_]+)\s*\(([^)]+)\)"""
    )
    private val CORE_LINE_REGEX = Regex("""^\s*-\s*(.+)$""")
    private val READ_WORD_REGEX = Regex("""(?:(?:0x)?[0-9a-f]+:\s*)?(?:0x)?([0-9a-f]{1,8})""", RegexOption.IGNORE_CASE)
    private val BUS_TOPOLOGY = Regex(
        """^(?:Debug Port:\s*(?:DPv\d+|Version\s+\d+)|(?:(?:0x[0-9a-f]+|\d+)\s+)?(?:MemoryAP|Memory Access Port|ROM Table)\b)""",
        RegexOption.IGNORE_CASE
    )
    private val BUS_IDENTIFIER = Regex(
        """\b(?:DPIDR|idcode)\s*[:=]\s*0x[0-9a-f]+|^Memory Map:|^(?:ARM Chip|RISC-V Chip|Xtensa)\b|\bComponent\s+0x[0-9a-f]+|\bDesigner:\s*(?!None\b)[a-z0-9]""",
        RegexOption.IGNORE_CASE
    )

    fun parseHexOrSizeNumber(raw: String): Long? {
        val text = raw.trim().replace("_", "").replace(",", "")
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        if (lower.startsWith("0x")) {
            return lower.removePrefix("0x").toLongOrNull(16)
        }
        val unitMatch = Regex("""^(\d+(?:\.\d+)?)\s*(kib|kb|k|mib|mb|m|b)?$""").matchEntire(lower)
        if (unitMatch != null) {
            val number = unitMatch.groupValues[1].toDoubleOrNull() ?: return null
            val mult = when (unitMatch.groupValues[2]) {
                "kib", "kb", "k" -> 1024.0
                "mib", "mb", "m" -> 1024.0 * 1024.0
                else -> 1.0
            }
            return (number * mult).toLong()
        }
        return lower.toLongOrNull()
    }

    fun formatByteSize(bytes: Long): String = ChipMemoryRegion.formatSize(bytes)

    fun parseChipMemoryInfo(fallbackChipName: String, rawOutput: String): ChipTargetMemoryInfo? {
        val lines = rawOutput.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        var chipTitle = fallbackChipName.trim()
        val cores = mutableListOf<String>()
        val nvmRegions = mutableListOf<ChipMemoryRegion>()
        val ramRegions = mutableListOf<ChipMemoryRegion>()
        var inCores = false

        for ((idx, line) in lines.withIndex()) {
            if (idx == 0 && !line.contains(':') && !line.startsWith("-")) {
                chipTitle = line.trim()
                continue
            }
            if (line.trim().startsWith("Cores")) {
                inCores = true
                continue
            }
            val regionMatch = MEMORY_REGION_REGEX.find(line)
            if (regionMatch != null) {
                inCores = false
                val kind = regionMatch.groupValues[1].uppercase(Locale.ROOT)
                val start = regionMatch.groupValues[2].replace("_", "").toLongOrNull(16) ?: continue
                val end = regionMatch.groupValues[3].replace("_", "").toLongOrNull(16) ?: continue
                if (end <= start) continue
                val displaySize = regionMatch.groupValues[4].trim()
                val region = ChipMemoryRegion(
                    kind = kind,
                    startAddress = start,
                    endAddress = end,
                    sizeBytes = end - start,
                    displaySize = displaySize
                )
                if (kind == "NVM") nvmRegions.add(region) else ramRegions.add(region)
                continue
            }
            if (inCores) {
                val coreMatch = CORE_LINE_REGEX.find(line)
                if (coreMatch != null) {
                    cores.add(coreMatch.groupValues[1].trim())
                } else if (!line.startsWith(" ")) {
                    inCores = false
                }
            }
        }

        if (nvmRegions.isEmpty() && ramRegions.isEmpty() && cores.isEmpty()) return null
        return ChipTargetMemoryInfo(
            chipName = chipTitle.ifBlank { fallbackChipName },
            cores = cores,
            nvmRegions = nvmRegions,
            ramRegions = ramRegions
        )
    }

    fun getChipMemoryInfo(
        chipName: String,
        probeRsExecutable: String = "probe-rs",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null
    ): ChipTargetMemoryInfo? {
        val trimmedChip = chipName.trim()
        if (trimmedChip.isEmpty()) return null
        val resolvedExe = ProbeRsCliService.resolveExecutable(probeRsExecutable, customEnv, passParentEnvs, baseDir)
        val exeFile = File(resolvedExe)
        if (!exeFile.isAbsolute && exeFile.parent == null) return null

        val cacheKey = "$resolvedExe::${trimmedChip.lowercase(Locale.ROOT)}"
        chipMemoryCache[cacheKey]?.let { return it }

        val outcome = runCli(
            args = listOf(resolvedExe, "chip", "info", trimmedChip),
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workDir = baseDir,
            timeoutSeconds = 6
        )
        if (outcome.exitCode != 0) return null
        val parsed = parseChipMemoryInfo(trimmedChip, outcome.output) ?: return null
        chipMemoryCache[cacheKey] = parsed
        return parsed
    }

    /**
     * Two-stage MCU connection sniffer:
     * 1. Verifies USB Debug Probe detection (`probe-rs list`).
     * 2. Probes SWD/JTAG bus (`probe-rs info`) and, when a target chip is selected, performs
     *    a non-destructive 32-bit word read (`probe-rs read`) to confirm actual MCU attachment.
     */
    fun sniffTargetConnection(
        chipName: String,
        probeSelector: String,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        probeRsExecutable: String = "probe-rs",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null
    ): ProbeTargetSniffResult {
        val scan = ProbeRsCliService.scanProbes(
            probeRsExecutable = probeRsExecutable,
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workingDir = baseDir
        )
        if (scan.errorMessage != null) {
            return ProbeTargetSniffResult(
                probeFound = false,
                mcuConnected = false,
                connectedProbes = emptyList(),
                selectedProbeLabel = "不可用",
                detectedDetails = emptyList(),
                chipMemoryInfo = null,
                summaryTitle = "无法启动 probe-rs 工具",
                diagnosticAdvice = scan.errorMessage,
                rawOutput = scan.errorMessage
            )
        }

        if (scan.probes.isEmpty()) {
            return ProbeTargetSniffResult(
                probeFound = false,
                mcuConnected = false,
                connectedProbes = emptyList(),
                selectedProbeLabel = "未检测到 USB 调试探针",
                detectedDetails = emptyList(),
                chipMemoryInfo = null,
                summaryTitle = "未检测到调试探针 (USB)",
                diagnosticAdvice = "请检查 ST-Link / J-Link / CMSIS-DAP USB 数据线是否插稳（排除纯充电线）；Linux 下请确认已配置 probe-rs udev 权限规则。",
                rawOutput = "No debug probes were found."
            )
        }

        val resolvedExe = scan.resolvedExecutable
        val matchedProbe = if (probeSelector.isNotBlank()) {
            scan.probes.firstOrNull { it.probeSelector == probeSelector.trim() }
        } else {
            scan.probes.firstOrNull()
        }
        val activeSelector = probeSelector.trim().ifBlank { matchedProbe?.probeSelector.orEmpty() }
        val selectedLabel = matchedProbe?.displayLabel
            ?: if (probeSelector.isNotBlank()) "指定探针 ($probeSelector - 当前未在线)" else scan.probes.first().displayLabel

        if (probeSelector.isNotBlank() && matchedProbe == null) {
            return ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = false,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = scan.probes.map { "在线探针: ${it.displayLabel}" },
                chipMemoryInfo = null,
                summaryTitle = "指定的调试探针未在线",
                diagnosticAdvice = "当前连接了 ${scan.probes.size} 个探针，但未匹配到 '$probeSelector'。请清空调试探针下拉框（使用自动选择）或切换为当前在线探针。",
                rawOutput = scan.probes.joinToString("\n") { it.rawLine }
            )
        }

        val trimmedChip = chipName.trim()
        val memInfo = if (trimmedChip.isNotEmpty()) {
            getChipMemoryInfo(trimmedChip, resolvedExe, customEnv, passParentEnvs, baseDir)
        } else null

        val commonProbeFlags = buildList {
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (activeSelector.isNotBlank()) {
                add("--probe")
                add(activeSelector)
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
        }

        // Verbose info enumerates the bus directly, including chips without automatic YAML identification.
        val infoArgs = listOf(resolvedExe, "info", "--verbose") + commonProbeFlags
        val infoOutcome = runCli(infoArgs, customEnv, passParentEnvs, baseDir, timeoutSeconds = 10)
        val busDetected = hasDetectedBusTarget(infoOutcome.output)
        val details = mutableListOf<String>()

        // Stage 2B: Exact chip attach + non-destructive 4-byte memory read when chip is configured
        var chipReadSucceeded = false
        var chipReadOutput = ""
        if (trimmedChip.isNotEmpty()) {
            val probeAddr = memInfo?.ramRegions?.firstOrNull()?.startAddress
                ?: memInfo?.primaryFlashRegion?.startAddress
                ?: 0xE000ED00L
            val addrHex = "0x%08X".format(probeAddr)
            val readArgs = buildList {
                add(resolvedExe)
                add("read")
                add("--chip")
                add(trimmedChip)
                addAll(commonProbeFlags)
                add("--format")
                add("simple-hex")
                add("b32")
                add(addrHex)
                add("1")
            }
            val readOutcome = runCli(readArgs, customEnv, passParentEnvs, baseDir, timeoutSeconds = 8)
            chipReadOutput = readOutcome.output
            if (readOutcome.exitCode == 0) {
                chipReadSucceeded = true
                val word = chipReadOutput.lineSequence().mapNotNull {
                    READ_WORD_REGEX.matchEntire(it.trim())?.groupValues?.get(1)
                }.firstOrNull()
                val sample = word?.let { " @ $addrHex = 0x${it.uppercase(Locale.ROOT).padStart(8, '0')}" }.orEmpty()
                details.add("目标芯片握手成功 ($trimmedChip$sample)")
            }
        }

        val showBusInfo = infoOutcome.exitCode == 0 || !chipReadSucceeded
        if (showBusInfo) details.addAll(extractBusDetails(infoOutcome.output))
        if (memInfo != null) {
            if (memInfo.cores.isNotEmpty()) {
                details.add("内核架构: ${memInfo.cores.joinToString(", ")}")
            }
            if (memInfo.programFlashExtents.isNotEmpty()) {
                details.add("主 Flash: ${memInfo.programFlashExtents.joinToString { it.formattedRange }}")
            }
            if (memInfo.totalRamBytes > 0) {
                details.add("总 RAM: ${formatByteSize(memInfo.totalRamBytes)}")
            }
        }

        val combinedRaw = buildString {
            if (showBusInfo) {
                appendLine("=== probe-rs info --verbose (${protocol.displayName}, ${speedKhz} kHz) ===")
                appendLine(infoOutcome.output.trim().ifEmpty { "(无输出)" })
            }
            if (trimmedChip.isNotEmpty()) {
                if (showBusInfo) appendLine()
                appendLine("=== probe-rs read ($trimmedChip) ===")
                appendLine(chipReadOutput.trim().ifEmpty { "(无输出)" })
            }
        }.trim()

        return when {
            chipReadSucceeded -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = true,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = memInfo,
                summaryTitle = "MCU 连接正常 ($trimmedChip 已握手就绪)",
                diagnosticAdvice = "调试探针与目标芯片 $trimmedChip 通信正常，可直接执行烧录、运行或断点调试。",
                rawOutput = combinedRaw
            )
            busDetected && trimmedChip.isNotEmpty() -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = true,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = memInfo,
                summaryTitle = "已嗅探到物理 MCU，但按 '$trimmedChip' 附加受限",
                diagnosticAdvice = "SWD/JTAG 总线已识别到目标设备，但以 '$trimmedChip' 读取内存未成功。请核对芯片具体型号是否正确、芯片是否开启了读保护 (RDP)（可尝试全片擦除解锁），或勾选「Connect under Reset」。",
                rawOutput = combinedRaw
            )
            busDetected -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = true,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = null,
                summaryTitle = "已嗅探到目标 MCU 总线响应",
                diagnosticAdvice = "SWD/JTAG 物理连接正常！请在「目标芯片 (Chip)」中选择对应的具体芯片型号即可开始烧录与调试。",
                rawOutput = combinedRaw
            )
            else -> ProbeTargetSniffResult(
                probeFound = true,
                mcuConnected = false,
                connectedProbes = scan.probes,
                selectedProbeLabel = selectedLabel,
                detectedDetails = details.distinct(),
                chipMemoryInfo = memInfo,
                summaryTitle = "探针在线，但未嗅探到目标 MCU",
                diagnosticAdvice = "调试探针 ($selectedLabel) 工作正常，但 ${protocol.displayName} 总线上未收到 MCU 响应。\n" +
                    "排查建议：\n" +
                    "1. 检查目标板独立供电 (3.3V/VCC) 与共地 (GND)；\n" +
                    "2. 检查 SWDIO / SWCLK 线序是否接反或接触不良；\n" +
                    "3. 若固件进入了休眠/关闭了调试口，请连接 NRST 并勾选「Connect under Reset」；\n" +
                    "4. 尝试将速率从 ${speedKhz} kHz 降低至 500 ~ 1000 kHz。",
                rawOutput = combinedRaw
            )
        }
    }

    private fun busLines(output: String): Sequence<String> = output.lineSequence().map { line ->
        line.trimEnd().trimStart { it.isWhitespace() || it in "│├└─" }
    }

    internal fun hasDetectedBusTarget(infoOutput: String): Boolean = busLines(infoOutput).any {
        BUS_TOPOLOGY.containsMatchIn(it) || BUS_IDENTIFIER.containsMatchIn(it)
    }

    internal fun extractBusDetails(infoOutput: String): List<String> {
        val (topology, other) = busLines(infoOutput).distinct().partition(BUS_TOPOLOGY::containsMatchIn)
        val details = other.filter { line ->
            BUS_IDENTIFIER.containsMatchIn(line) || line.startsWith("RISC-V", ignoreCase = true) ||
                line.contains("Part:", ignoreCase = true) || line.contains("ROM Table", ignoreCase = true) ||
                line.contains("Cortex-", ignoreCase = true)
        }
        return (topology + details).take(6)
    }

    /**
     * Builds CLI arguments for `probe-rs download` incorporating the configured `FlashEraseMode`,
     * `preverify`, `verify`, `connectUnderReset`, and `allowEraseAll`.
     */
    fun buildFlashDownloadArgs(
        chip: String,
        elfPath: String,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        eraseMode: FlashEraseMode = FlashEraseMode.SECTOR_ERASE,
        preverify: Boolean = false,
        verify: Boolean = true,
        allowEraseAll: Boolean = false
    ): List<String> = buildList {
        add("download")
        add("--chip")
        add(chip)
        add("--protocol")
        add(protocol.dapValue.lowercase(Locale.ROOT))
        if (speedKhz > 0) {
            add("--speed")
            add(speedKhz.toString())
        }
        if (!probeSelector.isNullOrBlank()) {
            add("--probe")
            add(probeSelector.trim())
        }
        if (connectUnderReset) {
            add("--connect-under-reset")
        }
        if (allowEraseAll) {
            add("--allow-erase-all")
        }
        when (eraseMode) {
            FlashEraseMode.FULL_CHIP_ERASE -> add("--chip-erase")
            FlashEraseMode.RESTORE_UNWRITTEN -> add("--restore-unwritten")
            FlashEraseMode.SECTOR_ERASE -> Unit
        }
        if (preverify) {
            add("--preverify")
        }
        if (verify) {
            add("--verify")
        }
        add(elfPath)
    }

    /**
     * Prepares an execution plan for Full Chip, First-Half 50%, Second-Half 50%, or Custom Address Range erase.
     * For partial/range erases, creates a `0xFF`-filled binary payload and uses
     * `probe-rs download --binary-format bin --base-address <start> --restore-unwritten`
     * so untouched bytes in partially-overlapping edge sectors are preserved!
     */
    fun createStandaloneErasePlan(
        chip: String,
        kind: StandaloneEraseKind,
        primaryFlashRegion: ChipMemoryRegion? = null,
        customStartAddress: Long? = null,
        customSizeBytes: Long? = null,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false,
        allowEraseAll: Boolean = false,
        verifyAfterErase: Boolean = false,
        memoryInfo: ChipTargetMemoryInfo? = null
    ): EraseExecutionPlan {
        val trimmedChip = chip.trim()
        require(trimmedChip.isNotEmpty()) { "芯片型号不能为空" }

        val commonFlags = buildList {
            add("--chip")
            add(trimmedChip)
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (!probeSelector.isNullOrBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
            if (allowEraseAll) {
                add("--allow-erase-all")
            }
        }

        if (kind == StandaloneEraseKind.FULL_CHIP) {
            return EraseExecutionPlan(
                title = "Erase All: $trimmedChip",
                commandArgs = listOf("erase") + commonFlags,
                tempPayloadFile = null,
                description = "全片擦除 $trimmedChip 的所有非易失性存储器 (NVM)"
            )
        }

        val ranges = if (kind == StandaloneEraseKind.CUSTOM_RANGE) {
            val start = requireNotNull(customStartAddress) { "请填写起始地址" }
            val size = requireNotNull(customSizeBytes) { "请填写擦除长度" }
            require(start >= 0 && size in 1..(Long.MAX_VALUE - start)) { "指定的起始地址或长度无效" }
            listOf(ChipMemoryRegion("NVM", start, start + size, size, formatByteSize(size)))
        } else {
            val info = memoryInfo ?: ChipTargetMemoryInfo(trimmedChip, emptyList(), listOfNotNull(primaryFlashRegion), emptyList())
            info.flashHalf(second = kind == StandaloneEraseKind.SECOND_HALF).also {
                require(it.isNotEmpty()) { "无法获取 $trimmedChip 的主 Flash 半区，请选择指定地址区间。" }
            }
        }
        val rangeSize = ranges.sumOf { it.sizeBytes }
        require(rangeSize in 1L..(64L * 1024L * 1024L)) {
            "单次区间擦除长度需在 1 B ~ 64 MiB 之间（当前: $rangeSize B）"
        }

        val contiguous = ranges.size == 1
        val payloadFile = File.createTempFile("chipprobe-erase-0xff-", if (contiguous) ".bin" else ".hex")
        payloadFile.deleteOnExit()
        if (contiguous) payloadFile.outputStream().buffered().use { out ->
            val chunk = ByteArray(minOf(rangeSize, 64L * 1024L).toInt()) { 0xFF.toByte() }
            var remaining = rangeSize
            while (remaining > 0L) {
                val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                out.write(chunk, 0, toWrite)
                remaining -= toWrite
            }
        } else writeSparseEraseHex(payloadFile, ranges)
        val rangeText = ranges.joinToString { it.formattedRange }
        val args = buildList {
            add("download")
            addAll(commonFlags)
            add("--binary-format")
            add(if (contiguous) "bin" else "hex")
            if (contiguous) {
                add("--base-address")
                add("0x%08X".format(ranges.first().startAddress))
            }
            add("--restore-unwritten")
            if (verifyAfterErase) {
                add("--verify")
            }
            add(payloadFile.absolutePath)
        }
        return EraseExecutionPlan(
            title = "Erase Range: $trimmedChip [$rangeText]",
            commandArgs = args,
            tempPayloadFile = payloadFile,
            description = "区间擦除 $trimmedChip: $rangeText（保留未指定地址）"
        )
    }

    // Intel HEX can describe separate banks in one download without filling an address hole.
    private fun writeSparseEraseHex(file: File, ranges: List<ChipMemoryRegion>) {
        file.bufferedWriter(Charsets.US_ASCII).use { out ->
            var upper = -1L
            for (range in ranges) {
                require(range.endAddress <= 0x1_0000_0000L) { "Intel HEX 地址超出 32 位范围" }
                var address = range.startAddress
                while (address < range.endAddress) {
                    val high = address ushr 16
                    if (high != upper) {
                        upper = high
                        val checksum = -(2 + 4 + (high ushr 8).toInt() + high.toInt()) and 255
                        out.appendLine(":02000004%04X%02X".format(high, checksum))
                    }
                    val low = (address and 0xffff).toInt()
                    val length = minOf(range.endAddress - address, 64L, (65536 - low).toLong()).toInt()
                    val checksum = -(length + (low ushr 8) + low + 255 * length) and 255
                    out.appendLine(":%02X%04X00%s%02X".format(length, low, "FF".repeat(length), checksum))
                    address += length
                }
            }
            out.appendLine(":00000001FF")
        }
    }

    /**
     * Builds CLI arguments to read back / backup on-chip Flash memory to a `.bin` or `.hex` file.
     */
    fun buildFlashReadbackArgs(
        chip: String,
        startAddress: Long,
        sizeBytes: Long,
        outputFile: File,
        format: ReadbackDumpFormat = ReadbackDumpFormat.BINARY,
        probeSelector: String? = null,
        protocol: WireProtocol = WireProtocol.SWD,
        speedKhz: Int = 4000,
        connectUnderReset: Boolean = false
    ): List<String> {
        require(chip.isNotBlank()) { "芯片型号不能为空" }
        require(sizeBytes in 1L..(64L * 1024L * 1024L)) { "回读长度需在 1 B ~ 64 MiB 之间" }
        return buildList {
            add("read")
            add("--chip")
            add(chip.trim())
            add("--protocol")
            add(protocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            if (!probeSelector.isNullOrBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            if (connectUnderReset) {
                add("--connect-under-reset")
            }
            add("--format")
            add(format.cliFormat)
            add("--output")
            add(outputFile.absolutePath)
            add("b8")
            add("0x%08X".format(startAddress))
            add(sizeBytes.toString())
        }
    }

    private fun runCli(
        args: List<String>,
        customEnv: Map<String, String>,
        passParentEnvs: Boolean,
        workDir: File?,
        timeoutSeconds: Long
    ): CliExecOutcome {
        return try {
            val pb = ProcessBuilder(args)
            if (workDir != null && workDir.isDirectory) {
                pb.directory(workDir)
            }
            val env = ProbeRsCliService.buildEffectiveEnvironment(customEnv, passParentEnvs)
            pb.environment().clear()
            pb.environment().putAll(env)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val outBuf = StringBuilder()
            val reader = Thread({
                runCatching {
                    proc.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                        outBuf.append(line).append('\n')
                    }
                }
            }, "chipprobe-cli-reader").apply { isDaemon = true; start() }
            val done = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                reader.join(300)
                CliExecOutcome(-1, outBuf.toString(), timedOut = true)
            } else {
                reader.join(500)
                CliExecOutcome(proc.exitValue(), outBuf.toString())
            }
        } catch (t: Throwable) {
            CliExecOutcome(-1, t.message ?: t.javaClass.simpleName)
        }
    }
}
