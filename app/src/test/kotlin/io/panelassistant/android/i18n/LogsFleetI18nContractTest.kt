package io.panelassistant.android.i18n

import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.testsupport.packagedCatalogue
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogsFleetI18nContractTest {
    private val assets = File("src/main/assets")
    // Source-text reason: whole-tree scan for literal logs./fleet. catalogue keys (translation catalogue contract).
    private val serverSource by lazy { TestSources.productionCode().values.joinToString("\n") }
    private val sourceRecords = JSONObject(File(assets, "i18n/en.json").readText()).getJSONObject("strings")
    private val sourceCatalogue = SourceCatalogue.parse(File(assets, "i18n/en.json").readText())
    private val releaseTargetLocales = AppLocale.RELEASE_LOCALES.filterNot { it == AppLocale.ENGLISH }

    private val expectedKeys = mapOf(
        "logs" to setOf("logs.management.central"),
    )

    @Test fun `Logs and Fleet catalogue contract matches the literal consumer keys`() {
        expectedKeys.forEach { (surface, expected) ->
            val consumed = literalKeys(serverSource, surface, "strings\\.get")
            assertEquals("$surface must consume its complete bounded catalogue slice", expected, consumed)
            expected.forEach { key ->
                val entry = sourceCatalogue.strings[key]
                assertTrue("English catalogue is missing $key", entry != null)
                assertEquals("$key is assigned to the wrong surface", surface, sourceRecords.getJSONObject(key).getString("surface"))
            }
        }
    }

    @Test fun `Logs and Fleet language accounting exposes shared per-key English fallback`() {
        val german = JSONObject(packagedCatalogue("i18n/de.json")).apply { remove("shell.menu.label") }
        val strings = CatalogueLoader { path -> if (path == "i18n/de.json") german.toString() else packagedCatalogue(path) }.strings("de")

        listOf("logs").forEach { surface ->
            assertEquals(
                "shared hidden fallback must be represented for /$surface",
                listOf("de", "en"),
                strings.languages(setOf("shell.", "$surface.management.")),
            )
        }
    }

    private fun literalKeys(source: String, prefix: String, function: String): Set<String> =
        Regex("$function\\(\\s*[\\\"'](($prefix)\\.[a-z0-9._-]+)[\\\"']")
            .findAll(source)
            .mapTo(sortedSetOf()) { it.groupValues[1] }
}
