package io.panelassistant.android.i18n

import io.panelassistant.android.testsupport.TestSources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one release-readiness rule for a translated record: reviewed (cross-checked or community-corrected),
 * a machine draft in an early-access locale, an early-access review hold, or a named approved English
 * fallback. Every i18n contract asks this function instead of restating the rule.
 */
internal fun releaseReady(locale: String, key: String, translated: TargetString): Boolean = when (translated.state) {
    TranslationState.MACHINE_CROSS_CHECKED, TranslationState.COMMUNITY_CORRECTED -> true
    TranslationState.MACHINE_DRAFT -> locale in AppLocale.EARLY_ACCESS_LOCALES ||
        // The Bluetooth proxy switch's copy is drafted and awaits its cross-check pass; that pass removes this line.
        key in PENDING_BLUETOOTH_PROXY_DRAFTS
    TranslationState.ENGLISH_FALLBACK ->
        (locale to key) in APPROVED_PROFILES_ENGLISH_FALLBACKS ||
            // The notification card's severity words have explicit English fallback records pending their
            // translation pass; that pass removes this line.
            key in PENDING_NOTIFICATION_SEVERITY_WORDS ||
            key in PENDING_NOTIFICATION_AUDIO_SETTINGS ||
            // The Dashboard microphone setting ships English fallbacks pending its translation pass,
            // which removes this line.
            key in PENDING_DASHBOARD_MICROPHONE_KEYS ||
            // Keep ADB off has explicit English fallback records pending its translation pass.
            key in KEEP_ADB_OFF_PENDING_TRANSLATION ||
            // The REST API setting has explicit English fallback records pending its translation pass.
            key in REST_API_PENDING_TRANSLATION ||
            // The retired Logs page's pointer has explicit English fallback records pending its translation pass.
            key in LOGS_POINTER_PENDING_TRANSLATION ||
            EarlyAccessReviewHold.holds(locale, key, translated)
}

private val PENDING_BLUETOOTH_PROXY_DRAFTS = setOf("settings.bluetooth_proxy.label", "settings.bluetooth_proxy.summary")

private val PENDING_NOTIFICATION_SEVERITY_WORDS = setOf("dashboard.notification.critical", "dashboard.notification.time_sensitive")
// Replace these English fallback records during the notification audio translation pass.
internal val PENDING_NOTIFICATION_AUDIO_SETTINGS = setOf(
    "settings.notifications_enabled.help",
    "settings.notifications_enabled.summary",
)

internal val PENDING_DASHBOARD_MICROPHONE_KEYS = setOf(
    "settings.dashboard_microphone.label",
    "settings.dashboard_microphone.summary",
    "settings.dashboard_microphone.help",
)

/** English records the Keep ADB off change added; the translation pass that reviews them removes this set. */
internal val KEEP_ADB_OFF_PENDING_TRANSLATION = setOf(
    "configure.adb_keep_off.waiting", "configure.network_adb.external",
    "configure.network_adb.kept_off", "settings.adb_keep_off.help", "settings.adb_keep_off.label",
    "settings.adb_keep_off.summary",
)

/** English records the Logs page retirement added; the translation pass that reviews them removes this set. */
internal val LOGS_POINTER_PENDING_TRANSLATION = setOf("logs.management.central")

/** English records the REST API setting added; the translation pass that reviews them removes this set. */
internal val REST_API_PENDING_TRANSLATION = setOf(
    "settings.rest_api.help", "settings.rest_api.label", "settings.rest_api.summary",
    // The API Explorer's network note, reworded when REST became off by default.
    "api.intro.network",
)

class ReleaseReadinessContractTest {
    // Source-text reason: loads the shipped i18n catalogues as input data.
    private val sourceJson = TestSources.asset("i18n/en.json").readText()
    private val source = SourceCatalogue.parse(sourceJson)
    private val surfaces = JSONObject(sourceJson).getJSONObject("strings").let { records ->
        source.strings.keys.associateWith { records.getJSONObject(it).getString("surface") }
    }
    private val targets = AppLocale.RELEASE_LOCALES.filterNot { it == AppLocale.ENGLISH }
    private fun shipped(locale: String) = TestSources.asset("i18n/$locale.json").readText()

    /** Each promoted slice of the catalogue, by the surface or key family that owns it. */
    private val slices: Map<String, (String) -> Boolean> = mapOf(
        "HTML UI" to { key -> surfaces[key] in setOf("shell", "dashboard", "configure", "profiles", "entities", "install", "api") },
        "Setup" to { key -> key.startsWith("setup.") },
        "Settings" to { key -> key.startsWith("settings.") || key.startsWith("configure.enum.") },
        "Logs and Fleet" to { key -> surfaces[key] in setOf("logs", "fleet") },
        "OAuth callback" to { key -> key.startsWith("oauth.callback.") },
        "Proximity learning" to { key -> key.startsWith("configure.proximity") },
        "Runtime" to { key -> key.startsWith("runtime.") },
    )

    private fun failures(load: (String) -> String): List<String> = targets.flatMap { locale ->
        val target = TargetCatalogue.parse(load(locale), source)
        slices.flatMap { (slice, owns) ->
            source.strings.filterKeys(owns).mapNotNull { (key, english) ->
                val translated = target.strings[key]
                when {
                    translated == null -> "$slice: $locale is missing $key"
                    translated.sourceHash != english.sourceHash -> "$slice: $locale has stale source text for $key"
                    !releaseReady(locale, key, translated) -> "$slice: $locale $key is ${translated.state} and not release-ready"
                    else -> null
                }
            }
        }
    }

    @Test fun `every promoted slice is current and release-ready in every release locale`() {
        slices.forEach { (slice, owns) -> assertTrue("$slice owns no keys", source.strings.keys.any(owns)) }
        assertEquals(emptyList<String>(), failures(::shipped))
    }

    @Test fun `a Setup key set back to machine draft outside early access fails the rule`() {
        val locale = targets.first { it !in AppLocale.EARLY_ACCESS_LOCALES }
        val json = JSONObject(shipped(locale))
        val records = json.getJSONObject("strings")
        val key = source.strings.keys.first { it.startsWith("setup.") && records.getJSONObject(it).getString("state") != "english-fallback" }
        records.getJSONObject(key).put("state", "machine-draft")

        val found = failures { if (it == locale) json.toString() else shipped(it) }

        assertEquals(listOf("Setup: $locale $key is MACHINE_DRAFT and not release-ready"), found)
    }
}
