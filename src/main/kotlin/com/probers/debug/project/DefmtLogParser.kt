package com.probers.debug.project

import com.probers.debug.console.TerminalTextFilter
import com.probers.debug.model.DefmtLogLevel
import com.probers.debug.model.ParsedLogLine

object DefmtLogParser {
    private const val time = """\d+(?::\d{2}){0,2}(?:\.\d+)?"""
    private const val level = "TRACE|DEBUG|INFO|WARN|ERROR"
    private val header = Regex(
        """^\s*(?:(?:\[($time)]|($time)|<time>)\s+)?(?:\[\s*($level)\s*]|($level)(?=\s|$))\s*""",
        RegexOption.IGNORE_CASE
    )
    private val source = Regex("""^(?:(\S+)\s+@\s+)?(.+):(\d+)$""")

    fun stripAnsi(text: String): String = TerminalTextFilter.plainText(text)

    fun parseLine(rawLine: String): ParsedLogLine {
        val text = stripAnsi(rawLine).trimEnd('\r', '\n')
        val prefix = header.find(text)
        val timestamp = prefix?.let { it.groups[1]?.value ?: it.groups[2]?.value }
        val severity = prefix?.let { it.groups[3]?.value ?: it.groups[4]?.value }
        val body = text.substring(prefix?.value?.length ?: 0)
        val trimmed = body.trim()
        val continuation = trimmed.startsWith("└─")
        // Work backwards so that parentheses in a directory name remain part of the path.
        var suffixStart = -1
        if (trimmed.endsWith(')')) {
            var depth = 0
            for (i in trimmed.indices.reversed()) {
                when (trimmed[i]) {
                    ')' -> depth++
                    '(' -> if (--depth == 0) {
                        suffixStart = i
                        break
                    }
                }
            }
        }
        val locationText = when {
            continuation -> trimmed.removePrefix("└─").trim()
            suffixStart >= 0 -> trimmed.substring(suffixStart + 1, trimmed.lastIndex)
            else -> ""
        }
        val location = source.matchEntire(locationText.trim())
        val line = location?.groupValues?.get(3)?.toIntOrNull()?.takeIf { it > 0 }
        val message = if (!continuation && line != null) trimmed.take(suffixStart).trimEnd() else body
        return ParsedLogLine(
            rawText = rawLine,
            level = severity?.let { DefmtLogLevel.valueOf(it.uppercase()) } ?: DefmtLogLevel.UNKNOWN,
            timestamp = timestamp,
            message = message,
            modulePath = location?.groups?.get(1)?.value.takeIf { line != null },
            sourceFile = location?.groups?.get(2)?.value.takeIf { line != null },
            sourceLine = line
        )
    }
}
