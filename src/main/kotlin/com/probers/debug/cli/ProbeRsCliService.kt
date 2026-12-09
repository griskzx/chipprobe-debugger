package com.probers.debug.cli

import com.intellij.util.EnvironmentUtil
import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.ProbeChipTarget
import com.probers.debug.model.ProbeInfo
import com.probers.debug.project.CargoEmbeddedDetector
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.InvalidPathException
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class CliCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean get() = exitCode == 0
    val combinedOutput: String
        get() = listOf(stdout.trim(), stderr.trim()).filter { it.isNotEmpty() }.joinToString("\n")
}

data class ProbeScanResult(
    val probes: List<ProbeInfo>,
    val errorMessage: String? = null,
    val resolvedExecutable: String = "probe-rs"
)

object ProbeRsCliService {

    private val chipCache = ConcurrentHashMap<String, List<ProbeChipTarget>>()
    private val isWindows = File.separatorChar == '\\'

    // Example line from `probe-rs list`:
    // [0]: STLink V2-1 -- 0483:374b:066DFF485756785187072928 (ST-LINK)
    // or without serial: [0]: CMSIS-DAP -- 0d28:0204 (CMSIS-DAP)
    private val PROBE_LINE_REGEX = Regex(
        """^\[\d+]:\s+(.+?)\s+--\s+([0-9a-fA-F]{4}):([0-9a-fA-F]{4})(?::([^\s(]*))?\s*(?:\((.+)\))?$"""
    )

    private fun userBinDirectories(): List<File> {
        val home = System.getProperty("user.home") ?: return emptyList()
        return listOf(File(home, ".cargo/bin"), File(home, ".local/bin")).filter { it.isDirectory }
    }

    fun buildEffectiveEnvironment(
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true
    ): Map<String, String> {
        val env = parentEnvironment(passParentEnvs)
        env.putAll(customEnv)
        if (passParentEnvs) {
            enrichPathWithUserBins(env)
        }
        return env
    }

    private fun parentEnvironment(inherit: Boolean): MutableMap<String, String> {
        val env: MutableMap<String, String> = if (isWindows) TreeMap(String.CASE_INSENSITIVE_ORDER) else linkedMapOf()
        if (inherit) env.putAll(runCatching { EnvironmentUtil.getEnvironmentMap() }.getOrNull() ?: System.getenv())
        return env
    }

    private fun enrichPathWithUserBins(env: MutableMap<String, String>) {
        val path = env["PATH"].orEmpty()
        val entries = path.split(File.pathSeparatorChar)
        val missing = userBinDirectories().map { it.absolutePath }
            .filterNot { dir -> entries.any { it.equals(dir, ignoreCase = isWindows) } }
        if (missing.isNotEmpty()) {
            env["PATH"] = (listOf(path).filter { it.isNotEmpty() } + missing).joinToString(File.pathSeparator)
        }
    }

    fun parseDotEnvContent(content: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (rawLine in content.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
            val body = if (trimmed.startsWith("export ") && trimmed.length > 7) {
                trimmed.substring(7).trimStart()
            } else {
                trimmed
            }
            val eqIdx = body.indexOf('=')
            if (eqIdx <= 0) continue
            val key = body.substring(0, eqIdx).trim()
            if (key.isEmpty()) continue
            val rawVal = body.substring(eqIdx + 1).trim()
            val value = when {
                rawVal.length >= 2 && rawVal.startsWith('"') && rawVal.endsWith('"') -> {
                    rawVal.substring(1, rawVal.length - 1)
                        .replace("\\n", "\n")
                        .replace("\\r", "\r")
                        .replace("\\t", "\t")
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                }
                rawVal.length >= 2 && rawVal.startsWith('\'') && rawVal.endsWith('\'') -> {
                    rawVal.substring(1, rawVal.length - 1)
                }
                else -> {
                    val hashIdx = rawVal.indexOf(" #")
                    (if (hashIdx >= 0) rawVal.substring(0, hashIdx) else rawVal).trim()
                }
            }
            result[key] = value
        }
        return result
    }

    fun loadEnvFiles(paths: List<String>, baseDir: File? = null): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        for (rawPath in paths) {
            val p = rawPath.trim()
            if (p.isEmpty()) continue
            val candidate = File(p)
            val resolved = if (candidate.isAbsolute || baseDir == null) candidate else File(baseDir, p)
            if (resolved.isFile) {
                runCatching { resolved.readText(StandardCharsets.UTF_8) }
                    .getOrNull()
                    ?.let { merged.putAll(parseDotEnvContent(it)) }
            }
        }
        return merged
    }

    fun mergeConfiguredEnvironment(
        cargoDefaults: Map<String, String> = emptyMap(),
        envFilePaths: List<String> = emptyList(),
        userEnvs: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null,
        workspaceRoot: File? = null,
        packageDir: File? = baseDir,
        ignoreDotEnvDiscovery: Boolean = false,
        globalIdeOverlay: Map<String, String> = emptyMap()
    ): Map<String, String> {
        val env = parentEnvironment(passParentEnvs)
        if (passParentEnvs) {
            cargoDefaults.forEach { (key, value) -> env.putIfAbsent(key, value) }
            if (!ignoreDotEnvDiscovery) {
                val discovered = listOfNotNull(workspaceRoot, packageDir)
                    .map { File(it, ".env").absoluteFile.normalize().path }.distinct()
                for ((key, value) in loadEnvFiles(discovered)) {
                    // Keep tool discovery stable. Explicit env files and user overrides may set PATH below.
                    if (!key.equals("PATH", ignoreCase = isWindows)) env[key] = value
                }
            }
            env.putAll(globalIdeOverlay)
        }
        if (!ignoreDotEnvDiscovery) {
            env.putAll(loadEnvFiles(envFilePaths, baseDir))
        }
        env.putAll(userEnvs)
        if (passParentEnvs) {
            enrichPathWithUserBins(env)
        }
        return env
    }

    fun resolveProjectEnvironment(
        baseDir: File?,
        projectDir: File?,
        binaryName: String,
        envFilePaths: List<String> = emptyList(),
        userEnvs: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        ignoreDotEnvDiscovery: Boolean = false,
        globalIdeOverlay: Map<String, String> = emptyMap()
    ): Map<String, String> {
        val workDir = baseDir ?: projectDir
        val cargo = if (passParentEnvs && workDir != null) {
            try {
                CargoEmbeddedDetector.environmentForBinary(workDir.toPath(), binaryName)
            } catch (_: InvalidPathException) {
                null
            }
        } else null
        return mergeConfiguredEnvironment(
            cargoDefaults = cargo?.defaults.orEmpty(),
            envFilePaths = envFilePaths,
            userEnvs = userEnvs,
            passParentEnvs = passParentEnvs,
            baseDir = workDir,
            workspaceRoot = cargo?.workspaceRoot?.toFile() ?: projectDir,
            packageDir = cargo?.packageDir?.toFile() ?: workDir,
            ignoreDotEnvDiscovery = ignoreDotEnvDiscovery,
            globalIdeOverlay = globalIdeOverlay
        )
    }

    fun resolveExecutable(
        executable: String,
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        workingDir: File? = null
    ): String = resolveExecutable(executable, buildEffectiveEnvironment(customEnv, passParentEnvs), workingDir)

    private fun resolveExecutable(executable: String, env: Map<String, String>, workingDir: File?): String {
        val rawTrimmed = executable.trim()
        if (rawTrimmed.isEmpty()) return executable
        val isProbeRsRequest = rawTrimmed.equals("probe-rs", ignoreCase = true) ||
            rawTrimmed.equals("probe-rs.exe", ignoreCase = true) ||
            rawTrimmed.equals(ProbeRsToolchainManager.MANAGED_SENTINEL, ignoreCase = true)
        val trimmed = if (isProbeRsRequest) {
            ProbeRsToolchainManager.selectPreferredExecutableToken(rawTrimmed)
        } else {
            rawTrimmed
        }
        val commandFile = File(trimmed)
        val directory = workingDir ?: File(".")
        if (commandFile.isAbsolute || commandFile.parent != null) {
            val file = directory.resolve(commandFile)
            return if (file.isFile && (isWindows || file.canExecute())) file.absoluteFile.normalize().path else trimmed
        }

        val names = mutableListOf(trimmed)
        if (isWindows && commandFile.extension.isEmpty()) {
            val extensions = env["PATHEXT"] ?: ".COM;.EXE;.BAT;.CMD"
            names += extensions.split(';').filter { it.isNotBlank() }.map { trimmed + it }
        }
        val pathDirs = env["PATH"]?.split(File.pathSeparatorChar).orEmpty()
            .filter { it.isNotBlank() }
            .map { directory.resolve(it) }
        for (dir in (pathDirs + userBinDirectories()).distinct()) {
            for (name in names) {
                val file = dir.resolve(name)
                if (file.isFile && (isWindows || file.canExecute())) return file.absoluteFile.normalize().path
            }
        }
        if (isProbeRsRequest) {
            ProbeRsToolchainManager.findLatestManagedBinary()?.let { managed ->
                return managed.absoluteFile.normalize().path
            }
        }
        return trimmed
    }

    fun parseProbeListOutput(output: String): List<ProbeInfo> {
        return output.lineSequence()
            .map { it.trim() }
            .mapNotNull { line ->
                val match = PROBE_LINE_REGEX.matchEntire(line) ?: return@mapNotNull null
                val name = match.groupValues[1].trim()
                val vid = match.groupValues[2].lowercase()
                val pid = match.groupValues[3].lowercase()
                val serial = match.groupValues[4].trim().takeIf { it.isNotEmpty() }
                val selector = if (serial != null) "$vid:$pid:$serial" else "$vid:$pid"
                ProbeInfo(
                    identifier = name,
                    vendorId = vid,
                    productId = pid,
                    serialNumber = serial,
                    probeSelector = selector,
                    rawLine = line
                )
            }
            .toList()
    }

    fun listProbes(probeRsExecutable: String = "probe-rs", timeoutSeconds: Long = 10): List<ProbeInfo> {
        return scanProbes(probeRsExecutable, timeoutSeconds = timeoutSeconds).probes
    }

    fun scanProbes(
        probeRsExecutable: String = "probe-rs",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        timeoutSeconds: Long = 10,
        workingDir: File? = null
    ): ProbeScanResult {
        val resolved = resolveExecutable(probeRsExecutable, customEnv, passParentEnvs, workingDir)
        val result = runCommand(
            listOf(resolved, "list"),
            env = customEnv,
            timeoutSeconds = timeoutSeconds,
            passParentEnvs = passParentEnvs
        )
        val error = if (result.isSuccess) null else result.combinedOutput.ifBlank { message("cmd.cli.exit", result.exitCode) }
        return ProbeScanResult(parseProbeListOutput(result.combinedOutput), error, resolved)
    }

    fun probeVersion(probeRsExecutable: String = "probe-rs"): String? {
        val result = runCommand(listOf(probeRsExecutable, "--version"), timeoutSeconds = 5)
        return if (result.isSuccess) result.stdout.trim().lineSequence().firstOrNull() else null
    }

    fun targetInfo(
        probeRsExecutable: String = "probe-rs",
        probeSelector: String? = null
    ): CliCommandResult {
        val args = mutableListOf(probeRsExecutable, "info")
        if (!probeSelector.isNullOrBlank()) {
            args.addAll(listOf("--probe", probeSelector))
        }
        return runCommand(args, timeoutSeconds = 15)
    }

    fun resetTarget(
        probeRsExecutable: String = "probe-rs",
        chip: String? = null,
        probeSelector: String? = null,
        connectUnderReset: Boolean = false
    ): CliCommandResult {
        val args = mutableListOf(probeRsExecutable, "reset")
        if (!chip.isNullOrBlank()) args.addAll(listOf("--chip", chip))
        if (!probeSelector.isNullOrBlank()) args.addAll(listOf("--probe", probeSelector))
        if (connectUnderReset) args.add("--connect-under-reset")
        return runCommand(args, timeoutSeconds = 15)
    }

    fun eraseChip(
        probeRsExecutable: String = "probe-rs",
        chip: String,
        probeSelector: String? = null,
        connectUnderReset: Boolean = false
    ): CliCommandResult {
        val args = mutableListOf(probeRsExecutable, "erase", "--chip", chip)
        if (!probeSelector.isNullOrBlank()) args.addAll(listOf("--probe", probeSelector))
        if (connectUnderReset) args.add("--connect-under-reset")
        return runCommand(args, timeoutSeconds = 45)
    }

    fun downloadFirmware(
        probeRsExecutable: String = "probe-rs",
        chip: String,
        elfPath: String,
        probeSelector: String? = null,
        verify: Boolean = false,
        workingDir: File? = null
    ): CliCommandResult {
        val args = mutableListOf(probeRsExecutable, "download", "--chip", chip)
        if (!probeSelector.isNullOrBlank()) args.addAll(listOf("--probe", probeSelector))
        if (verify) args.add("--verify")
        args.add(elfPath)
        return runCommand(args, workingDir = workingDir, timeoutSeconds = 60)
    }

    fun parseChipListOutput(output: String): List<ProbeChipTarget> = buildList {
        var series = ""
        var inVariants = false
        for (line in output.lineSequence()) {
            val name = line.trim()
            if (name.isEmpty()) continue
            when (line.indexOfFirst { !it.isWhitespace() }) {
                0 -> {
                    series = if (name == "Available chips:") "" else name
                    inVariants = false
                }
                4 -> inVariants = name == "Variants:" && series.isNotEmpty()
                8 -> if (inVariants) add(ProbeChipTarget(name, series))
            }
        }
    }

    fun listChips(
        probeRsExecutable: String = "probe-rs",
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        forceRefresh: Boolean = false
    ): List<ProbeChipTarget> {
        val resolved = resolveExecutable(probeRsExecutable, customEnv, passParentEnvs)
        return chipCache.compute(resolved) { _, previous ->
            if (!forceRefresh && previous != null) return@compute previous
            val result = runCommand(
                listOf(resolved, "chip", "list"),
                env = customEnv,
                timeoutSeconds = 10,
                passParentEnvs = passParentEnvs
            )
            if (result.isSuccess) parseChipListOutput(result.stdout).takeIf { it.isNotEmpty() } else null
        }.orEmpty()
    }

    fun cachedChips(resolvedExecutable: String): List<ProbeChipTarget>? = chipCache[resolvedExecutable]

    /** Match complete built-in variant names, never prefixes or a manufacturer's series name. */
    fun canonicalChip(input: String, catalog: List<ProbeChipTarget>): String? {
        val name = input.trim()
        return if (catalog.isEmpty()) name else catalog.firstOrNull { it.name.equals(name, ignoreCase = true) }?.name
    }

    fun searchChipTargets(query: String, chips: List<ProbeChipTarget>, limit: Int = 300): List<ProbeChipTarget> {
        val needle = query.trim()
        if (needle.isEmpty()) return if (limit > 0) chips.take(limit) else chips

        val ranked = chips.mapNotNull { chip ->
            val rank = when {
                chip.name.equals(needle, ignoreCase = true) -> 0
                chip.name.startsWith(needle, ignoreCase = true) -> 1
                chip.name.contains(needle, ignoreCase = true) -> 2
                chip.series.contains(needle, ignoreCase = true) -> 3
                else -> return@mapNotNull null
            }
            rank to chip
        }.sortedWith(
            compareBy<Pair<Int, ProbeChipTarget>> { it.first }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.second.name }
        )
        val matches = if (limit > 0) ranked.take(limit) else ranked
        return matches.map { it.second }
    }

    fun searchChips(query: String, probeRsExecutable: String = "probe-rs"): List<String> =
        searchChipTargets(query, listChips(probeRsExecutable), limit = 200).map { it.name }

    // Preserve the original positional call with the cancellation callback as its fifth argument.
    fun runCommand(
        command: List<String>,
        workingDir: File?,
        env: Map<String, String>,
        timeoutSeconds: Long,
        isCancelled: () -> Boolean
    ): CliCommandResult = runCommand(command, workingDir, env, timeoutSeconds, true, isCancelled)

    fun runCommand(
        command: List<String>,
        workingDir: File? = null,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 30,
        passParentEnvs: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): CliCommandResult {
        return try {
            val directory = workingDir?.takeIf { it.isDirectory }
            val environment = buildEffectiveEnvironment(env, passParentEnvs)
            val executable = resolveExecutable(command.first(), environment, directory)
            // ProcessBuilder otherwise searches the IDE's own PATH for a bare command.
            if (File(executable).parent == null && !File(executable).isAbsolute) {
                return CliCommandResult(-1, "", message("cmd.run.tool.missing", executable))
            }
            val pb = ProcessBuilder(listOf(executable) + command.drop(1)).directory(directory)
            pb.environment().clear()
            pb.environment().putAll(environment)
            val process = pb.start()
            process.outputStream.close()
            var stdout = ""
            var stderr = ""
            val outThread = Thread {
                stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            }.apply { isDaemon = true; start() }
            val errThread = Thread {
                stderr = process.errorStream.bufferedReader(StandardCharsets.UTF_8).readText()
            }.apply { isDaemon = true; start() }

            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (process.isAlive) {
                if (isCancelled()) {
                    process.destroyForcibly()
                    return CliCommandResult(-2, stdout, "$stderr\n" + message("cmd.cli.cancelled"))
                }
                if (System.nanoTime() >= deadlineNanos) {
                    process.destroyForcibly()
                    return CliCommandResult(-1, stdout, "$stderr\n" + message("cmd.cli.timeout", timeoutSeconds))
                }
                process.waitFor(100, TimeUnit.MILLISECONDS)
            }
            outThread.join(2000)
            errThread.join(2000)
            CliCommandResult(process.exitValue(), stdout, stderr)
        } catch (t: Throwable) {
            CliCommandResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }
}
