package com.probers.debug.xdebug

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.probers.debug.dap.DapSource
import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStackTraceResult
import com.probers.debug.dap.DapThread
import com.probers.debug.dap.ProbeRsDapClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CompletableFuture

class ProbeRsExecutionStackAndGuiSelectionTest : BasePlatformTestCase() {
    private val thread = DapThread(1, "core")
    private lateinit var client: ProbeRsDapClient
    private lateinit var root: File
    private lateinit var resolver: RustSourceResolver

    override fun setUp() {
        super.setUp()
        root = kotlin.io.path.createTempDirectory("firmware").toFile()
        resolver = RustSourceResolver(root.path)
        client = ProbeRsDapClient.overStreams(InputStream.nullInputStream(), ByteArrayOutputStream())
    }

    override fun tearDown() {
        try {
            client.close()
            root.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun frame(id: Int, name: String, path: String, line: Int, pc: String): DapStackFrame {
        val file = root.resolve(path)
        if (!file.exists()) {
            file.parentFile.mkdirs()
            file.writeText("// Rust source\n".repeat(80))
        }
        return DapStackFrame(id, name, DapSource(path = file.path), line, instructionPointerReference = pc)
    }

    private fun trace(line: Int, pc: String, name: String?, file: String?): List<DapStackFrame> = buildList {
        if (name != null) add(frame(12, "$name #[inline]", ".cargo/registry/src/vendor/$file.rs", 48, pc))
        add(frame(21, "main", "src/app.rs", line, pc))
        add(frame(38, "Reset", ".cargo/registry/src/vendor/reset.rs", 3, "0x08007000"))
    }

    private fun rows(stack: XExecutionStack, offset: Int = 0): List<ProbeRsStackFrame> {
        val frames = mutableListOf<ProbeRsStackFrame>()
        val done = CompletableFuture<Unit>()
        stack.computeStackFrames(offset, object : XExecutionStack.XStackFrameContainer {
            override fun isObsolete() = false
            override fun errorOccurred(errorMessage: String) {
                done.completeExceptionally(AssertionError(errorMessage))
            }
            override fun addStackFrames(batch: List<XStackFrame>, last: Boolean) {
                frames.addAll(batch.map { it as ProbeRsStackFrame })
                if (last) done.complete(Unit)
            }
        })
        PlatformTestUtil.waitWithEventsDispatching("frame list did not finish", { done.isDone }, 10)
        done.join()
        return frames
    }

    fun testRealStopShapesAndLibraryToggleKeepRowZeroAndRawIds() {
        for ((line, raw) in listOf(
            22 to trace(22, "0x0800012e", "read_raw", "primask"),
            27 to trace(27, "0x08000490", "set_as_af", "gpio"),
            36 to trace(36, "0x0800061c", "set_baudrate", "usart/mod"),
            39 to trace(39, "0x08000636", null, null)
        )) {
            var show = true
            val stack = ProbeRsExecutionStack(client, thread, DapStackTraceResult(raw), resolver, true, { show })
            val all = rows(stack)
            assertSame(stack.topFrame, all.first())
            assertEquals("app.rs", all.first().sourcePosition!!.file.name)
            assertEquals(line - 1, all.first().sourcePosition!!.line)
            assertEquals(listOf(21) + raw.filter { it.id != 21 }.map { it.id }, all.map { it.dapFrame.id })
            assertEquals(all.drop(1), rows(stack, 1))
            if (raw.first().id == 12) {
                assertEquals(raw.first().source!!.path, all[1].sourcePosition!!.file.path)
                assertEquals(raw.first().line - 1, all[1].sourcePosition!!.line)
            }
            show = false
            assertEquals(listOf(stack.topFrame), rows(stack))
            assertEmpty(rows(stack, 1))
            val explicit = ProbeRsExecutionStack(client, thread, DapStackTraceResult(raw), resolver, false, { false })
            assertEquals(raw.first(), rows(explicit).first().dapFrame)
        }
    }

    fun testPaginationCountsVisibleRowsAndReusesFramesForLazyStacks() {
        val base = trace(22, "0x0800012e", "read_raw", "primask")
        val raw = base + List(133) { i -> base[1 + i % 2].copy(id = 100 + i) }
        for (preload in listOf(null, DapStackTraceResult(raw.take(50), raw.size))) {
            val requests = mutableListOf<Int>()
            val stack = ProbeRsExecutionStack(client, thread, preload, resolver, true, { false }) { start, count ->
                requests.add(start)
                CompletableFuture.completedFuture(DapStackTraceResult(raw.drop(start).take(count), raw.size))
            }
            val all = rows(stack)
            assertSame(stack.topFrame, all.first())
            assertEquals(raw.filter { it.source?.path?.endsWith("/app.rs") == true }, all.map { it.dapFrame })
            assertEquals(all.drop(50), rows(stack, 50))
            assertEmpty(rows(stack, 200))
            assertEquals(if (preload == null) listOf(0, 64, 128) else listOf(50, 114), requests)
        }
    }

    fun testDebugSessionSelectsPromotedFrameAndCapturesClickedFrameBeforeResume() {
        lateinit var session: XDebugSession
        lateinit var selection: ResumeFrameSelection
        var stepFrom: ProbeRsStackFrame? = null
        val starter = object : XDebugProcessStarter() {
            override fun start(debugSession: XDebugSession): XDebugProcess {
                session = debugSession
                selection = ResumeFrameSelection(session)
                session.addSessionListener(selection)
                return object : XDebugProcess(session) {
                    override fun getEditorsProvider() = ProbeRsEditorsProvider
                    override fun isLibraryFrameFilterSupported() = true
                    override fun stop() {}
                    override fun startStepInto(context: XSuspendContext?) {
                        val suspendCtx = context as? ProbeRsSuspendContext ?: return
                        val trace = suspendCtx.preloadedTopTrace ?: return
                        val selected = selection.consume(suspendCtx) ?: return
                        val targetIdx = SourceStepping.virtualInlineStepIntoIndex(
                            trace.stackFrames,
                            trace.stackFrames.map(resolver::source),
                            selected.dapFrame.id,
                            skipLibraries = true
                        ) ?: return
                        session.positionReached(
                            ProbeRsSuspendContext(
                                dapClient = client,
                                rawThreads = suspendCtx.rawThreads,
                                activeThreadId = suspendCtx.activeThreadId,
                                preloadedTopTrace = trace,
                                resolver = resolver,
                                preferUserOverInlineExternal = false,
                                forcedPromotedIndex = targetIdx
                            )
                        )
                    }
                    override fun startStepOut(context: XSuspendContext?) {
                        stepFrom = selection.consume(context)
                    }
                }
            }
        }
        val started = XDebuggerManager.getInstance(project).newSessionBuilder(starter).sessionName("ChipProbe frame selection")
            .showTab(true).startSession()
        try {
            for ((line, raw) in listOf(
                22 to trace(22, "0x0800012e", "read_raw", "primask"),
                27 to trace(27, "0x08000490", "set_as_af", "gpio"),
                36 to trace(36, "0x0800061c", "set_baudrate", "usart/mod"),
                39 to trace(39, "0x08000636", null, null)
            )) {
                val stack = ProbeRsExecutionStack(client, thread, DapStackTraceResult(raw), resolver,
                    showLibraryFrames = { true })
                val ctx = object : XSuspendContext() {
                    override fun getActiveExecutionStack() = stack
                }
                session.positionReached(ctx)
                PlatformTestUtil.waitWithEventsDispatching("session did not select app.rs:$line",
                    { session.currentStackFrame === stack.topFrame }, 10)
                // Let XFramesView's deferred computeStackFrames + selectCurrentFrame finish on EDT,
                // verifying row 0 does NOT hijack the session back to primask.rs / gpio.rs / usart/mod.rs.
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                assertSame(stack.topFrame, session.currentStackFrame)
                assertEquals("app.rs", session.currentPosition?.file?.name)
                assertEquals(line - 1, session.currentPosition?.line)
                if (raw.first().id == 12) {
                    val selected = rows(stack)[1]
                    assertEquals(12, selected.dapFrame.id)
                    session.setCurrentStackFrame(stack, selected, false)
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    assertSame(selected, session.currentStackFrame)
                    session.stepOut()
                    assertSame(selected, stepFrom)
                    assertSame(stack.topFrame, selection.consume(ctx))
                }
            }

            // Stepping into parse_at_up promotes modem.rs:68 first; pressing F7 again steps virtually into at.rs:20.
            val atNew = frame(40, "AtLineParser<32>::new #[inline]", "shared/src/at.rs", 20, "0x08002134")
            val parseAtUp = frame(41, "parse_at_up", "shared/src/modem.rs", 68, "0x08002134")
            val main43 = frame(42, "__cortex_m_rt_main", "src/app.rs", 43, "0x080006a6")
            val entryTrace = DapStackTraceResult(listOf(atNew, parseAtUp, main43))
            val enteredCtx = ProbeRsSuspendContext(
                dapClient = client,
                rawThreads = listOf(thread),
                activeThreadId = thread.id,
                preloadedTopTrace = entryTrace,
                resolver = resolver,
                preferUserOverInlineExternal = false,
                forcedPromotedIndex = 1
            )
            session.positionReached(enteredCtx)
            PlatformTestUtil.waitWithEventsDispatching("session did not land on modem.rs:68",
                { session.currentPosition?.file?.name == "modem.rs" && session.currentPosition?.line == 67 }, 10)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("modem.rs", session.currentPosition?.file?.name)
            assertEquals(67, session.currentPosition?.line)

            session.stepInto()
            PlatformTestUtil.waitWithEventsDispatching("virtual inline Step Into did not enter at.rs:20",
                { session.currentPosition?.file?.name == "at.rs" && session.currentPosition?.line == 19 }, 10)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("at.rs", session.currentPosition?.file?.name)
            assertEquals(19, session.currentPosition?.line)
        } finally {
            session.stop()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            started.runContentDescriptor?.let { descriptor ->
                com.intellij.execution.ui.RunContentManager.getInstance(project).removeRunContent(
                    com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(),
                    descriptor
                )
                com.intellij.openapi.util.Disposer.dispose(descriptor)
            }
            session.consoleView?.let { com.intellij.openapi.util.Disposer.dispose(it) }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
    }
}
