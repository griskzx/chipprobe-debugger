package com.probers.debug.xdebug

import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import com.probers.debug.i18n.ChipProbeBundle.message
import java.util.concurrent.CompletableFuture

internal enum class SourceStep { OVER, INTO, INSTRUCTION, OUT }

/** Owns only the follow-up requests of one source step. Incoming non-step stops always reach the IDE. */
internal class SourceStepping(
    private val send: (SourceStep, Int) -> CompletableFuture<*>,
    private val onFailure: (Int, Throwable) -> Unit
) {
    private data class Active(val step: SourceStep, val thread: Int, val filter: Boolean,
                              val origin: DapStackFrame?, var sent: Int = 0)
    private var active: Active? = null
    private var lastStepNotice: Pair<Int, Long>? = null

    @Synchronized
    fun start(step: SourceStep, thread: Int, filtering: Boolean, origin: DapStackFrame? = null) {
        val plan = Active(step, thread, filtering && step != SourceStep.INSTRUCTION, origin)
        active = plan
        issue(plan, step)
    }

    @Synchronized
    fun cancel() {
        active = null
        lastStepNotice = null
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
        val plan = active ?: return false
        val toolchain = RustStackPolicy.isToolchain(top?.source?.path)
        val sameLine = plan.step == SourceStep.OVER && plan.origin != null && top != null &&
            top.line > 0 && top.line == plan.origin.line && top.source?.path == plan.origin.source?.path &&
            top.name == plan.origin.name
        val diagnostics = listOfNotNull(event.description, event.text, top?.name)
        val exception = diagnostics.any { fault.containsMatchIn(it) }
        if (!plan.filter || (event.threadId ?: plan.thread) != plan.thread ||
            !event.reason.equals("step", true) || event.hitBreakpointIds.isNotEmpty() || userBreakpoint ||
            exception || top == null || (mapped && !toolchain && !sameLine) || plan.sent >= MAX_REQUESTS) {
            // Preserve the notice until the reader sees the paired event, even if stack lookup won the race.
            active = null
            return false
        }
        // Over an inline expansion, continue the original source step. Escape a physical
        // wrapper when stepping into, so following the wrapper cannot descend further.
        val next = when {
            plan.step == SourceStep.OVER -> SourceStep.OVER
            RustStackPolicy.isInline(top) -> SourceStep.OVER
            else -> SourceStep.OUT
        }
        issue(plan, next)
        return true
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
        private val fault = Regex("hard.?fault|memmanage|bus.?fault|usage.?fault|default.?handler|panic|exception",
            RegexOption.IGNORE_CASE)
        private val stopPc = Regex("0x[0-9a-f]+", RegexOption.IGNORE_CASE)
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
