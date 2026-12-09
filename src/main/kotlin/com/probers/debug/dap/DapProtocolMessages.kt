package com.probers.debug.dap

import com.google.gson.JsonElement
import com.google.gson.JsonObject

data class DapCapabilities(
    val supportsConfigurationDoneRequest: Boolean = false,
    val supportsFunctionBreakpoints: Boolean = false,
    val supportsConditionalBreakpoints: Boolean = false,
    val supportsHitConditionalBreakpoints: Boolean = false,
    val supportsEvaluateForHovers: Boolean = false,
    val supportsSetVariable: Boolean = false,
    val supportsRestartRequest: Boolean = false,
    val supportsReadMemoryRequest: Boolean = false,
    val supportsWriteMemoryRequest: Boolean = false,
    val supportsDisassembleRequest: Boolean = false,
    val supportsSteppingGranularity: Boolean = false,
    val supportsInstructionBreakpoints: Boolean = false,
    val supportsDataBreakpoints: Boolean = false,
    val supportTerminateDebuggee: Boolean = false,
    val supportSuspendDebuggee: Boolean = false
)

data class DapSource(
    val name: String? = null,
    val path: String? = null,
    val sourceReference: Int? = null
)

data class DapSourceBreakpoint(
    val line: Int,
    val column: Int? = null,
    val condition: String? = null,
    val hitCondition: String? = null,
    val logMessage: String? = null
)

data class DapBreakpointResult(
    val id: Int? = null,
    val verified: Boolean = false,
    val message: String? = null,
    val source: DapSource? = null,
    val line: Int? = null,
    val column: Int? = null,
    val instructionReference: String? = null
)

data class DapFunctionBreakpoint(
    val name: String,
    val condition: String? = null,
    val hitCondition: String? = null
)

data class DapDataBreakpoint(
    val dataId: String,
    val accessType: String? = "write",
    val condition: String? = null,
    val hitCondition: String? = null
)

data class DapThread(
    val id: Int,
    val name: String
)

data class DapStackFrame(
    val id: Int,
    val name: String,
    val source: DapSource? = null,
    val line: Int = 0,
    val column: Int = 0,
    val instructionPointerReference: String? = null,
    val presentationHint: String? = null
)

data class DapStackTraceResult(
    val stackFrames: List<DapStackFrame>,
    val totalFrames: Int? = null
)

data class DapScope(
    val name: String,
    val presentationHint: String? = null,
    val variablesReference: Int,
    val namedVariables: Int? = null,
    val indexedVariables: Int? = null,
    val expensive: Boolean = false,
    val memoryReference: String? = null
)

data class DapVariable(
    val name: String,
    val value: String,
    val type: String? = null,
    val variablesReference: Int = 0,
    val namedVariables: Int? = null,
    val indexedVariables: Int? = null,
    val evaluateName: String? = null,
    val memoryReference: String? = null
)

data class DapEvaluateResult(
    val result: String,
    val type: String? = null,
    val variablesReference: Int = 0,
    val memoryReference: String? = null
)

data class DapMemoryReadResult(
    val address: String,
    val unreadableBytes: Int = 0,
    val data: ByteArray = ByteArray(0)
)

data class DapDisassembledInstruction(
    val address: String,
    val instructionBytes: String? = null,
    val instruction: String,
    val symbol: String? = null,
    val location: DapSource? = null,
    val line: Int? = null
)

data class DapStoppedEvent(
    val reason: String,
    val description: String? = null,
    val threadId: Int? = null,
    val text: String? = null,
    val allThreadsStopped: Boolean = true,
    val hitBreakpointIds: List<Int> = emptyList()
)

data class DapRttChannelConfigEvent(
    val channelNumber: Int,
    val channelName: String,
    val dataFormat: String
)

data class DapRttDataEvent(
    val channelNumber: Int,
    val data: String
)

interface ProbeRsDapListener {
    fun onInitialized() {}
    fun onStopped(event: DapStoppedEvent) {}
    fun onContinued(threadId: Int?, allThreadsContinued: Boolean) {}
    fun onTerminated() {}
    fun onExited(exitCode: Int) {}
    fun onOutput(category: String, output: String) {}
    fun onRttChannelConfig(event: DapRttChannelConfigEvent) {}
    fun onRttData(event: DapRttDataEvent) {}
    fun onShowMessage(severity: String, message: String) {}
    fun onProgress(title: String?, message: String?, percentage: Int?) {}
    fun onBreakpointChanged(reason: String, breakpoint: DapBreakpointResult) {}
    fun onRawEvent(eventName: String, body: JsonObject?) {}
    fun onTransportClosed(error: Throwable?) {}
}

class DapRequestException(
    val command: String,
    override val message: String
) : RuntimeException(com.probers.debug.i18n.ChipProbeBundle.message("dap.request.failed", command, message))

internal data class RawDapResponse(
    val seq: Int,
    val requestSeq: Int,
    val success: Boolean,
    val command: String,
    val message: String?,
    val body: JsonElement?
)
