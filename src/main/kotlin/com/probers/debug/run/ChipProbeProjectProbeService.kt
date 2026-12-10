package com.probers.debug.run

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic

@Service(Service.Level.PROJECT)
@State(name = "ChipProbeProjectProbe", storages = [Storage("chipprobe-probe.xml")])
class ChipProbeProjectProbeService(private val project: Project) :
    PersistentStateComponent<ChipProbeProjectProbeService.Selection> {
    class Selection {
        var selector: String = ""
    }

    @Volatile
    private var selection = ""

    val selector: String get() = selection

    override fun getState() = Selection().apply { selector = selection }

    override fun loadState(state: Selection) {
        selection = state.selector.trim()
    }

    fun select(selector: String) {
        val value = selector.trim()
        if (selection == value) return
        selection = value
        project.messageBus.syncPublisher(CHANGED).changed()
    }

    fun subscribe(parent: Disposable, update: () -> Unit) {
        project.messageBus.connect(parent).subscribe(CHANGED, Listener(update))
    }

    fun effective(selector: String) = selector.trim().ifEmpty { selection }

    fun interface Listener { fun changed() }

    companion object {
        private val CHANGED = Topic.create("ChipProbe project probe", Listener::class.java)
        fun get(project: Project): ChipProbeProjectProbeService =
            project.getService(ChipProbeProjectProbeService::class.java)
    }
}
