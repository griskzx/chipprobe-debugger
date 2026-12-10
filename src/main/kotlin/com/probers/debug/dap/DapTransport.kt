package com.probers.debug.dap

import com.probers.debug.i18n.ChipProbeBundle.message
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thread-safe, UTF-8 byte-accurate Debug Adapter Protocol (DAP) wire transport
 * using `Content-Length: <bytes>\r\n\r\n<json>` framing.
 */
class DapTransport(
    inputStream: InputStream,
    private val outputStream: OutputStream,
    private val onEvent: (eventName: String, body: JsonObject?) -> Unit,
    private val onClosed: (Throwable?) -> Unit = {}
) : Closeable {

    private val gson = Gson()
    private val input = BufferedInputStream(inputStream)
    private val writerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "probe-rs-dap-writer").apply { isDaemon = true }
    }
    private val seqGenerator = AtomicInteger(1)
    private val pendingRequests = ConcurrentHashMap<Int, CompletableFuture<RawDapResponse>>()
    private val closed = AtomicBoolean(false)
    private var readerThread: Thread? = null

    fun start() {
        check(readerThread == null) { message("dap.duplicate") }
        readerThread = Thread({ readLoop() }, "probe-rs-dap-reader").apply {
            isDaemon = true
            start()
        }
    }

    fun sendRequest(command: String, arguments: Any? = null): CompletableFuture<JsonObject> =
        sendRequest(command, arguments, when (command) {
            "launch", "attach" -> 60_000
            "restart" -> 30_000
            "disconnect" -> 3_000
            else -> 15_000
        })

    internal fun sendRequest(command: String, arguments: Any?, timeoutMillis: Long): CompletableFuture<JsonObject> {
        val future = CompletableFuture<RawDapResponse>()
        if (closed.get()) {
            future.completeExceptionally(IOException(message("dap.closed")))
            return future.thenApply { JsonObject() }
        }

        val seq = seqGenerator.getAndIncrement()
        pendingRequests[seq] = future
        future.completeOnTimeout(null, timeoutMillis, TimeUnit.MILLISECONDS)
        future.whenComplete { _, _ -> pendingRequests.remove(seq, future) }

        val envelope = JsonObject().apply {
            addProperty("seq", seq)
            addProperty("type", "request")
            addProperty("command", command)
            if (arguments is JsonElement) {
                add("arguments", arguments)
            } else if (arguments != null) {
                add("arguments", gson.toJsonTree(arguments))
            }
        }

        val payloadJson = gson.toJson(envelope)
        try {
            writerExecutor.execute {
                if (future.isDone) return@execute
                try {
                    writeFrame(payloadJson)
                } catch (t: Throwable) {
                    pendingRequests.remove(seq)?.completeExceptionally(t)
                }
            }
        } catch (t: Throwable) {
            pendingRequests.remove(seq)
            future.completeExceptionally(t)
        }

        return future.thenApply { raw ->
            if (raw == null) throw java.util.concurrent.TimeoutException(
                message("tier1.dap.timeout", command, timeoutMillis / 1000.0))
            if (!raw.success) {
                val detail = raw.message
                    ?: raw.body?.takeIf { it.isJsonObject }?.asJsonObject?.get("error")?.toString()
                    ?: message("dap.unknown")
                throw DapRequestException(command, detail)
            }
            when {
                raw.body == null || raw.body.isJsonNull -> JsonObject()
                raw.body.isJsonObject -> raw.body.asJsonObject
                else -> JsonObject().apply { add("value", raw.body) }
            }
        }
    }

    fun sendRequestBlocking(command: String, arguments: Any? = null, timeoutMs: Long = 15_000L): JsonObject =
        sendRequest(command, arguments, timeoutMs).get(timeoutMs, TimeUnit.MILLISECONDS)

    private fun writeFrame(jsonPayload: String) {
        val payloadBytes = jsonPayload.toByteArray(StandardCharsets.UTF_8)
        val headerBytes = "Content-Length: ${payloadBytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        outputStream.write(headerBytes)
        outputStream.write(payloadBytes)
        outputStream.flush()
    }

    private fun readLoop() {
        var failure: Throwable? = null
        try {
            while (!closed.get()) {
                val frameJson = readNextFrame() ?: break
                dispatchMessage(frameJson)
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                failure = t
            }
        } finally {
            shutdownInternal(failure)
        }
    }

    private fun readNextFrame(): String? {
        var contentLength = -1
        while (true) {
            val line = readAsciiHeaderLine() ?: return null
            if (line.isEmpty()) {
                if (contentLength >= 0) break
                continue
            }
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val name = line.substring(0, colonIdx).trim()
                val value = line.substring(colonIdx + 1).trim()
                if (name.equals("Content-Length", ignoreCase = true)) {
                    contentLength = value.toIntOrNull()
                        ?: throw IOException(message("dap.length", line))
                }
            }
        }

        val bodyBytes = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(bodyBytes, offset, contentLength - offset)
            if (read < 0) {
                throw EOFException(message("dap.eof", offset, contentLength))
            }
            offset += read
        }
        return String(bodyBytes, StandardCharsets.UTF_8)
    }

    private fun readAsciiHeaderLine(): String? {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buf.size() == 0) return null
                break
            }
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                buf.write(b)
            }
        }
        return buf.toString(StandardCharsets.US_ASCII.name())
    }

    private fun dispatchMessage(jsonText: String) {
        val rootElement: JsonElement = JsonParser.parseString(jsonText)
        if (!rootElement.isJsonObject) return
        val obj = rootElement.asJsonObject
        when (obj.get("type")?.asString) {
            "response" -> {
                val requestSeq = obj.get("request_seq")?.asInt ?: return
                val resp = RawDapResponse(
                    seq = obj.get("seq")?.asInt ?: 0,
                    requestSeq = requestSeq,
                    success = obj.get("success")?.asBoolean ?: false,
                    command = obj.get("command")?.asString ?: "",
                    message = obj.get("message")?.takeIf { !it.isJsonNull }?.asString,
                    body = obj.get("body")
                )
                pendingRequests.remove(requestSeq)?.complete(resp)
            }
            "event" -> {
                val eventName = obj.get("event")?.asString ?: return
                val body = obj.get("body")?.takeIf { it.isJsonObject }?.asJsonObject
                try {
                    onEvent(eventName, body)
                } catch (_: Throwable) {
                    // Isolate UI/listener exceptions from killing the reader thread
                }
            }
        }
    }

    // Signal EOF to the server while the DAP reader can still drain its final output.
    internal fun closeWriter() {
        writerExecutor.shutdownNow()
        try {
            outputStream.close()
        } catch (_: IOException) {
            // The peer may have closed its end first.
        }
    }

    private fun shutdownInternal(cause: Throwable?) {
        if (closed.compareAndSet(false, true)) {
            closeWriter()
            val cancelError = cause ?: IOException(message("dap.session.closed"))
            for ((seq, fut) in pendingRequests) {
                if (pendingRequests.remove(seq, fut)) {
                    fut.completeExceptionally(cancelError)
                }
            }
            try {
                input.close()
            } catch (_: Throwable) {
            }
            onClosed(cause)
        }
    }

    override fun close() {
        shutdownInternal(null)
    }
}
