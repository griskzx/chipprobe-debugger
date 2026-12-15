package com.probers.debug.xdebug

import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import com.probers.debug.dap.ProbeRsDapClient

/** One GUI Step Out operates on a single physical activation. DAP frame IDs expire on resume. */
internal class PhysicalStepOut(
    private val client: ProbeRsDapClient,
    private val workspace: String,
    private val targetTriple: String,
    private val hasBreakpointAt: (Long) -> Boolean,
    private val mayBeUserStop: (DapStackFrame) -> Boolean,
    private val restoreUnknownSourceBreakpoints: () -> Unit,
    private val onFailure: (Int, Throwable) -> Unit,
    private val resolver: RustSourceResolver = RustSourceResolver(workspace),
) {
    internal enum class StopOutcome {
        CONTINUED_INTERNALLY,
        RETURNED_TO_CALLER,
        NOT_HANDLED
    }

    private var active: StepOutPlan? = null
    private var generation = 0L
    private var returnBreakpointOwned = false
    private var runningToReturn = false
    private var armedReturnTargets: Set<Long> = emptySet()

    @Synchronized
    fun start(tid: Int, frames: List<DapStackFrame>, selectedFrame: DapStackFrame? = null) {
        startWithPlan(tid, StepOutPlan.start(tid, frames, workspace, resolver, selectedFrame))
    }

    /** Safely escapes an accidentally entered non-inline callee at frames[0] back to its direct caller. */
    @Synchronized
    fun startCalleeEscape(tid: Int, frames: List<DapStackFrame>) {
        startWithPlan(tid, StepOutPlan.forPhysicalCallee(tid, frames))
    }

    /**
     * Jumps past a large LTO-inlined external call by arming temporary hardware instruction
     * breakpoints at every proven non-panic control-flow exit address. Falls back to [onFallback]
     * if the adapter cannot verify every required slot.
     */
    @Synchronized
    fun startInlineExit(tid: Int, targets: List<Long>, onFallback: () -> Unit) {
        cancel()
        val unique = targets.distinct().filter { it >= 2L && it % 2L == 0L }
        if (unique.isEmpty() || !client.capabilities.supportsInstructionBreakpoints) {
            onFallback()
            return
        }
        val generationAtStart = generation
        val toArm = unique.filterNot(hasBreakpointAt)
        if (toArm.isEmpty()) {
            continueToTargets(tid, unique.toSet())
            return
        }
        returnBreakpointOwned = true
        val refs = toArm.map { "0x" + it.toString(16) }
        client.setInstructionBreakpoints(refs).whenComplete { results, _ ->
            var shouldFallback = false
            synchronized(this) {
                if (generation != generationAtStart) return@whenComplete
                if (results != null && results.size == toArm.size && results.all { it.verified }) {
                    continueToTargets(tid, unique.toSet())
                } else {
                    removeOwnedBreakpoint()
                    shouldFallback = true
                }
            }
            if (shouldFallback) onFallback()
        }
    }

    private fun startWithPlan(tid: Int, plan: StepOutPlan?) {
        cancel()
        val generationAtStart = generation
        active = plan
        val target = plan?.thumbReturnAddress(targetTriple)
        if (target == null || target < 4 || !client.capabilities.supportsInstructionBreakpoints) {
            native(tid)
            return
        }
        // Native stepOut can use a stale live LR, run through the caller and hit a later loop
        // iteration before it reports "step". Install the unwound return BP *before* resuming.
        client.readMemory("0x" + (target - 4).toString(16), 4).whenComplete { memory, _ ->
            synchronized(this) {
                if (generation != generationAtStart) return@whenComplete
                if (memory == null || !StepOutPlan.followsThumbCall(memory.data)) {
                    native(tid)
                } else if (hasBreakpointAt(target)) {
                    continueToTargets(tid, setOf(target))
                } else {
                    arm(tid, target, generationAtStart)
                }
            }
        }
    }

    private fun arm(tid: Int, target: Long, expectedGeneration: Long) {
        returnBreakpointOwned = true
        client.setInstructionBreakpoints(listOf("0x" + target.toString(16))).whenComplete { results, _ ->
            synchronized(this) {
                if (generation != expectedGeneration) return@whenComplete
                if (results?.singleOrNull()?.verified == true) {
                    continueToTargets(tid, setOf(target))
                } else {
                    removeOwnedBreakpoint()
                    native(tid)
                }
            }
        }
    }

    private fun continueToTargets(tid: Int, targets: Set<Long>) {
        runningToReturn = true
        armedReturnTargets = targets
        val expected = generation
        client.continueExecution(tid).whenComplete { _, error -> if (error != null) failed(tid, expected, error) }
    }

    private fun native(tid: Int) {
        val expected = generation
        client.stepOut(tid).whenComplete { _, error -> if (error != null) failed(tid, expected, error) }
    }

    @Synchronized
    private fun failed(tid: Int, expected: Long, error: Throwable) {
        if (expected != generation) return
        cancel()
        onFailure(tid, error)
    }

    /** True only for an intermediate native inline step. Every ordinary continue stop is visible. */
    @Synchronized
    fun stopped(event: DapStoppedEvent, frames: List<DapStackFrame>): Boolean =
        handleStop(event, frames) == StopOutcome.CONTINUED_INTERNALLY

    @Synchronized
    fun handleStop(event: DapStoppedEvent, frames: List<DapStackFrame>): StopOutcome {
        if (runningToReturn) {
            val top = frames.firstOrNull()
            val pc = StepOutPlan.codeAddress(top?.instructionPointerReference)
            val hitArmedReturn = pc != null && pc in armedReturnTargets &&
                top != null && !mayBeUserStop(top)
            cancel()
            return if (hitArmedReturn) StopOutcome.RETURNED_TO_CALLER else StopOutcome.NOT_HANDLED
        }
        val plan = active ?: return StopOutcome.NOT_HANDLED
        val next = plan.retry(event, frames)
        if (next != null && frames.isNotEmpty() && !mayBeUserStop(frames.first())) {
            active = next
            native(next.threadId)
            return StopOutcome.CONTINUED_INTERNALLY
        }
        cancel()
        return StopOutcome.NOT_HANDLED
    }

    private fun removeOwnedBreakpoint() {
        if (!returnBreakpointOwned) return
        returnBreakpointOwned = false
        client.setInstructionBreakpoints(emptyList())
        // An adapter can omit the instruction reference for a source breakpoint. If one
        // occupied our PC probe-rs replaced it when arming, so restore that source's set.
        restoreUnknownSourceBreakpoints()
    }

    @Synchronized
    fun cancel() {
        generation++
        active = null
        runningToReturn = false
        armedReturnTargets = emptySet()
        removeOwnedBreakpoint()
    }
}
