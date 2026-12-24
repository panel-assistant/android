package io.panelassistant.android.i18n

import io.panelassistant.android.http.localizedHref
import io.panelassistant.android.testsupport.TestSources
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlUiCatalogueContractTest {
    private val assets = File("src/main/assets")
    // Source-text reason: whole-tree scan for literal catalogue keys (translation catalogue contract), not code structure.
    private val serverSource by lazy { TestSources.productionCode().values.joinToString("\n") }
    // Source-text reason: loads the shipped i18n catalogues and page scripts' literal key/fallback pairs as catalogue input.
    private val catalogue = JSONObject(File(assets, "i18n/en.json").readText()).getJSONObject("strings")
    private val releaseTargetLocales = AppLocale.RELEASE_LOCALES.filterNot { it == AppLocale.ENGLISH }

    @Test fun `shell Dashboard Configure Profiles and Entities literal keys are present and owned by their source surface`() {
        val buildwatch = File(assets, "buildwatch.js").readText()
        val switcher = File(assets, "switcher.js").readText()
        val usages = linkedMapOf(
            "shell" to (
                literalKeys(serverSource, "strings\\.get") +
                    literalKeys(buildwatch, "i18nText") +
                    literalKeys(switcher, "i18nText")
                ).filterTo(sortedSetOf()) { it.startsWith("shell.") },
            "dashboard" to (
                literalKeys(serverSource, "strings\\.get") +
                    literalKeys(File(assets, "info.js").readText(), "i18nText") +
                    literalKeys(buildwatch, "i18nText")
                ).filterTo(sortedSetOf()) { it.startsWith("dashboard.") },
            "configure" to (
                literalKeys(serverSource, "strings\\.get") +
                    assets.listFiles { file -> file.name == "configure.js" || (file.name.startsWith("configure-") && file.extension == "js") }!!.flatMap { file -> literalKeys(file.readText(), "i18nText") } +
                    literalKeys(File(assets, "proximity-learning.js").readText(), "t").filterNot { it.endsWith(".") }
                ).filterTo(sortedSetOf()) { it.startsWith("configure.") },
            "entities" to (
                literalKeys(serverSource, "strings\\.get") +
                    literalKeys(File(assets, "entities.js").readText(), "t")
                ).filterTo(sortedSetOf()) { it.startsWith("entities.") },
        )

        usages.forEach { (surface, allKeys) ->
            val keys = allKeys.filterTo(sortedSetOf()) { it.startsWith("$surface.") }
            assertFalse("$surface must have literal catalogue consumers", keys.isEmpty())
            keys.forEach { key ->
                assertTrue("$key is used but absent from the English catalogue", catalogue.has(key))
                assertEquals("$key is assigned to the wrong catalogue surface", surface, catalogue.getJSONObject(key).getString("surface"))
            }
        }
    }

    @Test fun `release target HTML UI slices including Install and API are complete current and promoted`() {
        val source = SourceCatalogue.parse(File(assets, "i18n/en.json").readText())
        val sourceKeys = source.strings.keys
        val optionalPluralKeys = sourceKeys.filterTo(mutableSetOf()) { isOptionalPluralKey(it, sourceKeys) }

        assertTrue("the source catalogue must not shrink", sourceKeys.size >= 2435) // 2026-10-08 broker removed: setup step, broker, setup-progress and runtime keys removed
        releaseTargetLocales.forEach { locale ->
            val target = TargetCatalogue.parse(File(assets, "i18n/$locale.json").readText(), source)
            assertEquals(
                "$locale target must provide every required catalogue key and contain no unknown keys",
                sourceKeys - optionalPluralKeys,
                target.strings.keys - optionalPluralKeys,
            )
        }
    }

    @Test fun `Zigbee join confirmation keeps its consequential paragraph structure in every release locale`() {
        val source = SourceCatalogue.parse(File(assets, "i18n/en.json").readText())
        val key = "configure.zigbee.join_confirm"
        val english = checkNotNull(source.strings[key]) { "English catalogue is missing $key" }.text
        val englishParagraphs = english.split("\n\n")

        assertEquals("the consequential English confirmation must remain a three-paragraph contract", 3, englishParagraphs.size)
        assertTrue("the English confirmation must not contain isolated line breaks", englishParagraphs.none { '\n' in it })
        releaseTargetLocales.forEach { locale ->
            val translated = targetText(locale, key)
            val translatedParagraphs = translated.split("\n\n")

            assertEquals(
                "$locale $key must retain the source's three-paragraph confirmation structure",
                englishParagraphs.size,
                translatedParagraphs.size,
            )
            assertTrue("$locale $key must not contain an empty paragraph", translatedParagraphs.none { it.isBlank() })
            assertTrue("$locale $key must not replace paragraph breaks with isolated line breaks", translatedParagraphs.none { '\n' in it })
        }
    }

    @Test fun `translated guidance names internal controls exactly as their localized labels`() {
        val source = SourceCatalogue.parse(File(assets, "i18n/en.json").readText())
        val internalReferences = mapOf(
            "shell.nav.configure" to setOf(
                "dashboard.banner.auth_rejected.action",
                "dashboard.banner.schema_rollback.configure_action",
                "dashboard.camera.configure_link",
                "dashboard.camera.delivery.short_help",
                "dashboard.link.edit_configure",
            ),
            "shell.nav.install" to setOf(
                "dashboard.banner.companion_url.install_action",
                "dashboard.banner.manage_install",
                "dashboard.link.open_install",
            ),
            "dashboard.controls.admin_launcher" to setOf(
                "dashboard.controls.no_separate_launcher",
            ),
            "setup.dashboard.action.follow_default" to setOf(
                "setup.dashboard.fetch_failed.continue",
            ),
            "shell.nav.dashboard" to setOf(
                "setup.proof.dashboard_help",
            ),
        )

        releaseTargetLocales.forEach { locale ->
            val target = TargetCatalogue.parse(File(assets, "i18n/$locale.json").readText(), source)
            fun isHeld(key: String, string: TargetString): Boolean =
                EarlyAccessReviewHold.holds(locale, key, string) || (
                    string.state == TranslationState.ENGLISH_FALLBACK && releaseReady(locale, key, string) &&
                        string.text == source.strings.getValue(key).text
                )

            for ((labelKey, referenceKeys) in internalReferences) {
                val englishLabel = source.strings.getValue(labelKey).text
                val label = target.strings.getValue(labelKey)
                if (isHeld(labelKey, label)) continue
                val localizedLabel = label.text

                for (referenceKey in referenceKeys) {
                    val guidance = target.strings.getValue(referenceKey)
                    if (isHeld(referenceKey, guidance)) continue
                    val guidanceWithoutLongerLabel = if (labelKey == "dashboard.controls.launcher") {
                        guidance.text.replace(target.strings.getValue("dashboard.controls.admin_launcher").text, "")
                    } else {
                        guidance.text
                    }
                    assertTrue(
                        "$locale $referenceKey must name $labelKey exactly as the visible localized control '$localizedLabel'",
                        localizedLabel in guidanceWithoutLongerLabel,
                    )
                    if (localizedLabel != englishLabel) {
                        assertFalse(
                            "$locale $referenceKey must not retain the internal English control name '$englishLabel'",
                            Regex("(?<![\\p{L}\\p{N}])${Regex.escape(englishLabel)}(?![\\p{L}\\p{N}])").containsMatchIn(guidanceWithoutLongerLabel),
                        )
                    }
                }
            }
        }

        val externalChromeLabels = setOf("dashboard.inspect.instructions", "dashboard.inspect.running")
        releaseTargetLocales.forEach { locale ->
            externalChromeLabels.forEach { key ->
                assertTrue(
                    "$locale $key must preserve Chrome DevTools' external Configure… label",
                    "Configure…" in targetText(locale, key),
                )
            }
        }
    }

    @Test fun `every human tab keeps an explicit Simplified Chinese shell and navigation`() {
        val chinese = CatalogueLoader { name -> File(assets, name).readText() }.strings("zh-Hans")
        assertEquals("zh-Hans", chinese.requestedLocale)
        assertFalse("the Dashboard shell sentinel must be translated", chinese.get("shell.nav.dashboard") == "Dashboard")
        assertFalse("the Configure shell sentinel must be translated", chinese.get("shell.nav.configure") == "Configure")

        assertEquals(
            "/configure?lang=zh-Hans#cfg-camera",
            localizedHref("/configure#cfg-camera", chinese),
        )
        assertEquals(
            "/install?repair=1&lang=zh-Hans#camera",
            localizedHref("/install?repair=1#camera", chinese),
        )
    }

    @Test fun `shared runtime literal English fallbacks match their authoritative records`() {
        val scripts = listOf("buildwatch.js", "switcher.js").associateWith { File(assets, it).readText() }
        val bindings = scripts.flatMap { (name, source) ->
            literalFallbackBindings(source).map { (key, fallback) -> Triple(name, key, fallback) }
        }

        assertTrue("shared runtime scripts must expose auditable literal fallback bindings", bindings.isNotEmpty())
        bindings.forEach { (name, key, fallback) ->
            assertTrue("$name consumes $key but English does not define it", catalogue.has(key))
            assertEquals(
                "$name fallback for $key drifted from i18n/en.json",
                catalogue.getJSONObject(key).getString("text"),
                fallback,
            )
        }

        // Lifecycle entries are deliberately held in a closed data map and selected by wire state;
        // bind that map's literal key/text pairs as strongly as direct i18nText calls.
        val lifecycleBindings = Regex(
            "key:\\s*[\\\"']((?:shell|dashboard)\\.[a-z0-9._-]+)[\\\"']\\s*,\\s*" +
                "text:\\s*[\\\"']([^\\\"']*)[\\\"']",
        ).findAll(checkNotNull(scripts["buildwatch.js"]))
            .map { it.groupValues[1] to it.groupValues[2] }
            .toList()
        assertEquals("the lifecycle map must remain a finite four-state projection", 4, lifecycleBindings.size)
        lifecycleBindings.forEach { (key, fallback) ->
            assertEquals(
                "buildwatch.js lifecycle fallback for $key drifted from i18n/en.json",
                catalogue.getJSONObject(key).getString("text"),
                fallback,
            )
        }
    }

    @Test fun `shared runtime chrome owns exactly its finite 32-key catalogue addition`() {
        val addedKeys = setOf(
            "shell.runtime.ha_lifecycle.offline",
            "shell.runtime.ha_lifecycle.starting",
            "shell.runtime.ha_lifecycle.back_online",
            "shell.runtime.ha_lifecycle.shutting_down",
            "shell.runtime.ha_network.banner_warning",
            "shell.runtime.ha_network.banner_severe",
            "shell.runtime.ha_network.banner_latency_warning",
            "shell.runtime.ha_network.banner_latency_severe",
            "shell.runtime.duration_seconds",
            "shell.runtime.duration_minutes",
            "shell.runtime.ha_network_evidence_no_probes",
            "shell.runtime.ha_network_evidence_no_answer",
            "shell.runtime.ha_network_evidence_no_reply_no_misses",
            "shell.runtime.ha_network_evidence_no_reply_missed",
            "shell.runtime.ha_network_evidence_p95_no_misses",
            "shell.runtime.ha_network_evidence_p95_missed",
            "shell.panel_switcher.title",
            "dashboard.runtime.ha_network_healthy_slow",
            "dashboard.runtime.ha_network_healthy_very_slow",
            "dashboard.runtime.ha_network_losing_probes",
            "dashboard.runtime.ha_network_losing_probes_slow",
            "dashboard.runtime.ha_network_losing_probes_very_slow",
            "dashboard.runtime.ha_network_failing",
            "dashboard.runtime.ha_network_failing_slow",
            "dashboard.runtime.ha_network_failing_very_slow",
            "dashboard.runtime.ha_network_settling",
            "dashboard.runtime.ha_network_latency_warning",
            "dashboard.runtime.ha_network_latency_warning_response_slow",
            "dashboard.runtime.ha_network_latency_warning_response_very_slow",
            "dashboard.runtime.ha_network_latency_severe",
            "dashboard.runtime.ha_network_latency_severe_response_slow",
            "dashboard.runtime.ha_network_latency_severe_response_very_slow",
        )
        addedKeys.forEach { key ->
            assertTrue("English is missing shared-runtime key $key", catalogue.has(key))
            assertEquals(
                "$key is assigned to the wrong projection surface",
                key.substringBefore('.'),
                catalogue.getJSONObject(key).getString("surface"),
            )
        }

        val latencyFallbacks = linkedMapOf(
            "shell.runtime.ha_network.banner_latency_warning" to
                "The network path to Home Assistant is slow. Every action waits on this path. It is measured at the network level, so this is not the panel or Home Assistant being slow — check the Wi-Fi or the link between them.",
            "shell.runtime.ha_network.banner_latency_severe" to
                "The network path to Home Assistant is very slow. Every action waits on this path. It is measured at the network level, so this is not the panel or Home Assistant being slow — check the Wi-Fi or the link between them.",
            "dashboard.runtime.ha_network_latency_warning" to "slow",
            "dashboard.runtime.ha_network_latency_warning_response_slow" to "slow; Home Assistant answering slowly",
            "dashboard.runtime.ha_network_latency_warning_response_very_slow" to "slow; Home Assistant answering very slowly",
            "dashboard.runtime.ha_network_latency_severe" to "very slow",
            "dashboard.runtime.ha_network_latency_severe_response_slow" to "very slow; Home Assistant answering slowly",
            "dashboard.runtime.ha_network_latency_severe_response_very_slow" to "very slow; Home Assistant answering very slowly",
        )
        val buildwatch = File(assets, "buildwatch.js").readText()
        latencyFallbacks.forEach { (key, fallback) ->
            assertTrue("buildwatch must bind $key through a finite literal pair", buildwatch.contains("[\"$key\", \"$fallback\"]"))
            assertEquals("$key fallback drifted from the English catalogue", fallback, catalogue.getJSONObject(key).getString("text"))
        }
    }

    private fun literalKeys(source: String, function: String): Set<String> =
        Regex("(?<![A-Za-z0-9_$])$function\\(\\s*[\\\"']((?:shell|dashboard|configure|profiles|entities)\\.[a-z0-9._-]+)[\\\"'](?=\\s*[,\\)])")
            .findAll(source)
            .mapTo(sortedSetOf()) { it.groupValues[1] }

    private fun literalFallbackBindings(source: String): List<Pair<String, String>> =
        Regex(
            "i18nText\\(\\s*([\\\"'])((?:shell|dashboard)\\.[a-z0-9._-]+)\\1\\s*,\\s*" +
                "([\\\"'])((?:\\\\.|(?!\\3).)*)\\3",
        ).findAll(source).map { match ->
            match.groupValues[2] to decodeJsLiteral(match.groupValues[4])
        }.toList()

    private fun decodeJsLiteral(value: String): String = value
        .replace("\\\\'", "'")
        .replace("\\\\\"", "\"")
        .replace("\\\\n", "\n")
        .replace("\\\\\\\\", "\\")

    private fun targetText(locale: String, key: String): String {
        val strings = JSONObject(File(assets, "i18n/$locale.json").readText()).getJSONObject("strings")
        require(strings.has(key)) { "$locale is missing $key" }
        return strings.getJSONObject(key).getString("text")
    }

}

internal fun isOptionalPluralKey(key: String, sourceKeys: Set<String>): Boolean {
    val stem = key.substringBeforeLast('.')
    return key.substringAfterLast('.') in setOf("few", "many") &&
        "$stem.one" in sourceKeys && "$stem.other" in sourceKeys
}
