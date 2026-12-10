package com.probers.debug.console

import com.intellij.build.FilePosition
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.probers.debug.run.ProbeRsCargoBuildRunner
import java.io.InputStream
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleStreamDecoderTest {
    @Test
    fun stripsNonSgrCsiAndOscAcrossEveryChunkBoundary() {
        val controls = "\u001B[?25l\u001B[2K\u001B[K\u001B[1G\u001B[1A\u001B[?25h"
        val hyperlink = "\u001B]8;;file:///测试.rs\u001B\\源码\u001B]8;;\u0007"
        val input = "$controls$hyperlink\u009b2K\u001B[38;5;11m警告\u001B[0m\n"
        val colored = "源码\u001B[38;5;11m警告\u001B[0m\n"
        for (split in 0..input.length) {
            val filter = TerminalTextFilter(keepSgr = true)
            assertEquals(colored, filter.accept(input.take(split)) + filter.accept(input.drop(split)))
        }
        assertEquals("源码警告\n", TerminalTextFilter.plainText(input))
        assertEquals("before\nafter", TerminalTextFilter.plainText("before\u001B[?25\nafter"))
        assertEquals("before\nafter", TerminalTextFilter.plainText("before\u001B]unfinished\nafter"))
    }

    @Test
    fun keepsNormalForegroundForStderrWarningsAndProgressAndColorsRealFailures() {
        val decoded = mutableListOf<Pair<String, Key<*>>>()
        val stream = ConsoleStreamDecoder(classify = true) { text, key, out -> out.coloredTextAvailable(text, key) }
        val collect: (String, Key<*>) -> Unit = { text, type -> decoded.add(text to type) }
        stream.emit(" WA", collect)
        assertTrue(decoded.isEmpty())
        stream.emit("RN 降低 SWD 速率\n\u001B[1mFinished\u001B[0m in 1s\r", collect)
        stream.emit("\nProgramming 5%\r\u001B[2KProgramming 100%\nprobe-rs-debug: connected\nError: failure\n", collect)
        stream.emit("Caused by: 电源错误\nthread 'main' panicked at src/main.rs:1\nerror[E0308]: mismatched types\n", collect)
        stream.emit("FATAL unknown probe\n\u001B[35mError:\u001B[0m overridden color\nlast line", collect)
        stream.finish(collect)
        assertEquals(List(4) { ProcessOutputTypes.STDOUT } + List(5) { ProcessOutputTypes.STDERR } +
            List(2) { ProcessOutputTypes.STDOUT }, decoded.map { it.second })
        assertTrue(decoded[0].first.contains("\u001B[33mWARN\u001B[0m 降低 SWD 速率"))
        assertTrue(decoded[1].first.contains("\u001B[32mFinished\u001B[0m in 1s"))
        assertFalse(decoded.any { "5%" in it.first })
        assertTrue(decoded[2].first.contains("100%"))
        assertEquals("last line", decoded.last().first)
    }

    @Test
    fun diagnosticDetailsArePlainTextAndUtf8SurvivesSplitByteReads() {
        val bytes = "\u001B[?25l\u001B[38;5;11mwarning\u001B[0m: 中文路径\r\n\u001B]8;;file:///测试.rs\u001B\\测试.rs\u001B]8;;\u0007"
            .toByteArray(Charsets.UTF_8)
        val input = object : InputStream() {
            private var index = 0
            override fun read(): Int = if (index == bytes.size) -1 else bytes[index++].toInt() and 255
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                val one = read()
                if (one == -1) return -1
                buffer[offset] = one.toByte()
                return 1
            }
        }
        assertEquals("warning: 中文路径\n测试.rs", ProbeRsCargoBuildRunner.plainDiagnostic(input.reader(Charsets.UTF_8).readText()))
    }

}

class CargoDiagnosticDetailsTest : BasePlatformTestCase() {
    fun testBuildNodeKeepsWarningSeverityButItsDetailsArePlainNormalOutput() {
        val position = FilePosition(Path.of("测试.rs"), 0, 0, 0, 0)
        val detail = "\u001B[33mwarning\u001B[0m: 中文\n\u001B[2K源码"
        val buildId = Any()
        val (node, body) = ProbeRsCargoBuildRunner.compilerDiagnosticEvents(
            buildId, "warning: 中文", MessageEvent.Kind.WARNING, detail, position)
        assertEquals(MessageEvent.Kind.WARNING, (node as MessageEvent).kind)
        assertEquals(node.id, body.parentId)
        assertEquals(ProcessOutputType.STDOUT, (body as OutputBuildEvent).outputType)
        assertEquals("warning: 中文\n源码", body.message)
        val error = ProbeRsCargoBuildRunner.compilerDiagnosticEvents(
            buildId, "error: 中文", MessageEvent.Kind.ERROR, "\u001B[31merror\u001B[0m\u001B[?25h: 中文", position).single()
        assertEquals(MessageEvent.Kind.ERROR, (error as MessageEvent).kind)
        assertEquals("error: 中文", error.description)
    }
}
