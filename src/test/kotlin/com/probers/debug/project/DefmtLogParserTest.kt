package com.probers.debug.project

import com.probers.debug.model.DefmtLogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DefmtLogParserTest {
    @Test
    fun parsesTimestampAndLevelFromColoredRttLine() {
        val raw = "0.000123 \u001b[32;1mINFO \u001b[0m Hello world\r\n"
        val line = DefmtLogParser.parseLine(raw)
        assertEquals(raw, line.rawText)
        assertEquals("0.000123", line.timestamp)
        assertEquals(DefmtLogLevel.INFO, line.level)
        assertEquals("Hello world", line.message)
        assertNull(line.sourceFile)
    }

    @Test
    fun parsesEveryBracketedLevelAndInlineSource() {
        for (level in DefmtLogLevel.entries.filterNot { it == DefmtLogLevel.UNKNOWN }) {
            val line = DefmtLogParser.parseLine("[$level] read (port 2) (src/main.rs:42)")
            assertEquals(level, line.level)
            assertEquals("read (port 2)", line.message)
            assertEquals("src/main.rs", line.sourceFile)
            assertEquals(42, line.sourceLine)
            assertNull(line.timestamp)
        }
    }

    @Test
    fun locatesContinuationInWindowsProjectWithSpaces() {
        val raw = """  └─ app::main @ E:\firmware demo\src\main.rs:42"""
        val line = DefmtLogParser.parseLine(raw)
        assertEquals("app::main", line.modulePath)
        assertEquals("""E:\firmware demo\src\main.rs""", line.sourceFile)
        assertEquals(42, line.sourceLine)
        assertEquals(DefmtLogLevel.UNKNOWN, line.level)
        assertEquals(raw, line.message)
    }

    @Test
    fun inlineWindowsLocationKeepsParenthesizedDirectoriesAndMessage() {
        val parsed = DefmtLogParser.parseLine("""<time> [INFO ] hello (board) (D:\firmware (debug)\src\main.rs:41  )""")
        assertEquals("hello (board)", parsed.message)
        assertNull(parsed.timestamp)
        assertEquals(DefmtLogLevel.INFO, parsed.level)
        assertEquals("""D:\firmware (debug)\src\main.rs""", parsed.sourceFile)
        assertEquals(41, parsed.sourceLine)
        assertNull(DefmtLogParser.parseLine("[INFO] unknown (src/main.rs:0)").sourceFile)
    }

    @Test
    fun terminalHyperlinksKeepTheirVisibleText() {
        val raw = "[00:01:02.345] [WARN ] \u001b]8;;file:///source\u001b\\源文件\u001b]8;;\u0007"
        val line = DefmtLogParser.parseLine(raw)
        assertEquals("源文件", line.message)
        assertEquals(DefmtLogLevel.WARN, line.level)
        assertEquals("00:01:02.345", line.timestamp)
    }

    @Test
    fun preservesUnformattedAndMalformedInput() {
        for (raw in listOf("", "  waiting for INFO", "INFORMATION", "RTT (src/main.rs:9999999999999)")) {
            val line = DefmtLogParser.parseLine(raw)
            assertEquals(DefmtLogLevel.UNKNOWN, line.level)
            assertEquals(raw, line.message)
            assertNull(line.sourceFile)
            assertNull(line.sourceLine)
        }
    }
}
