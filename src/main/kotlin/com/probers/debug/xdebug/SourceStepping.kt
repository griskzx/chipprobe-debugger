package com.probers.debug.xdebug

import com.probers.debug.dap.DapDisassembledInstruction
import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import com.probers.debug.i18n.ChipProbeBundle.message
import java.util.concurrent.CompletableFuture

internal enum class SourceStep { OVER, INTO, FORCE_INTO, INSTRUCTION, OUT }

internal data class StepOrigin(
    val visibleFrame: DapStackFrame? = null,
    val isUser: Boolean = false,
    val physicalFrameName: String? = null,
    val physicalDepth: Int = 0
)

internal data class CompletedStep(
    val step: SourceStep,
    val origin: StepOrigin
)

/** Owns only the follow-up requests of one source step. Incoming non-step stops always reach the IDE. */
internal class SourceStepping(
    private val send: (SourceStep, Int) -> CompletableFuture<*>,
    private val onFailure: (Int, Throwable) -> Unit,
    private val onEscapePhysicalCallee: ((Int, List<DapStackFrame>) -> Unit)? = null,
    private val onEscapeInlineCallee: ((Int, List<DapStackFrame>, StepOrigin, () -> Unit) -> Boolean)? = null,
    private val onFilterLimitReached: ((SourceStep, Int) -> Unit)? = null,
    private val onStalled: ((SourceStep, DapStackFrame?) -> Unit)? = null,
    private val onContinueAfterCalleeEscape: ((Int, DapStackFrame, (SourceStep) -> Unit) -> Boolean)? = null
) {
    private data class Active(
        val step: SourceStep,
        val thread: Int,
        val filter: Boolean,
        val origin: StepOrigin,
        val maxRequests: Int,
        var lastPc: Long? = null,
        var sent: Int = 0,
        var inlineEscapes: Int = 0,
        var awaitingCalleeEscape: Boolean = false
    )
    private var active: Active? = null
    private var lastStepNotice: Pair<Int, Long>? = null
    private var lastCompleted: CompletedStep? = null

    @Synchronized
    fun start(step: SourceStep, thread: Int, filtering: Boolean, origin: DapStackFrame? = null) {
        val isUser = origin?.source?.path?.let { !RustStackPolicy.isExternalLibrary(it) } == true
        val stepOrigin = StepOrigin(
            visibleFrame = origin,
            isUser = isUser,
            physicalFrameName = origin?.takeUnless(RustStackPolicy::isInline)?.name,
            physicalDepth = if (origin != null && !RustStackPolicy.isInline(origin)) 1 else 0
        )
        start(step, thread, filtering, stepOrigin)
    }

    @Synchronized
    fun start(
        step: SourceStep,
        thread: Int,
        filtering: Boolean,
        origin: StepOrigin,
        initialFrames: List<DapStackFrame> = emptyList()
    ) {
        val budget = if (step == SourceStep.OVER) MAX_OVER_REQUESTS else MAX_REQUESTS
        val initialPc = StepOutPlan.codeAddress(
            initialFrames.firstOrNull()?.instructionPointerReference
                ?: origin.visibleFrame?.instructionPointerReference
        )
        val plan = Active(
            step = step,
            thread = thread,
            filter = filtering && step != SourceStep.INSTRUCTION && step != SourceStep.FORCE_INTO,
            origin = origin,
            maxRequests = budget,
            lastPc = initialPc
        )
        active = plan
        lastCompleted = null
        val top = initialFrames.firstOrNull()
        if (step == SourceStep.OVER && plan.filter && origin.isUser &&
            top != null && RustStackPolicy.isInline(top) && top != origin.visibleFrame &&
            tryInlineEscape(plan, initialFrames)
        ) {
            return
        }
        issue(plan, step)
    }

    @Synchronized
    fun isFiltering(): Boolean = active?.filter == true

    @Synchronized
    fun cancel() {
        active = null
        lastStepNotice = null
        lastCompleted = null
    }

    @Synchronized
    fun consumeLastCompletedStep(): SourceStep? = consumeLastCompleted()?.step

    @Synchronized
    fun consumeLastCompleted(): CompletedStep? {
        val completed = lastCompleted
        lastCompleted = null
        return completed
    }

    /** probe-rs 0.32 can emit a "step" notice plus a polled breakpoint stop for the same PC. */
    @Synchronized
    fun duplicateStop(event: DapStoppedEvent, mayBeUserBreakpoint: (Long) -> Boolean): Boolean {
        val pc = stopPc.find(event.description.orEmpty())?.value?.let(StepOutPlan::codeAddress)
        val current = pc?.let { (event.threadId ?: 0) to it }
        if (active != null && event.reason.equals("step", true)) {
            lastStepNotice = current
            return false
        }
        val duplicate = current != null && current == lastStepNotice && event.reason.equals("breakpoint", true) &&
            event.hitBreakpointIds.isEmpty() && !mayBeUserBreakpoint(current.second)
        lastStepNotice = null
        return duplicate
    }

    @Synchronized
    fun stopped(event: DapStoppedEvent, top: DapStackFrame?, mapped: Boolean, userBreakpoint: Boolean): Boolean {
        val frames = listOfNotNull(top)
        val sources = if (top == null) emptyList() else listOf(
            if (mapped) {
                val path = top.source?.path.orEmpty()
                RustSourceResolver.Source(java.io.File(path), !RustStackPolicy.isExternalLibrary(path))
            } else null
        )
        return stopped(event, frames, sources, userBreakpoint, fromCalleeEscape = false)
    }

    @Synchronized
    fun stopped(
        event: DapStoppedEvent,
        frames: List<DapStackFrame>,
        sources: List<RustSourceResolver.Source?>,
        userBreakpoint: Boolean,
        fromCalleeEscape: Boolean = false
    ): Boolean {
        val plan = active ?: return false
        val top = frames.firstOrNull()
        val expectedEscapeReturn = fromCalleeEscape && plan.awaitingCalleeEscape
        plan.awaitingCalleeEscape = false
        val stepLikeStop = event.reason.equals("step", true) || expectedEscapeReturn
        val exception = isFault(event, top)
        if (!plan.filter || (event.threadId ?: plan.thread) != plan.thread ||
            !stepLikeStop || event.hitBreakpointIds.isNotEmpty() || userBreakpoint ||
            exception || top == null) {
            // Preserve the notice until the reader sees the paired event, even if stack lookup won the race.
            lastCompleted = CompletedStep(plan.step, plan.origin)
            active = null
            return false
        }

        val topSource = sources.firstOrNull()
        val topIsToolchain = RustStackPolicy.isToolchain(top.source?.path)
        val topIsExternal = RustStackPolicy.isExternalLibrary(top.source?.path)
        // Under Just My Code, both Step Over and Step Into project inlined external frames
        // onto the enclosing user line so dependency/stdlib code is skipped transparently.
        val preferUser = (plan.step == SourceStep.OVER || plan.step == SourceStep.INTO) && plan.origin.isUser
        val visibleIdx = RustStackPolicy.preferredFrame(frames, sources, preferUserOverInlineExternal = preferUser)
        val visible = frames.getOrNull(visibleIdx)
        val visibleSource = sources.getOrNull(visibleIdx)
        val originFrame = plan.origin.visibleFrame
        val sameVisibleLine = originFrame != null && visible != null &&
            visible.line > 0 && visible.line == originFrame.line &&
            visible.source?.path == originFrame.source?.path &&
            visible.name == originFrame.name
        val physicalFrames = frames.filterNot(RustStackPolicy::isInline)
        val enteredPhysicalCallee = !RustStackPolicy.isInline(top) &&
            plan.origin.physicalFrameName != null &&
            plan.origin.physicalDepth > 0 &&
            physicalFrames.size > plan.origin.physicalDepth &&
            physicalFrames.drop(1).any { it.name == plan.origin.physicalFrameName }
        val inlinedCalleeOfOrigin = originFrame != null && !RustStackPolicy.isInline(originFrame) &&
            visible != null && RustStackPolicy.isInline(visible) &&
            frames.drop(1).any { it.name == originFrame.name && it.line == originFrame.line }
        val unmappedInSamePhysical = !RustStackPolicy.isInline(top) &&
            topSource == null &&
            plan.origin.physicalFrameName != null &&
            top.name == plan.origin.physicalFrameName

        val shouldStopHere = when (plan.step) {
            SourceStep.OVER -> {
                if (plan.origin.isUser) {
                    if (RustStackPolicy.isAtExecutorWait(frames)) {
                        // The async task yielded at `.await` and returned to Embassy's executor
                        // poll/WFE loop; stop here so the user gets the executor-wait hint instead
                        // of letting the step filter spin inside the executor.
                        true
                    } else if (unmappedInSamePhysical || (enteredPhysicalCallee && topSource?.user != true)) {
                        false
                    } else {
                        visibleSource?.user == true && visible != null && visible.line > 0 &&
                            !sameVisibleLine && !inlinedCalleeOfOrigin
                    }
                } else {
                    val originPath = originFrame?.source?.path
                    if (originPath != null && !RustStackPolicy.isToolchain(originPath)) {
                        // Started explicitly inside a mapped external crate: step cleanly within it.
                        topSource != null && top.line > 0 && !topIsToolchain && !sameVisibleLine
                    } else {
                        (visibleSource?.user == true && visible != null && visible.line > 0 && !sameVisibleLine) ||
                            (topSource != null && top.line > 0 && !topIsExternal && !sameVisibleLine)
                    }
                }
            }
            SourceStep.INTO -> {
                if (plan.origin.isUser) {
                    if (RustStackPolicy.isAtExecutorWait(frames)) {
                        true
                    } else if (unmappedInSamePhysical || (enteredPhysicalCallee && topSource?.user != true)) {
                        false
                    } else {
                        // Stop inside entered user functions (including inlined helpers and single-line
                        // recursive callees) while skipping inlined or physical library code.
                        val enteredUserCallee = enteredPhysicalCallee && topSource?.user == true
                        visibleSource?.user == true && visible != null && visible.line > 0 &&
                            (!sameVisibleLine || enteredUserCallee)
                    }
                } else {
                    val originPath = originFrame?.source?.path
                    if (originPath != null && !RustStackPolicy.isToolchain(originPath)) {
                        // User explicitly started stepping inside a mapped third-party crate (e.g. via
                        // Force Step Into, a library breakpoint, or clicking a frame): keep stepping
                        // within external crates while still skipping Rust stdlib.
                        topSource != null && top.line > 0 && !topIsToolchain
                    } else {
                        (visibleSource?.user == true && visible != null && visible.line > 0) ||
                            (topSource != null && top.line > 0 && !topIsExternal)
                    }
                }
            }
            else -> true
        }

        if (shouldStopHere) {
            lastCompleted = CompletedStep(plan.step, plan.origin)
            active = null
            return false
        }
        val currentPc = StepOutPlan.codeAddress(top.instructionPointerReference)
        if (currentPc != null && plan.lastPc != null && currentPc == plan.lastPc) {
            // Stop immediately when the adapter halts at the exact same PC (e.g. probe-rs refusing
            // OverStatement on a DW_AT_noreturn entry wrapper such as __cortex_m_rt_main, or a
            // single-PC spin loop) instead of re-sending identical steps up to maxRequests.
            val stalledStep = plan.step
            lastCompleted = CompletedStep(stalledStep, plan.origin)
            active = null
            onStalled?.invoke(stalledStep, top)
            return false
        }
        if (plan.sent >= plan.maxRequests) {
            val limitedStep = plan.step
            val limitedCount = plan.sent
            lastCompleted = CompletedStep(limitedStep, plan.origin)
            active = null
            onFilterLimitReached?.invoke(limitedStep, limitedCount)
            return false
        }
        if (currentPc != null) {
            plan.lastPc = currentPc
        }

        // Escape an accidentally entered non-inline callee (physical frame) via safe return breakpoint
        // when possible; never step out of the user's own frame after returning to the origin line.
        val escapeNonInlineCallee = !RustStackPolicy.isInline(top) &&
            (enteredPhysicalCallee || (plan.step == SourceStep.INTO && topSource?.user != true &&
                (plan.origin.physicalFrameName == null || top.name != plan.origin.physicalFrameName)))
        if (escapeNonInlineCallee) {
            if (onEscapePhysicalCallee != null && StepOutPlan.forPhysicalCallee(plan.thread, frames) != null) {
                plan.sent++
                plan.awaitingCalleeEscape = true
                lastStepNotice = null
                onEscapePhysicalCallee.invoke(plan.thread, frames)
                return true
            }
            issue(plan, SourceStep.OUT)
            return true
        }
        if (plan.step == SourceStep.OVER && plan.origin.isUser &&
            RustStackPolicy.isInline(top) && topSource?.user != true &&
            sameVisibleLine && tryInlineEscape(plan, frames)
        ) {
            return true
        }
        // After escaping a skipped library callee back to the same user statement, only re-issue
        // Step Into when another call remains on that same source line (e.g. `user_fn(dep())`).
        // probe-rs 0.32's IntoStatement uses an inclusive `pc..=target_pc` single-step loop that
        // overshoots the next statement's first instruction when no call remains on the current line;
        // issuing OverStatement (`next`) instead lands cleanly on the next user line.
        if (plan.step == SourceStep.INTO && expectedEscapeReturn &&
            topSource?.user == true && sameVisibleLine
        ) {
            val resolver = onContinueAfterCalleeEscape
            if (resolver != null) {
                val handled = resolver(plan.thread, top) { chosenStep ->
                    synchronized(this) {
                        if (active === plan) {
                            issue(plan, chosenStep)
                        }
                    }
                }
                if (handled) return true
            }
            issue(plan, SourceStep.INTO)
            return true
        }
        issue(plan, SourceStep.OVER)
        return true
    }

    private fun tryInlineEscape(plan: Active, frames: List<DapStackFrame>): Boolean {
        val escape = onEscapeInlineCallee ?: return false
        if (plan.inlineEscapes >= MAX_INLINE_ESCAPES) return false
        val fallback: () -> Unit = {
            synchronized(this) {
                if (active === plan) {
                    plan.awaitingCalleeEscape = false
                    issue(plan, SourceStep.OVER)
                }
            }
        }
        plan.awaitingCalleeEscape = true
        lastStepNotice = null
        val started = escape(plan.thread, frames, plan.origin, fallback)
        if (started) {
            plan.sent++
            plan.inlineEscapes++
            return true
        }
        plan.awaitingCalleeEscape = false
        return false
    }

    private fun issue(plan: Active, step: SourceStep) {
        plan.sent++
        send(step, plan.thread).whenComplete { _, error ->
            if (error != null) synchronized(this) {
                if (active === plan) {
                    active = null
                    onFailure(plan.thread, error.cause ?: error)
                }
            }
        }
    }

    companion object {
        const val MAX_REQUESTS = 8
        const val MAX_OVER_REQUESTS = 32
        const val MAX_INLINE_ESCAPES = 4
        private val fault = Regex("hard.?fault|memmanage|bus.?fault|usage.?fault|default.?handler|panic|exception",
            RegexOption.IGNORE_CASE)
        private fun isFault(event: DapStoppedEvent, top: DapStackFrame?) =
            event.reason.equals("exception", true) ||
                listOfNotNull(event.description, event.text, top?.name).any(fault::containsMatchIn)

        /**
         * Decides whether an inlined external/stdlib top frame should be projected onto its enclosing
         * user frame when publishing a stop. Under Just My Code (`skipLibraries = true`), both Step
         * Over and user-origin Step Into stay on user code; Force Step Into, instruction stepping,
         * faults, explicit library breakpoints, and steps initiated inside a library keep raw frames.
         */
        fun preferUserAtStop(
            skipLibraries: Boolean,
            completed: SourceStep?,
            event: DapStoppedEvent,
            top: DapStackFrame?,
            externalBreakpoint: Boolean,
            completedOriginIsUser: Boolean = true
        ): Boolean =
            skipLibraries &&
                completed != SourceStep.FORCE_INTO &&
                completed != SourceStep.INSTRUCTION &&
                !(completed == SourceStep.INTO && !completedOriginIsUser) &&
                !isFault(event, top) &&
                !externalBreakpoint

        /**
         * When F7 (Step Into) enters a new physical function whose first post-prologue instruction
         * is already inside an inlined callee (e.g. `parse_at_up` -> `AtLineParser::new #[inline]`),
         * promote the newly entered physical function first so 1 press of F7 enters 1 call level
         * (matching GDB/LLDB virtual inline frames).
         */
        fun physicalEntryFrameIndex(
            completed: CompletedStep?,
            frames: List<DapStackFrame>,
            sources: List<RustSourceResolver.Source?>,
            skipLibraries: Boolean = true
        ): Int? {
            if (completed == null || completed.step != SourceStep.INTO) return null
            val top = frames.firstOrNull() ?: return null
            if (!RustStackPolicy.isInline(top)) return null
            val origin = completed.origin
            if (origin.physicalDepth <= 0) return null
            val physicalIdx = frames.indexOfFirst { !RustStackPolicy.isInline(it) }
            if (physicalIdx <= 0) return null
            val physicalFrames = frames.filterNot(RustStackPolicy::isInline)
            if (physicalFrames.size <= origin.physicalDepth) return null
            val entered = frames[physicalIdx]
            if (origin.physicalFrameName != null && entered.name == origin.physicalFrameName) return null
            val enteredSource = sources.getOrNull(physicalIdx) ?: return null
            if (entered.line <= 0) return null
            return if (skipLibraries && origin.isUser) {
                if (enteredSource.user) physicalIdx else null
            } else {
                if (!RustStackPolicy.isToolchain(enteredSource.file.path)) physicalIdx else null
            }
        }

        /**
         * When paused at a virtually promoted caller frame above one or more inlined callees at
         * the exact same PC, pressing F7 / Force Step Into steps one inline frame deeper without
         * advancing the MCU past the inlined callee's entry statement. When [skipLibraries] is
         * enabled from a user frame, non-user inline frames (third-party crates and stdlib) are
         * skipped so F7 stays in user code.
         */
        fun virtualInlineStepIntoIndex(
            frames: List<DapStackFrame>,
            sources: List<RustSourceResolver.Source?>,
            selectedFrameId: Int,
            skipLibraries: Boolean
        ): Int? {
            val selectedIdx = frames.indexOfFirst { it.id == selectedFrameId }
            if (selectedIdx <= 0) return null
            for (i in 0 until selectedIdx) {
                if (!RustStackPolicy.isInline(frames[i])) return null
            }
            val selectedIsUser = sources.getOrNull(selectedIdx)?.user == true
            for (candidate in (selectedIdx - 1) downTo 0) {
                val frame = frames[candidate]
                val src = sources.getOrNull(candidate) ?: continue
                if (frame.line <= 0) continue
                if (skipLibraries) {
                    if (selectedIsUser && !src.user) continue
                    if (!selectedIsUser && RustStackPolicy.isToolchain(src.file.path)) continue
                }
                return candidate
            }
            return null
        }

        private val stopPc = Regex("0x[0-9a-f]+", RegexOption.IGNORE_CASE)
        // Matches ARM/Thumb calls (`bl`, `blx`, `bl.w`, `blx.w`) and RISC-V calls (`call`, `c.jal`,
        // `c.jalr`, `jal/jalr` targeting link register `ra`/`x1`), excluding conditional branches
        // (`ble`/`blt`/`bls`) and plain jumps (`jal zero, ...`).
        private val callInstruction = Regex(
            """^\s*(?:blx?(?:\.[wn])?\s+|call\s+|c\.jalr?\s+|jalr?\s+(?:ra|x1)\b|jalr?\s+[^\s,]+\s*$)""",
            RegexOption.IGNORE_CASE
        )
        private val unconditionalExitInstruction = Regex(
            """^\s*(?:b(?:\.[wn])?\s+|bx\s+lr\b|ret\b|pop(?:\.w)?\s+\{[^}]*\bpc\b|j\s+|jr\s+)""",
            RegexOption.IGNORE_CASE
        )

        /**
         * Inspects disassembled instructions starting at [currentPc] to decide whether another
         * subroutine call still remains on `[originPath]:[originLine]` before control advances to
         * a different source line or leaves the linear block.
         */
        internal fun hasRemainingCallOnSameLine(
            instructions: List<DapDisassembledInstruction>,
            currentPc: Long,
            originPath: String?,
            originLine: Int
        ): Boolean {
            if (instructions.isEmpty() || originLine < 1) return false
            val normalizedOrigin = normalizePathForCompare(originPath)
            var started = false
            for (inst in instructions) {
                val addr = StepOutPlan.codeAddress(inst.address)
                if (!started) {
                    if (addr != null && addr < currentPc) continue
                    started = true
                }
                val instLine = inst.line
                val instPath = normalizePathForCompare(inst.location?.path)
                val differentFile = instPath != null && normalizedOrigin != null && instPath != normalizedOrigin
                val differentLine = instLine != null && instLine > 0 && instLine != originLine
                if (differentFile || differentLine) {
                    return false
                }
                val text = inst.instruction.trim()
                if (callInstruction.containsMatchIn(text)) {
                    return true
                }
                if (unconditionalExitInstruction.containsMatchIn(text)) {
                    return false
                }
            }
            return false
        }

        private fun normalizePathForCompare(path: String?): String? =
            path?.takeIf(String::isNotBlank)?.replace('\\', '/')?.lowercase()
    }
}

internal fun stopSummary(event: DapStoppedEvent, frames: List<DapStackFrame>,
                         sources: List<RustSourceResolver.Source?>, resolver: RustSourceResolver): String {
    val top = frames.firstOrNull()
    val source = sources.firstOrNull()
    fun location(frame: DapStackFrame, src: RustSourceResolver.Source?): String =
        if (src == null) message("tier3.stop.unmapped")
        else "${resolver.displayPath(src)}:${frame.line}"
    val detail = message("tier3.stop.summary", top?.let { RustStackPolicy.frameLabel(it.name) } ?: message("tier3.stop.unknown"),
        top?.let { location(it, source) } ?: message("tier3.stop.unmapped"),
        top?.instructionPointerReference ?: "?", event.reason)
    val caller = sources.indexOfFirst { it?.user == true }
    return if (caller > 0) detail + " " + message("tier3.stop.caller",
        RustStackPolicy.frameLabel(frames[caller].name), location(frames[caller], sources[caller])) else detail
}
