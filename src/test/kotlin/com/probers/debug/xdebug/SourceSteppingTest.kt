package com.probers.debug.xdebug

import com.probers.debug.dap.DapDisassembledInstruction
import com.probers.debug.dap.DapSource
import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException

class SourceSteppingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val stdlib = DapStackFrame(1, "wrapping_add #[inline]", DapSource(path = "/rustc/sha/library/core/src/num/uint_macros.rs"), 82)
    private val step = DapStoppedEvent("step", threadId = 1)

    @Test
    fun explicitEntryAndFaultStopsKeepTheMappedAdapterFrame() {
        val sent = mutableListOf<SourceStep>()
        val controller = SourceStepping({ kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            { _, error -> throw AssertionError(error) })
        for (kind in listOf(SourceStep.FORCE_INTO, SourceStep.INSTRUCTION)) {
            controller.start(kind, 1, true)
            assertFalse(controller.isFiltering())
            assertFalse(controller.stopped(step, stdlib, true, false))
            assertEquals(kind, controller.consumeLastCompletedStep())
        }
        assertEquals(listOf(SourceStep.FORCE_INTO, SourceStep.INSTRUCTION), sent)
        for (kind in listOf(SourceStep.FORCE_INTO, SourceStep.INSTRUCTION)) {
            assertFalse(SourceStepping.preferUserAtStop(true, kind, step, stdlib, false))
        }
        // Under Just My Code, Step Into from user code prefers the user frame over inlined external code,
        // whereas Step Into started inside an external library preserves the raw library frame.
        assertTrue(SourceStepping.preferUserAtStop(true, SourceStep.INTO, step, stdlib, false, completedOriginIsUser = true))
        assertFalse(SourceStepping.preferUserAtStop(true, SourceStep.INTO, step, stdlib, false, completedOriginIsUser = false))
        assertFalse(SourceStepping.preferUserAtStop(false, SourceStep.OVER, step, stdlib, false))
        assertFalse(SourceStepping.preferUserAtStop(false, SourceStep.INTO, step, stdlib, false))
        assertFalse(SourceStepping.preferUserAtStop(true, null, step.copy(reason = "exception"), stdlib, false))
        assertFalse(SourceStepping.preferUserAtStop(true, null, step.copy(text = "HardFault"), stdlib, false))
        val breakpoint = step.copy(reason = "breakpoint")
        assertFalse(SourceStepping.preferUserAtStop(true, null, breakpoint, stdlib, true))
        assertTrue(SourceStepping.preferUserAtStop(true, null, breakpoint, stdlib, false))
    }

    @Test
    fun boundedFilteringAndProtectedStops() {
        val sent = mutableListOf<SourceStep>()
        val controller = SourceStepping({ kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            { _, error -> throw AssertionError(error) })
        controller.start(SourceStep.INTO, 1, true)
        repeat(7) { assertTrue(controller.stopped(step, stdlib, false, false)) }
        assertFalse(controller.stopped(step, stdlib, false, false))
        assertEquals(listOf(SourceStep.INTO) + List(7) { SourceStep.OVER }, sent)

        val protected = listOf(step.copy(reason = "breakpoint"), step.copy(hitBreakpointIds = listOf(3)),
            step.copy(reason = "pause"), step.copy(reason = "exception"), step.copy(text = "HardFault"), step.copy(threadId = 2))
        for (stop in protected) {
            controller.start(SourceStep.OVER, 1, true)
            assertFalse(controller.stopped(stop, stdlib, false, false))
        }
        controller.start(SourceStep.OVER, 1, true)
        assertFalse(controller.stopped(step, stdlib, false, true))
        controller.start(SourceStep.OVER, 1, false)
        assertFalse(controller.stopped(step, stdlib, false, false))
        controller.start(SourceStep.INSTRUCTION, 1, true)
        assertFalse(controller.stopped(step, stdlib, false, false))
        assertEquals(SourceStep.INSTRUCTION, sent.last())
        controller.start(SourceStep.INTO, 1, true)
        assertTrue(controller.stopped(step, stdlib.copy(name = "wrapper", source = null), false, false))
        assertEquals(SourceStep.OUT, sent.last())
    }

    @Test
    fun reportsTimeoutAndClearsThePendingStep() {
        val future = CompletableFuture<Unit>()
        val errors = mutableListOf<Throwable>()
        val controller = SourceStepping({ _, _ -> future }, { _, error -> errors.add(error) })
        controller.start(SourceStep.INTO, 1, true)
        future.completeExceptionally(TimeoutException("test"))
        assertEquals("test", errors.single().message)
        assertFalse(controller.stopped(step, stdlib, false, false))
    }

    @Test
    fun coalescesPairedAdapterEventsWithoutHidingUserBreakpointsOrSameLineAdvances() {
        val sent = mutableListOf<SourceStep>()
        val controller = SourceStepping({ kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            { _, error -> throw AssertionError(error) })
        val origin = DapStackFrame(1, "board_cycle", DapSource(path = "src/main.rs"), 52)
        val reported = step.copy(description = "Halted after a step @0x0800050C.")
        val paired = reported.copy(reason = "breakpoint")
        controller.start(SourceStep.OVER, 1, true, origin)
        assertFalse(controller.duplicateStop(reported) { false })
        assertTrue(controller.duplicateStop(paired) { false })
        assertTrue(controller.stopped(step, origin.copy(id = 2), true, false))
        assertFalse(controller.duplicateStop(reported) { false })
        assertFalse(controller.duplicateStop(paired) { it == 0x0800050cL })
        assertFalse(controller.duplicateStop(reported) { false })
        assertFalse(controller.duplicateStop(paired.copy(hitBreakpointIds = listOf(7))) { false })
        assertFalse(controller.stopped(step, origin.copy(line = 53), true, false))
    }

    @Test
    fun mapsWorkspaceMemberPathsAndRustSourcesAndDescribesTheActualStop() {
        val workspace = temporary.newFolder("workspace")
        val member = workspace.resolve("crates/shared-core")
        val userFile = member.resolve("src/lib.rs").apply { parentFile.mkdirs(); writeText("// user") }
        val library = temporary.newFolder("toolchain", "lib", "rustlib", "src", "rust", "library")
        val rustFile = library.resolve("core/src/ptr/mod.rs").apply { parentFile.mkdirs(); writeText("// stdlib") }
        val resolver = RustSourceResolver(workspace.path, workspace.path, { listOf(member) }, { library })
        val user = DapStackFrame(2, "LedState::advance", DapSource(path = "crates\\shared-core\\src\\lib.rs"), 27,
            instructionPointerReference = "0x08001234")
        val direct = requireNotNull(resolver.source(user))
        assertEquals(userFile, direct.file)
        assertEquals(userFile, resolver.source(user.copy(source = DapSource(path = "src/lib.rs")))?.file)
        assertFalse(requireNotNull(resolver.source(stdlib.copy(source = DapSource(path = "/rustc/sha/library/core/src/ptr/mod.rs")))).user)
        assertEquals(rustFile, resolver.source(stdlib.copy(source = DapSource(path = "/rustc/sha/library/core/src/ptr/mod.rs")))?.file)
        assertNull(resolver.source(stdlib))
        val summary = stopSummary(step, listOf(stdlib.copy(instructionPointerReference = "0x0800C0DE"), user),
            listOf(null, direct), resolver)
        assertTrue(summary.contains("wrapping_add"))
        assertTrue(summary.contains("0x0800C0DE [step]"))
        assertTrue(summary.contains("LedState::advance (crates/shared-core/src/lib.rs:27)"))

        // Build-script generated files inside workspace target/ must not be classified as user source code.
        val generated = workspace.resolve("target/thumbv6m-none-eabi/release/build/embassy-stm32/abc/out/_generated.rs")
            .apply { parentFile.mkdirs(); writeText("// generated") }
        val genFrame = DapStackFrame(3, "init_clocks #[inline]", DapSource(path = generated.path), 855)
        assertFalse(requireNotNull(resolver.source(genFrame)).user)
    }

    @Test
    fun stepOverSkipsInlinedDependencyCratesAndStopsAtNextUserLine() {
        val sent = mutableListOf<SourceStep>()
        val controller = SourceStepping({ kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            { _, error -> throw AssertionError(error) })
        val appFile = temporary.newFolder("src", "bin").resolve("app.rs").apply { writeText("// app") }
        val regFile = temporary.newFolder(".cargo", "registry", "src", "idx", "cortex-m-0.7.10", "src")
            .resolve("primask.rs").apply { writeText("// reg") }
        val genFile = temporary.root.resolve("target/thumbv6m-none-eabi/release/build/embassy-stm32/abc/out/_generated.rs")
            .apply { parentFile.mkdirs(); writeText("// gen") }
        val resolver = RustSourceResolver(temporary.root.path)

        val mainLine21 = DapStackFrame(1, "__cortex_m_rt_main", DapSource(path = appFile.path), 21, instructionPointerReference = "0x08000126")
        val mainLine22 = mainLine21.copy(id = 2, line = 22, instructionPointerReference = "0x0800012e")
        val mainLine27 = mainLine21.copy(id = 3, line = 27, instructionPointerReference = "0x08000490")
        val primask = DapStackFrame(10, "primask::read #[inline]", DapSource(path = regFile.path), 48, instructionPointerReference = "0x0800012e")
        val generated = DapStackFrame(11, "rcc_init #[inline]", DapSource(path = genFile.path), 855, instructionPointerReference = "0x08000402")

        // Step Over from app.rs:21 stops directly at app.rs:22 even though the top frame is an inlined crate.
        controller.start(SourceStep.OVER, 1, true, StepOrigin(mainLine21, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 1))
        val atLine22 = listOf(primask, mainLine22)
        assertFalse(controller.stopped(step, atLine22, atLine22.map(resolver::source), userBreakpoint = false))

        // Step Over from app.rs:22 skips subsequent inlined dependency / generated frames on line 22 until app.rs:27.
        controller.start(SourceStep.OVER, 1, true, StepOrigin(mainLine22, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 1))
        val stillLine22 = listOf(generated, mainLine22)
        assertTrue(controller.stopped(step, stillLine22, stillLine22.map(resolver::source), userBreakpoint = false))
        val atLine27 = listOf(primask.copy(instructionPointerReference = "0x08000490"), mainLine27)
        assertFalse(controller.stopped(step, atLine27, atLine27.map(resolver::source), userBreakpoint = false))
    }

    @Test
    fun stepOverEscapesNonInlineLibraryCalleeAndPreservesEntryTrampolineAndDependencyStepping() {
        val sent = mutableListOf<SourceStep>()
        val escapes = mutableListOf<List<DapStackFrame>>()
        val limitHits = mutableListOf<Pair<SourceStep, Int>>()
        val controller = SourceStepping(
            send = { kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            onFailure = { _, error -> throw AssertionError(error) },
            onEscapePhysicalCallee = { _, frames -> escapes.add(frames) },
            onFilterLimitReached = { s, n -> limitHits.add(s to n) }
        )
        val appFile = temporary.newFolder("app_proj", "src", "bin").resolve("app.rs").apply { writeText("// app") }
        val depFile = temporary.newFolder(".cargo", "registry", "src", "idx", "defmt-1.2.0", "src")
            .resolve("export.rs").apply { writeText("// defmt") }
        val resolver = RustSourceResolver(temporary.root.resolve("app_proj").path)

        val trampoline = DapStackFrame(1, "main", DapSource(path = appFile.path), 18, instructionPointerReference = "0x080007d8")
        val mainBody19 = DapStackFrame(2, "__cortex_m_rt_main", DapSource(path = appFile.path), 19, instructionPointerReference = "0x08000118")
        val mainBody21 = mainBody19.copy(id = 3, line = 21, instructionPointerReference = "0x08000126")
        val mainBody22 = mainBody19.copy(id = 4, line = 22, instructionPointerReference = "0x0800012e")
        val defmtCallee = DapStackFrame(5, "defmt::export::acquire", DapSource(path = depFile.path), 40, instructionPointerReference = "0x08001312")

        // 1. Stepping over #[cortex_m_rt::entry] trampoline into user __cortex_m_rt_main stops at line 19 immediately.
        controller.start(SourceStep.OVER, 1, true, StepOrigin(trampoline, isUser = true, physicalFrameName = "main", physicalDepth = 1))
        val enteredMain = listOf(mainBody19, trampoline)
        assertFalse(controller.stopped(step, enteredMain, enteredMain.map(resolver::source), userBreakpoint = false))

        // 2. Accidentally stepping into non-inline library callee triggers physical callee escape and completes cleanly on return.
        controller.start(SourceStep.OVER, 1, true, StepOrigin(mainBody21, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 2))
        val inDefmt = listOf(defmtCallee, mainBody21, trampoline)
        assertTrue(controller.stopped(step, inDefmt, inDefmt.map(resolver::source), userBreakpoint = false))
        assertEquals(1, escapes.size)
        val returned = listOf(mainBody22, trampoline)
        assertFalse(controller.stopped(step.copy(reason = "breakpoint"), returned, returned.map(resolver::source), userBreakpoint = false, fromCalleeEscape = true))

        // 3. Starting Step Over explicitly inside a dependency crate stays inside that crate.
        controller.start(SourceStep.OVER, 1, true, StepOrigin(defmtCallee, isUser = false, physicalFrameName = "defmt::export::acquire", physicalDepth = 3))
        val nextDepLine = listOf(defmtCallee.copy(id = 6, line = 41), mainBody21, trampoline)
        assertFalse(controller.stopped(step, nextDepLine, nextDepLine.map(resolver::source), userBreakpoint = false))

        // 4. Hitting the Step Over filter limit while PC keeps advancing through inlined code reports the diagnostic callback.
        controller.start(SourceStep.OVER, 1, true, StepOrigin(mainBody22, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 2))
        repeat(SourceStepping.MAX_OVER_REQUESTS - 1) { index ->
            val advancingInline = listOf(
                defmtCallee.copy(
                    name = "init #[inline]",
                    instructionPointerReference = "0x" + (0x08001312L + index * 2L).toString(16)
                ),
                mainBody22,
                trampoline
            )
            assertTrue(controller.stopped(step, advancingInline, advancingInline.map(resolver::source), userBreakpoint = false))
        }
        val finalInline = listOf(
            defmtCallee.copy(name = "init #[inline]", instructionPointerReference = "0x08001390"),
            mainBody22,
            trampoline
        )
        assertFalse(controller.stopped(step, finalInline, finalInline.map(resolver::source), userBreakpoint = false))
        assertEquals(listOf(SourceStep.OVER to SourceStepping.MAX_OVER_REQUESTS), limitHits)
    }

    @Test
    fun stepOverUsesFastInlineEscapeSkipsLineZeroAndFallsBackWhenHardwareSlotsFail() {
        val sent = mutableListOf<SourceStep>()
        var inlineEscapeCalls = 0
        var pendingFallback: (() -> Unit)? = null
        val controller = SourceStepping(
            send = { kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            onFailure = { _, error -> throw AssertionError(error) },
            onEscapeInlineCallee = { _, _, _, fallback ->
                inlineEscapeCalls++
                pendingFallback = fallback
                true
            }
        )
        val appFile = temporary.newFolder("fast_proj", "src", "bin").resolve("app.rs").apply { writeText("// app") }
        val regFile = temporary.newFolder(".cargo", "registry", "src", "idx2", "cortex-m-0.7.10", "src")
            .resolve("primask.rs").apply { writeText("// reg") }
        val resolver = RustSourceResolver(temporary.root.resolve("fast_proj").path)

        val primask = DapStackFrame(10, "primask::read #[inline]", DapSource(path = regFile.path), 48, instructionPointerReference = "0x0800012e")
        val mainLine22 = DapStackFrame(11, "__cortex_m_rt_main", DapSource(path = appFile.path), 22, instructionPointerReference = "0x0800012e")
        val mainLine0 = mainLine22.copy(id = 12, line = 0, instructionPointerReference = "0x08000634")
        val trampoline = DapStackFrame(14, "__cortex_m_rt_main_trampoline", DapSource(path = appFile.path), 18, instructionPointerReference = "0x080007dc")
        val mainLine27 = mainLine22.copy(id = 13, line = 27, instructionPointerReference = "0x08000490")

        // 1. Starting Step Over inside an inlined external call invokes fast inline escape without sending `next`.
        assertFalse(controller.isFiltering())
        controller.start(
            SourceStep.OVER,
            1,
            true,
            StepOrigin(mainLine22, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 2),
            initialFrames = listOf(primask, mainLine22, trampoline)
        )
        assertTrue(controller.isFiltering())
        assertEquals(1, inlineEscapeCalls)
        assertTrue(sent.isEmpty())

        // 2. Landing at an intermediate DWARF line-0 bridge inside the same physical frame does NOT fall back
        //    to the outer caller (trampoline:18); it advances automatically via 1 `next`.
        val atLineZero = listOf(mainLine0, trampoline)
        assertTrue(controller.stopped(step.copy(reason = "breakpoint"), atLineZero, atLineZero.map(resolver::source), userBreakpoint = false, fromCalleeEscape = true))
        assertEquals(listOf(SourceStep.OVER), sent)

        // 3. Next stop at app.rs:27 completes cleanly.
        val atLine27 = listOf(mainLine27, trampoline)
        assertFalse(controller.stopped(step, atLine27, atLine27.map(resolver::source), userBreakpoint = false))
        assertFalse(controller.isFiltering())

        // 4. If hardware breakpoint arming fails asynchronously, fallback issues a normal `SourceStep.OVER`.
        sent.clear()
        controller.start(
            SourceStep.OVER,
            1,
            true,
            StepOrigin(mainLine22, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 1),
            initialFrames = listOf(primask, mainLine22)
        )
        assertEquals(2, inlineEscapeCalls)
        assertTrue(sent.isEmpty())
        requireNotNull(pendingFallback).invoke()
        assertEquals(listOf(SourceStep.OVER), sent)
    }

    @Test
    fun stepIntoNewPhysicalFunctionStopsAtEnteredFunctionBeforeVirtualInlineStepInto() {
        val workspace = temporary.newFolder("shared_ws")
        val appFile = workspace.resolve("firmware/src/bin/app.rs").apply { parentFile.mkdirs(); writeText("// app") }
        val modemFile = workspace.resolve("shared/src/modem.rs").apply { parentFile.mkdirs(); writeText("// modem") }
        val atFile = workspace.resolve("shared/src/at.rs").apply { parentFile.mkdirs(); writeText("// at") }
        val resolver = RustSourceResolver(workspace.path)

        val main43 = DapStackFrame(1, "__cortex_m_rt_main", DapSource(path = appFile.path), 43, instructionPointerReference = "0x080006a4")
        val trampoline = DapStackFrame(2, "__cortex_m_rt_main_trampoline", DapSource(path = appFile.path), 18, instructionPointerReference = "0x080007dc")
        val atNew = DapStackFrame(10, "AtLineParser<32>::new #[inline]", DapSource(path = atFile.path), 20, instructionPointerReference = "0x08002134")
        val parseAtUp = DapStackFrame(11, "parse_at_up", DapSource(path = modemFile.path), 68, instructionPointerReference = "0x08002134")

        val origin = StepOrigin(visibleFrame = main43, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 2)
        val afterStepInto = listOf(atNew, parseAtUp, main43, trampoline)
        val sources = afterStepInto.map(resolver::source)

        // 1. First F7 from app.rs:43 enters parse_at_up (modem.rs:68), NOT AtLineParser::new (at.rs:20).
        assertEquals(
            1,
            SourceStepping.physicalEntryFrameIndex(CompletedStep(SourceStep.INTO, origin), afterStepInto, sources)
        )
        // Force Step Into does not promote past raw row 0.
        assertNull(
            SourceStepping.physicalEntryFrameIndex(CompletedStep(SourceStep.FORCE_INTO, origin), afterStepInto, sources)
        )

        // 2. Pressing F7 again while paused at promoted parse_at_up (id=11) steps virtually into AtLineParser::new (idx=0).
        assertEquals(0, SourceStepping.virtualInlineStepIntoIndex(afterStepInto, sources, selectedFrameId = 11, skipLibraries = true))
        // Once already at raw row 0 (id=10), virtual step-in returns null so real DAP stepIn runs.
        assertNull(SourceStepping.virtualInlineStepIntoIndex(afterStepInto, sources, selectedFrameId = 10, skipLibraries = true))
    }

    @Test
    fun stepOverStopsImmediatelyWhenPcStallsOnNoreturnEntryWrapper() {
        val sent = mutableListOf<SourceStep>()
        val stalled = mutableListOf<Pair<SourceStep, String?>>()
        val limitHits = mutableListOf<Pair<SourceStep, Int>>()
        val controller = SourceStepping(
            send = { kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            onFailure = { _, error -> throw AssertionError(error) },
            onFilterLimitReached = { s, n -> limitHits.add(s to n) },
            onStalled = { s, frame -> stalled.add(s to frame?.instructionPointerReference) }
        )
        val mainFile = temporary.newFolder("embassy_proj", "src").resolve("main.rs").apply { writeText("#[embassy_executor::main]\n") }
        val resolver = RustSourceResolver(temporary.root.resolve("embassy_proj").path)
        val entryMain = DapStackFrame(1, "__cortex_m_rt_main", DapSource(path = mainFile.path), 12, instructionPointerReference = "0x08000174")
        val trampoline = DapStackFrame(2, "__cortex_m_rt_main_trampoline", DapSource(path = mainFile.path), 12, instructionPointerReference = "0x0800016c")
        val frames = listOf(entryMain, trampoline)

        // Stepping over a noreturn #[embassy_executor::main] wrapper fails in probe-rs without
        // advancing PC; SourceStepping must stop after the first request instead of retrying 32x.
        controller.start(
            SourceStep.OVER,
            1,
            true,
            StepOrigin(entryMain, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 2),
            initialFrames = frames
        )
        assertFalse(controller.stopped(step, frames, frames.map(resolver::source), userBreakpoint = false))
        assertEquals(listOf(SourceStep.OVER), sent)
        assertEquals(listOf(SourceStep.OVER to "0x08000174"), stalled)
        assertTrue(limitHits.isEmpty())
        assertFalse(controller.isFiltering())
    }

    @Test
    fun stepOverStopsWhenEmbassyTaskYieldsToExecutorPollOrWfe() {
        val sent = mutableListOf<SourceStep>()
        val controller = SourceStepping(
            send = { kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            onFailure = { _, error -> throw AssertionError(error) }
        )
        val proj = temporary.newFolder("embassy_await_proj")
        val mainFile = proj.resolve("src/main.rs").apply { parentFile.mkdirs(); writeText("// main\n") }
        val execDir = temporary.newFolder(".cargo", "registry", "src", "idx", "embassy-executor-0.10.0", "src")
        val cortexMFile = execDir.resolve("platform/cortex_m.rs").apply {
            parentFile.mkdirs()
            writeText("init(self.inner.spawner());\nasm!(\"wfe\");\n")
        }
        val rawModFile = execDir.resolve("raw/mod.rs").apply { parentFile.mkdirs(); writeText("// poll\n") }
        val runQueueFile = execDir.resolve("raw/run_queue.rs").apply { parentFile.mkdirs(); writeText("// queue\n") }
        val resolver = RustSourceResolver(proj.path)

        val asyncBody = DapStackFrame(1, "____embassy_main_task_inner_function::{closure#0} #[inline]", DapSource(path = mainFile.path), 49, instructionPointerReference = "0x08001c00")
        val taskPoll = DapStackFrame(2, "TaskStorage::poll", DapSource(path = rawModFile.path), 251, instructionPointerReference = "0x08001c00")
        val queueHelper = DapStackFrame(3, "RunQueue::dequeue_all #[inline]", DapSource(path = runQueueFile.path), 89, instructionPointerReference = "0x080029fc")
        val syncPoll = DapStackFrame(4, "SyncExecutor::poll #[inline]", DapSource(path = rawModFile.path), 479, instructionPointerReference = "0x080029fc")
        val execRun = DapStackFrame(5, "Executor::run<task>", DapSource(path = cortexMFile.path), 2, instructionPointerReference = "0x080029fe")

        // When `.await` returns Poll::Pending, TaskStorage::poll unwinds into SyncExecutor::poll / Executor::run.
        controller.start(
            SourceStep.OVER,
            1,
            true,
            StepOrigin(asyncBody, isUser = true, physicalFrameName = "TaskStorage::poll", physicalDepth = 2),
            initialFrames = listOf(asyncBody, taskPoll, execRun)
        )
        val yieldedFrames = listOf(queueHelper, syncPoll, execRun)
        assertFalse(controller.stopped(step, yieldedFrames, yieldedFrames.map(resolver::source), userBreakpoint = false))
        assertEquals(listOf(SourceStep.OVER), sent)
    }

    @Test
    fun stepIntoSkipsThirdPartyAndStdlibCallsUnderJustMyCodeAndEntersUserFunctions() {
        val sent = mutableListOf<SourceStep>()
        val escapes = mutableListOf<List<DapStackFrame>>()
        val controller = SourceStepping(
            send = { kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            onFailure = { _, error -> throw AssertionError(error) },
            onEscapePhysicalCallee = { _, frames -> escapes.add(frames) }
        )
        val workspace = temporary.newFolder("jmc_ws")
        val appFile = workspace.resolve("src/main.rs").apply { parentFile.mkdirs(); writeText("// app\n") }
        val userHelperFile = workspace.resolve("src/modem.rs").apply { parentFile.mkdirs(); writeText("// modem\n") }
        val depDir = temporary.newFolder(".cargo", "registry", "src", "idx", "embassy-stm32-0.6.0", "src")
        val depFile = depDir.resolve("usart.rs").apply { writeText("// dep\n") }
        val depInlineFile = depDir.resolve("primask.rs").apply { writeText("// inline dep\n") }
        val resolver = RustSourceResolver(workspace.path)

        val main25 = DapStackFrame(1, "main", DapSource(path = appFile.path), 25, instructionPointerReference = "0x08001000")
        val main25AfterHal = main25.copy(id = 2, instructionPointerReference = "0x08001008")
        val main26 = main25.copy(id = 3, line = 26, instructionPointerReference = "0x08001020")
        val main27 = main25.copy(id = 4, line = 27, instructionPointerReference = "0x08001030")
        val halRead = DapStackFrame(10, "embassy_stm32::usart::read", DapSource(path = depFile.path), 88, instructionPointerReference = "0x08002000")
        val depInline = DapStackFrame(11, "primask::read #[inline]", DapSource(path = depInlineFile.path), 14, instructionPointerReference = "0x08001022")
        val userProcess = DapStackFrame(12, "modem::process", DapSource(path = userHelperFile.path), 12, instructionPointerReference = "0x08001200")
        val origin25 = StepOrigin(main25, isUser = true, physicalFrameName = "main", physicalDepth = 1)

        // 1. F7 on `modem::process(embassy_stm32::usart::read())`: escapes third-party callee,
        //    re-issues Step Into on the same user line, and stops inside `modem::process`.
        controller.start(SourceStep.INTO, 1, filtering = true, origin = origin25, initialFrames = listOf(main25))
        val inHal = listOf(halRead, main25)
        assertTrue(controller.stopped(step, inHal, inHal.map(resolver::source), userBreakpoint = false))
        assertEquals(1, escapes.size)
        val backAt25 = listOf(main25AfterHal)
        assertTrue(controller.stopped(step.copy(reason = "breakpoint"), backAt25, backAt25.map(resolver::source), userBreakpoint = false, fromCalleeEscape = true))
        assertEquals(listOf(SourceStep.INTO, SourceStep.INTO), sent)
        val inUserProcess = listOf(userProcess, main25AfterHal)
        assertFalse(controller.stopped(step, inUserProcess, inUserProcess.map(resolver::source), userBreakpoint = false))

        // 2. F7 on an inlined third-party call skips it and lands on the next user line.
        sent.clear()
        val origin26 = StepOrigin(main26, isUser = true, physicalFrameName = "main", physicalDepth = 1)
        controller.start(SourceStep.INTO, 1, filtering = true, origin = origin26, initialFrames = listOf(main26))
        val inDepInline = listOf(depInline, main26)
        assertTrue(controller.stopped(step, inDepInline, inDepInline.map(resolver::source), userBreakpoint = false))
        assertEquals(listOf(SourceStep.INTO, SourceStep.OVER), sent)
        val at27 = listOf(main27)
        assertFalse(controller.stopped(step, at27, at27.map(resolver::source), userBreakpoint = false))

        // 3. When user checks "Allow stepping into third-party crates and Rust stdlib" (filtering = false),
        //    F7 stops directly inside the third-party crate without escaping.
        sent.clear()
        escapes.clear()
        controller.start(SourceStep.INTO, 1, filtering = false, origin = origin25, initialFrames = listOf(main25))
        assertFalse(controller.stopped(step, inHal, inHal.map(resolver::source), userBreakpoint = false))
        assertTrue(escapes.isEmpty())

        // 4. Virtual inline Step Into skips third-party inline frames under Just My Code,
        //    while Force Step Into (skipLibraries = false) enters them directly.
        val depInlineOverUser = listOf(depInline, main26)
        val depInlineSources = depInlineOverUser.map(resolver::source)
        assertNull(SourceStepping.virtualInlineStepIntoIndex(depInlineOverUser, depInlineSources, selectedFrameId = main26.id, skipLibraries = true))
        assertEquals(0, SourceStepping.virtualInlineStepIntoIndex(depInlineOverUser, depInlineSources, selectedFrameId = main26.id, skipLibraries = false))

        // 5. Starting F7 explicitly inside a third-party crate (e.g., after Force Step Into or a
        //    library breakpoint) still steps within external crates while skipping Rust stdlib.
        sent.clear()
        val depOrigin = StepOrigin(halRead, isUser = false, physicalFrameName = halRead.name, physicalDepth = 2)
        controller.start(SourceStep.INTO, 1, filtering = true, origin = depOrigin, initialFrames = inHal)
        val nextHalLine = listOf(halRead.copy(id = 13, line = 89, instructionPointerReference = "0x08002004"), main25)
        assertFalse(controller.stopped(step, nextHalLine, nextHalLine.map(resolver::source), userBreakpoint = false))
    }

    @Test
    fun postEscapeStepIntoUsesOverWhenNoCallRemainsOnLineToAvoidProbeRsOvershoot() {
        val mainSrc = DapSource(name = "main.rs", path = "/tmp/askja/src/main.rs")

        // Real STM32G071 capture — line 24 (`count = core::cmp::min(upper, 250);`):
        // only two `str` instructions remain before line 25 (`count = user_fn(count);`).
        val line24Tail = listOf(
            DapDisassembledInstruction("0x08000208", "03 91", "str  r1, [sp, #0xc]", location = mainSrc, line = 24),
            DapDisassembledInstruction("0x0800020A", "02 90", "str  r0, [sp, #8]"),
            DapDisassembledInstruction("0x0800020C", "03 99", "ldr  r1, [sp, #0xc]", location = mainSrc, line = 25),
            DapDisassembledInstruction("0x0800020E", "02 98", "ldr  r0, [sp, #8]"),
            DapDisassembledInstruction("0x08000210", "00 F0 04 F8", "bl  #0x800021c", location = mainSrc, line = 25)
        )
        assertFalse(SourceStepping.hasRemainingCallOnSameLine(line24Tail, 0x08000208L, mainSrc.path, 24))

        // Real STM32G071 capture — line 18 (`let skipped = over.as_ticks();`):
        // only `str` instructions remain before line 19 (`let adjusted = user_fn(skipped);`).
        val line18Tail = listOf(
            DapDisassembledInstruction("0x0800011A", "09 91", "str  r1, [sp, #0x24]"),
            DapDisassembledInstruction("0x0800011C", "08 90", "str  r0, [sp, #0x20]"),
            DapDisassembledInstruction("0x0800011E", "00 F0 17 F8", "bl  #0x8000150", location = mainSrc, line = 19)
        )
        assertFalse(SourceStepping.hasRemainingCallOnSameLine(line18Tail, 0x0800011AL, mainSrc.path, 18))

        // Real STM32G071 capture — line 22 (`count = user_fn(Duration::from_ticks(enabled).as_ticks());`):
        // nested calls remain on the SAME line 22 after escaping `from_ticks` and `as_ticks`.
        val line22Nested = listOf(
            DapDisassembledInstruction("0x0800013C", "07 91", "str  r1, [sp, #0x1c]"),
            DapDisassembledInstruction("0x0800013E", "06 90", "str  r0, [sp, #0x18]"),
            DapDisassembledInstruction("0x08000140", "06 A8", "add  r0, sp, #0x18"),
            DapDisassembledInstruction("0x08000142", "00 F0 8A F9", "bl  #0x800045a", location = mainSrc, line = 22),
            DapDisassembledInstruction("0x08000146", "00 F0 03 F8", "bl  #0x8000150", location = mainSrc, line = 22),
            DapDisassembledInstruction("0x0800014E", "DB E7", "b  #0x8000108", location = mainSrc, line = 16)
        )
        assertTrue(SourceStepping.hasRemainingCallOnSameLine(line22Nested, 0x0800013CL, mainSrc.path, 22))
        assertTrue(SourceStepping.hasRemainingCallOnSameLine(line22Nested, 0x08000146L, mainSrc.path, 22))

        // Conditional ARM branches (`ble`/`blt`) and RISC-V `jal zero` must not be misread as calls;
        // RISC-V `jal ra` / `call` must be recognized as calls.
        assertFalse(
            SourceStepping.hasRemainingCallOnSameLine(
                listOf(
                    DapDisassembledInstruction("0x08000300", null, "ble  #0x8000320", location = mainSrc, line = 30),
                    DapDisassembledInstruction("0x08000302", null, "blt  #0x8000324"),
                    DapDisassembledInstruction("0x08000304", null, "jal  zero, 0x8000328"),
                    DapDisassembledInstruction("0x08000308", null, "bx   lr")
                ),
                0x08000300L, mainSrc.path, 30
            )
        )
        assertTrue(
            SourceStepping.hasRemainingCallOnSameLine(
                listOf(
                    DapDisassembledInstruction("0x42000100", null, "mv   a0, s0", location = mainSrc, line = 30),
                    DapDisassembledInstruction("0x42000104", null, "jal  ra, 0x42000200")
                ),
                0x42000100L, mainSrc.path, 30
            )
        )

        // End-to-end controller test: escaping `core::cmp::min` on line 24 dispatches OVER (not INTO)
        // when the post-escape resolver reports no remaining call on line 24.
        val workspace = temporary.newFolder("core_step_ws")
        val appFile = workspace.resolve("src/main.rs").apply { parentFile.mkdirs(); writeText("// app\n") }
        val sent = mutableListOf<SourceStep>()
        val escapes = mutableListOf<List<DapStackFrame>>()
        val controller = SourceStepping(
            send = { kind, _ -> sent.add(kind); CompletableFuture.completedFuture(Unit) },
            onFailure = { _, error -> throw AssertionError(error) },
            onEscapePhysicalCallee = { _, frames -> escapes.add(frames) },
            onContinueAfterCalleeEscape = { _, frame, decide ->
                val pc = StepOutPlan.codeAddress(frame.instructionPointerReference)!!
                val hasCall = SourceStepping.hasRemainingCallOnSameLine(line24Tail, pc, mainSrc.path, frame.line)
                decide(if (hasCall) SourceStep.INTO else SourceStep.OVER)
                true
            }
        )
        val resolver = RustSourceResolver(workspace.path)
        val line24Start = DapStackFrame(1, "__cortex_m_rt_main", DapSource(path = appFile.path), 24, instructionPointerReference = "0x08000202")
        val line24Return = line24Start.copy(id = 2, instructionPointerReference = "0x08000208")
        val line25Start = line24Start.copy(id = 3, line = 25, instructionPointerReference = "0x0800020c")
        val coreMin = DapStackFrame(10, "core::cmp::min<u64>", DapSource(path = "/rustc/4fe83d837/library/core/src/cmp.rs"), 1653, instructionPointerReference = "0x0800011c")
        val origin24 = StepOrigin(line24Start, isUser = true, physicalFrameName = "__cortex_m_rt_main", physicalDepth = 1)

        controller.start(SourceStep.INTO, 1, filtering = true, origin = origin24, initialFrames = listOf(line24Start))
        val inCoreMin = listOf(coreMin, line24Start)
        assertTrue(controller.stopped(step, inCoreMin, inCoreMin.map(resolver::source), userBreakpoint = false))
        assertEquals(1, escapes.size)
        val atReturn24 = listOf(line24Return)
        assertTrue(controller.stopped(step.copy(reason = "breakpoint"), atReturn24, atReturn24.map(resolver::source), userBreakpoint = false, fromCalleeEscape = true))
        assertEquals(listOf(SourceStep.INTO, SourceStep.OVER), sent)
        val atLine25 = listOf(line25Start)
        assertFalse(controller.stopped(step, atLine25, atLine25.map(resolver::source), userBreakpoint = false))
    }
}
