package com.probers.debug.cli

import com.probers.debug.project.ProbeRsTargetYamlParser
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Manages the user's collection of custom `probe-rs` target description YAML files (for MCUs not
 * bundled in `probe-rs`'s built-in chip registry) and orchestrates optional `target-gen` CLI
 * invocations to convert CMSIS-Packs (`.pack` / directories) and `.FLM` / flash-algorithm ELFs
 * into ready-to-use `probe-rs` YAML files.
 *
 * Delegating `.pack`/`.FLM` extraction to `target-gen` keeps the plugin lightweight while staying
 * schema-compatible with upstream `probe-rs`.
 */
object ProbeRsCustomTargetManager {

    const val TARGET_GEN_INSTALL_COMMAND = "cargo install target-gen"

    /** Storage scope of a discovered custom target YAML entry. */
    enum class TargetScope {
        ACTIVE,
        PROJECT,
        GLOBAL
    }

    /** Storage destination when generating new YAML files from `.pack` or `.FLM`. */
    enum class StorageLocation {
        PROJECT,
        GLOBAL,
        CUSTOM
    }

    data class CustomTargetEntry(
        val file: File,
        val scope: TargetScope,
        val parsed: ProbeRsTargetYamlParser.ParsedCustomTargetYaml
    )

    data class ProcessRunResult(
        val exitCode: Int,
        val output: String,
        val errorMessage: String? = null
    )

    data class GenerationResult(
        val success: Boolean,
        val generatedEntries: List<CustomTargetEntry>,
        val output: String,
        val errorMessage: String? = null
    )

    data class FlmInspectionResult(
        val algorithm: ProbeRsTargetYamlParser.ExtractedFlmAlgorithm?,
        val rawOutput: String,
        val errorMessage: String? = null
    )

    /** Returns the default project-local directory where generated custom target YAMLs are stored. */
    fun projectTargetsDir(projectBasePath: String?): File? =
        projectBasePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
            File(it, ".idea/chipprobe/targets")
        }

    /** Returns the OS-appropriate user-wide directory for sharing custom target YAMLs across projects. */
    fun globalTargetsDir(): File {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        val home = System.getProperty("user.home").orEmpty()
        return when {
            os.contains("win") -> {
                val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                if (localAppData != null) File(localAppData, "chipprobe/targets")
                else File(home, "AppData/Local/chipprobe/targets")
            }
            os.contains("mac") -> File(home, "Library/Application Support/chipprobe/targets")
            else -> {
                val xdg = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
                if (xdg != null) File(xdg, "chipprobe/targets")
                else File(home, ".local/share/chipprobe/targets")
            }
        }
    }

    /**
     * Discovers and parses custom target YAML files across the active file, the project targets
     * collection, and the global targets collection, deduplicated by canonical path.
     */
    fun discoverCollection(
        projectBasePath: String?,
        activeYamlPaths: Collection<String> = emptyList(),
        globalDirOverride: File? = null
    ): List<CustomTargetEntry> {
        val seen = LinkedHashSet<String>()
        val entries = mutableListOf<CustomTargetEntry>()

        fun addFile(file: File, scope: TargetScope) {
            if (!file.isFile) return
            val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (!seen.add(canonical)) return
            val parsed = ProbeRsTargetYamlParser.parseFile(file) ?: return
            entries.add(CustomTargetEntry(file = file.absoluteFile.normalize(), scope = scope, parsed = parsed))
        }

        for (raw in activeYamlPaths) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val candidate = File(trimmed)
            val resolved = if (candidate.isAbsolute || projectBasePath.isNullOrBlank()) candidate
            else File(projectBasePath, trimmed).normalize()
            addFile(resolved, TargetScope.ACTIVE)
        }

        projectTargetsDir(projectBasePath)?.let { dir ->
            listYamlFiles(dir).forEach { addFile(it, TargetScope.PROJECT) }
        }
        val globalDir = globalDirOverride ?: globalTargetsDir()
        listYamlFiles(globalDir).forEach { addFile(it, TargetScope.GLOBAL) }

        return entries.sortedWith(
            compareBy<CustomTargetEntry> { it.scope.ordinal }
                .thenBy { it.parsed.familyName.ifBlank { it.file.nameWithoutExtension }.lowercase(Locale.ROOT) }
                .thenBy { it.file.name.lowercase(Locale.ROOT) }
        )
    }

    /** Resolves `target-gen` from PATH / `~/.cargo/bin`, returning null when not installed. */
    fun resolveTargetGenExecutable(
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null
    ): String? {
        val resolved = ProbeRsCliService.resolveExecutable("target-gen", customEnv, passParentEnvs, baseDir)
        val file = File(resolved)
        return if (file.isFile && (file.isAbsolute || file.parent != null)) file.path else null
    }

    /** Builds the CLI argument vector for `target-gen pack <input> <outputDir>`. */
    fun buildPackArgs(targetGenExecutable: String, packPath: File, outputDir: File): List<String> =
        listOf(targetGenExecutable, "pack", packPath.absolutePath, outputDir.absolutePath)

    /** Builds the CLI argument vector for `target-gen elf <flmOrElf>`. */
    fun buildElfArgs(targetGenExecutable: String, flmFile: File): List<String> =
        listOf(targetGenExecutable, "elf", flmFile.absolutePath)

    /** Installs `target-gen` via `cargo install target-gen`, streaming lines to [onOutputLine]. */
    fun installTargetGen(
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null,
        onOutputLine: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): ProcessRunResult {
        val cargoExe = ProbeRsCliService.resolveExecutable("cargo", customEnv, passParentEnvs, baseDir)
        val cargoFile = File(cargoExe)
        if (!cargoFile.isFile && !cargoFile.isAbsolute && cargoFile.parent == null) {
            return ProcessRunResult(exitCode = -1, output = "", errorMessage = "cargo not found in PATH or ~/.cargo/bin")
        }
        return runStreamingProcess(
            args = listOf(cargoExe, "install", "target-gen"),
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workDir = baseDir,
            timeoutSeconds = 600,
            onOutputLine = onOutputLine,
            isCancelled = isCancelled
        )
    }

    /**
     * Runs `target-gen pack` on a `.pack` archive or extracted CMSIS-Pack directory, then parses
     * every generated YAML in [outputDir].
     */
    fun generateFromCmsisPack(
        packOrDir: File,
        outputDir: File,
        scope: TargetScope,
        targetGenExecutable: String,
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null,
        onOutputLine: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): GenerationResult {
        if (!packOrDir.exists()) {
            return GenerationResult(false, emptyList(), "", "Pack file or folder not found: ${packOrDir.path}")
        }
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            return GenerationResult(false, emptyList(), "", "Cannot create output directory: ${outputDir.path}")
        }
        val beforeSnapshots = listYamlFiles(outputDir).associate {
            runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) to (it.lastModified() to it.length())
        }
        val run = runStreamingProcess(
            args = buildPackArgs(targetGenExecutable, packOrDir, outputDir),
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workDir = baseDir ?: outputDir,
            timeoutSeconds = 120,
            onOutputLine = onOutputLine,
            isCancelled = isCancelled
        )
        if (run.exitCode != 0) {
            return GenerationResult(
                success = false,
                generatedEntries = emptyList(),
                output = run.output,
                errorMessage = run.errorMessage ?: "target-gen pack exited with code ${run.exitCode}"
            )
        }
        val allAfter = listYamlFiles(outputDir)
        val reportedFiles = extractReportedYamlFiles(run.output, outputDir)
        val freshFiles = when {
            reportedFiles.isNotEmpty() -> reportedFiles
            else -> allAfter.filter { file ->
                val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                val prev = beforeSnapshots[key]
                prev == null || file.lastModified() > prev.first || file.length() != prev.second
            }.ifEmpty { allAfter }
        }
        val entries = freshFiles.mapNotNull { file ->
            ProbeRsTargetYamlParser.parseFile(file)?.let { CustomTargetEntry(file, scope, it) }
        }
        return if (entries.isNotEmpty()) {
            GenerationResult(true, entries, run.output)
        } else {
            GenerationResult(false, emptyList(), run.output, "target-gen pack completed without generating YAML files")
        }
    }

    /**
     * Runs `target-gen elf <flmFile>` to extract the CMSIS flash algorithm metadata and YAML block
     * so the UI can pre-fill Flash address/size before synthesizing the full target YAML.
     */
    fun inspectFlmAlgorithm(
        flmFile: File,
        targetGenExecutable: String,
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null
    ): FlmInspectionResult {
        if (!flmFile.isFile) {
            return FlmInspectionResult(null, "", "FLM / ELF file not found: ${flmFile.path}")
        }
        val run = runStreamingProcess(
            args = buildElfArgs(targetGenExecutable, flmFile),
            customEnv = customEnv,
            passParentEnvs = passParentEnvs,
            workDir = baseDir ?: flmFile.parentFile,
            timeoutSeconds = 30
        )
        if (run.exitCode != 0) {
            return FlmInspectionResult(null, run.output, run.errorMessage ?: "target-gen elf exited with code ${run.exitCode}")
        }
        val extracted = ProbeRsTargetYamlParser.extractFlashAlgorithmFromTargetGenElf(run.output)
        return if (extracted != null) {
            FlmInspectionResult(extracted, run.output)
        } else {
            FlmInspectionResult(null, run.output, "Could not parse flash algorithm YAML from target-gen elf output")
        }
    }

    /**
     * Generates and persists a complete `probe-rs` target YAML from a standalone `.FLM` / ELF file
     * plus user-supplied chip parameters.
     */
    fun generateFromFlm(
        flmFile: File,
        outputDir: File,
        scope: TargetScope,
        chipName: String,
        familyName: String,
        coreArch: ProbeRsTargetYamlParser.CustomCoreArchitecture,
        flashStart: Long,
        flashSizeBytes: Long,
        ramStart: Long,
        ramSizeBytes: Long,
        targetGenExecutable: String,
        cachedAlgorithm: ProbeRsTargetYamlParser.ExtractedFlmAlgorithm? = null,
        customEnv: Map<String, String> = emptyMap(),
        passParentEnvs: Boolean = true,
        baseDir: File? = null
    ): GenerationResult {
        val inspected = if (cachedAlgorithm != null) {
            FlmInspectionResult(cachedAlgorithm, "")
        } else {
            inspectFlmAlgorithm(flmFile, targetGenExecutable, customEnv, passParentEnvs, baseDir)
        }
        val algo = inspected.algorithm ?: return GenerationResult(
            success = false,
            generatedEntries = emptyList(),
            output = inspected.rawOutput,
            errorMessage = inspected.errorMessage
        )
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            return GenerationResult(false, emptyList(), inspected.rawOutput, "Cannot create output directory: ${outputDir.path}")
        }
        val yamlContent = ProbeRsTargetYamlParser.synthesizeTargetYaml(
            chipName = chipName,
            familyName = familyName,
            coreArch = coreArch,
            flashStart = flashStart,
            flashSizeBytes = flashSizeBytes,
            ramStart = ramStart,
            ramSizeBytes = ramSizeBytes,
            algorithm = algo
        )
        val safeFileName = sanitizeFileName(chipName.trim()) + ".yaml"
        val outFile = File(outputDir, safeFileName)
        runCatching { outFile.writeText(yamlContent, StandardCharsets.UTF_8) }.onFailure { err ->
            return GenerationResult(false, emptyList(), inspected.rawOutput, err.message ?: err.javaClass.simpleName)
        }
        val parsed = ProbeRsTargetYamlParser.parseFile(outFile)
            ?: return GenerationResult(false, emptyList(), inspected.rawOutput, "Failed to reload generated YAML: ${outFile.path}")
        return GenerationResult(
            success = true,
            generatedEntries = listOf(CustomTargetEntry(outFile.absoluteFile.normalize(), scope, parsed)),
            output = inspected.rawOutput
        )
    }

    /**
     * Formats [yamlFile] cleanly for storage in a run configuration: prefers a path relative to
     * [workDir] when the file resides inside [workDir] (keeping project configs portable).
     */
    fun formatStoredPath(yamlFile: File, workDir: File?): String {
        val normFile = yamlFile.absoluteFile.normalize()
        val normWork = workDir?.absoluteFile?.normalize()
        if (normWork != null) {
            val filePath = normFile.toPath()
            val workPath = normWork.toPath()
            if (filePath.startsWith(workPath)) {
                return workPath.relativize(filePath).toString().replace('\\', '/')
            }
        }
        return normFile.path
    }

    internal fun extractReportedYamlFiles(rawOutput: String, outputDir: File): List<File> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<File>()
        for (rawLine in rawOutput.replace("\r\n", "\n").lines()) {
            val trimmed = rawLine.trim().trim('"', '\'')
            if (!trimmed.endsWith(".yaml", ignoreCase = true) && !trimmed.endsWith(".yml", ignoreCase = true)) continue
            val candidate = File(trimmed)
            val resolved = if (candidate.isAbsolute) candidate else File(outputDir, trimmed)
            if (resolved.isFile) {
                val canonical = runCatching { resolved.canonicalPath }.getOrDefault(resolved.absolutePath)
                if (seen.add(canonical)) {
                    result.add(resolved.absoluteFile.normalize())
                }
            }
        }
        return result
    }

    private fun listYamlFiles(dir: File): List<File> {
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown()
            .maxDepth(2)
            .filter { it.isFile && (it.extension.equals("yaml", true) || it.extension.equals("yml", true)) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .toList()
    }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("""[^A-Za-z0-9._-]+"""), "_").trim('_').ifEmpty { "custom_target" }

    private fun runStreamingProcess(
        args: List<String>,
        customEnv: Map<String, String>,
        passParentEnvs: Boolean,
        workDir: File?,
        timeoutSeconds: Long,
        onOutputLine: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): ProcessRunResult {
        return try {
            val pb = ProcessBuilder(args)
            pb.redirectErrorStream(true)
            if (workDir != null && workDir.isDirectory) {
                pb.directory(workDir)
            }
            val effectiveEnv = ProbeRsCliService.buildEffectiveEnvironment(customEnv, passParentEnvs)
            pb.environment().clear()
            pb.environment().putAll(effectiveEnv)
            val process = pb.start()
            val captured = StringBuilder()
            val readerThread = Thread({
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(captured) {
                            captured.appendLine(line)
                        }
                        onOutputLine(line)
                    }
                }
            }, "chipprobe-target-gen-io").apply { isDaemon = true; start() }

            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            var finished = false
            while (System.nanoTime() < deadlineNanos) {
                if (isCancelled()) {
                    process.destroyForcibly()
                    readerThread.join(1000)
                    return ProcessRunResult(-1, synchronized(captured) { captured.toString() }, "Cancelled")
                }
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    finished = true
                    break
                }
            }
            if (!finished) {
                process.destroyForcibly()
                readerThread.join(1000)
                return ProcessRunResult(-1, synchronized(captured) { captured.toString() }, "Timed out after ${timeoutSeconds}s")
            }
            readerThread.join(2000)
            ProcessRunResult(process.exitValue(), synchronized(captured) { captured.toString() })
        } catch (t: Throwable) {
            ProcessRunResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }
}
