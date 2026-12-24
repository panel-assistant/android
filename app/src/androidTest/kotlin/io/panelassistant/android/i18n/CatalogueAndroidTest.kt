package io.panelassistant.android.i18n

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.panelassistant.android.CoreInstrumentation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Reads the packaged texts with Android's own JSON parser, regex engine and assets rather than the desktop JVM's. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class CatalogueAndroidTest {
    @Test fun everyPackagedLanguageIsReadOnceAndShownOnAndroid() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        fun read(path: String) = assets.open(path).bufferedReader().use { it.readText() }
        val key = "settings.auto_brightness.label"
        val reads = mutableListOf<String>()
        val loader = CatalogueLoader { path -> read(path).also { reads += path } }

        repeat(2) {
            AppLocale.RELEASE_LOCALES.forEach { locale ->
                val expected = JSONObject(read("i18n/$locale.json")).getString(key)
                assertEquals(LocalizedText(expected, locale), loader.strings(locale).resolve(key))
            }
        }
        assertEquals(AppLocale.RELEASE_LOCALES.map { "i18n/$it.json" }.sorted(), reads.sorted())
        assertEquals("de", loader.strings("de").resolved(setOf("settings.")).getValue(key).language)
        assertEquals(AppLocale.PSEUDO, loader.strings(AppLocale.PSEUDO).resolve(key).language)
    }
}
