package com.probers.debug.console

import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key

/** Convert embedded terminal output into append-only IDE console records. */
internal class ConsoleStreamDecoder(
    private val classify: Boolean = false,
    private val decodeAnsi: (String, Key<*>, AnsiEscapeDecoder.ColoredTextAcceptor) -> Unit = AnsiEscapeDecoder()::escapeText
) {
    private val terminal = TerminalTextFilter(keepSgr = true)
    private val line = StringBuilder()
    private var carriageReturn = false

    @Synchronized
    fun emit(text: String, output: (String, Key<*>) -> Unit) {
        for (ch in terminal.accept(text)) {
            when {
                ch == '\n' -> {
                    write(line.toString() + '\n', output)
                    line.setLength(0)
                    carriageReturn = false
                }
                ch == '\r' -> carriageReturn = true
                else -> {
                    // A bare CR rewrites a progress row. Keep its completed text, not its old fragments.
                    if (carriageReturn) {
                        line.setLength(0)
                        carriageReturn = false
                    }
                    line.append(ch)
                }
            }
        }
        if (line.length >= 32_768 && !carriageReturn) {
            write(line.toString(), output)
            line.setLength(0)
        }
    }

    @Synchronized
    fun finish(output: (String, Key<*>) -> Unit) {
        if (line.isNotEmpty()) write(line.toString(), output)
        line.setLength(0)
        carriageReturn = false
    }

    private fun write(text: String, output: (String, Key<*>) -> Unit) {
        val plain = if (classify) TerminalTextFilter.plainText(text) else ""
        val hasForeground = classify && foreground.containsMatchIn(text)
        val base = if (classify && !hasForeground && failure.containsMatchIn(plain)) ProcessOutputTypes.STDERR
            else ProcessOutputTypes.STDOUT
        val style = if (classify && !hasForeground && base == ProcessOutputTypes.STDOUT) status.find(plain) else null
        val colored = if (style != null) {
            // Supply a severity color for adapters that emit plain progress/severity labels.
            val label = style.groups[1]!!
            val color = if (label.value.startsWith("warn", true)) 33 else 32
            plain.substring(0, label.range.first) + "\u001B[${color}m" + label.value + "\u001B[0m" +
                plain.substring(label.range.last + 1)
        } else text
        decodeAnsi(colored, base) { chunk, attributes -> output(chunk, attributes) }
    }

    companion object {
        private val timedPrefix = """^\s*(?:\d{4}-\d\d-\d\dT\S+\s+)?"""
        private val failure = Regex(
            timedPrefix + """(?:(?:\[)?(?:error(?:\[E\d+])?|fatal)(?=[:\]\s]|$)|caused by:|(?:thread .+ )?panicked at\b)""",
            RegexOption.IGNORE_CASE
        )
        private val status = Regex(timedPrefix + """(WARN(?:ING)?|Finished|Compiling|Checking|Erasing|Programming|Flashing)(?=[:\s]|$)""",
            RegexOption.IGNORE_CASE)
        private val foreground = Regex("""\x1B\[(?:[\d:]*;)*(?:3[0-8]|9[0-7])(?=[;:m])""")
    }
}
