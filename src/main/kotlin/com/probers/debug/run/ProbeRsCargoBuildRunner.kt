package com.probers.debug.run

import com.probers.debug.i18n.ChipProbeBundle.message
import com.google.gson.JsonParser
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.StartBuildEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.build.process.BuildProcessHandler
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.TransactionGuard
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.cli.ProbeRsHardwareOps
import com.probers.debug.console.ConsoleStreamDecoder
import com.probers.debug.console.TerminalTextFilter
import com.probers.debug.model.ChipMemoryRegion
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.project.ElfSizeAnalyzer
import com.probers.debug.project.LinkerScriptLayout
import java.io.File
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean

/** Adapter from the shared terminal decoder's process keys to Build View output types. */
internal class CargoOutputDecoder(
    decodeAnsi: (String, Key<*>, AnsiEscapeDecoder.ColoredTextAcceptor) -> Unit = AnsiEscapeDecoder()::escapeText
) {
    private val decoder = ConsoleStreamDecoder(classify = true, decodeAnsi = decodeAnsi)

    fun emit(text: String, output: (String, ProcessOutputType) -> Unit) =
        decoder.emit(text) { chunk, type -> output(chunk, type as? ProcessOutputType ?: ProcessOutputType.STDOUT) }

    fun finish(output: (String, ProcessOutputType) -> Unit) =
        decoder.finish { chunk, type -> output(chunk, type as? ProcessOutputType ?: ProcessOutputType.STDOUT) }
}

/**
 * Executes `cargo build --message-format=json-diagnostic-rendered-ansi` and streams real-time
 * colored compiler output, progress, clickable Rust source file diagnostics, and the exact
 * produced ELF artifact path into IntelliJ / RustRover's native Build Tool Window.
 */
object ProbeRsCargoBuildRunner {

    data class CargoBuildResult @JvmOverloads constructor(
        val success: Boolean,
        val executablePath: String? = null,
        val cancelled: Boolean = false,
        val linkerLayout: LinkerScriptLayout? = null
    )

    data class CargoBuildRequest(
        val title: String,
        val workingDirectory: String,
        val cargoBinaryName: String = "",
        val cargoTargetTriple: String = "",
        val cargoReleaseBuild: Boolean = false,
        val cargoExtraArgs: String = "",
        val effectiveEnv: Map<String, String> = emptyMap(),
        val passParentEnvs: Boolean = true,
        val executionEnvironment: ExecutionEnvironment? = null,
        val cargoProfile: String = "",
        val flashCapacityBytes: Long? = null,
        val ramCapacityBytes: Long? = null
    ) {
        // Preserve the original JVM constructor and default-argument bridge for compiled callers.
        constructor(
            title: String,
            workingDirectory: String,
            cargoBinaryName: String = "",
            cargoTargetTriple: String = "",
            cargoReleaseBuild: Boolean = false,
            cargoExtraArgs: String = "",
            effectiveEnv: Map<String, String> = emptyMap(),
            passParentEnvs: Boolean = true,
            executionEnvironment: ExecutionEnvironment? = null
        ) : this(title, workingDirectory, cargoBinaryName, cargoTargetTriple, cargoReleaseBuild,
            cargoExtraArgs, effectiveEnv, passParentEnvs, executionEnvironment, "", null, null)

        fun copy(
            title: String = this.title,
            workingDirectory: String = this.workingDirectory,
            cargoBinaryName: String = this.cargoBinaryName,
            cargoTargetTriple: String = this.cargoTargetTriple,
            cargoReleaseBuild: Boolean = this.cargoReleaseBuild,
            cargoExtraArgs: String = this.cargoExtraArgs,
            effectiveEnv: Map<String, String> = this.effectiveEnv,
            passParentEnvs: Boolean = this.passParentEnvs,
            executionEnvironment: ExecutionEnvironment? = this.executionEnvironment
        ): CargoBuildRequest = copy(title, workingDirectory, cargoBinaryName, cargoTargetTriple, cargoReleaseBuild,
            cargoExtraArgs, effectiveEnv, passParentEnvs, executionEnvironment, cargoProfile, flashCapacityBytes, ramCapacityBytes)
    }

    fun buildCargoCommandArgs(
        workDir: File,
        cargoExecutable: String,
        cargoBinaryName: String,
        cargoTargetTriple: String,
        cargoReleaseBuild: Boolean,
        cargoExtraArgs: String,
        useJsonMessageFormat: Boolean = true
    ): List<String> = buildCargoCommandArgs(workDir, cargoExecutable, cargoBinaryName, cargoTargetTriple,
        cargoReleaseBuild, cargoExtraArgs, useJsonMessageFormat, "")

    fun buildCargoCommandArgs(
        workDir: File,
        cargoExecutable: String,
        cargoBinaryName: String,
        cargoTargetTriple: String,
        cargoReleaseBuild: Boolean,
        cargoExtraArgs: String,
        useJsonMessageFormat: Boolean = true,
        cargoProfile: String = ""
    ): List<String> {
        val suppliedArgs = ParametersListUtil.parse(cargoExtraArgs)
        val parsedExtra = if (useJsonMessageFormat) FirmwareCargoCommand.withoutOptions(suppliedArgs, "--message-format") else suppliedArgs
        val selection = CargoBuildSelection(workDir, parsedExtra)
        val packageName = if (selection.packages.isEmpty() && "--workspace" !in parsedExtra && "--all" !in parsedExtra)
            resolveWorkspacePackageIfNeeded(selection.manifestDir.toFile(), selection.bins.singleOrNull() ?: cargoBinaryName)
        else null
        return buildList {
            add(cargoExecutable)
            add("build")
            if (useJsonMessageFormat) {
                add("--message-format=json-diagnostic-rendered-ansi")
            } else if (parsedExtra.none { it == "--color" || it.startsWith("--color=") }) {
                add("--color=always")
            }
            if (!packageName.isNullOrBlank()) {
                add("--package")
                add(packageName)
            }
            if (cargoBinaryName.isNotBlank() && parsedExtra.none { it == "--bin" || it.startsWith("--bin=") }) {
                add("--bin")
                add(cargoBinaryName)
            }
            if (cargoTargetTriple.isNotBlank() && parsedExtra.none { it == "--target" || it.startsWith("--target=") }) {
                add("--target")
                add(cargoTargetTriple)
            }
            if (!selection.release && selection.profile == null) {
                val profile = cargoProfile.trim().ifEmpty { if (cargoReleaseBuild) "release" else "dev" }
                when (profile) {
                    "dev" -> Unit
                    "release" -> add("--release")
                    else -> {
                        add("--profile")
                        add(profile)
                    }
                }
            }
            addAll(parsedExtra)
        }
    }

    internal fun resolveWorkspacePackageIfNeeded(workDir: File, cargoBinaryName: String): String? {
        if (cargoBinaryName.isBlank() || !workDir.isDirectory) return null
        val workPath = workDir.toPath().toAbsolutePath().normalize()
        val pkgDir = runCatching {
            CargoEmbeddedDetector.uniquePackageForBuild(workPath, cargoBinaryName)
        }.getOrNull() ?: return null
        if (pkgDir == workPath) return null
        return CargoEmbeddedDetector.packageName(pkgDir)
    }

    internal data class ParsedCargoJsonEvent(
        val renderedMessage: String? = null,
        val severityKind: MessageEvent.Kind? = null,
        val headline: String? = null,
        val spanFile: String? = null,
        val spanLineZeroBased: Int = 0,
        val spanColZeroBased: Int = 0,
        val artifactExecutable: String? = null,
        val artifactTargetName: String? = null,
        val isBinArtifact: Boolean = false,
        val artifactManifestPath: String? = null,
        val testArtifact: Boolean = false,
        val artifactPackageId: String? = null,
        val buildScriptPackageId: String? = null,
        val buildScriptOutDir: String? = null,
        val buildScriptLinkedPaths: List<String> = emptyList()
    )

    internal fun plainDiagnostic(message: String): String =
        TerminalTextFilter.plainText(message).replace("\r\n", "\n").replace('\r', '\n')

    internal fun compilerDiagnosticEvents(buildId: Any, headline: String, kind: MessageEvent.Kind,
                                         details: String, position: FilePosition): List<BuildEvent> {
        val plain = plainDiagnostic(details)
        val warning = kind == MessageEvent.Kind.WARNING
        val node = MessageEvent.builder(plainDiagnostic(headline), kind)
            .withParentId(buildId)
            .withGroup(message("cmd.build.compiler"))
            // The legacy Build View renders every diagnostic description as error output,
            // including warnings. Give the warning node its plain payload as normal output.
            .withDescription(if (warning) "" else plain)
            .withFilePosition(position)
            .build()
        if (!warning) return listOf(node)
        val body = OutputBuildEvent.builder(plain)
            .withParentId(node.id)
            .withOutputType(ProcessOutputType.STDOUT)
            .build()
        return listOf(node, body)
    }

    internal fun parseCargoJsonLine(line: String): ParsedCargoJsonEvent? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        val obj = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return null
        val reason = obj.get("reason")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        return when (reason) {
            "compiler-artifact" -> {
                val exe = obj.get("executable")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
                val targetObj = obj.get("target")?.takeIf { it.isJsonObject }?.asJsonObject
                val targetName = targetObj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                val kinds = targetObj?.get("kind")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { runCatching { it.asString }.getOrNull() }
                    .orEmpty()
                ParsedCargoJsonEvent(
                    artifactExecutable = exe,
                    artifactTargetName = targetName,
                    isBinArtifact = "bin" in kinds,
                    artifactManifestPath = obj.get("manifest_path")?.takeIf { it.isJsonPrimitive }?.asString,
                    testArtifact = obj.getAsJsonObject("profile")?.get("test")?.takeIf { it.isJsonPrimitive }?.asBoolean == true,
                    artifactPackageId = obj.get("package_id")?.takeIf { it.isJsonPrimitive }?.asString
                )
            }
            "build-script-executed" -> {
                val pkgId = obj.get("package_id")?.takeIf { it.isJsonPrimitive }?.asString
                val outDir = obj.get("out_dir")?.takeIf { it.isJsonPrimitive }?.asString
                val linkedPaths = obj.get("linked_paths")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { runCatching { it.asString }.getOrNull() }
                    .orEmpty()
                ParsedCargoJsonEvent(
                    buildScriptPackageId = pkgId,
                    buildScriptOutDir = outDir,
                    buildScriptLinkedPaths = linkedPaths
                )
            }
            "compiler-message" -> {
                val msgObj = obj.get("message")?.takeIf { it.isJsonObject }?.asJsonObject ?: return ParsedCargoJsonEvent()
                val rendered = msgObj.get("rendered")?.takeIf { it.isJsonPrimitive }?.asString
                val level = msgObj.get("level")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val shortMsg = msgObj.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                val kind = when (level) {
                    "error", "error: internal compiler error" -> MessageEvent.Kind.ERROR
                    "warning" -> MessageEvent.Kind.WARNING
                    else -> null
                }
                val spans = msgObj.get("spans")?.takeIf { it.isJsonArray }?.asJsonArray
                val primarySpan = spans
                    ?.mapNotNull { it.takeIf { el -> el.isJsonObject }?.asJsonObject }
                    ?.firstOrNull { it.get("is_primary")?.takeIf { p -> p.isJsonPrimitive }?.asBoolean == true }
                    ?: spans?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                val fileName = primarySpan?.get("file_name")?.takeIf { it.isJsonPrimitive }?.asString
                val lineStart = ((primarySpan?.get("line_start")?.takeIf { it.isJsonPrimitive }?.asInt ?: 1) - 1).coerceAtLeast(0)
                val colStart = ((primarySpan?.get("column_start")?.takeIf { it.isJsonPrimitive }?.asInt ?: 1) - 1).coerceAtLeast(0)
                ParsedCargoJsonEvent(
                    renderedMessage = rendered,
                    severityKind = kind,
                    headline = shortMsg?.let { "$level: $it" },
                    spanFile = fileName,
                    spanLineZeroBased = lineStart,
                    spanColZeroBased = colStart
                )
            }
            else -> ParsedCargoJsonEvent()
        }
    }

    fun runCargoBuild(
        project: Project,
        configuration: ProbeRsRunConfiguration,
        executionEnvironment: ExecutionEnvironment? = null
    ): CargoBuildResult {
        val targetName = configuration.cargoBinaryName.ifBlank { configuration.name }
        val effectiveEnv = configuration.resolveEffectiveEnvironment(forCargoBuild = true)
        val workDirFile = configuration.effectiveWorkingDirectory()
        val memInfo = configuration.chip.trim().takeIf { it.isNotEmpty() }?.let { chipName ->
            ProbeRsHardwareOps.getChipMemoryInfo(
                chipName = chipName,
                probeRsExecutable = configuration.probeRsExecutable,
                customEnv = effectiveEnv,
                passParentEnvs = configuration.envData.isPassParentEnvs,
                baseDir = workDirFile,
                chipDescriptionPath = configuration.resolvedEffectiveChipDescriptionPath(effectiveEnv)
            )
        }
        val request = CargoBuildRequest(
            title = message("cmd.build.title", targetName),
            workingDirectory = workDirFile.path,
            cargoBinaryName = configuration.cargoBinaryName,
            cargoTargetTriple = configuration.cargoTargetTriple,
            cargoReleaseBuild = configuration.cargoReleaseBuild,
            cargoExtraArgs = ParametersListUtil.join(FirmwareCargoCommand.arguments(configuration.cargoCommand)),
            effectiveEnv = effectiveEnv,
            passParentEnvs = configuration.envData.isPassParentEnvs,
            executionEnvironment = executionEnvironment,
            cargoProfile = (executionEnvironment?.executionTarget as? ProbeRsBuildProfileExecutionTarget)?.profileName
                ?: configuration.effectiveCargoProfileName(),
            flashCapacityBytes = memInfo?.totalFlashBytes?.takeIf { it > 0 },
            ramCapacityBytes = memInfo?.totalRamBytes?.takeIf { it > 0 }
        )
        return runCargoBuild(
            project = project,
            request = request,
            ramRegions = memInfo?.mappedRamRegions.orEmpty(),
            flashRegions = memInfo?.programFlashExtents.orEmpty(),
            requireArtifact = configuration.programBinary.isBlank()
        )
    }

    @JvmOverloads
    fun runCargoBuild(
        project: Project,
        request: CargoBuildRequest,
        ramRegions: List<ChipMemoryRegion> = emptyList(),
        flashRegions: List<ChipMemoryRegion> = emptyList()
    ): CargoBuildResult = runCargoBuild(project, request, ramRegions, flashRegions, requireArtifact = true)

    /**
     * Returns a write-safe modality for EDT document/model updates dispatched from background threads.
     * Background progress indicators or coroutine thread contexts can propagate `ModalityState.any()`,
     * which `TransactionGuard` rejects for write operations such as `FileDocumentManager.saveAllDocuments()`.
     */
    internal fun writeSafeModality(
        candidate: ModalityState = ModalityState.defaultModalityState(),
        isWriteSafe: (ModalityState) -> Boolean = { TransactionGuard.getInstance().isWriteSafeModality(it) }
    ): ModalityState = if (isWriteSafe(candidate)) candidate else ModalityState.nonModal()

    private fun runCargoBuild(
        project: Project,
        request: CargoBuildRequest,
        ramRegions: List<ChipMemoryRegion>,
        flashRegions: List<ChipMemoryRegion>,
        requireArtifact: Boolean
    ): CargoBuildResult {
        if (project.isDisposed) return CargoBuildResult(false, cancelled = true)

        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            if (TransactionGuard.getInstance().isWritingAllowed()) {
                FileDocumentManager.getInstance().saveAllDocuments()
            } else {
                // Avoid tripping TransactionGuard assertions if invoked from a write-unsafe EDT callback.
                app.invokeLater({
                    if (!project.isDisposed) {
                        FileDocumentManager.getInstance().saveAllDocuments()
                    }
                }, ModalityState.nonModal())
            }
        } else {
            app.invokeAndWait({
                if (!project.isDisposed) {
                    FileDocumentManager.getInstance().saveAllDocuments()
                }
            }, writeSafeModality())
        }

        val buildViewManager = project.getService(BuildViewManager::class.java)
        val buildId = Any()
        val startTime = System.currentTimeMillis()
        val workDirPath = request.workingDirectory.trim().ifBlank { project.basePath.orEmpty() }
        val workDir = File(workDirPath.ifBlank { "." })

        fun emitOutput(text: String, outputType: ProcessOutputType) {
            buildViewManager.onEvent(
                buildId,
                OutputBuildEvent.builder(text)
                    .withParentId(buildId)
                    .withOutputType(outputType)
                    .build()
            )
        }

        val selection = CargoBuildSelection(workDir, ParametersListUtil.parse(request.cargoExtraArgs))
        if (workDirPath.isBlank() || !workDir.isDirectory || !selection.manifestDir.resolve("Cargo.toml").toFile().isFile) {
            val errDescriptor = DefaultBuildDescriptor(buildId, request.title, workDir.absolutePath, startTime).apply {
                isActivateToolWindowWhenAdded = true
                isActivateToolWindowWhenFailed = true
                if (request.executionEnvironment != null) {
                    withExecutionEnvironment(request.executionEnvironment)
                }
            }
            buildViewManager.onEvent(buildId, StartBuildEvent.builder(message("cmd.build.check"), errDescriptor).build())
            emitOutput(
                message("cmd.build.manifest.missing", workDir.absolutePath) +
                    message("cmd.build.manifest.help"),
                ProcessOutputType.STDERR
            )
            buildViewManager.onEvent(
                buildId,
                FinishBuildEvent.builder(buildId, message("cmd.build.no.manifest"), FailureResultImpl())
                    .withTime(System.currentTimeMillis())
                    .build()
            )
            return CargoBuildResult(false)
        }

        val cancelled = AtomicBoolean(false)
        var activeHandler: OSProcessHandler? = null

        val stopProcessBridge = object : BuildProcessHandler() {
            override fun getExecutionName(): String = request.title
            override fun detachIsDefault(): Boolean = false
            override fun getProcessInput(): OutputStream? = activeHandler?.processInput
            override fun destroyProcessImpl() {
                cancelled.set(true)
                activeHandler?.destroyProcess()
                notifyProcessTerminated(-2)
            }
            override fun detachProcessImpl() {
                cancelled.set(true)
                activeHandler?.detachProcess()
                notifyProcessDetached()
            }
            fun markFinished(exitCode: Int) {
                if (!isProcessTerminated && !isProcessTerminating) {
                    notifyProcessTerminated(exitCode)
                }
            }
        }

        val descriptor = DefaultBuildDescriptor(buildId, request.title, workDir.absolutePath, startTime).apply {
            isActivateToolWindowWhenAdded = true
            isActivateToolWindowWhenFailed = true
            withProcessHandler(stopProcessBridge, null)
            if (request.executionEnvironment != null) {
                withExecutionEnvironment(request.executionEnvironment)
            }
        }

        buildViewManager.onEvent(buildId, StartBuildEvent.builder(message("cmd.build.start"), descriptor).build())
        stopProcessBridge.startNotify()

        return try {
            val cargoExe = ProbeRsCliService.resolveExecutable(
                "cargo",
                request.effectiveEnv,
                request.passParentEnvs,
                workDir
            )
            if (File(cargoExe).parent == null && !File(cargoExe).isAbsolute) {
                throw IllegalStateException(message("cmd.build.no.cargo"))
            }

            val args = buildCargoCommandArgs(
                workDir = workDir,
                cargoExecutable = cargoExe,
                cargoBinaryName = request.cargoBinaryName,
                cargoTargetTriple = request.cargoTargetTriple,
                cargoReleaseBuild = request.cargoReleaseBuild,
                cargoExtraArgs = request.cargoExtraArgs,
                useJsonMessageFormat = true,
                cargoProfile = request.cargoProfile
            )

            val cmd = GeneralCommandLine(args)
                .withWorkDirectory(workDir)
                .withCharset(StandardCharsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            cmd.environment.putAll(request.effectiveEnv)
            cmd.withEnvironment("CARGO_TERM_COLOR", "always")
            cmd.withEnvironment("CARGO_TERM_HYPERLINKS", "false")
            cmd.withEnvironment("CLICOLOR_FORCE", "1")

            emitOutput("> ${ParametersListUtil.join(args)}\n", ProcessOutputType.SYSTEM)

            val handler = OSProcessHandler(cmd).apply {
                setShouldDestroyProcessRecursively(true)
            }
            activeHandler = handler

            val stdoutDecoder = CargoOutputDecoder()
            val stderrDecoder = CargoOutputDecoder()
            val stdoutLineBuf = StringBuilder()
            val artifacts = CargoArtifactCollector(workDir, args.drop(2), request.effectiveEnv)

            fun handleStdoutLine(rawLine: String) {
                val parsed = parseCargoJsonLine(rawLine)
                if (parsed == null) {
                    if (rawLine.isNotEmpty()) {
                        stdoutDecoder.emit("$rawLine\n", ::emitOutput)
                    }
                    return
                }
                artifacts.accept(parsed)
                if (!parsed.renderedMessage.isNullOrEmpty()) {
                    val text = if (parsed.renderedMessage.endsWith('\n')) parsed.renderedMessage else "${parsed.renderedMessage}\n"
                    stdoutDecoder.emit(text, ::emitOutput)
                }
                val kind = parsed.severityKind
                val headline = parsed.headline
                val spanFile = parsed.spanFile
                if (kind != null && headline != null && !spanFile.isNullOrBlank()) {
                    val resolvedFile = resolveDiagnosticFile(workDir, spanFile)
                    val lineIdx = parsed.spanLineZeroBased
                    val colIdx = parsed.spanColZeroBased
                    val pos = FilePosition(resolvedFile.toPath(), lineIdx, colIdx, lineIdx, colIdx)
                    compilerDiagnosticEvents(buildId, headline, kind, parsed.renderedMessage ?: headline, pos)
                        .forEach { buildViewManager.onEvent(buildId, it) }
                }
            }

            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    when {
                        outputType === ProcessOutputTypes.STDOUT -> {
                            synchronized(stdoutLineBuf) {
                                stdoutLineBuf.append(event.text)
                                while (true) {
                                    val nl = stdoutLineBuf.indexOf("\n")
                                    if (nl < 0) break
                                    val singleLine = stdoutLineBuf.substring(0, nl).trimEnd('\r')
                                    stdoutLineBuf.delete(0, nl + 1)
                                    handleStdoutLine(singleLine)
                                }
                            }
                        }
                        outputType === ProcessOutputTypes.STDERR -> {
                            stderrDecoder.emit(event.text, ::emitOutput)
                        }
                    }
                }
            })

            handler.startNotify()
            val indicator = ProgressManager.getInstance().progressIndicator
            while (!handler.waitFor(100L)) {
                if (cancelled.get() || indicator?.isCanceled == true || project.isDisposed) {
                    cancelled.set(true)
                    handler.destroyProcess()
                    break
                }
            }
            handler.waitFor(2000L)
            synchronized(stdoutLineBuf) {
                if (stdoutLineBuf.isNotEmpty()) {
                    handleStdoutLine(stdoutLineBuf.toString().trimEnd('\r', '\n'))
                    stdoutLineBuf.clear()
                }
            }

            stdoutDecoder.finish(::emitOutput)
            stderrDecoder.finish(::emitOutput)

            val exitCode = handler.exitCode ?: -1
            stopProcessBridge.markFinished(exitCode)
            if (cancelled.get()) {
                buildViewManager.onEvent(
                    buildId,
                    FinishBuildEvent.builder(buildId, message("cmd.build.cancelled"), FailureResultImpl())
                        .withTime(System.currentTimeMillis())
                        .build()
                )
                CargoBuildResult(false, cancelled = true)
            } else if (exitCode == 0) {
                val artifact = artifacts.firmware()?.path
                if (requireArtifact && artifact == null) {
                    val detail = if (artifacts.ambiguous) message("cmd.build.ambiguous") else message("cmd.build.no.artifact")
                    emitOutput(message("cmd.build.artifact.help", detail), ProcessOutputType.STDERR)
                    buildViewManager.onEvent(buildId, FinishBuildEvent.builder(buildId, detail, FailureResultImpl())
                        .withTime(System.currentTimeMillis()).build())
                    return CargoBuildResult(false)
                }
                var matchedLayout: LinkerScriptLayout? = null
                if (artifact != null) {
                    val candidateLayouts = artifacts.candidateLinkerLayouts()
                    ElfSizeAnalyzer.analyze(workDir.resolve(artifact), ramRegions, candidateLayouts)?.let { size ->
                        if (size.linkerRegionUsage.isNotEmpty() && size.linkerSourceLabel != null) {
                            matchedLayout = LinkerScriptLayout(size.linkerSourceLabel, size.linkerRegionUsage.keys.toList())
                        }
                        val summary = size.formatSummary(request.flashCapacityBytes, request.ramCapacityBytes, flashRegions)
                        emitOutput("\n$summary\n", ProcessOutputType.STDOUT)
                    }
                }
                buildViewManager.onEvent(
                    buildId,
                    FinishBuildEvent.builder(buildId, message("cmd.build.success"), SuccessResultImpl())
                        .withTime(System.currentTimeMillis())
                        .build()
                )
                CargoBuildResult(true, artifact, linkerLayout = matchedLayout)
            } else {
                buildViewManager.onEvent(
                    buildId,
                    FinishBuildEvent.builder(buildId, message("cmd.build.exit", exitCode), FailureResultImpl())
                        .withTime(System.currentTimeMillis())
                        .build()
                )
                CargoBuildResult(false)
            }
        } catch (t: Throwable) {
            stopProcessBridge.markFinished(-1)
            val msg = t.message ?: t.javaClass.simpleName
            emitOutput(message("cmd.build.failed", msg), ProcessOutputType.STDERR)
            buildViewManager.onEvent(
                buildId,
                FinishBuildEvent.builder(buildId, message("cmd.build.failure.title"), FailureResultImpl(t))
                    .withTime(System.currentTimeMillis())
                    .build()
            )
            CargoBuildResult(false)
        }
    }

    private fun resolveDiagnosticFile(workDir: File, reportedPath: String): File {
        val direct = File(reportedPath)
        if (direct.isAbsolute && direct.exists()) return direct
        val inWorkDir = File(workDir, reportedPath)
        if (inWorkDir.exists()) return inWorkDir
        val wsRoot = runCatching {
            CargoEmbeddedDetector.resolveTargetDirectory(Paths.get(workDir.absolutePath)).parent?.toFile()
        }.getOrNull()
        if (wsRoot != null) {
            val inWs = File(wsRoot, reportedPath)
            if (inWs.exists()) return inWs
        }
        return inWorkDir
    }
}
