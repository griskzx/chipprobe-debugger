package com.probers.debug.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DapTimeoutTest {
    @Test
    fun missingReplyTimesOutAndTransportCloseFailsPendingRequests() {
        val reader = PipedInputStream()
        PipedOutputStream(reader).use { server ->
            DapTransport(reader, ByteArrayOutputStream(), { _, _ -> }).use { transport ->
                transport.start()
                val timedOut = transport.sendRequest("initialize", null, 80)
                try {
                    timedOut.get(2, TimeUnit.SECONDS)
                    error("Expected timeout")
                } catch (e: ExecutionException) {
                    assertTrue(e.cause is TimeoutException)
                }
                val later = transport.sendRequest("configurationDone")
                val json = """{"type":"response","seq":50,"request_seq":2,"success":true,"body":{"ready":true}}"""
                server.write("Content-Length: ${json.length}\r\n\r\n$json".toByteArray())
                assertEquals(true, later.get(2, TimeUnit.SECONDS).get("ready").asBoolean)
                val pending = transport.sendRequest("pause")
                transport.close()
                assertTrue(pending.isCompletedExceptionally)
            }
        }
    }
}
