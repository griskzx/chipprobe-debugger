package com.probers.debug.dap

import com.probers.debug.i18n.ChipProbeBundle.message
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.probers.debug.cli.ProbeRsCliService
import com.probers.debug.model.DebugSessionMode
import com.probers.debug.model.FlashEraseMode
import com.probers.debug.model.ProbeRsLaunchSettings
import com.probers.debug.model.RttDataFormat
import com.probers.debug.model.reflashesOnStart
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ProbeRsDapClient private constructor(
    private val process: Process?,
    inputStream: InputStream,
    outputStream: OutputStream
) : Closeable {

    private val listeners = CopyOnWriteArrayList<ProbeRsDapListener>()
    private val closed = AtomicBoolean(false)
    @Volatile
    var capabilities: DapCapabilities = DapCapabilities()
        private set
    @Volatile
    var lastServerErrorMessage: String? = null
        private set

    private val transport = DapTransport(
        inputStream = inputStream,
        outputStream = outputStream,
        onEvent = ::handleDapEvent,
        onClosed = { err ->
            listeners.forEach { it.onTransportClosed(err) }
        }
    )

    companion object {
        // probe-rs 0.32 restarts the core for every DAP launch, even with flashing disabled.
        internal fun launchCommand(settings: ProbeRsLaunchSettings): String =
            if (settings.mode == DebugSessionMode.LAUNCH) "launch" else "attach"

        fun spawnProcess(
            settings: ProbeRsLaunchSettings,
            extraEnv: Map<String, String> = emptyMap()
        ): ProbeRsDapClient {
            val workDir = settings.workingDirectory.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
            val mergedCustomEnv = LinkedHashMap<String, String>().apply {
                putAll(settings.envVars)
                putAll(extraEnv)
            }
            val effectiveEnv = ProbeRsCliService.buildEffectiveEnvironment(
                customEnv = mergedCustomEnv,
                passParentEnvs = settings.passParentEnvs
            )
            val resolvedExe = ProbeRsCliService.resolveExecutable(
                settings.probeRsExecutable.ifBlank { "probe-rs" },
                mergedCustomEnv,
                settings.passParentEnvs,
                workDir
            )
            if (File(resolvedExe).parent == null && !File(resolvedExe).isAbsolute) {
                throw java.io.IOException(message("exec.missing", resolvedExe))
            }
            val cmd = mutableListOf(
                resolvedExe,
                "dap-server"
            )
            val pb = ProcessBuilder(cmd)
            if (workDir != null) {
                pb.directory(workDir)
            }
            pb.environment().clear()
            pb.environment().putAll(effectiveEnv)
            val proc = pb.start()
            val client = ProbeRsDapClient(proc, proc.inputStream, proc.outputStream)
            Thread({
                try {
                    proc.errorStream.reader(StandardCharsets.UTF_8).use { reader ->
                        val buffer = CharArray(4096)
                        while (true) {
                            val size = reader.read(buffer)
                            if (size < 0) break
                            val chunk = String(buffer, 0, size)
                            client.listeners.forEach { it.onOutput("adapter-stderr", chunk) }
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "probe-rs-dap-stderr").apply {
                isDaemon = true
                start()
            }
            client.transport.start()
            return client
        }

        fun overStreams(inputStream: InputStream, outputStream: OutputStream): ProbeRsDapClient {
            val client = ProbeRsDapClient(null, inputStream, outputStream)
            client.transport.start()
            return client
        }

        /**
         * Converts IntelliJ forward-slash paths (`e:/probe-rs debug/...`) to OS-canonical paths
         * (`E:\probe-rs debug\...` on Windows) so DWARF paths inside ELF binaries match reliably.
         */
        fun normalizeSourcePathForDap(rawPath: String): String {
            if (rawPath.isBlank()) return rawPath
            return try {
                File(rawPath).canonicalPath
            } catch (_: Throwable) {
                val sepPath = rawPath.replace('/', File.separatorChar)
                if (File.separatorChar == '\\' && sepPath.length >= 2 && sepPath[1] == ':') {
                    sepPath[0].uppercaseChar() + sepPath.substring(1)
                } else {
                    sepPath
                }
            }
        }
    }

    fun addListener(listener: ProbeRsDapListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: ProbeRsDapListener) {
        listeners.remove(listener)
    }

    val isAlive: Boolean
        get() = !closed.get() && (process?.isAlive ?: true)

    fun initialize(): CompletableFuture<DapCapabilities> {
        val args = mapOf(
            "clientID" to "rustrover-probe-rs",
            "clientName" to "RustRover probe-rs Visual Debugger",
            "adapterID" to "probe-rs-debug",
            "linesStartAt1" to true,
            "columnsStartAt1" to true,
            "pathFormat" to "path",
            "supportsVariableType" to true,
            "supportsMemoryReferences" to true,
            "supportsReadMemoryRequest" to true,
            "supportsWriteMemoryRequest" to true,
            "supportsDisassembleRequest" to true,
            "supportsSteppingGranularity" to true,
            "supportsInstructionBreakpoints" to true
        )
        return transport.sendRequest("initialize", args).thenApply { body ->
            val caps = DapCapabilities(
                supportsConfigurationDoneRequest = body.bool("supportsConfigurationDoneRequest"),
                supportsFunctionBreakpoints = body.bool("supportsFunctionBreakpoints"),
                supportsConditionalBreakpoints = body.bool("supportsConditionalBreakpoints"),
                supportsHitConditionalBreakpoints = body.bool("supportsHitConditionalBreakpoints"),
                supportsEvaluateForHovers = body.bool("supportsEvaluateForHovers"),
                supportsSetVariable = body.bool("supportsSetVariable"),
                supportsRestartRequest = body.bool("supportsRestartRequest"),
                supportsReadMemoryRequest = body.bool("supportsReadMemoryRequest"),
                supportsWriteMemoryRequest = body.bool("supportsWriteMemoryRequest"),
                supportsDisassembleRequest = body.bool("supportsDisassembleRequest"),
                supportsSteppingGranularity = body.bool("supportsSteppingGranularity"),
                supportsInstructionBreakpoints = body.bool("supportsInstructionBreakpoints"),
                supportsDataBreakpoints = body.bool("supportsDataBreakpoints"),
                supportTerminateDebuggee = body.bool("supportTerminateDebuggee"),
                supportSuspendDebuggee = body.bool("supportSuspendDebuggee")
            )
            capabilities = caps
            caps
        }
    }

    fun launchOrAttach(settings: ProbeRsLaunchSettings): CompletableFuture<JsonObject> {
        val command = launchCommand(settings)
        val payload = buildLaunchPayload(settings)
        return transport.sendRequest(command, payload)
    }

    fun buildLaunchPayload(settings: ProbeRsLaunchSettings): JsonObject {
        return JsonObject().apply {
            if (settings.workingDirectory.isNotBlank()) {
                addProperty("cwd", normalizeSourcePathForDap(settings.workingDirectory))
            }
            addProperty("chip", settings.chip.trim())
            // `probe-rs dap-server` accepts `chipDescriptionPath` in SessionConfig JSON, whereas
            // free-form CLI flags in `probeRsExtraArgs` apply strictly to CLI subcommands.
            if (settings.chipDescriptionPath.isNotBlank()) {
                addProperty("chipDescriptionPath", normalizeSourcePathForDap(settings.chipDescriptionPath))
            }
            if (settings.probeSelector.isNotBlank()) {
                addProperty("probe", settings.probeSelector.trim())
            }
            addProperty("wireProtocol", settings.wireProtocol.dapValue)
            if (settings.speedKhz > 0) {
                addProperty("speed", settings.speedKhz)
            }
            val isLaunch = settings.mode == DebugSessionMode.LAUNCH
            addProperty("connectUnderReset", isLaunch && settings.connectUnderReset)
            if (settings.reflashesOnStart && settings.allowEraseAll) {
                addProperty("allowEraseAll", true)
            }
            addProperty("consoleLogLevel", settings.consoleLogLevel)

            if (isLaunch) {
                add("flashingConfig", JsonObject().apply {
                    addProperty("flashingEnabled", settings.flashingEnabled)
                    addProperty("haltAfterReset", settings.haltAfterReset)
                    if (settings.flashingEnabled) {
                        if (settings.flashEraseMode == FlashEraseMode.FULL_CHIP_ERASE) {
                            addProperty("fullChipErase", true)
                        }
                        if (settings.flashEraseMode == FlashEraseMode.RESTORE_UNWRITTEN) {
                            addProperty("restoreUnwrittenBytes", true)
                        }
                        if (settings.preverifyBeforeFlashing) {
                            addProperty("verifyBeforeFlashing", true)
                        }
                        if (settings.verifyAfterFlashing) {
                            addProperty("verifyAfterFlashing", true)
                        }
                    }
                })
            }

            val coreObj = JsonObject().apply {
                addProperty("coreIndex", settings.coreIndex)
                addProperty("catchHardfault", settings.catchHardfault)
                addProperty("catchReset", isLaunch && settings.catchReset)
                if (settings.programBinary.isNotBlank()) {
                    addProperty("programBinary", normalizeSourcePathForDap(settings.programBinary))
                }
                if (settings.svdFilePath.isNotBlank()) {
                    addProperty("svdFile", normalizeSourcePathForDap(settings.svdFilePath))
                }
                addProperty("rttEnabled", settings.rttEnabled)
                if (settings.rttEnabled && settings.rttChannels.isNotEmpty()) {
                    val formats = JsonArray()
                    for (ch in settings.rttChannels) {
                        formats.add(JsonObject().apply {
                            addProperty("channelNumber", ch.channelNumber)
                            addProperty("dataFormat", ch.dataFormat.dapValue)
                            addProperty("showTimestamps", ch.showTimestamps)
                            if (ch.dataFormat == RttDataFormat.DEFMT) {
                                addProperty("showLocation", true)
                                // Keep the message and its full DWARF path on the same searchable row.
                                val prefix = if (ch.showTimestamps) "{t} " else ""
                                addProperty("logFormat", prefix + "[{L}] {s} ({F}:{l})")
                            }
                        })
                    }
                    add("rttChannelFormats", formats)
                }
            }
            add("coreConfigs", JsonArray().apply { add(coreObj) })
        }
    }

    fun configurationDone(): CompletableFuture<JsonObject> =
        transport.sendRequest("configurationDone", emptyMap<String, Any>())

    fun setBreakpoints(
        sourcePath: String,
        breakpoints: List<DapSourceBreakpoint>
    ): CompletableFuture<List<DapBreakpointResult>> {
        val canonicalPath = normalizeSourcePathForDap(sourcePath)
        val args = JsonObject().apply {
            add("source", JsonObject().apply {
                addProperty("path", canonicalPath)
                addProperty("name", File(canonicalPath).name)
            })
            val arr = JsonArray()
            for (bp in breakpoints) {
                arr.add(JsonObject().apply {
                    addProperty("line", bp.line)
                    bp.column?.let { addProperty("column", it) }
                    bp.condition?.takeIf { it.isNotBlank() }?.let { addProperty("condition", it) }
                    bp.hitCondition?.takeIf { it.isNotBlank() }?.let { addProperty("hitCondition", it) }
                    bp.logMessage?.takeIf { it.isNotBlank() }?.let { addProperty("logMessage", it) }
                })
            }
            add("breakpoints", arr)
        }
        return transport.sendRequest("setBreakpoints", args).thenApply { parseBreakpointResults(it) }
    }

    fun setFunctionBreakpoints(
        breakpoints: List<DapFunctionBreakpoint>
    ): CompletableFuture<List<DapBreakpointResult>> {
        val arr = JsonArray()
        for (bp in breakpoints) {
            arr.add(JsonObject().apply {
                addProperty("name", bp.name)
                bp.condition?.takeIf { it.isNotBlank() }?.let { addProperty("condition", it) }
                bp.hitCondition?.takeIf { it.isNotBlank() }?.let { addProperty("hitCondition", it) }
            })
        }
        val args = JsonObject().apply { add("breakpoints", arr) }
        return transport.sendRequest("setFunctionBreakpoints", args).thenApply { parseBreakpointResults(it) }
    }

    fun setInstructionBreakpoints(
        instructionReferences: List<String>
    ): CompletableFuture<List<DapBreakpointResult>> {
        val arr = JsonArray()
        for (addr in instructionReferences) {
            arr.add(JsonObject().apply { addProperty("instructionReference", addr.trim()) })
        }
        val args = JsonObject().apply { add("breakpoints", arr) }
        return transport.sendRequest("setInstructionBreakpoints", args).thenApply { parseBreakpointResults(it) }
    }

    fun setDataBreakpoints(
        breakpoints: List<DapDataBreakpoint>
    ): CompletableFuture<List<DapBreakpointResult>> {
        val arr = JsonArray()
        for (bp in breakpoints) {
            arr.add(JsonObject().apply {
                addProperty("dataId", bp.dataId)
                bp.accessType?.let { addProperty("accessType", it) }
                bp.condition?.takeIf { it.isNotBlank() }?.let { addProperty("condition", it) }
            })
        }
        val args = JsonObject().apply { add("breakpoints", arr) }
        return transport.sendRequest("setDataBreakpoints", args).thenApply { parseBreakpointResults(it) }
    }

    fun continueExecution(threadId: Int = 0): CompletableFuture<JsonObject> =
        transport.sendRequest("continue", mapOf("threadId" to threadId))

    fun pause(threadId: Int = 0): CompletableFuture<JsonObject> =
        transport.sendRequest("pause", mapOf("threadId" to threadId))

    fun next(threadId: Int = 0, instructionGranularity: Boolean = false): CompletableFuture<JsonObject> =
        transport.sendRequest(
            "next",
            mapOf(
                "threadId" to threadId,
                "granularity" to if (instructionGranularity) "instruction" else "statement"
            )
        )

    fun stepIn(threadId: Int = 0, instructionGranularity: Boolean = false): CompletableFuture<JsonObject> =
        transport.sendRequest(
            "stepIn",
            mapOf(
                "threadId" to threadId,
                "granularity" to if (instructionGranularity) "instruction" else "statement"
            )
        )

    fun stepOut(threadId: Int = 0, instructionGranularity: Boolean = false): CompletableFuture<JsonObject> =
        transport.sendRequest(
            "stepOut",
            mapOf(
                "threadId" to threadId,
                "granularity" to if (instructionGranularity) "instruction" else "statement"
            )
        )

    fun restart(): CompletableFuture<JsonObject> =
        transport.sendRequest("restart", emptyMap<String, Any>())

    fun threads(): CompletableFuture<List<DapThread>> =
        transport.sendRequest("threads", emptyMap<String, Any>()).thenApply { body ->
            val arr = body.getAsJsonArray("threads") ?: return@thenApply emptyList()
            arr.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                DapThread(
                    id = o.int("id"),
                    name = o.str("name") ?: "Core ${o.int("id")}"
                )
            }
        }

    fun stackTracePage(threadId: Int, startFrame: Int = 0, levels: Int = 50): CompletableFuture<DapStackTraceResult> =
        transport.sendRequest(
            "stackTrace",
            mapOf("threadId" to threadId, "startFrame" to startFrame, "levels" to levels)
        ).thenApply { body ->
            val arr = body.getAsJsonArray("stackFrames")
            val frames = arr?.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val srcObj = o.get("source")?.takeIf { it.isJsonObject }?.asJsonObject
                DapStackFrame(
                    id = o.int("id"),
                    name = o.str("name") ?: "<unknown>",
                    source = srcObj?.let {
                        DapSource(
                            name = it.str("name"),
                            path = it.str("path"),
                            sourceReference = it.optInt("sourceReference")
                        )
                    },
                    line = o.int("line"),
                    column = o.int("column"),
                    instructionPointerReference = o.str("instructionPointerReference"),
                    presentationHint = o.str("presentationHint")
                )
            }.orEmpty()
            DapStackTraceResult(frames, body.optInt("totalFrames"))
        }

    fun stackTrace(threadId: Int, startFrame: Int = 0, levels: Int = 50): CompletableFuture<List<DapStackFrame>> =
        stackTracePage(threadId, startFrame, levels).thenApply { it.stackFrames }

    fun scopes(frameId: Int): CompletableFuture<List<DapScope>> =
        transport.sendRequest("scopes", mapOf("frameId" to frameId)).thenApply { body ->
            val arr = body.getAsJsonArray("scopes") ?: return@thenApply emptyList()
            arr.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                DapScope(
                    name = o.str("name") ?: "Scope",
                    presentationHint = o.str("presentationHint"),
                    variablesReference = o.int("variablesReference"),
                    namedVariables = o.optInt("namedVariables"),
                    indexedVariables = o.optInt("indexedVariables"),
                    expensive = o.bool("expensive"),
                    memoryReference = o.str("memoryReference")
                )
            }
        }

    fun variables(variablesReference: Int): CompletableFuture<List<DapVariable>> =
        transport.sendRequest("variables", mapOf("variablesReference" to variablesReference)).thenApply { body ->
            val arr = body.getAsJsonArray("variables") ?: return@thenApply emptyList()
            arr.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                DapVariable(
                    name = o.str("name") ?: "",
                    value = o.str("value") ?: "",
                    type = o.str("type"),
                    variablesReference = o.int("variablesReference"),
                    namedVariables = o.optInt("namedVariables"),
                    indexedVariables = o.optInt("indexedVariables"),
                    evaluateName = o.str("evaluateName"),
                    memoryReference = o.str("memoryReference")
                )
            }
        }

    fun setVariable(variablesReference: Int, name: String, value: String): CompletableFuture<DapVariable> =
        transport.sendRequest(
            "setVariable",
            mapOf("variablesReference" to variablesReference, "name" to name, "value" to value)
        ).thenApply { body ->
            DapVariable(
                name = name,
                value = body.str("value") ?: value,
                type = body.str("type"),
                variablesReference = body.int("variablesReference"),
                namedVariables = body.optInt("namedVariables"),
                indexedVariables = body.optInt("indexedVariables")
            )
        }

    fun evaluate(expression: String, frameId: Int?, context: String = "watch"): CompletableFuture<DapEvaluateResult> {
        val args = JsonObject().apply {
            addProperty("expression", expression)
            frameId?.let { addProperty("frameId", it) }
            addProperty("context", context)
        }
        return transport.sendRequest("evaluate", args).thenApply { body ->
            DapEvaluateResult(
                result = body.str("result") ?: "",
                type = body.str("type"),
                variablesReference = body.int("variablesReference"),
                memoryReference = body.str("memoryReference")
            )
        }
    }

    fun readMemory(memoryReference: String, count: Int, offset: Long = 0L): CompletableFuture<DapMemoryReadResult> {
        val args = JsonObject().apply {
            addProperty("memoryReference", memoryReference.trim())
            addProperty("count", count)
            if (offset != 0L) addProperty("offset", offset)
        }
        return transport.sendRequest("readMemory", args).thenApply { body ->
            val b64 = body.str("data") ?: ""
            val decoded = if (b64.isNotEmpty()) Base64.getDecoder().decode(b64) else ByteArray(0)
            DapMemoryReadResult(
                address = body.str("address") ?: memoryReference,
                unreadableBytes = body.int("unreadableBytes"),
                data = decoded
            )
        }
    }

    fun writeMemory(memoryReference: String, bytes: ByteArray, offset: Long = 0L): CompletableFuture<Int> {
        val args = JsonObject().apply {
            addProperty("memoryReference", memoryReference.trim())
            addProperty("data", Base64.getEncoder().encodeToString(bytes))
            if (offset != 0L) addProperty("offset", offset)
        }
        return transport.sendRequest("writeMemory", args).thenApply { body ->
            body.optInt("bytesWritten") ?: bytes.size
        }
    }

    fun disassemble(
        memoryReference: String,
        instructionCount: Int = 32,
        instructionOffset: Int = 0
    ): CompletableFuture<List<DapDisassembledInstruction>> {
        val args = JsonObject().apply {
            addProperty("memoryReference", memoryReference.trim())
            addProperty("instructionCount", instructionCount)
            addProperty("instructionOffset", instructionOffset)
            addProperty("resolveSymbols", true)
        }
        return transport.sendRequest("disassemble", args).thenApply { body ->
            val arr = body.getAsJsonArray("instructions") ?: return@thenApply emptyList()
            arr.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val locObj = o.get("location")?.takeIf { it.isJsonObject }?.asJsonObject
                DapDisassembledInstruction(
                    address = o.str("address") ?: "",
                    instructionBytes = o.str("instructionBytes"),
                    instruction = o.str("instruction") ?: "",
                    symbol = o.str("symbol"),
                    location = locObj?.let { DapSource(name = it.str("name"), path = it.str("path")) },
                    line = o.optInt("line")
                )
            }
        }
    }

    fun rttWindowOpened(channelNumber: Int, windowIsOpen: Boolean = true): CompletableFuture<JsonObject> =
        transport.sendRequest(
            "rttWindowOpened",
            mapOf("channelNumber" to channelNumber, "windowIsOpen" to windowIsOpen)
        )

    /**
     * Sends data to a target RTT down-channel via probe-rs 0.32's REPL command (`rtt write <ch> <data>`).
     * Note: probe-rs automatically appends a trailing newline on the server side.
     */
    fun sendRttDownData(channelNumber: Int, data: String): CompletableFuture<DapEvaluateResult> {
        val cleanText = data.trimEnd('\r', '\n')
        return evaluate("rtt write $channelNumber $cleanText", frameId = null, context = "repl")
    }

    fun disconnect(terminateDebuggee: Boolean = false): CompletableFuture<JsonObject> =
        transport.sendRequest("disconnect", mapOf("terminateDebuggee" to terminateDebuggee))

    private fun handleDapEvent(eventName: String, body: JsonObject?) {
        listeners.forEach { it.onRawEvent(eventName, body) }
        when (eventName) {
            "initialized" -> listeners.forEach { it.onInitialized() }
            "stopped" -> {
                val hitIds = body?.get("hitBreakpointIds")
                    ?.takeIf { it.isJsonArray }
                    ?.asJsonArray
                    ?.mapNotNull { runCatching { it.asInt }.getOrNull() }
                    ?: emptyList()
                val evt = DapStoppedEvent(
                    reason = body?.str("reason") ?: "stopped",
                    description = body?.str("description"),
                    threadId = body?.optInt("threadId") ?: 0,
                    text = body?.str("text"),
                    allThreadsStopped = body?.optBool("allThreadsStopped") ?: true,
                    hitBreakpointIds = hitIds
                )
                listeners.forEach { it.onStopped(evt) }
            }
            "continued" -> {
                val tid = body?.optInt("threadId")
                val all = body?.optBool("allThreadsContinued") ?: true
                listeners.forEach { it.onContinued(tid, all) }
            }
            "terminated" -> listeners.forEach { it.onTerminated() }
            "exited" -> listeners.forEach { it.onExited(body?.int("exitCode") ?: 0) }
            "output" -> {
                val cat = body?.str("category") ?: "console"
                val out = body?.str("output") ?: ""
                if (out.isNotEmpty()) {
                    listeners.forEach { it.onOutput(cat, out) }
                }
            }
            "probe-rs-rtt-channel-config" -> {
                val chNum = body?.int("channelNumber") ?: 0
                val chName = body?.str("channelName") ?: "Channel $chNum"
                val fmt = body?.str("dataFormat") ?: "String"
                val evt = DapRttChannelConfigEvent(chNum, chName, fmt)
                listeners.forEach { it.onRttChannelConfig(evt) }
                // Immediately acknowledge so probe-rs begins streaming RTT data without dropping frames
                rttWindowOpened(chNum, true)
            }
            "probe-rs-rtt-data" -> {
                val chNum = body?.int("channelNumber") ?: 0
                val data = body?.str("data") ?: ""
                listeners.forEach { it.onRttData(DapRttDataEvent(chNum, data)) }
            }
            "probe-rs-show-message" -> {
                val severity = body?.str("severity") ?: "information"
                val msg = body?.str("message") ?: ""
                if (msg.isNotBlank()) {
                    if (severity.contains("error", ignoreCase = true)) {
                        lastServerErrorMessage = msg
                    }
                    listeners.forEach { it.onShowMessage(severity, msg) }
                }
            }
            "progressStart", "progressUpdate" -> {
                val title = body?.str("title")
                val msg = body?.str("message")
                val pct = body?.optInt("percentage")
                listeners.forEach { it.onProgress(title, msg, pct) }
            }
            "breakpoint" -> {
                val reason = body?.str("reason") ?: "changed"
                val bpObj = body?.get("breakpoint")?.takeIf { it.isJsonObject }?.asJsonObject
                if (bpObj != null) {
                    val bp = parseSingleBreakpoint(bpObj)
                    listeners.forEach { it.onBreakpointChanged(reason, bp) }
                }
            }
        }
    }

    private fun parseBreakpointResults(body: JsonObject): List<DapBreakpointResult> {
        val arr = body.getAsJsonArray("breakpoints") ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            parseSingleBreakpoint(o)
        }
    }

    private fun parseSingleBreakpoint(o: JsonObject): DapBreakpointResult {
        val srcObj = o.get("source")?.takeIf { it.isJsonObject }?.asJsonObject
        return DapBreakpointResult(
            id = o.optInt("id"),
            verified = o.bool("verified"),
            message = o.str("message"),
            source = srcObj?.let { DapSource(name = it.str("name"), path = it.str("path")) },
            line = o.optInt("line"),
            column = o.optInt("column"),
            instructionReference = o.str("instructionReference")
        )
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                if (process == null || process.isAlive) {
                    disconnect(false).get(2500, TimeUnit.MILLISECONDS)
                }
            } catch (_: Throwable) {
            }
            try {
                val eof = CompletableFuture.runAsync { transport.closeWriter() }
                eof.get(3, TimeUnit.SECONDS)
                process?.waitFor(5, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // The IDE session must finish even if a USB call outlives disconnect.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                CompletableFuture.runAsync { transport.close() }
            }
        }
    }
}

private fun JsonObject.str(key: String): String? =
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

private fun JsonObject.bool(key: String): Boolean =
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asBoolean ?: false

private fun JsonObject.optBool(key: String): Boolean? =
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asBoolean

private fun JsonObject.int(key: String): Int =
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asInt ?: 0

private fun JsonObject.optInt(key: String): Int? =
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asInt
