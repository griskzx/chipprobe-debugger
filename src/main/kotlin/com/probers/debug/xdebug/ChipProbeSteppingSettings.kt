package com.probers.debug.xdebug

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@Service(Service.Level.APP)
@State(name = "ChipProbeStepping", storages = [Storage("chipprobe-stepping.xml")])
class ChipProbeSteppingSettings : PersistentStateComponent<ChipProbeSteppingSettings.Options> {
    class Options {
        var skipLibraryFrames: Boolean = true
    }

    @Volatile
    var skipLibraryFrames: Boolean = true

    override fun getState() = Options().also { it.skipLibraryFrames = skipLibraryFrames }
    override fun loadState(state: Options) { skipLibraryFrames = state.skipLibraryFrames }

    companion object {
        fun get(): ChipProbeSteppingSettings =
            ApplicationManager.getApplication().getService(ChipProbeSteppingSettings::class.java)
    }
}
