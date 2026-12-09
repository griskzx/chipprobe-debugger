package com.probers.debug.xdebug

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueModifier
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.probers.debug.dap.DapScope
import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStackTraceResult
import com.probers.debug.dap.DapThread
import com.probers.debug.dap.DapVariable
import com.probers.debug.dap.ProbeRsDapClient
import com.probers.debug.icons.ProbeIcons

class ProbeRsSuspendContext(
    private val dapClient: ProbeRsDapClient,
    threads: List<DapThread>,
    activeThreadId: Int,
    internal val preloadedTopTrace: DapStackTraceResult? = null,
    workspace: String = ""
) : XSuspendContext() {

    private val stacks: Array<ProbeRsExecutionStack>
    private val activeStack: ProbeRsExecutionStack?

    init {
        val effectiveThreads = threads.ifEmpty { listOf(DapThread(activeThreadId, message("debug.core", activeThreadId))) }
        stacks = effectiveThreads.map { thread ->
            val preloaded = if (thread.id == activeThreadId) preloadedTopTrace else null
            ProbeRsExecutionStack(dapClient, thread, preloaded, workspace)
        }.toTypedArray()
        activeStack = stacks.firstOrNull { it.threadId == activeThreadId } ?: stacks.firstOrNull()
    }

    override fun getActiveExecutionStack(): XExecutionStack? = activeStack
    override fun getExecutionStacks(): Array<out XExecutionStack> = stacks
}

class ProbeRsExecutionStack(
    private val dapClient: ProbeRsDapClient,
    private val thread: DapThread,
    private val initialTrace: DapStackTraceResult? = null,
    private val workspace: String = ""
) : XExecutionStack("MCU ${thread.name}", AllIcons.Debugger.ThreadSuspended) {

    val threadId: Int get() = thread.id
    private val pageSize = 64
    // XExecutionStack callers may request index 1 after consuming getTopFrame(). Keep both
    // entry points on the same ordering and reuse the actual selected XStackFrame instance.
    private val firstPage = initialTrace?.stackFrames?.let { frames ->
        val preferred = RustStackPolicy.preferredFrame(frames, workspace)
        val mapped = frames.map { ProbeRsStackFrame(dapClient, thread.id, it, workspace) }.toMutableList()
        if (preferred > 0) mapped.add(0, mapped.removeAt(preferred))
        mapped
    }

    override fun getTopFrame(): XStackFrame? = firstPage?.firstOrNull()

    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
        if (firstPage != null && (firstFrameIndex == 0 || firstFrameIndex < firstPage.size)) {
            container.addStackFrames(firstPage.drop(firstFrameIndex), isLastPage(0, firstPage.size, initialTrace?.totalFrames, 50))
            return
        }
        val remaining = initialTrace?.totalFrames?.minus(firstFrameIndex)
        if (remaining != null && remaining <= 0) {
            container.addStackFrames(emptyList(), true)
            return
        }
        val count = remaining?.coerceAtMost(pageSize) ?: pageSize
        dapClient.stackTracePage(thread.id, startFrame = firstFrameIndex, levels = count)
            .whenCompleteAsync { res, err ->
                if (err != null || res == null) {
                    container.errorOccurred(err?.message ?: message("stack.read.failed"))
                } else {
                    val isLast = isLastPage(firstFrameIndex, res.stackFrames.size, res.totalFrames, pageSize)
                    val mapped = res.stackFrames.map { ProbeRsStackFrame(dapClient, thread.id, it, workspace) }
                    container.addStackFrames(mapped, isLast)
                }
            }
    }

    private fun isLastPage(startIndex: Int, fetchedCount: Int, totalFrames: Int?, requestedPageSize: Int): Boolean {
        if (fetchedCount == 0) return true
        return if (totalFrames != null && totalFrames > 0) {
            startIndex + fetchedCount >= totalFrames
        } else {
            fetchedCount < requestedPageSize
        }
    }
}

class ProbeRsStackFrame(
    private val dapClient: ProbeRsDapClient,
    val threadId: Int,
    val dapFrame: DapStackFrame,
    workspace: String = ""
) : XStackFrame() {

    private val sourceFile = dapFrame.source?.path?.takeIf { it.isNotBlank() }
        ?.let { RustStackPolicy.sourceFile(it, workspace) }
        ?.takeUnless(RustStackPolicy::blocksSource)
    private val resolvedPosition: XSourcePosition? by lazy {
        val file = sourceFile ?: return@lazy null
        val vFile = LocalFileSystem.getInstance().findFileByIoFile(file)
            ?: LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
            ?: return@lazy null
        val zeroBasedLine = (dapFrame.line - 1).coerceAtLeast(0)
        XDebuggerUtil.getInstance().createPosition(vFile, zeroBasedLine)
    }

    private val evaluator by lazy { ProbeRsDebuggerEvaluator(dapClient, dapFrame.id) }

    override fun getSourcePosition(): XSourcePosition? = resolvedPosition

    override fun getEvaluator(): XDebuggerEvaluator = evaluator

    override fun getEqualityObject(): Any = "${threadId}:${dapFrame.id}:${dapFrame.name}"

    override fun customizePresentation(component: ColoredTextContainer) {
        val fnAttrs = if (sourceFile != null) {
            SimpleTextAttributes.REGULAR_ATTRIBUTES
        } else {
            SimpleTextAttributes.GRAYED_ATTRIBUTES
        }
        component.append(RustStackPolicy.frameLabel(dapFrame.name), fnAttrs)

        val srcName = dapFrame.source?.name ?: dapFrame.source?.path?.replace('\\', '/')?.substringAfterLast('/')
        if (srcName != null && dapFrame.line > 0) {
            component.append("  ($srcName:${dapFrame.line})", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        dapFrame.instructionPointerReference?.let { pc ->
            component.append("  @ $pc", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
        }
        component.setIcon(AllIcons.Debugger.Frame)
    }

    override fun computeChildren(node: XCompositeNode) {
        dapClient.scopes(dapFrame.id).whenComplete { scopes, err ->
            if (err != null) {
                node.setErrorMessage(err.message ?: message("stack.scope.failed"))
                return@whenComplete
            }
            if (scopes.isEmpty()) {
                node.addChildren(XValueChildrenList.EMPTY, true)
                return@whenComplete
            }

            // Inline Locals directly at top level for fast inspection; group Registers/Statics/Peripherals cleanly
            val localScopes = scopes.filter {
                it.presentationHint.equals("locals", ignoreCase = true) ||
                    it.name.contains("Local", ignoreCase = true) ||
                    it.name.contains("Arg", ignoreCase = true)
            }
            val groupScopes = scopes - localScopes.toSet()

            if (localScopes.isEmpty()) {
                val list = XValueChildrenList()
                groupScopes.forEach { scope ->
                    list.addTopGroup(ProbeRsScopeValueGroup(dapClient, scope))
                }
                node.addChildren(list, true)
            } else {
                val futures = localScopes.map { dapClient.variables(it.variablesReference).thenApply { vars -> it to vars } }
                java.util.concurrent.CompletableFuture.allOf(*futures.toTypedArray()).whenComplete { _, varErr ->
                    val list = XValueChildrenList()
                    if (varErr == null) {
                        for (f in futures) {
                            val (scope, vars) = f.join()
                            for (v in vars) {
                                list.add(ProbeRsNamedValue(dapClient, scope.variablesReference, v))
                            }
                        }
                    }
                    groupScopes.forEach { scope ->
                        list.addTopGroup(ProbeRsScopeValueGroup(dapClient, scope))
                    }
                    node.addChildren(list, true)
                }
            }
        }
    }
}

class ProbeRsScopeValueGroup(
    private val dapClient: ProbeRsDapClient,
    private val scope: DapScope
) : com.intellij.xdebugger.frame.XValueGroup(scope.name) {

    override fun isAutoExpand(): Boolean = false

    override fun getIcon() = when {
        scope.presentationHint.equals("registers", ignoreCase = true) ||
            scope.name.contains("Register", ignoreCase = true) -> ProbeIcons.RegisterBitfield
        scope.name.contains("Static", ignoreCase = true) -> AllIcons.Nodes.Static
        else -> AllIcons.Nodes.Folder
    }

    override fun computeChildren(node: XCompositeNode) {
        dapClient.variables(scope.variablesReference).whenComplete { vars, err ->
            if (err != null) {
                node.setErrorMessage(err.message ?: message("stack.expand.failed", scope.name))
                return@whenComplete
            }
            val list = XValueChildrenList()
            // Filter noisy compiler vtable debug symbols in Static scope while keeping real statics
            val filtered = if (scope.name.contains("Static", ignoreCase = true)) {
                vars.filterNot { it.name.contains("::{vtable}") }
            } else {
                vars
            }
            filtered.forEach { v ->
                list.add(ProbeRsNamedValue(dapClient, scope.variablesReference, v))
            }
            node.addChildren(list, true)
        }
    }
}

class ProbeRsNamedValue(
    private val dapClient: ProbeRsDapClient,
    private val parentVariablesReference: Int,
    private val variable: DapVariable
) : XNamedValue(variable.name) {

    override fun computePresentation(node: XValueNode, place: XValuePlace) {
        val hasChildren = variable.variablesReference > 0
        val icon = when {
            variable.type?.contains("Register", ignoreCase = true) == true -> ProbeIcons.RegisterBitfield
            hasChildren -> AllIcons.Debugger.Value
            else -> AllIcons.Debugger.Db_primitive
        }
        val formattedValue = MultiRadixFormatter.enrichNumericDisplay(RustStackPolicy.valueSummary(variable.value), variable.type)
        node.setPresentation(icon, variable.type, formattedValue, hasChildren)
    }

    override fun computeChildren(node: XCompositeNode) {
        if (variable.variablesReference <= 0) {
            node.addChildren(XValueChildrenList.EMPTY, true)
            return
        }
        dapClient.variables(variable.variablesReference).whenComplete { children, err ->
            if (err != null) {
                node.setErrorMessage(err.message ?: message("stack.children.failed"))
                return@whenComplete
            }
            val list = XValueChildrenList()
            children.forEach { child ->
                list.add(ProbeRsNamedValue(dapClient, variable.variablesReference, child))
            }
            node.addChildren(list, true)
        }
    }

    override fun getEvaluationExpression(): String? = variable.evaluateName ?: variable.name

    override fun getModifier(): XValueModifier? {
        if (!dapClient.capabilities.supportsSetVariable || parentVariablesReference <= 0) return null
        return object : XValueModifier() {
            override fun getInitialValueEditorText(): String = variable.value

            override fun setValue(expression: XExpression, callback: XModificationCallback) {
                dapClient.setVariable(parentVariablesReference, variable.name, expression.expression.trim())
                    .whenComplete { _, err ->
                        ApplicationManager.getApplication().invokeLater {
                            if (err != null) {
                                callback.errorOccurred(err.cause?.message ?: err.message ?: message("stack.set.failed"))
                            } else {
                                callback.valueModified()
                            }
                        }
                    }
            }
        }
    }
}

class ProbeRsDebuggerEvaluator(
    private val dapClient: ProbeRsDapClient,
    private val frameId: Int
) : XDebuggerEvaluator() {

    override fun evaluate(
        expression: String,
        callback: XEvaluationCallback,
        expressionPosition: XSourcePosition?
    ) {
        val trimmed = expression.trim()
        if (trimmed.isEmpty()) {
            callback.errorOccurred(message("stack.empty.expression"))
            return
        }
        dapClient.evaluate(trimmed, frameId, context = "watch").whenComplete { res, err ->
            if (err != null) {
                callback.errorOccurred(err.cause?.message ?: err.message ?: message("stack.eval.failed"))
            } else {
                val syntheticVar = DapVariable(
                    name = trimmed,
                    value = res.result,
                    type = res.type,
                    variablesReference = res.variablesReference,
                    evaluateName = trimmed,
                    memoryReference = res.memoryReference
                )
                callback.evaluated(ProbeRsNamedValue(dapClient, 0, syntheticVar))
            }
        }
    }
}

object MultiRadixFormatter {
    private val DEC_INT_REGEX = Regex("""^-?\d+$""")
    private val HEX_INT_REGEX = Regex("""^0[xX]([0-9a-fA-F_]+)$""")

    fun enrichNumericDisplay(rawValue: String, typeName: String?): String {
        val trimmed = rawValue.trim()
        if (DEC_INT_REGEX.matches(trimmed)) {
            val num = trimmed.toLongOrNull() ?: return rawValue
            if (num in 0..0xFFFF_FFFFL) {
                val hex = "0x" + num.toString(16).uppercase()
                val bin = if (num <= 0xFF) " | 0b" + num.toString(2).padStart(8, '0') else ""
                return "$trimmed  [$hex$bin]"
            }
        } else {
            val hexMatch = HEX_INT_REGEX.matchEntire(trimmed)
            if (hexMatch != null && typeName?.contains("Register", ignoreCase = true) != true) {
                val parsed = hexMatch.groupValues[1].replace("_", "").toULongOrNull(16) ?: return rawValue
                return "$trimmed  ($parsed)"
            }
        }
        return rawValue
    }
}
