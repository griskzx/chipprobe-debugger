package com.probers.debug.xdebug

import com.probers.debug.i18n.ChipProbeBundle.message
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.settings.XDebuggerSettingsManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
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
    internal val rawThreads: List<DapThread>,
    internal val activeThreadId: Int,
    internal val preloadedTopTrace: DapStackTraceResult? = null,
    resolver: RustSourceResolver = RustSourceResolver(""),
    preferUserOverInlineExternal: Boolean = true,
    forcedPromotedIndex: Int? = null
) : XSuspendContext() {

    private val stacks: Array<ProbeRsExecutionStack>
    private val activeStack: ProbeRsExecutionStack?

    init {
        val effectiveThreads = rawThreads.ifEmpty { listOf(DapThread(activeThreadId, message("debug.core", activeThreadId))) }
        stacks = effectiveThreads.map { thread ->
            val preloaded = if (thread.id == activeThreadId) preloadedTopTrace else null
            val forced = if (thread.id == activeThreadId) forcedPromotedIndex else null
            ProbeRsExecutionStack(
                dapClient = dapClient,
                thread = thread,
                initialTrace = preloaded,
                resolver = resolver,
                preferUserOverInlineExternal = preferUserOverInlineExternal,
                forcedPromotedIndex = forced
            )
        }.toTypedArray()
        activeStack = stacks.firstOrNull { it.threadId == activeThreadId } ?: stacks.firstOrNull()
    }

    override fun getActiveExecutionStack(): XExecutionStack? = activeStack
    override fun getExecutionStacks(): Array<out XExecutionStack> = stacks
}

class ProbeRsExecutionStack(
    private val dapClient: ProbeRsDapClient,
    private val thread: DapThread,
    initialTrace: DapStackTraceResult? = null,
    private val resolver: RustSourceResolver = RustSourceResolver(""),
    private val preferUserOverInlineExternal: Boolean = true,
    private val showLibraryFrames: () -> Boolean = {
        ApplicationManager.getApplication() == null ||
            XDebuggerSettingsManager.getInstance()?.dataViewSettings?.isShowLibraryStackFrames != false
    },
    private val forcedPromotedIndex: Int? = null,
    private val loadPage: (Int, Int) -> CompletableFuture<DapStackTraceResult> = { start, count ->
        dapClient.stackTracePage(thread.id, start, count)
    }
) : XExecutionStack("MCU ${thread.name}", AllIcons.Debugger.ThreadSuspended) {
    val threadId: Int get() = thread.id

    private data class Page(val displayed: List<ProbeRsStackFrame>, val nextOffset: Int?)
    private val pages = ConcurrentHashMap<Int, CompletableFuture<Page>>()
    private val totalFrames = initialTrace?.totalFrames?.takeIf { it > 0 }

    init {
        if (initialTrace != null) {
            pages[0] = CompletableFuture.completedFuture(mapPage(initialTrace, 0, 50))
        }
    }

    private fun mapPage(trace: DapStackTraceResult, offset: Int, requested: Int): Page {
        val frames = trace.stackFrames
        val sources = frames.map(resolver::source)
        val mapped = frames.mapIndexed { i, frame ->
            val source = sources[i]
            ProbeRsStackFrame(dapClient, thread.id, frame, source?.let { resolver.position(frame, it) }, source?.user == true)
        }.toMutableList()
        if (offset == 0) {
            val navigable = sources.mapIndexed { i, source -> source.takeIf { mapped[i].sourcePosition != null } }
            val preferred = when {
                forcedPromotedIndex != null && forcedPromotedIndex in mapped.indices &&
                    mapped[forcedPromotedIndex].sourcePosition != null -> forcedPromotedIndex
                else -> RustStackPolicy.preferredFrame(frames, navigable, preferUserOverInlineExternal)
            }
            if (preferred > 0) mapped.add(0, mapped.removeAt(preferred))
        }
        val next = offset + frames.size
        val total = trace.totalFrames?.takeIf { it > 0 } ?: totalFrames
        val more = frames.isNotEmpty() && (total?.let { next < it } ?: (frames.size == requested))
        return Page(mapped, next.takeIf { more })
    }

    override fun getTopFrame(): XStackFrame? =
        pages[0]?.takeUnless { it.isCompletedExceptionally }?.getNow(null)?.displayed?.firstOrNull()

    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
        val includeLibraries = showLibraryFrames()
        fun deliver(offset: Int, skip: Int) {
            if (container.isObsolete) return
            val pageFuture = pages.computeIfAbsent(offset) {
                val count = totalFrames?.minus(offset)?.coerceIn(1, 64) ?: 64
                loadPage(offset, count).thenApplyAsync { mapPage(it, offset, count) }
            }
            pageFuture.whenComplete { page, error ->
                if (container.isObsolete) return@whenComplete
                if (error != null) {
                    pages.remove(offset, pageFuture)
                    container.errorOccurred(error.message ?: message("stack.read.failed"))
                    return@whenComplete
                }
                val visible = page.displayed.filterIndexed { i, frame ->
                    includeLibraries || (offset == 0 && i == 0) || frame.isUser
                }
                val batch = visible.drop(skip)
                if (batch.isNotEmpty() || page.nextOffset == null) {
                    container.addStackFrames(batch, page.nextOffset == null)
                }
                page.nextOffset?.let { deliver(it, (skip - visible.size).coerceAtLeast(0)) }
            }
        }
        deliver(0, firstFrameIndex)
    }
}

class ProbeRsStackFrame(
    private val dapClient: ProbeRsDapClient,
    val threadId: Int,
    val dapFrame: DapStackFrame,
    private val resolvedPosition: XSourcePosition? = null,
    val isUser: Boolean = false
) : XStackFrame() {

    private val evaluator by lazy { ProbeRsDebuggerEvaluator(dapClient, dapFrame.id) }

    override fun getSourcePosition(): XSourcePosition? = resolvedPosition

    override fun getEvaluator(): XDebuggerEvaluator = evaluator

    override fun getEqualityObject(): Any = "${threadId}:${dapFrame.id}:${dapFrame.name}"

    override fun customizePresentation(component: ColoredTextContainer) {
        val fnAttrs = if (isUser) {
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
