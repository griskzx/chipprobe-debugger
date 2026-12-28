package com.probers.debug.xdebug

import com.probers.debug.dap.DapSource
import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RustStackPolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    private val mean = frame("mean_q8", "src/dsp.rs", "0x0800142a")
    private val caller = frame("Filter::update", "src/dsp.rs", "0x0800123e")
    private val library = frame("unchecked_add #[inline]", "/rustc/hash/library/core/src/num/uint_macros.rs", "0x08004430")
    private val step = DapStoppedEvent("step", threadId = 2)

    @Test
    fun blocksNumericMacroBeforeFileLookupAndLargeMacroDefinitionsOnlyInToolchain() {
        assertTrue(RustStackPolicy.blocksSource(File(library.source!!.path!!)))
        assertTrue(RustStackPolicy.isToolchain("""C:\rust\lib\rustlib\src\rust\library\core\src\iter.rs"""))
        val core = temporary.newFolder("lib", "rustlib", "src", "rust", "library", "core", "src")
        val large = File(core, "integer.rs")
        large.writeText("// filler\n".repeat(16000))
        assertFalse(RustStackPolicy.blocksSource(large))
        large.appendText("macro_rules! integer_ops { () => {} }\n")
        assertTrue(RustStackPolicy.blocksSource(large))
        assertFalse(RustStackPolicy.blocksSource(File(temporary.newFolder("src"), "uint_macros.rs")))
    }

    @Test
    fun selectsTheFirstNavigableWorkspaceFrameForUnavailableTop() {
        val root = temporary.root
        val other = frame("driver", root.resolveSibling("application-dependency/driver.rs").path, "0xff")
        val userFile = temporary.newFolder("src").resolve("dsp.rs").apply { writeText("// source") }
        val user = mean.copy(source = DapSource(path = userFile.path))
        assertEquals(2, RustStackPolicy.preferredFrame(listOf(library, other, user), root.path))
        assertEquals(0, RustStackPolicy.preferredFrame(listOf(library, other), root.path))
        assertEquals(1, RustStackPolicy.preferredFrame(listOf(library.copy(name = "read"), user), root.path))
        assertEquals(1, RustStackPolicy.preferredFrame(listOf(mean.copy(source = null), user), root.path))
        assertEquals(0, RustStackPolicy.preferredFrame(listOf(user, library), root.path))
    }

    @Test
    fun retriesAcrossInlineStopsUntilPhysicalCallerIsReachedWithoutTrustingFrameIds() {
        val initial = StepOutPlan.start(2, listOf(mean, caller), temporary.root.path)!!
        val iter = frame("Iterator::sum", "/rustc/hash/library/core/src/iter.rs", "0x08003010")
        val resumed = mean.copy(id = 102, line = 40, instructionPointerReference = "0x08001426")
        val inside = listOf(library, iter, resumed, caller.copy(id = 103))
        val second = initial.retry(step, inside)!!
        val third = second.retry(step, inside.drop(1))!!
        assertNotNull(third.retry(step, listOf(resumed, caller)))
        assertNull(third.retry(step, listOf(caller)))
        assertNull(initial.retry(step, listOf(library, resumed, caller.copy(instructionPointerReference = "0xdead"))))
        assertNull(initial.retry(step, listOf(iter, resumed, caller)))
    }

    @Test
    fun staleLiveLinkRegisterInsideMeanUsesUnwoundThumbCallerContinuation() {
        val initial = StepOutPlan.start(2, listOf(mean, caller), temporary.root.path)!!
        val stillInMean = mean.copy(id = 10, line = 40, instructionPointerReference = "0x08001426")
        // Both reports have occurred on the test1 board: a virtual std frame or mean_q8 itself.
        for (afterNative in listOf(listOf(stillInMean, caller), listOf(library, stillInMean, caller))) {
            val retry = initial.retry(step, afterNative)!!
            assertEquals(0x08001240L, retry.thumbReturnAddress("thumbv7em-none-eabihf"))
            assertNull(retry.thumbReturnAddress("riscv32imac-unknown-none-elf"))
            assertNull(retry.retry(step.copy(reason = "breakpoint"), listOf(caller)))
        }
        // At 0x0800123c the ELF contains "bl mean_q8"; never continue on a guessed target.
        assertTrue(StepOutPlan.followsThumbCall(byteArrayOf(0, 0xf0.toByte(), 0xe8.toByte(), 0xf8.toByte())))
        assertTrue(StepOutPlan.followsThumbCall(byteArrayOf(0, 0, 0x98.toByte(), 0x47)))
        assertFalse(StepOutPlan.followsThumbCall(byteArrayOf(0, 0x46, 1, 0x60)))
        assertFalse(StepOutPlan.followsThumbCall(byteArrayOf()))
    }

    @Test
    fun neverOverridesManualPauseBreakpointsOtherThreadsOrEightRequestLimit() {
        val stack = listOf(library, mean, caller)
        var plan = StepOutPlan.start(2, listOf(mean, caller), temporary.root.path)!!
        for (reason in listOf("breakpoint", "exception", "pause", "data breakpoint")) {
            assertNull(plan.retry(step.copy(reason = reason), stack))
        }
        assertNull(plan.retry(step.copy(hitBreakpointIds = listOf(4)), stack))
        assertNull(plan.retry(step.copy(threadId = 3), stack))
        repeat(7) { index ->
            val advancingStack = listOf(
                library.copy(instructionPointerReference = "0x" + (0x08004430L + index * 2L).toString(16)),
                mean,
                caller
            )
            plan = plan.retry(step, advancingStack)!!
        }
        assertEquals(8, plan.requestsSent)
        assertNull(plan.retry(step, listOf(library.copy(instructionPointerReference = "0x08004490"), mean, caller)))

        // Stalling at the exact same PC (e.g. noreturn stepOut failure) terminates retries immediately.
        val stalledPlan = StepOutPlan.start(2, listOf(mean, caller), temporary.root.path)!!
        assertNull(stalledPlan.retry(step, listOf(mean, caller)))
    }

    @Test
    fun recursionAtOneCallSiteDoesNotUnwindTheNextActivation() {
        val recursiveCaller = mean.copy(instructionPointerReference = "0x0800140e")
        val initial = listOf(mean, recursiveCaller, recursiveCaller, caller)
        val plan = StepOutPlan.start(2, initial, temporary.root.path)!!
        assertNotNull(plan.retry(step, listOf(library) + initial))
        assertNull(plan.retry(step, listOf(library) + initial.drop(1)))
    }

    @Test
    fun recognizesAnEmbassyIdleStopWithoutTreatingEveryTaskAsIdle() {
        val src = temporary.newFolder("embassy-executor-0.10.0", "src", "platform").resolve("cortex_m.rs")
        src.writeText("init(self.inner.spawner());\nasm!(\"wfe\");\n")
        val executor = frame("Executor::run<task>", src.path, "0x0800150a")
        assertTrue(RustStackPolicy.atExecutorWait(executor.copy(line = 2)))
        assertFalse(RustStackPolicy.atExecutorWait(executor.copy(line = 1)))
        assertTrue(RustStackPolicy.atExecutorWait(executor.copy(name = "SyncExecutor::poll")))
        assertFalse(RustStackPolicy.atExecutorWait(mean.copy(name = "SyncExecutor::poll")))
        val taskPoll = frame("TaskStorage::poll", src.parentFile.parentFile.resolve("raw/mod.rs").path, "0x08001bbc")
        assertFalse(RustStackPolicy.isAtExecutorWait(listOf(mean.copy(name = "main #[inline]"), taskPoll, executor.copy(line = 2))))
        assertTrue(RustStackPolicy.isAtExecutorWait(listOf(library, executor.copy(line = 2))))
    }

    @Test
    fun summariesPreserveQuotedEscapesAndNestedGenericNamesRemainRecognizable() {
        assertEquals("[0, 10, 20]", RustStackPolicy.valueSummary("[\\n\\t0,\\n\\t10,\\n\\t20\\n]"))
        assertEquals("[0, 10]", RustStackPolicy.valueSummary("[\r\n\t0,\n\t10\n]"))
        assertEquals("[\"a\\n  b\", 1]", RustStackPolicy.valueSummary("[\\n\\t\"a\\n  b\",\\n\\t1\\n]"))
        assertEquals("\"a\\n  b\"", RustStackPolicy.valueSummary("\"a\\n  b\""))
        val long = "TaskStorage<test2::control::Task<core::pin::Pin<compiler_generated_future>>>::poll::{closure#1}"
        assertEquals("TaskStorage<…>::poll::{closure#1}", RustStackPolicy.frameLabel(long))
        assertEquals("Filter::update", RustStackPolicy.frameLabel("Filter::update"))
    }

    @Test
    fun classifiesCargoRegistryGitAndBuildScriptOutputsAsExternalLibraries() {
        assertTrue(RustStackPolicy.isDependencyOrGenerated("/home/user/.cargo/registry/src/index.crates.io-1949/cortex-m-0.7.10/src/register/primask.rs"))
        assertTrue(RustStackPolicy.isDependencyOrGenerated("""C:\Users\dev\.cargo\git\checkouts\embassy-123\src\lib.rs"""))
        assertTrue(RustStackPolicy.isDependencyOrGenerated("/home/user/proj/firmware/target/thumbv6m-none-eabi/release/build/embassy-stm32/abc/out/_generated.rs"))
        assertTrue(RustStackPolicy.isDependencyOrGenerated("/home/user/proj/firmware/target/thumbv6m-none-eabi/debug/build/embassy-stm32-abc123/out/_generated.rs"))
        // Cargo 1.101 trim-paths = "object" remapped prefixes
        assertTrue(RustStackPolicy.isDependencyOrGenerated("/cargo/registry/src/index.crates.io-1949/embassy-stm32-0.6.0/src/usart/mod.rs"))
        assertTrue(RustStackPolicy.isDependencyOrGenerated("/cargo/git/checkouts/embassy-123/src/lib.rs"))
        assertTrue(RustStackPolicy.isDependencyOrGenerated("/cargo/build-dir/thumbv6m-none-eabi/release/build/embassy-stm32/out/_generated.rs"))
        assertTrue(RustStackPolicy.isDependencyOrGenerated("index.crates.io-6f17d22bba15001f/cortex-m-0.7.10/src/register/primask.rs"))
        assertFalse(RustStackPolicy.isDependencyOrGenerated("/home/user/proj/firmware/src/bin/app.rs"))
        assertFalse(RustStackPolicy.isDependencyOrGenerated("/home/user/proj/shared/src/modem.rs"))
    }

    @Test
    fun prefersEnclosingUserFrameOverInlinedExternalCrateUnlessInspectingStepInto() {
        val root = temporary.root
        val appFile = temporary.newFolder("firmware", "src", "bin").resolve("app.rs").apply { writeText("fn main() {}") }
        val regFile = temporary.newFolder(".cargo", "registry", "src", "idx", "cortex-m-0.7.10", "src")
            .resolve("primask.rs").apply { writeText("pub fn read() {}") }
        val inlinedDep = frame("primask::read #[inline]", regFile.path, "0x0800012e").copy(line = 48)
        val userMain = frame("__cortex_m_rt_main", appFile.path, "0x0800012e").copy(line = 22)
        val resolver = RustSourceResolver(root.resolve("firmware").path)
        val resolved = listOf(inlinedDep, userMain).map(resolver::source)

        assertFalse(requireNotNull(resolved[0]).user)
        assertTrue(requireNotNull(resolved[1]).user)
        assertEquals(1, RustStackPolicy.preferredFrame(listOf(inlinedDep, userMain), resolved, preferUserOverInlineExternal = true))
        assertEquals(0, RustStackPolicy.preferredFrame(listOf(inlinedDep, userMain), resolved, preferUserOverInlineExternal = false))
        val physicalLibrary = inlinedDep.copy(name = "driver")
        val crossed = listOf(inlinedDep, physicalLibrary, userMain)
        assertEquals(0, RustStackPolicy.preferredFrame(crossed, crossed.map(resolver::source)))
        val stdInline = inlinedDep.copy(source = DapSource(path = "/rustc/hash/library/core/src/iter.rs"))
        assertEquals(0, RustStackPolicy.preferredFrame(listOf(stdInline, userMain), resolved, false))
        val clicked = listOf(inlinedDep.copy(id = 1), userMain.copy(id = 2), userMain.copy(id = 3))
        assertNull(StepOutPlan.start(0, clicked, root.path, resolver, clicked.first()))
        assertNotNull(StepOutPlan.start(0, clicked, root.path, resolver, clicked[1]))
    }

    @Test
    fun stepOutFromInlinedUserFunctionDefersToNativeInlineStepOutInsteadOfPhysicalCaller() {
        val root = temporary.root
        val appFile = temporary.newFolder("src", "bin").resolve("app.rs").apply { writeText("fn main() {}") }
        val helperFile = root.resolve("src/helper.rs").apply { writeText("fn helper() {}") }
        val inlinedUser = frame("helper #[inline]", helperFile.path, "0x08000200").copy(line = 10)
        val mainBody = frame("__cortex_m_rt_main", appFile.path, "0x08000200").copy(line = 25)
        val trampoline = frame("main", appFile.path, "0x080007dc").copy(line = 18)

        assertNull(StepOutPlan.start(0, listOf(inlinedUser, mainBody, trampoline), root.path))

        val physicalCallee = frame("defmt::acquire", "/home/user/.cargo/registry/src/idx/defmt/src/lib.rs", "0x08001312").copy(line = 12)
        val escapePlan = requireNotNull(StepOutPlan.forPhysicalCallee(0, listOf(physicalCallee, mainBody, trampoline)))
        assertEquals(0x08000202L, escapePlan.thumbReturnAddress("thumbv6m-none-eabi"))
        assertNull(StepOutPlan.forPhysicalCallee(0, listOf(inlinedUser, mainBody)))
    }

    private fun frame(name: String, path: String, pc: String) =
        DapStackFrame(1, name, DapSource(path = path), line = 1, instructionPointerReference = pc)
}
