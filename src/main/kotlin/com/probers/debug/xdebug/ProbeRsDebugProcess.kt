package com.probers.debug.xdebug

import com.probers.debug.i18n.ChipProbeBundle.message
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.reflashesOnStart
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.RunnerLayoutUi
import com.intellij.icons.AllIcons
import com.intellij.ui.content.Content
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Key
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.ui.XDebugTabLayouter
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.project.Project
import com.probers.debug.dap.DapBreakpointResult
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.console.ConsoleStreamDecoder
import com.probers.debug.console.TerminalTextFilter
import com.probers.debug.project.CargoEmbeddedDetector
import com.probers.debug.run.CargoBuildSelection
import com.intellij.util.execution.ParametersListUtil
import com.probers.debug.dap.DapDataBreakpoint
import com.probers.debug.dap.DapFunctionBreakpoint
import com.probers.debug.dap.DapRttChannelConfigEvent
import com.probers.debug.dap.DapRttDataEvent
import com.probers.debug.dap.DapSourceBreakpoint
import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import com.probers.debug.dap.DapVariable
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.dap.ProbeRsDapListener
import com.probers.debug.icons.ProbeIcons
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.ui.MemoryAndDiagPanel
import com.probers.debug.ui.PeripheralRegistersPanel
import com.probers.debug.ui.RttConsolePanel
import com.probers.debug.ui.extractPcFromCoreRegisters
import java.io.OutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ProbeRsDebugProcess(
    session: XDebugSession,
    val settings: ProbeRsLaunchSettings,
    val dapClient: ProbeRsDapClient
) : XDebugProcess(session), ProbeRsDapListener {

    private val processHandler = ProbeRsSyntheticProcessHandler { stopSession() }
    private val outputLock = Any()
    private var console: ConsoleView? = null
    private val pendingOutput = ArrayDeque<Pair<String, Key<*>>>()
    private var pendingOutputSize = 0
    private val stdout = ConsoleStreamDecoder(classify = true)
    private val stderr = ConsoleStreamDecoder(classify = true)
    private val adapterStderr = ConsoleStreamDecoder(classify = true)
    private val initialized = AtomicBoolean(false)
    private val stoppedFlag = AtomicBoolean(false)
    private val activeThreadId = AtomicInteger(0)
    private val workspace = settings.workingDirectory.ifBlank { session.project.basePath.orEmpty() }
    private val resolver = RustSourceResolver(session.project.basePath.orEmpty(), workspace, packageDirectories = {
        val workDir = File(workspace).absoluteFile
        val selection = CargoBuildSelection(workDir, ParametersListUtil.parse(settings.cargoExtraArgs))
        val pkg = selection.selectedPackageDir(settings.cargoBinaryName)?.toFile()
        // Cargo DWARF can name paths relative to the member even when launched from the workspace.
        listOfNotNull(pkg) + CargoEmbeddedDetector.packageDirectories(selection.manifestDir).map { it.toFile() }
    }, rustSourceRoot = {
        val rustc = ProbeRsCliService.runCommand(listOf("rustc", "--print", "sysroot"), File(workspace),
            settings.envVars, timeoutSeconds = 4, passParentEnvs = settings.passParentEnvs)
        rustc.stdout.trim().takeIf { rustc.isSuccess && it.isNotBlank() }
            ?.let { File(it, "lib/rustlib/src/rust/library") }?.takeIf(File::isDirectory)
    })
    private val lastStoppedTrace = AtomicReference<ProbeRsSuspendContext?>()
    private val selectedBeforeResume = ResumeFrameSelection(session)
    private val targetRevision = AtomicLong()
    private val verifiedBreakpointIds = ConcurrentHashMap<String, Set<Int>>()
    private val verifiedLines = ConcurrentHashMap<String, Set<Int>>()
    private val verifiedAddresses = ConcurrentHashMap<String, List<Long?>>()
    private val physicalStepOut = PhysicalStepOut(dapClient, workspace, settings.cargoTargetTriple,
        hasBreakpointAt = { address -> verifiedAddresses.values.any { address in it } },
        mayBeUserStop = ::hasUserBreakpoint,
        restoreUnknownSourceBreakpoints = {
            verifiedAddresses.filterValues { null in it }.keys.forEach { syncFileBreakpoints(it) }
        },
        onFailure = ::handlePhysicalStepOutFailure,
        resolver = resolver)
    private val sourceStepping = SourceStepping({ step, tid ->
        when (step) {
            SourceStep.OVER -> dapClient.next(tid)
            SourceStep.INTO, SourceStep.FORCE_INTO -> dapClient.stepIn(tid, instructionGranularity = false)
            SourceStep.INSTRUCTION -> dapClient.stepIn(tid, instructionGranularity = true)
            SourceStep.OUT -> dapClient.stepOut(tid)
        }
    }, { tid, error ->
        if (!stoppedFlag.get()) {
            physicalStepOut.cancel()
            val diagnostic = message("tier3.step.failed", error.message.orEmpty())
            session.consoleView?.print(diagnostic + "\n", ConsoleViewContentType.ERROR_OUTPUT)
                ?: printConsole(diagnostic + "\n", ProcessOutputTypes.STDERR)
            if (error is java.util.concurrent.TimeoutException) stopSession()
            else onStopped(DapStoppedEvent("pause", threadId = tid))
        }
    }, onEscapePhysicalCallee = { tid, frames ->
        physicalStepOut.startCalleeEscape(tid, frames)
    }, onEscapeInlineCallee = { tid, frames, _, onFallback ->
        tryStartInlineEscape(tid, frames, onFallback)
    }, onFilterLimitReached = { step, count ->
        if ((step == SourceStep.OVER || step == SourceStep.INTO) && !stoppedFlag.get()) {
            val hint = message("tier3.step.limit", count)
            session.consoleView?.print(hint + "\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                ?: printConsole(hint + "\n", ProcessOutputTypes.SYSTEM)
        }
    }, onStalled = { _, frame ->
        if (!stoppedFlag.get()) {
            val rawName = frame?.name.orEmpty()
            val pc = frame?.instructionPointerReference ?: "?"
            val isNoreturnEntry = rawName.contains("__cortex_m_rt_main") ||
                rawName.contains("Executor::run") ||
                rawName == "main"
            val hint = if (isNoreturnEntry) {
                message("tier3.step.stalled.entry", RustStackPolicy.frameLabel(rawName), pc)
            } else {
                message("tier3.step.stalled", pc)
            }
            session.consoleView?.print(hint + "\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                ?: printConsole(hint + "\n", ProcessOutputTypes.SYSTEM)
        }
    }, onContinueAfterCalleeEscape = { _, frame, decide ->
        val pcRef = frame.instructionPointerReference?.takeIf { it.isNotBlank() }
        val pc = StepOutPlan.codeAddress(pcRef)
        if (!dapClient.capabilities.supportsDisassembleRequest || pcRef == null || pc == null) {
            decide(SourceStep.OVER)
        } else {
            dapClient.disassemble(pcRef, instructionCount = 24, instructionOffset = 0)
                .whenComplete { instructions, err ->
                    val hasCall = err == null && instructions != null &&
                        SourceStepping.hasRemainingCallOnSameLine(
                            instructions = instructions,
                            currentPc = pc,
                            originPath = frame.source?.path,
                            originLine = frame.line
                        )
                    decide(if (hasCall) SourceStep.INTO else SourceStep.OVER)
                }
        }
        true
    })
    @Volatile
    private var reportedExitCode: Int = 0
    private val startupConfigured = java.util.concurrent.CompletableFuture<Unit>()

    // Track active breakpoints across ALL XLineBreakpointTypes so RustRover native red dots work out-of-the-box
    private val lineBreakpointsByFile = ConcurrentHashMap<String, CopyOnWriteArraySet<XLineBreakpoint<*>>>()
    private val functionBreakpoints = CopyOnWriteArraySet<XBreakpoint<ProbeRsFunctionBreakpointProperties>>()
    private val watchpoints = CopyOnWriteArraySet<XBreakpoint<ProbeRsWatchpointProperties>>()
    @Volatile
    private var temporaryRunToCursorLocation: Pair<String, Int>? = null

    // Embedded visualization panels bound to this debug session
    val rttConsolePanel = RttConsolePanel(session.project, dapClient, settings.workingDirectory)
    val peripheralRegistersPanel = PeripheralRegistersPanel(session.project, dapClient, settings.svdFilePath, settings.chip)
    val memoryAndDiagPanel = MemoryAndDiagPanel(session.project, dapClient, onStepInstruction = { startStepInstruction() })
    @Volatile private var runnerLayoutUi: RunnerLayoutUi? = null
    @Volatile private var memoryDiagContent: Content? = null
    private val pendingFocusDisassembly = AtomicBoolean(false)
    private val resetVectorHintShown = AtomicBoolean(false)

    private val allBreakpointHandlers: Array<XBreakpointHandler<*>> by lazy {
        val handlers = mutableListOf<XBreakpointHandler<*>>()
        // Filter strictly to actual XLineBreakpointType instances (the underlying EP holds all XBreakpointType subclasses!)
        for (lineType in XBreakpointType.EXTENSION_POINT_NAME.extensionList.filterIsInstance<XLineBreakpointType<*>>()) {
            handlers.add(UniversalLineBreakpointHandler(lineType.javaClass))
        }
        handlers.add(FunctionBreakpointHandler())
        handlers.add(WatchpointHandler())
        handlers.toTypedArray()
    }

    init {
        dapClient.addListener(this)
    }

    override fun isLibraryFrameFilterSupported() = true

    override fun sessionInitialized() {
        session.addSessionListener(selectedBeforeResume)
        // Enable native Pause button in RustRover 2026.x Split Debugger toolbar while MCU is running
        session.setPauseActionSupported(true)
        // Invoked by IntelliJ AFTER all initial IDE breakpoints have been registered to breakpointHandlers!
        startDapSession()
    }

    override fun createConsole(): ExecutionConsole {
        val banner = when {
            settings.reflashesOnStart -> "tier2.banner.flash"
            settings.mode == DebugSessionMode.ATTACH -> "tier2.banner.attach"
            else -> "tier2.banner.debug"
        }
        // Split Debugger can create the Console after session initialization has started.
        return super.createConsole().also { executionConsole ->
            if (executionConsole is ConsoleView) synchronized(outputLock) {
                executionConsole.print(message(banner) + "\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                console = executionConsole
                for ((text, key) in pendingOutput) {
                    executionConsole.print(text, ConsoleViewContentType.getConsoleViewType(key))
                }
                pendingOutput.clear()
                pendingOutputSize = 0
            }
        }
    }

    fun startDapSession() {
        startupConfigured.orTimeout(85, java.util.concurrent.TimeUnit.SECONDS).whenComplete { _, error ->
            if (error != null && !stoppedFlag.get()) {
                printConsole(message("debug.config.failed", error.message ?: message("tier1.dap.timeout", "configurationDone", 85)),
                    ProcessOutputTypes.STDERR)
                stopSession()
            }
        }
        printConsole(
            message("debug.session", settings.chip, settings.wireProtocol.displayName, settings.speedKhz, settings.programBinary),
            ProcessOutputTypes.SYSTEM
        )
        dapClient.initialize()
            .thenCompose { caps ->
                printConsole(
                    message("debug.capabilities", caps.supportsReadMemoryRequest, caps.supportsDisassembleRequest, caps.supportsSetVariable),
                    ProcessOutputTypes.SYSTEM
                )
                dapClient.launchOrAttach(settings)
            }
            .exceptionally { err ->
                val causeMsg = err.cause?.message ?: err.message ?: message("debug.start.failed")
                printConsole(message("debug.launch.error", causeMsg), ProcessOutputTypes.STDERR)
                stopSession()
                null
            }
    }

    override fun doGetProcessHandler(): ProcessHandler = processHandler

    override fun getEditorsProvider(): XDebuggerEditorsProvider = ProbeRsEditorsProvider

    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = allBreakpointHandlers

    override fun registerAdditionalActions(
        leftToolbar: DefaultActionGroup,
        topToolbar: DefaultActionGroup,
        settings: DefaultActionGroup
    ) {
        topToolbar.addSeparator()
        topToolbar.add(object : DumbAwareAction(
            message("debug.reset"),
            message("debug.reset.tip"),
            ProbeIcons.HardwareReset
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                sourceStepping.cancel()
                physicalStepOut.cancel()
                dapClient.restart().exceptionally { err ->
                    printConsole(message("debug.reset.error", err.cause?.message ?: err.message), ProcessOutputTypes.STDERR)
                    if ((err.cause ?: err) is java.util.concurrent.TimeoutException) stopSession()
                    null
                }
            }
        })
        topToolbar.add(object : DumbAwareAction(
            message("debug.instruction"),
            message("debug.instruction.tip"),
            AllIcons.Actions.TraceInto
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                startStepInstruction()
            }
        })
    }

    override fun createTabLayouter(): XDebugTabLayouter = object : XDebugTabLayouter() {
        override fun registerAdditionalContent(ui: RunnerLayoutUi) {
            val rttContent = ui.createContent(
                "probe-rs.rtt",
                rttConsolePanel,
                "RTT / defmt",
                ProbeIcons.RttTerminal,
                null
            ).apply { isCloseable = false }
            ui.addContent(rttContent)

            val regContent = ui.createContent(
                "probe-rs.registers",
                peripheralRegistersPanel,
                message("debug.peripherals"),
                ProbeIcons.RegisterBitfield,
                null
            ).apply { isCloseable = false }
            ui.addContent(regContent)

            val memContent = ui.createContent(
                "probe-rs.memory-diag",
                memoryAndDiagPanel,
                message("debug.diagnostics"),
                ProbeIcons.MemoryMatrix,
                null
            ).apply { isCloseable = false }
            ui.addContent(memContent)
            runnerLayoutUi = ui
            memoryDiagContent = memContent
            if (pendingFocusDisassembly.compareAndSet(true, false)) {
                memoryAndDiagPanel.selectDisassemblyTab()
                ui.selectAndFocus(memContent, false, false)
            }
        }
    }

    override fun startPausing() {
        sourceStepping.cancel()
        physicalStepOut.cancel()
        dapClient.pause(activeThreadId.get()).exceptionally { err ->
            printConsole(message("debug.pause.error", err.cause?.message ?: err.message), ProcessOutputTypes.STDERR)
            if ((err.cause ?: err) is java.util.concurrent.TimeoutException) stopSession()
            null
        }
    }

    override fun resume(context: XSuspendContext?) {
        sourceStepping.cancel()
        physicalStepOut.cancel()
        dapClient.continueExecution(activeThreadId.get()).exceptionally { err ->
            printConsole(message("debug.continue.error", err.cause?.message ?: err.message), ProcessOutputTypes.STDERR)
            null
        }
    }

    private fun handlePhysicalStepOutFailure(tid: Int, error: Throwable) {
        if (!stoppedFlag.get()) {
            sourceStepping.cancel()
            printConsole(message("debug.stepout.failed", error.cause?.message ?: error.message), ProcessOutputTypes.STDERR)
            onStopped(DapStoppedEvent("pause", description = message("debug.stepout.request"), threadId = tid))
        }
    }

    private fun captureStepOrigin(
        context: XSuspendContext?,
        preselected: ProbeRsStackFrame? = null
    ): StepOrigin {
        val suspendCtx = (context as? ProbeRsSuspendContext) ?: lastStoppedTrace.get()
        val visible = preselected ?: selectedBeforeResume.consume(suspendCtx)
        val frames = suspendCtx?.preloadedTopTrace?.stackFrames.orEmpty()
        val selectedIndex = frames.indexOfFirst { it.id == visible?.dapFrame?.id }.coerceAtLeast(0)
        val physical = frames.drop(selectedIndex).filterNot(RustStackPolicy::isInline)
        val visibleDap = visible?.dapFrame ?: frames.firstOrNull()
        val isUser = visibleDap?.let { resolver.source(it)?.user } == true
        return StepOrigin(
            visibleFrame = visibleDap,
            isUser = isUser,
            physicalFrameName = physical.firstOrNull()?.name,
            physicalDepth = physical.size
        )
    }

    private fun tryVirtualInlineStepInto(
        suspendCtx: ProbeRsSuspendContext?,
        selected: ProbeRsStackFrame?,
        skipLibraries: Boolean
    ): Boolean {
        val trace = suspendCtx?.preloadedTopTrace ?: return false
        val selectedId = selected?.dapFrame?.id ?: return false
        val sources = trace.stackFrames.map(resolver::source)
        val targetIdx = SourceStepping.virtualInlineStepIntoIndex(
            trace.stackFrames, sources, selectedId, skipLibraries
        ) ?: return false
        val revision = targetRevision.incrementAndGet()
        val tid = suspendCtx.activeThreadId
        val nextCtx = ProbeRsSuspendContext(
            dapClient = dapClient,
            rawThreads = suspendCtx.rawThreads,
            activeThreadId = tid,
            preloadedTopTrace = trace,
            resolver = resolver,
            preferUserOverInlineExternal = false,
            forcedPromotedIndex = targetIdx
        )
        val targetFrame = trace.stackFrames[targetIdx]
        val event = DapStoppedEvent("step", threadId = tid)
        val summary = stopSummary(event, listOf(targetFrame) + trace.stackFrames.drop(targetIdx + 1),
            listOf(sources[targetIdx]) + sources.drop(targetIdx + 1), resolver)
        publishStop(nextCtx, event, summary, revision)
        return true
    }

    private fun tryStartInlineEscape(
        tid: Int,
        frames: List<DapStackFrame>,
        onFallback: () -> Unit
    ): Boolean {
        if (!dapClient.capabilities.supportsInstructionBreakpoints) return false
        val elfPath = settings.programBinary.takeIf { it.isNotBlank() } ?: return false
        val top = frames.firstOrNull() ?: return false
        if (!RustStackPolicy.isInline(top)) return false
        val sources = frames.map(resolver::source)
        if (sources.firstOrNull()?.user == true) return false
        val visibleIdx = RustStackPolicy.preferredFrame(frames, sources, preferUserOverInlineExternal = true)
        if (visibleIdx <= 0) return false
        val visible = frames.getOrNull(visibleIdx) ?: return false
        if (sources.getOrNull(visibleIdx)?.user != true || visible.line < 1) return false

        val physicalIdx = (visibleIdx until frames.size).firstOrNull { !RustStackPolicy.isInline(frames[it]) }
            ?: return false
        val inlineDepthOfVisible = (visibleIdx until physicalIdx).count { RustStackPolicy.isInline(frames[it]) }
        val targetInlineDepth = inlineDepthOfVisible + 1

        val triple = settings.cargoTargetTriple
        val allowThumbCaller = triple.isBlank() || triple.startsWith("thumb", ignoreCase = true) ||
            triple.startsWith("arm", ignoreCase = true)
        val physicalCaller = if (allowThumbCaller) {
            frames.drop(physicalIdx + 1).firstOrNull { !RustStackPolicy.isInline(it) }
        } else {
            null
        }
        val callerReturnCandidate = physicalCaller?.instructionPointerReference
            ?.let(StepOutPlan::codeAddress)
            ?.takeIf { it in 2L..0xffff_fffcL && it % 2L == 0L }
            ?.let { it + 2L }

        val pc = StepOutPlan.codeAddress(top.instructionPointerReference) ?: return false
        val plan = DwarfInlineExitLocator.findExitPlan(
            elfFile = File(elfPath),
            pc = pc,
            callLine = visible.line,
            targetInlineDepth = targetInlineDepth,
            callerReturnCandidate = callerReturnCandidate
        ) ?: return false
        physicalStepOut.startInlineExit(tid, plan.targets, onFallback)
        return true
    }

    override fun startStepOver(context: XSuspendContext?) {
        physicalStepOut.cancel()
        val suspendCtx = (context as? ProbeRsSuspendContext) ?: lastStoppedTrace.get()
        val frames = suspendCtx?.preloadedTopTrace?.stackFrames.orEmpty()
        val origin = captureStepOrigin(suspendCtx)
        sourceStepping.start(
            SourceStep.OVER,
            activeThreadId.get(),
            ChipProbeSteppingSettings.get().skipLibraryFrames,
            origin,
            frames
        )
    }

    override fun startStepInto(context: XSuspendContext?) {
        physicalStepOut.cancel()
        val suspendCtx = (context as? ProbeRsSuspendContext) ?: lastStoppedTrace.get()
        val frames = suspendCtx?.preloadedTopTrace?.stackFrames.orEmpty()
        val selected = selectedBeforeResume.consume(suspendCtx)
        val skipLibraries = ChipProbeSteppingSettings.get().skipLibraryFrames
        if (tryVirtualInlineStepInto(suspendCtx, selected, skipLibraries)) return
        val origin = captureStepOrigin(suspendCtx, selected)
        sourceStepping.start(
            SourceStep.INTO,
            activeThreadId.get(),
            skipLibraries,
            origin,
            frames
        )
    }

    override fun startForceStepInto(context: XSuspendContext?) {
        physicalStepOut.cancel()
        val suspendCtx = (context as? ProbeRsSuspendContext) ?: lastStoppedTrace.get()
        val frames = suspendCtx?.preloadedTopTrace?.stackFrames.orEmpty()
        val selected = selectedBeforeResume.consume(suspendCtx)
        if (tryVirtualInlineStepInto(suspendCtx, selected, skipLibraries = false)) return
        sourceStepping.start(SourceStep.FORCE_INTO, activeThreadId.get(), false, captureStepOrigin(suspendCtx, selected), frames)
    }

    private fun startStepInstruction() {
        physicalStepOut.cancel()
        sourceStepping.start(SourceStep.INSTRUCTION, activeThreadId.get(), false)
    }

    override fun startStepOut(context: XSuspendContext?) {
        sourceStepping.cancel()
        val tid = activeThreadId.get()
        val ctx = (context as? ProbeRsSuspendContext) ?: lastStoppedTrace.get()
        val selected = selectedBeforeResume.consume(ctx)
        physicalStepOut.start(tid, ctx?.preloadedTopTrace?.stackFrames.orEmpty(), selected?.dapFrame)
    }

    override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
        sourceStepping.cancel()
        physicalStepOut.cancel()
        val canonicalPath = ProbeRsDapClient.normalizeSourcePathForDap(position.file.path)
        val oneBasedLine = position.line + 1
        temporaryRunToCursorLocation = canonicalPath to oneBasedLine
        syncFileBreakpoints(canonicalPath).whenComplete { results, err ->
            val tempVerified = err == null && results != null && results.any { it.verified && it.line == oneBasedLine }
            if (tempVerified || (err == null && results?.lastOrNull()?.verified == true)) {
                dapClient.continueExecution(activeThreadId.get()).exceptionally { contErr ->
                    temporaryRunToCursorLocation = null
                    syncFileBreakpoints(canonicalPath)
                    printConsole(message("debug.continue.error", contErr.cause?.message ?: contErr.message), ProcessOutputTypes.STDERR)
                    null
                }
            } else {
                temporaryRunToCursorLocation = null
                syncFileBreakpoints(canonicalPath)
                printConsole(message("debug.cursor.failed", canonicalPath, oneBasedLine), ProcessOutputTypes.STDERR)
            }
        }
    }

    override fun stop() {
        stopSession()
    }

    private fun stopSession() {
        if (stoppedFlag.compareAndSet(false, true)) {
            sourceStepping.cancel()
            startupConfigured.cancel(false)
            physicalStepOut.cancel()
            selectedBeforeResume.clear()
            lastStoppedTrace.set(null)
            targetRevision.incrementAndGet()
            dapClient.removeListener(this)
            memoryAndDiagPanel.dispose()
            Thread({
                try {
                    dapClient.close()
                } finally {
                    stdout.finish(::printDecoded)
                    stderr.finish(::printDecoded)
                    adapterStderr.finish(::printDecoded)
                    processHandler.notifyTerminatedCleanly(reportedExitCode)
                }
            }, "probe-rs-dap-stop").apply { isDaemon = true; start() }
        }
    }

    // --- DAP Event Callbacks ---

    override fun onInitialized() {
        if (stoppedFlag.get() || !initialized.compareAndSet(false, true)) return
        val syncFutures = mutableListOf<java.util.concurrent.CompletableFuture<*>>()
        for (path in lineBreakpointsByFile.keys) {
            syncFutures.add(syncFileBreakpoints(path))
        }
        if (functionBreakpoints.isNotEmpty()) {
            syncFutures.add(syncFunctionBreakpoints())
        }
        if (watchpoints.isNotEmpty()) {
            syncFutures.add(syncWatchpoints())
        }
        java.util.concurrent.CompletableFuture.allOf(*syncFutures.toTypedArray())
            .whenComplete { _, _ ->
                if (stoppedFlag.get()) return@whenComplete
                dapClient.configurationDone().whenComplete { _, err ->
                    if (err == null) startupConfigured.complete(Unit)
                    else startupConfigured.completeExceptionally(err.cause ?: err)
                }
            }
    }

    override fun onStopped(event: DapStoppedEvent) {
        if (sourceStepping.duplicateStop(event) { pc ->
                watchpoints.isNotEmpty() || functionBreakpoints.isNotEmpty() ||
                    verifiedAddresses.values.any { pc in it || null in it }
            }) return
        selectedBeforeResume.clear()
        val revision = targetRevision.incrementAndGet()
        val tid = event.threadId ?: 0
        activeThreadId.set(tid)

        // Clear any one-shot run-to-cursor breakpoint upon stopping
        val tempLoc = temporaryRunToCursorLocation
        if (tempLoc != null) {
            temporaryRunToCursorLocation = null
            syncFileBreakpoints(tempLoc.first)
        }

        dapClient.threads().thenCompose { threads ->
            dapClient.stackTracePage(tid, 0, 50).thenApply { trace -> threads to trace }
        }.whenCompleteAsync { pair, err ->
            if (revision != targetRevision.get() || stoppedFlag.get()) return@whenCompleteAsync
            if (err != null || pair == null) {
                sourceStepping.cancel()
                physicalStepOut.cancel()
                val fallbackCtx = ProbeRsSuspendContext(dapClient, emptyList(), tid, null, resolver, false)
                publishStop(fallbackCtx, event, stopSummary(event, emptyList(), emptyList(), resolver), revision)
                return@whenCompleteAsync
            }
            val (threads, trace) = pair
            val actualTop = trace.stackFrames.firstOrNull()
            val stepOutOutcome = physicalStepOut.handleStop(event, trace.stackFrames)
            if (stepOutOutcome == PhysicalStepOut.StopOutcome.CONTINUED_INTERNALLY) return@whenCompleteAsync
            val returnedFromCallee = stepOutOutcome == PhysicalStepOut.StopOutcome.RETURNED_TO_CALLER
            val sources = trace.stackFrames.map(resolver::source)
            if (sourceStepping.stopped(
                    event,
                    trace.stackFrames,
                    sources,
                    actualTop?.let(::hasUserBreakpoint) == true,
                    fromCalleeEscape = returnedFromCallee
                )) return@whenCompleteAsync
            val completed = sourceStepping.consumeLastCompleted()
            val completedStep = completed?.step
            val inlineChainEnd = trace.stackFrames.indexOfFirst { !RustStackPolicy.isInline(it) }
                .let { if (it < 0) trace.stackFrames.lastIndex else it }
            val externalBreakpoint = (event.reason.equals("breakpoint", true) || event.hitBreakpointIds.isNotEmpty()) &&
                (0..inlineChainEnd).any { index ->
                    val source = sources[index]
                    if (source == null || source.user) return@any false
                    val path = ProbeRsDapClient.normalizeSourcePathForDap(source.file.path)
                    if (event.hitBreakpointIds.isNotEmpty()) {
                        event.hitBreakpointIds.any { it in verifiedBreakpointIds[path].orEmpty() }
                    } else {
                        val frame = trace.stackFrames[index]
                        val pc = StepOutPlan.codeAddress(actualTop?.instructionPointerReference)
                        frame.line in verifiedLines[path].orEmpty() || (pc != null && pc in verifiedAddresses[path].orEmpty())
                    }
                }
            val skipLibraries = ChipProbeSteppingSettings.get().skipLibraryFrames
            val forcedPromotedIndex = SourceStepping.physicalEntryFrameIndex(
                completed, trace.stackFrames, sources, skipLibraries = skipLibraries
            )
            val preferUserOverInlineExternal = SourceStepping.preferUserAtStop(
                skipLibraries = skipLibraries,
                completed = completedStep,
                event = event,
                top = actualTop,
                externalBreakpoint = externalBreakpoint,
                completedOriginIsUser = completed?.origin?.isUser ?: true
            )
            val ctx = ProbeRsSuspendContext(
                dapClient = dapClient,
                rawThreads = threads,
                activeThreadId = tid,
                preloadedTopTrace = trace,
                resolver = resolver,
                preferUserOverInlineExternal = preferUserOverInlineExternal,
                forcedPromotedIndex = forcedPromotedIndex
            )
            val hasLocalSource = ctx.activeExecutionStack?.topFrame?.sourcePosition?.file?.isValid == true
            if (revision != targetRevision.get() || stoppedFlag.get()) return@whenCompleteAsync
            publishStop(
                ctx,
                event,
                stopSummary(event, trace.stackFrames, sources, resolver),
                revision
            )
            if (RustStackPolicy.isAtExecutorWait(trace.stackFrames)) {
                val message = message("debug.await")
                session.consoleView?.print(message, ConsoleViewContentType.SYSTEM_OUTPUT)
                    ?: printConsole(message, ProcessOutputTypes.SYSTEM)
            }
            refreshEmbeddedPanelsOnHalt(actualTop, hasLocalSource)
        }
    }

    private fun publishStop(
        ctx: ProbeRsSuspendContext,
        event: DapStoppedEvent,
        summary: String,
        revision: Long
    ) {
        val position = ctx.activeExecutionStack?.topFrame?.sourcePosition
        val hasLocalSource = position != null && position.file.isValid
        ApplicationManager.getApplication().invokeLater {
            val project = session.project
            if (project.isDisposed || revision != targetRevision.get() || stoppedFlag.get()) return@invokeLater
            lastStoppedTrace.set(ctx)
            session.positionReached(ctx)
            session.consoleView?.print(summary + "\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                ?: printConsole(summary + "\n", ProcessOutputTypes.SYSTEM)
            if (!hasLocalSource) {
                focusDisassemblyView()
                if (settings.mode == DebugSessionMode.LAUNCH && settings.haltAfterReset &&
                    resetVectorHintShown.compareAndSet(false, true)
                ) {
                    val hint = message("debug.halt.reset.vector")
                    session.consoleView?.print(hint, ConsoleViewContentType.SYSTEM_OUTPUT)
                        ?: printConsole(hint, ProcessOutputTypes.SYSTEM)
                }
            }
        }
    }

    private fun focusDisassemblyView() {
        memoryAndDiagPanel.selectDisassemblyTab()
        val ui = runnerLayoutUi
        val content = memoryDiagContent
        if (ui != null && content != null) {
            ui.selectAndFocus(content, false, false)
        } else {
            pendingFocusDisassembly.set(true)
        }
    }

    private fun hasUserBreakpoint(frame: DapStackFrame): Boolean {
        if (watchpoints.isNotEmpty() || functionBreakpoints.isNotEmpty()) return true
        val pc = StepOutPlan.codeAddress(frame.instructionPointerReference)
        if (pc != null && verifiedAddresses.values.any { pc in it }) return true
        val rawPath = resolver.source(frame)?.file?.path ?: frame.source?.path ?: return false
        val path = ProbeRsDapClient.normalizeSourcePathForDap(rawPath)
        val addresses = verifiedAddresses[path]
        if (pc != null && addresses != null && addresses.none { it == null }) return false
        return frame.line in verifiedLines[path].orEmpty()
    }

    private fun refreshEmbeddedPanelsOnHalt(topFrame: DapStackFrame?, hasLocalSource: Boolean) {
        val showDisassembly = !hasLocalSource
        if (topFrame != null) {
            val directPc = topFrame.instructionPointerReference?.takeIf { it.isNotBlank() }
            if (directPc != null) {
                memoryAndDiagPanel.onTargetHalted(directPc, topFrame.name, showDisassembly = showDisassembly)
            }
            dapClient.scopes(topFrame.id).thenCompose { scopes ->
                val regScope = scopes.firstOrNull {
                    it.presentationHint.equals("registers", ignoreCase = true) ||
                        it.name.contains("Register", ignoreCase = true)
                }
                if (regScope != null) {
                    dapClient.variables(regScope.variablesReference).thenApply { regScope.variablesReference to it }
                } else {
                    java.util.concurrent.CompletableFuture.completedFuture(0 to emptyList<DapVariable>())
                }
            }.whenComplete { pair, _ ->
                if (pair != null) {
                    peripheralRegistersPanel.updateCoreRegisters(pair.first, pair.second)
                    if (directPc == null) {
                        val fallbackPc = extractPcFromCoreRegisters(pair.second)
                        memoryAndDiagPanel.onTargetHalted(fallbackPc, topFrame.name, showDisassembly = showDisassembly)
                    }
                }
            }
        } else if (showDisassembly) {
            memoryAndDiagPanel.onTargetHalted(null, null, showDisassembly = true)
        }
        peripheralRegistersPanel.onTargetHalted()
        peripheralRegistersPanel.refreshExpandedPeripherals()
    }

    override fun onContinued(threadId: Int?, allThreadsContinued: Boolean) {
        targetRevision.incrementAndGet()
        lastStoppedTrace.set(null)
        peripheralRegistersPanel.onTargetRunning()
    }

    override fun onTerminated() {
        printConsole(message("debug.ended"), ProcessOutputTypes.SYSTEM)
        stopSession()
    }

    override fun onExited(exitCode: Int) {
        reportedExitCode = exitCode
        printConsole(message("debug.exited", exitCode), ProcessOutputTypes.SYSTEM)
        stopSession()
    }

    override fun onOutput(category: String, output: String) {
        val decoder = when (category.lowercase(java.util.Locale.ROOT)) {
            "adapter-stderr" -> adapterStderr
            "stderr" -> stderr
            else -> stdout
        }
        decoder.emit(output, ::printDecoded)
        if (output.contains("Failed to open the debug probe", ignoreCase = true) ||
            output.contains("reset not supported by WinUSB", ignoreCase = true)
        ) {
            printConsole(
                message("debug.probe.disconnected"),
                ProcessOutputTypes.SYSTEM
            )
        }
    }

    override fun onRttChannelConfig(event: DapRttChannelConfigEvent) {
        rttConsolePanel.ensureChannelTab(event.channelNumber, event.channelName, event.dataFormat)
    }

    override fun onRttData(event: DapRttDataEvent) {
        rttConsolePanel.appendChannelData(event.channelNumber, event.data)
    }

    override fun onShowMessage(severity: String, message: String) {
        if (sourceStepping.isFiltering() &&
            message.startsWith("Step error @", ignoreCase = true) &&
            message.contains("Unable to determine target address", ignoreCase = true)
        ) {
            return
        }
        val key = if (severity.contains("error", ignoreCase = true)) {
            ProcessOutputTypes.STDERR
        } else {
            ProcessOutputTypes.SYSTEM
        }
        printConsole("[probe-rs] $message\n", key)
    }

    override fun onProgress(title: String?, message: String?, percentage: Int?) {
        val pctStr = percentage?.let { " ($it%)" } ?: ""
        val text = listOfNotNull(title, message).joinToString(": ")
        if (text.isNotBlank()) {
            printConsole("⏳ $text$pctStr\n", ProcessOutputTypes.SYSTEM)
        }
    }

    override fun onTransportClosed(error: Throwable?) {
        if (error != null && !stoppedFlag.get()) {
            printConsole(message("debug.dap.lost", error.message), ProcessOutputTypes.STDERR)
        }
        stopSession()
    }

    private fun printConsole(text: String, outputType: Key<*>) {
        printDecoded(TerminalTextFilter.plainText(text), outputType)
    }

    private fun printDecoded(text: String, type: Key<*>) {
        synchronized(outputLock) {
            val view = console
            if (view != null) {
                view.print(text, ConsoleViewContentType.getConsoleViewType(type))
            } else {
                pendingOutput.addLast(text to type)
                pendingOutputSize += text.length
                while (pendingOutputSize > 65_536) pendingOutputSize -= pendingOutput.removeFirst().first.length
            }
        }
    }

    // --- Breakpoint Synchronization ---

    private fun syncFileBreakpoints(canonicalPath: String): java.util.concurrent.CompletableFuture<List<DapBreakpointResult>> {
        val bpList = lineBreakpointsByFile[canonicalPath]?.toList().orEmpty().sortedBy { it.line }
        val dapBps = bpList.map { bp ->
            DapSourceBreakpoint(
                line = bp.line + 1,
                condition = bp.conditionExpression?.expression,
                logMessage = bp.logExpressionObject?.expression
            )
        }.toMutableList()

        val temp = temporaryRunToCursorLocation
        if (temp != null && temp.first.equals(canonicalPath, ignoreCase = true)) {
            if (dapBps.none { it.line == temp.second }) {
                dapBps.add(DapSourceBreakpoint(line = temp.second))
            }
        }

        return dapClient.setBreakpoints(canonicalPath, dapBps)
            .thenCompose { initialResults ->
                val fileLines = if (bpList.indices.any { initialResults.getOrNull(it)?.verified != true }) {
                    runCatching { java.io.File(canonicalPath).readLines() }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                if (fileLines.isEmpty()) {
                    java.util.concurrent.CompletableFuture.completedFuture(initialResults to emptyMap<Int, Int>())
                } else {
                    snapUnverifiedBreakpointsAsync(canonicalPath, bpList, dapBps, initialResults, fileLines)
                }
            }
            .whenComplete { pair, err ->
                if (pair != null) {
                    val (results, snappedLines) = pair
                    verifiedBreakpointIds[canonicalPath] = results.filter { it.verified }.mapNotNull { it.id }.toSet()
                    verifiedAddresses[canonicalPath] = results.filter { it.verified }.map { StepOutPlan.codeAddress(it.instructionReference) }
                    verifiedLines[canonicalPath] = results.mapIndexedNotNull { index, result ->
                        if (result.verified) result.line ?: snappedLines[index] ?: dapBps.getOrNull(index)?.line else null
                    }.toSet()
                }
                ApplicationManager.getApplication().invokeLater {
                    if (err != null || pair == null) {
                        val reason = err?.cause?.message ?: err?.message ?: message("debug.break.failed")
                        bpList.forEach { session.setBreakpointInvalid(it, reason) }
                        return@invokeLater
                    }
                    val (results, snappedLines) = pair
                    val totalActiveHwBps = lineBreakpointsByFile.values.sumOf { it.size }
                    for (i in bpList.indices) {
                        val xbp = bpList[i]
                        val res = results.getOrNull(i)
                        if (res != null && res.verified) {
                            session.setBreakpointVerified(xbp)
                            val snappedTo = snappedLines[i]
                            if (snappedTo != null && snappedTo != xbp.line + 1) {
                                printConsole(
                                    message("debug.break.moved", xbp.line + 1, snappedTo),
                                    ProcessOutputTypes.SYSTEM
                                )
                            }
                        } else {
                            val msg = res?.message ?: message("debug.break.unavailable", totalActiveHwBps)
                            session.setBreakpointInvalid(xbp, msg)
                            printConsole(message("debug.break.inactive", canonicalPath, xbp.line + 1, msg), ProcessOutputTypes.STDERR)
                        }
                    }
                }
            }
            .thenApply { it.first }
    }

    private fun snapUnverifiedBreakpointsAsync(
        canonicalPath: String,
        bpList: List<XLineBreakpoint<*>>,
        workingBps: MutableList<DapSourceBreakpoint>,
        initialResults: List<DapBreakpointResult>,
        fileLines: List<String>
    ): java.util.concurrent.CompletableFuture<Pair<List<DapBreakpointResult>, Map<Int, Int>>> {
        val snapped = HashMap<Int, Int>()

        fun processIndex(idx: Int, curResults: List<DapBreakpointResult>): java.util.concurrent.CompletableFuture<Pair<List<DapBreakpointResult>, Map<Int, Int>>> {
            if (idx >= bpList.size) {
                return java.util.concurrent.CompletableFuture.completedFuture(curResults to snapped)
            }
            val curRes = curResults.getOrNull(idx)
            val msg = curRes?.message.orEmpty()
            if (curRes?.verified == true || msg.contains("FPB", ignoreCase = true) || msg.contains("limit", ignoreCase = true)) {
                return processIndex(idx + 1, curResults)
            }

            val origLine = bpList[idx].line + 1
            val candidates = mutableListOf<Int>()
            for (cand in (origLine + 1)..minOf(origLine + 4, fileLines.size)) {
                val trimmed = fileLines[cand - 1].trim()
                if (trimmed.startsWith("}")) break
                if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#")) continue
                if (workingBps.none { it.line == cand }) {
                    candidates.add(cand)
                }
            }
            if (candidates.isEmpty()) {
                return processIndex(idx + 1, curResults)
            }

            fun tryCandidate(candIdx: Int, lastResults: List<DapBreakpointResult>): java.util.concurrent.CompletableFuture<Pair<List<DapBreakpointResult>, Map<Int, Int>>> {
                if (candIdx >= candidates.size) {
                    workingBps[idx] = workingBps[idx].copy(line = origLine)
                    return dapClient.setBreakpoints(canonicalPath, workingBps)
                        .thenCompose { restored -> processIndex(idx + 1, restored) }
                }
                val candLine = candidates[candIdx]
                workingBps[idx] = workingBps[idx].copy(line = candLine)
                return dapClient.setBreakpoints(canonicalPath, workingBps)
                    .thenCompose { nextRes ->
                        if (nextRes.getOrNull(idx)?.verified == true) {
                            snapped[idx] = candLine
                            processIndex(idx + 1, nextRes)
                        } else {
                            tryCandidate(candIdx + 1, nextRes)
                        }
                    }
            }

            return tryCandidate(0, curResults)
        }

        return processIndex(0, initialResults)
    }

    private fun syncFunctionBreakpoints(): java.util.concurrent.CompletableFuture<List<DapBreakpointResult>> {
        val list = functionBreakpoints.toList()
        if (!dapClient.capabilities.supportsFunctionBreakpoints) {
            ApplicationManager.getApplication().invokeLater {
                val msg = message("debug.no.functions")
                list.forEach { it.properties?.runtimeStatusNote = message("debug.disabled") }
                if (list.isNotEmpty()) printConsole("⚠ $msg\n", ProcessOutputTypes.STDERR)
            }
            return java.util.concurrent.CompletableFuture.completedFuture(emptyList())
        }
        val dapList = list.mapNotNull { bp ->
            val fn = bp.properties?.functionName?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            DapFunctionBreakpoint(name = fn, condition = bp.conditionExpression?.expression)
        }
        return dapClient.setFunctionBreakpoints(dapList).whenComplete { results, err ->
            ApplicationManager.getApplication().invokeLater {
                for (i in list.indices) {
                    val bp = list[i]
                    val res = results?.getOrNull(i)
                    bp.properties?.runtimeStatusNote = if (err == null && res?.verified == true) {
                        message("debug.verified")
                    } else {
                        err?.cause?.message ?: res?.message ?: message("debug.unverified")
                    }
                }
            }
        }
    }

    private fun syncWatchpoints(): java.util.concurrent.CompletableFuture<List<DapBreakpointResult>> {
        val list = watchpoints.toList()
        if (!dapClient.capabilities.supportsDataBreakpoints) {
            ApplicationManager.getApplication().invokeLater {
                val msg = message("debug.no.watch")
                list.forEach { it.properties?.runtimeStatusNote = message("debug.disabled") }
                if (list.isNotEmpty()) printConsole("⚠ $msg\n", ProcessOutputTypes.STDERR)
            }
            return java.util.concurrent.CompletableFuture.completedFuture(emptyList())
        }
        val dapList = list.mapNotNull { bp ->
            val expr = bp.properties?.targetExpression?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            DapDataBreakpoint(
                dataId = expr,
                accessType = bp.properties?.accessType ?: "write",
                condition = bp.conditionExpression?.expression
            )
        }
        return dapClient.setDataBreakpoints(dapList).whenComplete { results, err ->
            ApplicationManager.getApplication().invokeLater {
                for (i in list.indices) {
                    val bp = list[i]
                    val res = results?.getOrNull(i)
                    bp.properties?.runtimeStatusNote = if (err == null && res?.verified == true) {
                        message("debug.verified")
                    } else {
                        err?.cause?.message ?: res?.message ?: message("debug.unverified")
                    }
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private inner class UniversalLineBreakpointHandler(
        breakpointTypeClass: Class<*>
    ) : XBreakpointHandler<XLineBreakpoint<*>>(
        breakpointTypeClass as Class<out com.intellij.xdebugger.breakpoints.XBreakpointType<XLineBreakpoint<*>, *>>
    ) {

        override fun registerBreakpoint(breakpoint: XLineBreakpoint<*>) {
            val pos = breakpoint.sourcePosition ?: return
            val canonical = ProbeRsDapClient.normalizeSourcePathForDap(pos.file.path)
            lineBreakpointsByFile.computeIfAbsent(canonical) { CopyOnWriteArraySet() }.add(breakpoint)
            if (initialized.get()) {
                syncFileBreakpoints(canonical)
            }
        }

        override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<*>, temporary: Boolean) {
            val pos = breakpoint.sourcePosition ?: return
            val canonical = ProbeRsDapClient.normalizeSourcePathForDap(pos.file.path)
            lineBreakpointsByFile[canonical]?.remove(breakpoint)
            if (initialized.get() && !stoppedFlag.get()) {
                syncFileBreakpoints(canonical)
            }
        }
    }

    private inner class FunctionBreakpointHandler :
        XBreakpointHandler<XBreakpoint<ProbeRsFunctionBreakpointProperties>>(ProbeRsFunctionBreakpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XBreakpoint<ProbeRsFunctionBreakpointProperties>) {
            functionBreakpoints.add(breakpoint)
            if (initialized.get()) syncFunctionBreakpoints()
        }

        override fun unregisterBreakpoint(breakpoint: XBreakpoint<ProbeRsFunctionBreakpointProperties>, temporary: Boolean) {
            functionBreakpoints.remove(breakpoint)
            if (initialized.get() && !stoppedFlag.get()) syncFunctionBreakpoints()
        }
    }

    private inner class WatchpointHandler :
        XBreakpointHandler<XBreakpoint<ProbeRsWatchpointProperties>>(ProbeRsWatchpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XBreakpoint<ProbeRsWatchpointProperties>) {
            watchpoints.add(breakpoint)
            if (initialized.get()) syncWatchpoints()
        }

        override fun unregisterBreakpoint(breakpoint: XBreakpoint<ProbeRsWatchpointProperties>, temporary: Boolean) {
            watchpoints.remove(breakpoint)
            if (initialized.get() && !stoppedFlag.get()) syncWatchpoints()
        }
    }
}

internal class ResumeFrameSelection(private val session: XDebugSession) : XDebugSessionListener {
    private val selected = AtomicReference<ProbeRsStackFrame?>()

    override fun beforeSessionResume() {
        selected.set(session.currentStackFrame as? ProbeRsStackFrame)
    }

    fun consume(context: XSuspendContext?): ProbeRsStackFrame? =
        selected.getAndSet(null) ?: context?.activeExecutionStack?.topFrame as? ProbeRsStackFrame

    fun clear() = selected.set(null)
}

private class ProbeRsSyntheticProcessHandler(
    private val onDestroyRequested: () -> Unit
) : ProcessHandler() {
    override fun destroyProcessImpl() {
        onDestroyRequested()
    }

    override fun detachProcessImpl() {
        onDestroyRequested()
    }

    override fun detachIsDefault(): Boolean = false
    override fun getProcessInput(): OutputStream? = null

    fun notifyTerminatedCleanly(exitCode: Int = 0) {
        if (!isProcessTerminated) {
            notifyProcessTerminated(exitCode)
        }
    }
}

object ProbeRsEditorsProvider : XDebuggerEditorsProvider() {
    override fun getFileType(): FileType = PlainTextFileType.INSTANCE

    override fun createDocument(
        project: Project,
        expression: com.intellij.xdebugger.XExpression,
        sourcePosition: XSourcePosition?,
        mode: com.intellij.xdebugger.evaluation.EvaluationMode
    ): Document = EditorFactory.getInstance().createDocument(expression.expression)
}
