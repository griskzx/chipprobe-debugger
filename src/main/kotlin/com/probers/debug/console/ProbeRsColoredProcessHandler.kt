package com.probers.debug.console

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key

internal class ProbeRsColoredProcessHandler(command: GeneralCommandLine) : KillableProcessHandler(command) {
    private val stdout = ConsoleStreamDecoder(classify = true)
    private val stderr = ConsoleStreamDecoder(classify = true)

    override fun notifyTextAvailable(text: String, outputType: Key<*>) {
        when (outputType) {
            ProcessOutputTypes.STDOUT -> stdout.emit(text, ::coloredText)
            ProcessOutputTypes.STDERR -> stderr.emit(text, ::coloredText)
            else -> super.notifyTextAvailable(text, outputType)
        }
    }

    override fun notifyProcessTerminated(exitCode: Int) {
        stdout.finish(::coloredText)
        stderr.finish(::coloredText)
        super.notifyProcessTerminated(exitCode)
    }

    private fun coloredText(text: String, type: Key<*>) = super.notifyTextAvailable(text, type)
}
