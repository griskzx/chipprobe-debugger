package com.probers.debug.i18n

import com.intellij.DynamicBundle
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.messages.Topic
import java.text.MessageFormat
import java.util.Locale
import java.util.ResourceBundle

enum class ChipProbeLanguage { FOLLOW_IDE, SIMPLIFIED_CHINESE, ENGLISH }

class ChipProbeLanguageState {
    var language: ChipProbeLanguage = ChipProbeLanguage.FOLLOW_IDE
}

@Service(Service.Level.APP)
@State(name = "ChipProbeLanguage", storages = [Storage("chipprobe-language.xml")])
class ChipProbeLanguageSettings : PersistentStateComponent<ChipProbeLanguageState> {
    @Volatile
    var language = ChipProbeLanguage.FOLLOW_IDE
        private set

    override fun getState() = ChipProbeLanguageState().also { it.language = language }

    override fun loadState(state: ChipProbeLanguageState) {
        language = state.language
    }

    fun select(value: ChipProbeLanguage) {
        if (value == language) return
        language = value
        val app = ApplicationManager.getApplication()
        val publish = Runnable {
            if (!app.isDisposed) app.messageBus.syncPublisher(ChipProbeBundle.LANGUAGE_CHANGED).languageChanged()
        }
        if (app.isDispatchThread) publish.run() else app.invokeLater(publish)
    }
}

fun interface ChipProbeLanguageListener {
    fun languageChanged()
}

object ChipProbeBundle {
    internal const val BASE_NAME = "messages.ChipProbeBundle"
    internal val LANGUAGE_CHANGED = Topic.create(
        "ChipProbe interface language", ChipProbeLanguageListener::class.java, Topic.BroadcastDirection.NONE
    )

    private val resources = ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES)

    internal fun localeFor(language: ChipProbeLanguage, ideLocale: Locale): Locale = when (language) {
        ChipProbeLanguage.SIMPLIFIED_CHINESE -> Locale.SIMPLIFIED_CHINESE
        ChipProbeLanguage.ENGLISH -> Locale.ENGLISH
        ChipProbeLanguage.FOLLOW_IDE -> if (ideLocale.language == Locale.CHINESE.language)
            Locale.SIMPLIFIED_CHINESE else Locale.ENGLISH
    }

    fun message(key: String, vararg args: Any?): String {
        val app = ApplicationManager.getApplication()
        val language = app?.getService(ChipProbeLanguageSettings::class.java)?.language ?: ChipProbeLanguage.FOLLOW_IDE
        val locale = when (language) {
            ChipProbeLanguage.FOLLOW_IDE -> localeFor(language, if (app == null) Locale.getDefault(Locale.Category.DISPLAY) else DynamicBundle.getLocale())
            ChipProbeLanguage.SIMPLIFIED_CHINESE -> Locale.SIMPLIFIED_CHINESE
            ChipProbeLanguage.ENGLISH -> Locale.ENGLISH
        }
        val bundle = ResourceBundle.getBundle(BASE_NAME, locale, javaClass.classLoader, resources)
        val pattern = bundle.getString(key)
        // DAP frame IDs, byte counts, addresses and line numbers must retain their literal digits.
        return if (args.isEmpty()) pattern else MessageFormat(pattern, locale).format(
            args.map { if (it is Number) it.toString() else it }.toTypedArray()
        )
    }

    fun subscribe(parent: Disposable, callback: () -> Unit) {
        ApplicationManager.getApplication().messageBus.connect(parent)
            .subscribe(LANGUAGE_CHANGED, ChipProbeLanguageListener(callback))
    }
}
