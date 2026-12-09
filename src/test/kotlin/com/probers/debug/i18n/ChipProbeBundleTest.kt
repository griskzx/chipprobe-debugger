package com.probers.debug.i18n

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.Locale
import java.util.Properties

class ChipProbeBundleTest : BasePlatformTestCase() {
    fun testCompleteTranslationsWithIdenticalPlaceholders() {
        fun properties(suffix: String) = Properties().apply {
            val path = "/messages/ChipProbeBundle${suffix}.properties"
            requireNotNull(ChipProbeBundle::class.java.getResourceAsStream(path)) { path }
                .bufferedReader(Charsets.UTF_8).use { load(it) }
        }
        val english = properties("")
        val chinese = properties("_zh_CN")
        assertEquals(english.stringPropertyNames(), chinese.stringPropertyNames())
        val slot = Regex("\\{(\\d+)(?:,[^{}]+)?}")
        fun slots(text: String) = slot.findAll(text).map { it.groupValues[1] }.toSet()
        for (key in english.stringPropertyNames()) {
            val one = english.getProperty(key)
            val two = chinese.getProperty(key)
            assertTrue("Missing translation: $key", one.isNotBlank() && two.isNotBlank())
            assertFalse("Chinese in English resource: $key", one.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN })
            assertEquals(key, slots(one), slots(two))
        }
    }

    fun testFollowIdeLocalePersistentSelectionAndSubscriptionLifetime() {
        assertEquals(Locale.SIMPLIFIED_CHINESE, ChipProbeBundle.localeFor(ChipProbeLanguage.FOLLOW_IDE, Locale.CHINA))
        assertEquals(Locale.ENGLISH, ChipProbeBundle.localeFor(ChipProbeLanguage.FOLLOW_IDE, Locale.GERMANY))
        val service = ApplicationManager.getApplication().getService(ChipProbeLanguageSettings::class.java)
        val old = service.language
        val events = mutableListOf<String>()
        val owner = Disposer.newDisposable()
        try {
            service.select(ChipProbeLanguage.ENGLISH)
            ChipProbeBundle.subscribe(owner) { events.add(ChipProbeBundle.message("periph.running")) }
            service.select(ChipProbeLanguage.SIMPLIFIED_CHINESE)
            service.select(ChipProbeLanguage.SIMPLIFIED_CHINESE)
            assertEquals(listOf("目标运行中"), events)
            assertEquals("通道 12345", ChipProbeBundle.message("rtt.channel", 12345))
            val reloaded = ChipProbeLanguageSettings()
            reloaded.loadState(service.getState())
            assertEquals(ChipProbeLanguage.SIMPLIFIED_CHINESE, reloaded.language)
        } finally {
            Disposer.dispose(owner)
            service.select(ChipProbeLanguage.ENGLISH)
            service.select(old)
        }
        assertEquals(1, events.size)
    }
}
