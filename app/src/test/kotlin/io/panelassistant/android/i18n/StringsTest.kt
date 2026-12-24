package io.panelassistant.android.i18n

import io.panelassistant.android.testsupport.packagedCatalogue
import io.panelassistant.android.testsupport.packagedCatalogues
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StringsTest {
    private val english = mapOf(
        "settings.example.help" to "Keep {name} on HTTP.",
        "settings.example.label" to "Example",
        "shell.nav.dashboard" to "Dashboard",
    )

    private fun german(vararg keys: String) = Strings(english, keys.associateWith { "de:$it" }, "de")

    @Test fun `a key the language lacks is shown in English`() {
        val strings = german("settings.example.label")
        assertEquals(LocalizedText("de:settings.example.label", "de"), strings.resolve("settings.example.label"))
        assertEquals(LocalizedText("Keep {name} on HTTP.", "en"), strings.resolve("settings.example.help"))
        assertEquals("de", strings.requestedLocale)
        assertEquals(listOf("de", "en"), strings.languages)
    }

    @Test fun `web surfaces resolve only the prefixes they ask for`() {
        val strings = german("settings.example.help", "settings.example.label")
        assertEquals(listOf("de"), strings.languages(setOf("settings.")))
        assertEquals(listOf("en"), strings.languages(setOf("shell.")))
        assertEquals(mapOf("shell.nav.dashboard" to LocalizedText("Dashboard", "en")), strings.resolved(setOf("shell.")))
        assertThrows(IllegalArgumentException::class.java) { strings.resolved(setOf("")) }
    }

    @Test fun `page locale changes only when every Settings text is translated`() {
        assertEquals("en", german("settings.example.label", "shell.nav.dashboard").locale)
        assertEquals("de", german("settings.example.label", "settings.example.help").locale)
        assertEquals("en", Strings(english).locale)
    }

    @Test fun `an unknown key is an error in every language`() {
        assertThrows(IllegalStateException::class.java) { Strings(english).get("settings.absent") }
        assertThrows(IllegalStateException::class.java) { german("settings.absent").get("settings.absent") }
    }

    @Test fun `pseudolocale expands prose without changing placeholders`() {
        val strings = Strings(english, requestedLocale = AppLocale.PSEUDO)
        assertEquals("［Këëp {name} ôn HTTP.］", strings.get("settings.example.help"))
        assertEquals(AppLocale.PSEUDO, strings.locale)
    }

    @Test fun `a language whose file is missing or unreadable is shown in English`() {
        val source = """{"settings.example.label":"Example"}"""
        for (german in listOf({ "not-json" }, { error("missing") })) {
            val strings = CatalogueLoader { path -> if (path == "i18n/en.json") source else german() }.strings("de")
            assertEquals("Example", strings.get("settings.example.label"))
            assertEquals("en", strings.requestedLocale)
        }
    }

    @Test fun `every release language is packaged and translates only keys the app has`() {
        val loader = packagedCatalogues()
        fun keys(locale: String) = JSONObject(packagedCatalogue("i18n/$locale.json")).keys().asSequence().toSet()
        for (locale in AppLocale.RELEASE_LOCALES) {
            val strings = loader.strings(locale)
            assertEquals(locale, strings.requestedLocale)
            assertEquals(locale, strings.resolve("shell.nav.configure").language)
            assertEquals(locale, emptySet<String>(), keys(locale) - keys(AppLocale.ENGLISH))
        }
    }
}
