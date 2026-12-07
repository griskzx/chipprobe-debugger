package com.probers.debug.run

import com.google.gson.JsonParser
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.build.progress.BuildProgressDescriptorImpl
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.project.CargoEmbeddedDetector
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Executes `cargo build --message-format=json-diagnostic-rendered-ansi` and streams real-time
 * colored compiler output, progress, clickable Rust source file diagnostics, and the exact
 * produced ELF artifact path into IntelliJ / RustRover's native Build Tool Window.
 */
object ProbeRsCargoBuildRunner {

    data class CargoBuildResult(
        val success: Boolean,
        val executablePath: String? = null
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
        val executionEnvironment: ExecutionEnvironment? = null
    )

    fun buildCargoCommandArgs(
        workDir: File,
        cargoExecutable: String,
        cargoBinaryName: String,
        cargoTargetTriple: String,
        cargoReleaseBuild: Boolean,
        cargoExtraArgs: String,
        useJsonMessageFormat: Boolean = true
    ): List<String> {
        val packageName = resolveWorkspacePackageIfNeeded(workDir, cargoBinaryName)
        val parsedExtra = if (cargoExtraArgs.isNotBlank()) {
            ParametersListUtil.parse(cargoExtraArgs)
        } else {
            emptyList()
        }
        val hasCustomMessageFormat = parsedExtra.any {
            it == "--message-format" || it.startsWith("--message-format=")
        }
        return buildList {
            add(cargoExecutable)
            add("build")
            if (useJsonMessageFormat && !hasCustomMessageFormat) {
                add("--message-format=json-diagnostic-rendered-ansi")
            } else if (parsedExtra.none { it == "--color" || it.startsWith("--color=") }) {
                add("--color=always")
            }
            if (!packageName.isNullOrBlank() && parsedExtra.none { it == "-p" || it == "--package" || it.startsWith("--package=") }) {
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
            if (cargoReleaseBuild && parsedExtra.none { it == "--release" || it == "-r" || it.startsWith("--profile") }) {
                add("--release")
            }
            addAll(parsedExtra)
        }
    }

    internal fun resolveWorkspacePackageIfNeeded(workDir: File, cargoBinaryName: String): String? {
        if (cargoBinaryName.isBlank() || !workDir.isDirectory) return null
        val workPath = workDir.toPath().toAbsolutePath().normalize()
        val pkgDir = runCatching {
            CargoEmbeddedDetector.findPackageDirectoryForBinary(workPath, cargoBinaryName)
        }.getOrNull() ?: return null
        if (pkgDir == workPath) return null
        return runCatching {
            CargoEmbeddedDetector.detectProjects(pkgDir).firstOrNull { it.projectDir == pkgDir.toString() }?.name
        }.getOrNull()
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
        val isBinArtifact: Boolean = false
    )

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
                    isBinArtifact = "bin" in kinds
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
        val effectiveEnv = configuration.resolveEffectiveEnvironment()
        val request = CargoBuildRequest(
            title = "Cargo Build ($targetName)",
            workingDirectory = configuration.workingDirectory,
            cargoBinaryName = configuration.cargoBinaryName,
            cargoTargetTriple = configuration.cargoTargetTriple,
            cargoReleaseBuild = configuration.cargoReleaseBuild,
            cargoExtraArgs = configuration.cargoExtraArgs,
            effectiveEnv = effectiveEnv,
            passParentEnvs = configuration.envData.isPassParentEnvs,
            executionEnvironment = executionEnvironment
        )
        return runCargoBuild(project, request)
    }

    fun runCargoBuild(project: Project, request: CargoBuildRequest): CargoBuildResult {
        if (project.isDisposed) return CargoBuildResult(false)

        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            FileDocumentManager.getInstance().saveAllDocuments()
        } else {
            app.invokeAndWait({
                if (!project.isDisposed) {
                    FileDocumentManager.getInstance().saveAllDocuments()
                }
            }, ModalityState.any())
        }

        val buildProgress = BuildViewManager.createBuildProgress(project)
        val buildId = buildProgress.id
        val startTime = System.currentTimeMillis()
        val workDirPath = request.workingDirectory.trim().ifBlank { project.basePath.orEmpty() }
        val workDir = File(workDirPath.ifBlank { "." })

        if (workDirPath.isBlank() || !File(workDir, "Cargo.toml").isFile) {
            val errDescriptor = DefaultBuildDescriptor(buildId, request.title, workDir.absolutePath, startTime).apply {
                isActivateToolWindowWhenAdded = true
                isActivateToolWindowWhenFailed = true
                if (request.executionEnvironment != null) {
                    withExecutionEnvironment(request.executionEnvironment)
                }
            }
            val running = buildProgress.start(BuildProgressDescriptorImpl("检查 Cargo 工程目录...", errDescriptor))
            running.output(
                "错误: 未在工程目录 '${workDir.absolutePath}' 下找到 Cargo.toml。\n" +
                    "请检查运行配置中的「工程目录」设置；若仅需直接烧录预编译 ELF 文件，可在「执行前(B)」中移除 Cargo Build (ChipProbe) 任务。\n",
                ProcessOutputType.STDERR
            )
            running.fail(System.currentTimeMillis(), "未找到 Cargo.toml")
            return CargoBuildResult(false)
        }

        val cancelled = AtomicBoolean(false)
        var activeHandler: OSProcessHandler? = null

        val stopAction: AnAction = object : DumbAwareAction(
            "停止 Cargo 编译",
            "终止当前正在运行的 cargo build 进程",
            AllIcons.Actions.Suspend
        ) {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

            override fun update(e: AnActionEvent) {
                val h = activeHandler
                e.presentation.isEnabled = h != null && !h.isProcessTerminated && !h.isProcessTerminating
            }

            override fun actionPerformed(e: AnActionEvent) {
                cancelled.set(true)
                activeHandler?.destroyProcess()
            }
        }

        val descriptor = DefaultBuildDescriptor(buildId, request.title, workDir.absolutePath, startTime).apply {
            isActivateToolWindowWhenAdded = true
            isActivateToolWindowWhenFailed = true
            withAction(stopAction)
            if (request.executionEnvironment != null) {
                withExecutionEnvironment(request.executionEnvironment)
            }
        }

        val running = buildProgress.start(BuildProgressDescriptorImpl("正在编译固件...", descriptor))

        return try {
            val cargoExe = ProbeRsCliService.resolveExecutable(
                "cargo",
                request.effectiveEnv,
                request.passParentEnvs,
                workDir
            )
            if (File(cargoExe).parent == null && !File(cargoExe).isAbsolute) {
                throw IllegalStateException("未在当前环境变量 PATH 或 ~/.cargo/bin 中找到 'cargo' 可执行文件")
            }

            val args = buildCargoCommandArgs(
                workDir = workDir,
                cargoExecutable = cargoExe,
                cargoBinaryName = request.cargoBinaryName,
                cargoTargetTriple = request.cargoTargetTriple,
                cargoReleaseBuild = request.cargoReleaseBuild,
                cargoExtraArgs = request.cargoExtraArgs,
                useJsonMessageFormat = true
            )

            val cmd = GeneralCommandLine(args)
                .withWorkDirectory(workDir)
                .withCharset(StandardCharsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            cmd.environment.putAll(request.effectiveEnv)
            cmd.withEnvironment("CARGO_TERM_COLOR", "always")
            cmd.withEnvironment("CLICOLOR_FORCE", "1")

            val displayArgs = args.filterNot { it == "--message-format=json-diagnostic-rendered-ansi" }
            running.output("> ${displayArgs.joinToString(" ")}\n", ProcessOutputType.SYSTEM)

            val handler = OSProcessHandler(cmd).apply {
                setShouldDestroyProcessRecursively(true)
            }
            activeHandler = handler

            val stdoutDecoder = AnsiEscapeDecoder()
            val stderrDecoder = AnsiEscapeDecoder()
            val stdoutLineBuf = StringBuilder()
            val builtExecutable = AtomicReference<String?>(null)

            fun emitAnsiToBuildView(ansiText: String, baseStreamKey: Key<*>) {
                val decoder = if (baseStreamKey === ProcessOutputTypes.STDERR) stderrDecoder else stdoutDecoder
                synchronized(decoder) {
                    decoder.escapeText(ansiText, baseStreamKey) { chunk, attrs ->
                        val pType = (attrs as? ProcessOutputType)
                            ?: if (baseStreamKey === ProcessOutputTypes.STDERR) ProcessOutputType.STDERR else ProcessOutputType.STDOUT
                        running.output(chunk, pType)
                    }
                }
            }

            fun handleStdoutLine(rawLine: String) {
                val parsed = parseCargoJsonLine(rawLine)
                if (parsed == null) {
                    if (rawLine.isNotEmpty()) {
                        emitAnsiToBuildView("$rawLine\n", ProcessOutputTypes.STDOUT)
                    }
                    return
                }
                if (!parsed.artifactExecutable.isNullOrBlank() && parsed.isBinArtifact) {
                    if (request.cargoBinaryName.isBlank() || parsed.artifactTargetName == request.cargoBinaryName) {
                        builtExecutable.set(parsed.artifactExecutable)
                    } else if (builtExecutable.get() == null) {
                        builtExecutable.set(parsed.artifactExecutable)
                    }
                }
                if (!parsed.renderedMessage.isNullOrEmpty()) {
                    val text = if (parsed.renderedMessage.endsWith('\n')) parsed.renderedMessage else "${parsed.renderedMessage}\n"
                    emitAnsiToBuildView(text, ProcessOutputTypes.STDOUT)
                }
                val kind = parsed.severityKind
                val headline = parsed.headline
                val spanFile = parsed.spanFile
                if (kind != null && headline != null && !spanFile.isNullOrBlank()) {
                    val resolvedFile = resolveDiagnosticFile(workDir, spanFile)
                    running.fileMessage(
                        headline,
                        parsed.renderedMessage ?: headline,
                        kind,
                        FilePosition(resolvedFile.toPath(), parsed.spanLineZeroBased, parsed.spanColZeroBased)
                    )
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
                            emitAnsiToBuildView(event.text, ProcessOutputTypes.STDERR)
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

            val exitCode = handler.exitCode ?: -1
            if (cancelled.get()) {
                running.cancel(System.currentTimeMillis(), "编译已取消")
                CargoBuildResult(false)
            } else if (exitCode == 0) {
                running.finish(System.currentTimeMillis(), "编译成功", SuccessResultImpl())
                CargoBuildResult(true, builtExecutable.get())
            } else {
                running.finish(System.currentTimeMillis(), "cargo build 失败 (exit=$exitCode)", FailureResultImpl())
                CargoBuildResult(false)
            }
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            running.output("\n启动 cargo build 失败: $msg\n", ProcessOutputType.STDERR)
            running.finish(System.currentTimeMillis(), "启动编译失败", FailureResultImpl(t))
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
