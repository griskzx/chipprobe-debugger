package com.probers.debug.xdebug

import com.probers.debug.dap.DapStackFrame
import com.probers.debug.dap.DapStoppedEvent
import java.io.File

internal object RustStackPolicy {
    private val toolchainPath = Regex("""^(?:[A-Z]:)?/rustc/[^/]+/|(?:^|/)(?:rustc/[^/]+/library/|rustlib/src/rust/library/|intellij-rust/stdlib(?:-local-copy)?/[^/]+/)""", RegexOption.IGNORE_CASE)
    // Match both standard Cargo cache/build paths and Cargo trim-paths remapped prefixes
    // (/cargo/registry/src, /cargo/git/checkouts, /cargo/build-dir, index.crates.io-<hash>).
    private val dependencyOrGeneratedPath = Regex("""(?:^|/)(?:\.?cargo/(?:registry/src|git/checkouts|build-dir)/|index\.crates\.io-[0-9a-f]+/|target/(?:[^/]+/)*build/(?:[^/]+/){1,2}out/)""", RegexOption.IGNORE_CASE)
    private val numericMacros = Regex("""/core/src/num/[^/]+_macros\.rs$""", RegexOption.IGNORE_CASE)
    private val macroDefinition = Regex("""\bmacro_rules\s*!|\bmacro\s+\w+""")
    private val summaryTokens = Regex(""""(?:\\.|[^"\\])*"|(?:\\r\\n|\\n|\\t|\s)+""")
    private val controlWhitespace = Regex("""[\r\n\t]+""")
    private val executorPath = Regex("""(?:^|/)embassy-executor(?:-\d[^/]*)?/""")
    private val waitInstruction = Regex("\\basm!\\s*\\(\\s*\"wfe\"", RegexOption.IGNORE_CASE)

    fun isToolchain(path: String?) = path != null && toolchainPath.containsMatchIn(path.replace('\\', '/'))

    fun isDependencyOrGenerated(path: String?) = path != null && dependencyOrGeneratedPath.containsMatchIn(path.replace('\\', '/'))

    fun isExternalLibrary(path: String?) = isToolchain(path) || isDependencyOrGenerated(path)

    fun isInline(frame: DapStackFrame) = frame.name.endsWith(" #[inline]")

    /** Inspect the file as plain text, without asking VFS/PSI to parse a Rust macro. */
    fun blocksSource(file: File): Boolean {
        val path = file.invariantSeparatorsPath
        if (!isToolchain(path)) return false
        if (numericMacros.containsMatchIn(path)) return true
        if (file.extension != "rs" || file.length() <= 150 * 1024) return false
        if (file.nameWithoutExtension.contains("macro", ignoreCase = true)) return true
        return runCatching { file.useLines { lines -> lines.any(macroDefinition::containsMatchIn) } }.getOrDefault(true)
    }

    fun preferredFrame(
        frames: List<DapStackFrame>,
        root: String,
        preferUserOverInlineExternal: Boolean = true
    ): Int {
        val resolver = RustSourceResolver(root)
        return preferredFrame(frames, frames.map(resolver::source), preferUserOverInlineExternal)
    }

    fun preferredFrame(
        frames: List<DapStackFrame>,
        resolved: List<RustSourceResolver.Source?>,
        preferUserOverInlineExternal: Boolean = true
    ): Int {
        val top = frames.firstOrNull() ?: return 0
        val source = resolved.firstOrNull()
        if (source == null) return resolved.indexOfFirst { it?.user == true }.coerceAtLeast(0)
        if (source.user || !preferUserOverInlineExternal || !isInline(top)) return 0
        for (index in 1 until frames.size) {
            if (resolved.getOrNull(index)?.user == true) return index
            if (!isInline(frames[index])) break
        }
        return 0
    }

    /**
     * Checks whether the active execution frame chain (top inline frames through the first
     * physical frame) is inside Embassy's idle/polling loop rather than a user task activation.
     */
    fun isAtExecutorWait(frames: List<DapStackFrame>): Boolean {
        if (frames.isEmpty()) return false
        val firstPhysical = frames.indexOfFirst { !isInline(it) }.let { if (it < 0) frames.lastIndex else it }
        for (index in 0..firstPhysical) {
            if (atExecutorWait(frames[index])) return true
        }
        return false
    }

    fun atExecutorWait(frame: DapStackFrame): Boolean {
        val path = frame.source?.path?.replace('\\', '/') ?: return false
        if (!executorPath.containsMatchIn(path)) return false
        if (frame.name.contains("SyncExecutor::poll")) return true
        if (!path.endsWith("/cortex_m.rs") || !frame.name.contains("Executor::run") || frame.line < 1) return false
        return runCatching {
            File(path).useLines { lines ->
                val line = lines.elementAtOrNull(frame.line - 1)?.trim().orEmpty()
                waitInstruction.containsMatchIn(line) || line == "self.inner.poll();"
            }
        }.getOrDefault(false)
    }

    fun valueSummary(raw: String): String {
        val value = raw.trim()
        val composite = value.any { it in "[{(" }
        if (!controlWhitespace.containsMatchIn(value) && !(composite && '\\' in value)) return value
        return summaryTokens.replace(value) { token ->
            val text = token.value
            when {
                text.startsWith('"') -> text.replace(controlWhitespace, " ")
                !composite && '\\' in text -> text
                value.getOrNull(token.range.first - 1) == '[' || value.getOrNull(token.range.last + 1) == ']' -> ""
                else -> " "
            }
        }
    }

    fun frameLabel(name: String): String {
        if (name.length <= 48) return name
        // Only collapse complete angle-bracket groups: closures, qualification and #[inline] remain visible.
        var depth = 0
        var opening = 0
        val short = buildString {
            name.forEachIndexed { index, ch ->
                when {
                    ch == '<' -> {
                        if (depth == 0) opening = index
                        depth++
                    }
                    ch == '>' && depth > 0 -> {
                        depth--
                        if (depth == 0) append("<…>")
                    }
                    depth == 0 -> append(ch)
                }
            }
            if (depth > 0) append(name.substring(opening))
        }
        return if (short.length <= 64) short else short.take(23) + "…" + short.takeLast(40)
    }
}

/**
 * probe-rs allocates fresh DAP frame IDs on every stop. Identify the physical activation by its
 * symbol and its unwound caller's return PC, which remains stable while that activation is live.
 */
internal data class StepOutPlan(
    val threadId: Int,
    private val origin: DapStackFrame,
    private val caller: DapStackFrame,
    private val activationsAtThisCallSite: Int,
    val requestsSent: Int = 1,
    private val lastPc: Long? = codeAddress(origin.instructionPointerReference)
) {
    fun retry(event: DapStoppedEvent, frames: List<DapStackFrame>): StepOutPlan? {
        if (requestsSent >= 8 || event.threadId != threadId || !event.reason.equals("step", true) ||
            event.hitBreakpointIds.isNotEmpty()) return null
        val top = frames.firstOrNull() ?: return null
        val currentPc = codeAddress(top.instructionPointerReference)
        // Abort retrying if probe-rs failed to advance PC (for instance on a noreturn function).
        if (currentPc != null && lastPc != null && currentPc == lastPc) return null
        val physical = frames.filterNot(RustStackPolicy::isInline)
        if (countActivations(physical, origin, caller) != activationsAtThisCallSite) return null
        val insideLibrary = RustStackPolicy.isExternalLibrary(top.source?.path)
        if (!sameFunction(top, origin) && !(insideLibrary && (requestsSent > 1 || RustStackPolicy.isInline(top)))) return null
        return copy(requestsSent = requestsSent + 1, lastPc = currentPc ?: lastPc)
    }

    /**
     * probe-rs 0.32 debug_info::unwind_program_counter_register reports (saved LR - 2) & !1
     * for a Thumb caller. The real continuation is the next halfword. Never apply the
     * Thumb unwind rule to other architectures or to exception-return pseudo frames.
     */
    fun thumbReturnAddress(targetTriple: String): Long? {
        if (!targetTriple.startsWith("thumbv") || activationsAtThisCallSite != 1 ||
            caller.source?.path == null || caller.line < 1) return null
        val pc = codeAddress(caller.instructionPointerReference) ?: return null
        return if (pc in 2L..0xfffffffCL && pc % 2 == 0L) pc + 2 else null
    }

    companion object {
        fun codeAddress(raw: String?): Long? = raw?.let {
            if (it.startsWith("0x", true)) it.drop(2).toLongOrNull(16) else it.toLongOrNull()
        }

        fun followsThumbCall(bytes: ByteArray): Boolean {
            if (bytes.size != 4) return false
            fun halfword(i: Int) = (bytes[i].toInt() and 255) or ((bytes[i + 1].toInt() and 255) shl 8)
            val first = halfword(0)
            val last = halfword(2)
            return ((first and 0xf800) == 0xf000 && (last and 0xd000) == 0xd000) || (last and 0xff87) == 0x4780
        }
        private fun sameFunction(a: DapStackFrame, b: DapStackFrame) = a.name == b.name && a.source?.path == b.source?.path

        private fun countActivations(physical: List<DapStackFrame>, origin: DapStackFrame, caller: DapStackFrame): Int =
            physical.zipWithNext().count { (here, parent) ->
                sameFunction(here, origin) && sameFunction(parent, caller) &&
                    parent.instructionPointerReference == caller.instructionPointerReference
            }

        fun start(
            threadId: Int,
            frames: List<DapStackFrame>,
            root: String,
            resolver: RustSourceResolver = RustSourceResolver(root),
            selectedFrame: DapStackFrame? = null
        ): StepOutPlan? {
            val sources = frames.map(resolver::source)
            val preferred = if (selectedFrame == null) RustStackPolicy.preferredFrame(frames, sources)
                else frames.indexOfFirst { it.id == selectedFrame.id }.takeIf { it >= 0 } ?: return null
            val selected = frames.getOrNull(preferred)
            // When stepping out of an inlined user function, stay on native DWARF inline stepOut
            // instead of skipping past its enclosing physical caller (which may even be noreturn).
            if (selected != null && RustStackPolicy.isInline(selected) && (selectedFrame != null || sources.getOrNull(preferred)?.user == true)) {
                return null
            }
            val physical = frames.drop(preferred).filterNot(RustStackPolicy::isInline)
            val from = physical.firstOrNull() ?: return null
            val caller = physical.getOrNull(1)?.takeIf { it.instructionPointerReference != null } ?: return null
            return StepOutPlan(threadId, from, caller, countActivations(physical, from, caller))
        }

        /** Targets the direct physical caller of frames[0] when escaping an accidentally entered non-inline callee. */
        fun forPhysicalCallee(threadId: Int, frames: List<DapStackFrame>): StepOutPlan? {
            val top = frames.firstOrNull() ?: return null
            if (RustStackPolicy.isInline(top)) return null
            val physical = frames.filterNot(RustStackPolicy::isInline)
            val from = physical.firstOrNull() ?: return null
            val caller = physical.getOrNull(1)?.takeIf { it.instructionPointerReference != null } ?: return null
            return StepOutPlan(threadId, from, caller, countActivations(physical, from, caller))
        }
    }
}
