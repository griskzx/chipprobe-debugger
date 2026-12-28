package com.probers.debug.xdebug

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * Application-wide stepping preferences persisted in `chipprobe-stepping.xml`.
 *
 * The persisted field [skipLibraryFrames] defaults to `true` ("Just My Code") so both Step Over
 * (F8) and Step Into (F7) skip Rust stdlib and third-party dependency crates unless the user opts
 * in via [stepIntoLibraries] or triggers Force Step Into (`Alt+Shift+F7`).
 */
@Service(Service.Level.APP)
@State(name = "ChipProbeStepping", storages = [Storage("chipprobe-stepping.xml")])
class ChipProbeSteppingSettings : PersistentStateComponent<ChipProbeSteppingSettings.Options> {
    class Options {
        var skipLibraryFrames: Boolean = true
    }

    @Volatile
    var skipLibraryFrames: Boolean = true

    /** UI-facing opt-in view of [skipLibraryFrames]; unchecked (`false`) by default. */
    var stepIntoLibraries: Boolean
        get() = !skipLibraryFrames
        set(value) {
            skipLibraryFrames = !value
        }

    override fun getState() = Options().also { it.skipLibraryFrames = skipLibraryFrames }
    override fun loadState(state: Options) { skipLibraryFrames = state.skipLibraryFrames }

    companion object {
        fun get(): ChipProbeSteppingSettings =
            ApplicationManager.getApplication().getService(ChipProbeSteppingSettings::class.java)
    }
}
