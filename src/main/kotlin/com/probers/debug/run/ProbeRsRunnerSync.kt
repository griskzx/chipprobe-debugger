package com.probers.debug.run

import com.google.gson.Gson
import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.model.CargoProbeRsRunnerConfig
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.WireProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale

/**
 * Coordinates configuration synchronization and argument translation for `probe-rs` invocations.
 *
 * Responsibility boundaries and data flow:
 * 1. **One-way Cargo config sync (`.cargo/config.toml` -> IDE)**: Parses `[target.<...>] runner`
 *    into structured defaults plus residual CLI flags and merges them into a
 *    [ProbeRsRunConfiguration] using a three-way baseline snapshot. This plugin never mutates
 *    `.cargo/config.toml`.
 * 2. **Two-way GUI <-> Arguments Box binding**: Formats current GUI controls + residual CLI flags
 *    into a single editable `probe-rs` argument string, and parses live user edits back into
 *    structured GUI state while preserving unknown CLI flags untouched.
 * 3. **Subcommand-safe CLI filtering**: Strips flags rejected by `download`, `verify`, or `attach`
 *    so a single configuration (or `runner = "probe-rs run ..."`) executes cleanly across all
 *    hardware actions without CLI argument errors.
 */
internal object ProbeRsRunnerSync {
    private val gson = Gson()

    internal const val DEFAULT_SPEED_KHZ = 4000
    internal const val DEFAULT_PREVERIFY = true
    internal val DEFAULT_PROTOCOL = WireProtocol.SWD
    internal val DEFAULT_ERASE_MODE = FlashEraseMode.SECTOR_ERASE

    /**
     * Compact JSON-serializable baseline of the last `.cargo/config.toml` `runner` applied to a
     * run configuration, used to tell untouched runner defaults apart from manual GUI overrides.
     */
    private data class RunnerSnapshot(
        val chip: String? = null,
        val probeSelector: String? = null,
        val wireProtocol: String? = null,
        val speedKhz: Int? = null,
        val connectUnderReset: Boolean? = null,
        val allowEraseAll: Boolean? = null,
        val flashEraseMode: String? = null,
        val preverifyBeforeFlashing: Boolean? = null,
        val verifyAfterFlashing: Boolean? = null,
        val catchHardfault: Boolean? = null,
        val catchReset: Boolean? = null,
        val chipDescriptionPath: String? = null,
        val extraArgs: String = ""
    )

    /** Relationship between the current IDE editor values and the workspace `.cargo/config.toml` runner. */
    enum class SyncStatus {
        NONE,
        SYNCED,
        OVERRIDDEN
    }

    /**
     * Structured parse result of an editable `probe-rs` arguments string.
     *
     * Presence booleans (`hasChipFlag`, `hasProbeFlag`, etc.) distinguish "user removed the flag"
     * from "user is mid-keystroke after typing `--chip `" so live editor syncing does not wipe
     * adjacent fields prematurely.
     */
    data class ParsedEditorArgs(
        val hasChipFlag: Boolean = false,
        val chip: String? = null,
        val hasProbeFlag: Boolean = false,
        val probeSelector: String? = null,
        val hasProtocolFlag: Boolean = false,
        val wireProtocol: WireProtocol? = null,
        val hasSpeedFlag: Boolean = false,
        val speedKhz: Int? = null,
        val connectUnderReset: Boolean = false,
        val allowEraseAll: Boolean = false,
        val flashEraseMode: FlashEraseMode = DEFAULT_ERASE_MODE,
        val preverifyBeforeFlashing: Boolean = false,
        val verifyAfterFlashing: Boolean = false,
        val catchHardfault: Boolean = true,
        val catchReset: Boolean = true,
        val hasChipDescriptionFlag: Boolean = false,
        val chipDescriptionPath: String? = null,
        val extraArgs: String = ""
    )

    private val RUN_ONLY_NO_VALUE_FLAGS = setOf(
        "--catch-reset", "--catch-hardfault", "--no-catch-reset", "--no-catch-hardfault",
        "--no-catch-svc", "--no-catch-hlt", "--list", "--exact", "--ignored", "--include-ignored",
        "--no-location", "--no-timestamps", "--list-rtt", "--always-print-stacktrace"
    )
    private val RUN_ONLY_VALUE_FLAGS = setOf(
        "--format", "--skip-test", "--log-format", "--target-output-file", "--scan-region",
        "--rtt-channel-mode", "--rtt-up-channels", "--rtt-down-channel", "--stack-frame-limit",
        "--semihosting-file"
    )
    private val DOWNLOAD_ONLY_NO_VALUE_FLAGS = setOf(
        "--disable-progressbars", "--disable-double-buffering", "--restore-unwritten",
        "--preverify", "--verify", "--chip-erase", "--read-flasher-rtt", "--reset",
        "--allow-erase-all", "--connect-under-reset"
    )
    private val DOWNLOAD_ONLY_VALUE_FLAGS = setOf(
        "--flash-layout", "--binary-format", "--base-address", "--skip",
        "--idf-bootloader", "--idf-partition-table", "--idf-target-app-partition",
        "--idf-flash-mode", "--idf-flash-freq", "--skip-section", "--prefer-flash-algorithm"
    )

    /** Serializes a parsed Cargo runner snapshot for persistence in `ProbeRsRunConfigurationOptions`. */
    fun encode(config: CargoProbeRsRunnerConfig?): String {
        if (config == null) return ""
        val snapshot = RunnerSnapshot(
            chip = config.chip,
            probeSelector = config.probeSelector,
            wireProtocol = config.wireProtocol?.dapValue,
            speedKhz = config.speedKhz,
            connectUnderReset = config.connectUnderReset,
            allowEraseAll = config.allowEraseAll,
            flashEraseMode = config.flashEraseMode?.name,
            preverifyBeforeFlashing = config.preverifyBeforeFlashing,
            verifyAfterFlashing = config.verifyAfterFlashing,
            catchHardfault = config.catchHardfault,
            catchReset = config.catchReset,
            chipDescriptionPath = config.chipDescriptionPath,
            extraArgs = config.extraArgs
        )
        return gson.toJson(snapshot)
    }

    /** Restores a previously serialized Cargo runner baseline snapshot, or `null` if empty/corrupt. */
    fun decode(raw: String?): CargoProbeRsRunnerConfig? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val snap = runCatching { gson.fromJson(text, RunnerSnapshot::class.java) }.getOrNull() ?: return null
        return CargoProbeRsRunnerConfig(
            chip = snap.chip,
            probeSelector = snap.probeSelector,
            wireProtocol = snap.wireProtocol?.let(WireProtocol::fromDapValue),
            speedKhz = snap.speedKhz,
            connectUnderReset = snap.connectUnderReset,
            allowEraseAll = snap.allowEraseAll,
            flashEraseMode = snap.flashEraseMode?.let(FlashEraseMode::fromNameOrDefault),
            preverifyBeforeFlashing = snap.preverifyBeforeFlashing,
            verifyAfterFlashing = snap.verifyAfterFlashing,
            catchHardfault = snap.catchHardfault,
            catchReset = snap.catchReset,
            chipDescriptionPath = snap.chipDescriptionPath,
            extraArgs = snap.extraArgs
        )
    }

    /**
     * Parses a user-editable `probe-rs` arguments string into GUI-mapped options and residual CLI
     * flags. Tolerates an optional leading `probe-rs [run|attach|download]` prefix so users can
     * paste commands directly from `.cargo/config.toml` or a terminal.
     */
    fun parseEditorArguments(rawText: String, baseDir: Path? = null): ParsedEditorArgs {
        val rawTokens = ParametersListUtil.parse(rawText.trim())
        if (rawTokens.isEmpty()) return ParsedEditorArgs()

        var start = 0
        val firstExe = File(rawTokens[0]).name.lowercase(Locale.ROOT)
        if (firstExe in setOf("probe-rs", "probe-rs.exe", "probe-rs-cli", "probe-rs-cli.exe")) {
            start = 1
            if (start < rawTokens.size && rawTokens[start].lowercase(Locale.ROOT) in setOf("run", "attach", "download")) {
                start++
            }
        } else if (rawTokens[0].lowercase(Locale.ROOT) in setOf("run", "attach", "download") &&
            rawTokens.size > 1 && rawTokens[1].startsWith("-")
        ) {
            start = 1
        }

        val tokens = rawTokens.subList(start, rawTokens.size)
        var hasChipFlag = false
        var chip: String? = null
        var hasProbeFlag = false
        var probeSelector: String? = null
        var hasProtocolFlag = false
        var wireProtocol: WireProtocol? = null
        var hasSpeedFlag = false
        var speedKhz: Int? = null
        var connectUnderReset = false
        var allowEraseAll = false
        var flashEraseMode = DEFAULT_ERASE_MODE
        var preverify = false
        var verify = false
        var catchHardfault = true
        var catchReset = true
        var hasChipDescFlag = false
        var chipDescriptionPath: String? = null
        val extraTokens = mutableListOf<String>()

        var idx = 0
        fun consumeValue(flag: String, inlineValue: String?): String? {
            if (inlineValue != null) return inlineValue
            val next = tokens.getOrNull(idx + 1) ?: return null
            // Avoid accidentally consuming the next flag when a user is mid-keystroke after `--chip `.
            if (next.startsWith("-") && flag !in setOf("--log-format", "--semihosting-file")) return null
            idx++
            return next
        }

        while (idx < tokens.size) {
            val token = tokens[idx]
            if (token == "--") {
                extraTokens.addAll(tokens.subList(idx, tokens.size))
                break
            }
            val eq = token.indexOf('=')
            val flag = if (eq > 0 && token.startsWith("--")) token.substring(0, eq) else token
            val inlineVal = if (eq > 0 && token.startsWith("--")) token.substring(eq + 1) else null

            when (flag) {
                "--chip" -> {
                    hasChipFlag = true
                    consumeValue(flag, inlineVal)?.takeIf { it.isNotBlank() }?.let { chip = it }
                }
                "--probe" -> {
                    hasProbeFlag = true
                    consumeValue(flag, inlineVal)?.takeIf { it.isNotBlank() }?.let { probeSelector = it }
                }
                "--protocol" -> {
                    hasProtocolFlag = true
                    consumeValue(flag, inlineVal)?.let { value ->
                        WireProtocol.entries.firstOrNull { it.dapValue.equals(value, ignoreCase = true) }
                            ?.let { wireProtocol = it }
                    }
                }
                "--speed" -> {
                    hasSpeedFlag = true
                    consumeValue(flag, inlineVal)?.toIntOrNull()?.takeIf { it > 0 }?.let { speedKhz = it }
                }
                "--connect-under-reset" -> connectUnderReset = true
                "--allow-erase-all" -> allowEraseAll = true
                "--chip-erase" -> flashEraseMode = FlashEraseMode.FULL_CHIP_ERASE
                "--restore-unwritten" -> flashEraseMode = FlashEraseMode.RESTORE_UNWRITTEN
                "--preverify" -> preverify = true
                "--verify" -> verify = true
                "--catch-hardfault" -> catchHardfault = true
                "--no-catch-hardfault" -> catchHardfault = false
                "--catch-reset" -> catchReset = true
                "--no-catch-reset" -> catchReset = false
                "--chip-description-path" -> {
                    hasChipDescFlag = true
                    consumeValue(flag, inlineVal)?.takeIf { it.isNotBlank() }?.let { rawPath ->
                        chipDescriptionPath = resolveExistingRelativePath(baseDir, rawPath)
                    }
                }
                "--non-interactive" -> Unit
                else -> extraTokens.add(token)
            }
            idx++
        }

        return ParsedEditorArgs(
            hasChipFlag = hasChipFlag,
            chip = chip,
            hasProbeFlag = hasProbeFlag,
            probeSelector = probeSelector,
            hasProtocolFlag = hasProtocolFlag,
            wireProtocol = wireProtocol,
            hasSpeedFlag = hasSpeedFlag,
            speedKhz = speedKhz,
            connectUnderReset = connectUnderReset,
            allowEraseAll = allowEraseAll,
            flashEraseMode = flashEraseMode,
            preverifyBeforeFlashing = preverify,
            verifyAfterFlashing = verify,
            catchHardfault = catchHardfault,
            catchReset = catchReset,
            hasChipDescriptionFlag = hasChipDescFlag,
            chipDescriptionPath = chipDescriptionPath,
            extraArgs = ParametersListUtil.join(extraTokens)
        )
    }

    /**
     * Formats the current GUI configuration state plus any unmapped CLI arguments into a single
     * editable `probe-rs` arguments string that mirrors the effective command flags.
     */
    fun formatEditorArguments(
        chip: String,
        chipDescriptionPath: String,
        probeSelector: String,
        wireProtocol: WireProtocol,
        speedKhz: Int,
        isLaunch: Boolean,
        flashingEnabled: Boolean,
        connectUnderReset: Boolean,
        allowEraseAll: Boolean,
        flashEraseMode: FlashEraseMode,
        preverifyBeforeFlashing: Boolean,
        verifyAfterFlashing: Boolean,
        catchHardfault: Boolean,
        catchReset: Boolean,
        extraArgs: String
    ): String {
        val tokens = buildList {
            if (chip.isNotBlank()) {
                add("--chip")
                add(chip.trim())
            }
            if (chipDescriptionPath.isNotBlank()) {
                add("--chip-description-path")
                add(chipDescriptionPath.trim())
            }
            if (probeSelector.isNotBlank()) {
                add("--probe")
                add(probeSelector.trim())
            }
            add("--protocol")
            add(wireProtocol.dapValue.lowercase(Locale.ROOT))
            if (speedKhz > 0) {
                add("--speed")
                add(speedKhz.toString())
            }
            val reflash = isLaunch && flashingEnabled
            if (reflash && connectUnderReset) add("--connect-under-reset")
            if (reflash && allowEraseAll) add("--allow-erase-all")
            if (!catchHardfault) add("--no-catch-hardfault")
            if (!catchReset) add("--no-catch-reset")
            if (reflash) {
                when (flashEraseMode) {
                    FlashEraseMode.FULL_CHIP_ERASE -> add("--chip-erase")
                    FlashEraseMode.RESTORE_UNWRITTEN -> add("--restore-unwritten")
                    FlashEraseMode.SECTOR_ERASE -> Unit
                }
                if (preverifyBeforeFlashing) add("--preverify")
                if (verifyAfterFlashing) add("--verify")
            }
            addAll(ParametersListUtil.parse(extraArgs.trim()))
        }
        return ParametersListUtil.join(tokens)
    }

    /**
     * Merges the current `.cargo/config.toml` `runner` into `target` one-way, preserving manual
     * GUI overrides whenever `force` is `false`. Returns `true` if any field or baseline changed.
     */
    fun applySync(
        target: ProbeRsRunConfiguration,
        current: CargoProbeRsRunnerConfig?,
        force: Boolean = false
    ): Boolean {
        val previous = decode(target.syncedCargoRunner)
        if (current == null && previous == null) return false

        var changed = false

        fun <T> syncField(
            currentGui: T,
            prevRunner: T?,
            nextRunner: T?,
            factoryDefault: T,
            equals: (T, T) -> Boolean = { a, b -> a == b },
            apply: (T) -> Unit
        ) {
            if (force) {
                val desired = nextRunner ?: factoryDefault
                if (!equals(currentGui, desired)) {
                    apply(desired)
                    changed = true
                }
                return
            }
            val expectedBefore = prevRunner ?: factoryDefault
            val desired = nextRunner ?: factoryDefault
            if (prevRunner == null && nextRunner == null) return
            if (equals(currentGui, expectedBefore) && !equals(currentGui, desired)) {
                apply(desired)
                changed = true
            }
        }

        // Preserve an existing target chip when a runner omits `--chip`, unless forced on a runner specifying one.
        if (current?.chip != null) {
            val prevChip = previous?.chip
            val shouldUpdate = force ||
                target.chip.isBlank() ||
                (prevChip != null && target.chip.equals(prevChip, ignoreCase = true))
            if (shouldUpdate && !target.chip.equals(current.chip, ignoreCase = true)) {
                target.chip = current.chip
                changed = true
            }
        }

        syncField(target.probeSelector, previous?.probeSelector, current?.probeSelector, "") { target.probeSelector = it }
        syncField(target.wireProtocol, previous?.wireProtocol, current?.wireProtocol, DEFAULT_PROTOCOL) { target.wireProtocol = it }
        syncField(target.speedKhz, previous?.speedKhz, current?.speedKhz, DEFAULT_SPEED_KHZ) { target.speedKhz = it }
        syncField(target.connectUnderReset, previous?.connectUnderReset, current?.connectUnderReset, false) { target.connectUnderReset = it }
        syncField(target.allowEraseAll, previous?.allowEraseAll, current?.allowEraseAll, false) { target.allowEraseAll = it }
        syncField(target.flashEraseMode, previous?.flashEraseMode, current?.flashEraseMode, DEFAULT_ERASE_MODE) { target.flashEraseMode = it }
        syncField(target.preverifyBeforeFlashing, previous?.preverifyBeforeFlashing, current?.preverifyBeforeFlashing, DEFAULT_PREVERIFY) { target.preverifyBeforeFlashing = it }
        syncField(target.verifyAfterFlashing, previous?.verifyAfterFlashing, current?.verifyAfterFlashing, false) { target.verifyAfterFlashing = it }
        syncField(target.catchHardfault, previous?.catchHardfault, current?.catchHardfault, true) { target.catchHardfault = it }
        syncField(target.catchReset, previous?.catchReset, current?.catchReset, false) { target.catchReset = it }
        syncField(target.chipDescriptionPath, previous?.chipDescriptionPath, current?.chipDescriptionPath, "") { target.chipDescriptionPath = it }

        val prevExtra = previous?.extraArgs?.takeIf { it.isNotEmpty() }
        val nextExtra = current?.extraArgs?.takeIf { it.isNotEmpty() }
        if (force) {
            val desired = current?.extraArgs.orEmpty()
            if (target.probeRsExtraArgs != desired) {
                target.probeRsExtraArgs = desired
                changed = true
            }
        } else {
            syncField(target.probeRsExtraArgs, prevExtra, nextExtra, "") { target.probeRsExtraArgs = it }
        }

        val encodedNext = encode(current)
        if (target.syncedCargoRunner != encodedNext) {
            target.syncedCargoRunner = encodedNext
            changed = true
        }
        return changed
    }

    /**
     * Compares live editor values against the detected `.cargo/config.toml` `runner` to indicate
     * whether the IDE configuration is in sync or carries local overrides.
     */
    fun classifyStatus(
        runner: CargoProbeRsRunnerConfig?,
        chip: String,
        probeSelector: String,
        wireProtocol: WireProtocol,
        speedKhz: Int,
        connectUnderReset: Boolean,
        allowEraseAll: Boolean,
        flashEraseMode: FlashEraseMode,
        preverifyBeforeFlashing: Boolean,
        verifyAfterFlashing: Boolean,
        catchHardfault: Boolean,
        catchReset: Boolean,
        chipDescriptionPath: String,
        probeRsExtraArgs: String
    ): SyncStatus {
        if (runner == null) return SyncStatus.NONE
        if (runner.chip != null && !chip.trim().equals(runner.chip, ignoreCase = true)) return SyncStatus.OVERRIDDEN
        if (runner.probeSelector != null && probeSelector.trim() != runner.probeSelector) return SyncStatus.OVERRIDDEN
        if (runner.wireProtocol != null && wireProtocol != runner.wireProtocol) return SyncStatus.OVERRIDDEN
        if (runner.speedKhz != null && speedKhz != runner.speedKhz) return SyncStatus.OVERRIDDEN
        if (runner.connectUnderReset != null && connectUnderReset != runner.connectUnderReset) return SyncStatus.OVERRIDDEN
        if (runner.allowEraseAll != null && allowEraseAll != runner.allowEraseAll) return SyncStatus.OVERRIDDEN
        if (runner.flashEraseMode != null && flashEraseMode != runner.flashEraseMode) return SyncStatus.OVERRIDDEN
        if (runner.preverifyBeforeFlashing != null && preverifyBeforeFlashing != runner.preverifyBeforeFlashing) return SyncStatus.OVERRIDDEN
        if (runner.verifyAfterFlashing != null && verifyAfterFlashing != runner.verifyAfterFlashing) return SyncStatus.OVERRIDDEN
        if (runner.catchHardfault != null && catchHardfault != runner.catchHardfault) return SyncStatus.OVERRIDDEN
        if (runner.catchReset != null && catchReset != runner.catchReset) return SyncStatus.OVERRIDDEN
        if (runner.chipDescriptionPath != null && chipDescriptionPath.trim() != runner.chipDescriptionPath) return SyncStatus.OVERRIDDEN
        if (runner.extraArgs.trim() != probeRsExtraArgs.trim()) return SyncStatus.OVERRIDDEN
        return SyncStatus.SYNCED
    }

    /**
     * Appends subcommand-compatible extra CLI options onto `dest`, avoiding duplicate flags already
     * emitted from structured GUI fields, and returns any trailing positional arguments (such as
     * `embedded-test` filters after `--` on `run`) to place after `<PATH>`.
     */
    fun appendFilteredExtraArgs(
        dest: MutableList<String>,
        subcommand: String,
        rawExtraArgs: String,
        hasChipDescriptionPath: Boolean = false,
        emittedNoCatchHardfault: Boolean = false,
        emittedNoCatchReset: Boolean = false
    ): List<String> {
        val (extraOpts, trailingArgs) = splitAndFilterExtraArgs(subcommand, rawExtraArgs)
        var skipNext = false
        for (tok in extraOpts) {
            if (skipNext) {
                skipNext = false
                continue
            }
            if (hasChipDescriptionPath &&
                (tok == "--chip-description-path" || tok.startsWith("--chip-description-path="))
            ) {
                if (tok == "--chip-description-path") skipNext = true
                continue
            }
            if ((emittedNoCatchHardfault && tok == "--no-catch-hardfault") ||
                (emittedNoCatchReset && tok == "--no-catch-reset")
            ) {
                continue
            }
            dest.add(tok)
        }
        return trailingArgs
    }

    /**
     * Splits parsed `probeRsExtraArgs` into options placed before `<PATH>` and optional trailing
     * positional arguments after `--`, filtering out flags unsupported by `download`, `verify`,
     * or `attach`.
     */
    fun splitAndFilterExtraArgs(subcommand: String, rawExtraArgs: String): Pair<List<String>, List<String>> {
        val tokens = ParametersListUtil.parse(rawExtraArgs.trim())
        if (tokens.isEmpty()) return emptyList<String>() to emptyList()
        val sep = tokens.indexOf("--")
        val optionPart = if (sep >= 0) tokens.subList(0, sep) else tokens
        val trailingPart = if (sep >= 0 && subcommand == "run") tokens.subList(sep + 1, tokens.size) else emptyList()
        return filterOptionsForSubcommand(subcommand, optionPart) to trailingPart
    }

    private fun filterOptionsForSubcommand(subcommand: String, tokens: List<String>): List<String> {
        val dropNoVal: Set<String>
        val dropWithVal: Set<String>
        when (subcommand) {
            "download" -> {
                dropNoVal = RUN_ONLY_NO_VALUE_FLAGS
                dropWithVal = RUN_ONLY_VALUE_FLAGS
            }
            "verify" -> {
                dropNoVal = RUN_ONLY_NO_VALUE_FLAGS + setOf(
                    "--disable-double-buffering", "--restore-unwritten", "--preverify",
                    "--verify", "--chip-erase", "--reset", "--allow-erase-all"
                )
                dropWithVal = RUN_ONLY_VALUE_FLAGS + setOf("--flash-layout", "--prefer-flash-algorithm")
            }
            "attach" -> {
                dropNoVal = DOWNLOAD_ONLY_NO_VALUE_FLAGS + setOf(
                    "--list", "--exact", "--ignored", "--include-ignored"
                )
                dropWithVal = DOWNLOAD_ONLY_VALUE_FLAGS + setOf("--format", "--skip-test")
            }
            else -> return tokens
        }

        val out = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            val eq = token.indexOf('=')
            val flag = if (eq > 0 && token.startsWith("--")) token.substring(0, eq) else token
            when {
                flag in dropNoVal -> i++
                flag in dropWithVal -> i += if (eq > 0) 1 else 2
                else -> {
                    out.add(token)
                    i++
                }
            }
        }
        return out
    }

    private fun resolveExistingRelativePath(baseDir: Path?, rawPath: String): String {
        val candidate = File(rawPath)
        if (candidate.isAbsolute || baseDir == null) return rawPath
        return try {
            val resolved = baseDir.resolve(rawPath).normalize()
            if (Files.exists(resolved)) resolved.toString() else rawPath
        } catch (_: InvalidPathException) {
            rawPath
        }
    }
}
