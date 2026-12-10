package com.probers.debug.console

/** A terminal string filter. Each physical stream owns its own escape state. */
internal class TerminalTextFilter(private val keepSgr: Boolean = false) {
    private enum class State { TEXT, ESCAPE, ESCAPE_INTERMEDIATE, CSI, STRING, STRING_ESCAPE }
    private var state = State.TEXT
    private val parameters = StringBuilder()
    private var validSgr = false

    fun accept(chunk: String): String = buildString(chunk.length) {
        for (ch in chunk) {
            // A truncated terminal sequence must not consume subsequent diagnostic lines.
            if (ch == '\n' || ch == '\r') {
                state = State.TEXT
                append(ch)
                continue
            }
            when (state) {
                State.TEXT -> when (ch) {
                    ESC -> state = State.ESCAPE
                    '\u009B' -> beginCsi()
                    '\u0090', '\u0098', '\u009D', '\u009E', '\u009F' -> state = State.STRING
                    '\t' -> append(ch)
                    else -> if (ch >= ' ' && ch !in '\u007F'..'\u009F') append(ch)
                }
                State.ESCAPE -> when (ch) {
                    '[' -> beginCsi()
                    ']', 'P', 'X', '^', '_' -> state = State.STRING
                    in ' '..'/' -> state = State.ESCAPE_INTERMEDIATE
                    ESC -> Unit
                    else -> state = State.TEXT
                }
                State.ESCAPE_INTERMEDIATE -> when {
                    ch == ESC -> state = State.ESCAPE
                    ch !in ' '..'/' -> state = State.TEXT
                }
                State.CSI -> when {
                    ch in '@'..'~' -> {
                        if (keepSgr && validSgr && ch == 'm') append(ESC).append('[').append(parameters).append('m')
                        state = State.TEXT
                    }
                    ch == ESC -> state = State.ESCAPE
                    ch == '\u009B' -> beginCsi()
                    ch == '\u0018' || ch == '\u001A' -> state = State.TEXT
                    ch in '0'..'9' || ch == ';' || ch == ':' -> {
                        if (parameters.length < 128) parameters.append(ch) else validSgr = false
                    }
                    else -> validSgr = false
                }
                State.STRING, State.STRING_ESCAPE -> state = when {
                    ch == '\u0007' || ch == '\u009C' || (state == State.STRING_ESCAPE && ch == '\\') -> State.TEXT
                    ch == ESC -> State.STRING_ESCAPE
                    else -> State.STRING
                }
            }
        }
    }

    private fun beginCsi() {
        state = State.CSI
        parameters.setLength(0)
        validSgr = true
    }

    companion object {
        private const val ESC = '\u001B'

        fun plainText(text: String): String = TerminalTextFilter().accept(text)
    }
}
