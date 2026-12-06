package com.probers.debug.cli

import com.probers.debug.model.ProbeInfo
import java.io.File
import java.nio.charset.StandardCharsets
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

object ProbeRsCliService {

    // Example line from `probe-rs list`:
    // [0]: STLink V2-1 -- 0483:374b:066DFF485756785187072928 (ST-LINK)
    // or without serial: [0]: CMSIS-DAP -- 0d28:0204 (CMSIS-DAP)
    private val PROBE_LINE_REGEX = Regex(
        """^\[\d+]:\s+(.+?)\s+--\s+([0-9a-fA-F]{4}):([0-9a-fA-F]{4})(?::([^\s(]+))?\s*(?:\((.+)\))?$"""
    )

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
        val result = runCommand(listOf(probeRsExecutable, "list"), timeoutSeconds = timeoutSeconds)
        if (!result.isSuccess && result.stdout.isBlank()) {
            return emptyList()
        }
        return parseProbeListOutput(result.combinedOutput)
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

    fun searchChips(
        query: String,
        probeRsExecutable: String = "probe-rs"
    ): List<String> {
        val result = runCommand(listOf(probeRsExecutable, "chip", "list"), timeoutSeconds = 10)
        if (!result.isSuccess) return emptyList()
        val needle = query.trim().lowercase()
        return result.stdout.lineSequence()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.endsWith("Variants:") &&
                    !line.endsWith("Series:") &&
                    (needle.isEmpty() || line.lowercase().contains(needle))
            }
            .distinct()
            .take(200)
            .toList()
    }

    fun runCommand(
        command: List<String>,
        workingDir: File? = null,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 30,
        isCancelled: () -> Boolean = { false }
    ): CliCommandResult {
        return try {
            val pb = ProcessBuilder(command)
            if (workingDir != null && workingDir.isDirectory) {
                pb.directory(workingDir)
            }
            if (env.isNotEmpty()) {
                pb.environment().putAll(env)
            }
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
                    return CliCommandResult(-2, stdout, "$stderr\nCommand cancelled by user")
                }
                if (System.nanoTime() >= deadlineNanos) {
                    process.destroyForcibly()
                    return CliCommandResult(-1, stdout, "$stderr\nCommand timed out after ${timeoutSeconds}s")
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
