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
    private var armedReturnTarget: Long? = null

    @Synchronized
    fun start(tid: Int, frames: List<DapStackFrame>) {
        startWithPlan(tid, StepOutPlan.start(tid, frames, workspace, resolver))
    }

    /** Safely escapes an accidentally entered non-inline callee at frames[0] back to its direct caller. */
    @Synchronized
    fun startCalleeEscape(tid: Int, frames: List<DapStackFrame>) {
        startWithPlan(tid, StepOutPlan.forPhysicalCallee(tid, frames))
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
                    continueToReturn(tid, target)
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
                    continueToReturn(tid, target)
                } else {
                    removeOwnedBreakpoint()
                    native(tid)
                }
            }
        }
    }

    private fun continueToReturn(tid: Int, target: Long) {
        runningToReturn = true
        armedReturnTarget = target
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
        val plan = active ?: return StopOutcome.NOT_HANDLED
        if (runningToReturn) {
            val top = frames.firstOrNull()
            val pc = StepOutPlan.codeAddress(top?.instructionPointerReference)
            val hitArmedReturn = armedReturnTarget != null && pc == armedReturnTarget &&
                top != null && !mayBeUserStop(top)
            cancel()
            return if (hitArmedReturn) StopOutcome.RETURNED_TO_CALLER else StopOutcome.NOT_HANDLED
        }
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
        armedReturnTarget = null
        removeOwnedBreakpoint()
    }
}
