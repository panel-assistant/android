package io.panelassistant.android.i18n

import io.panelassistant.android.testsupport.TestSources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one release-readiness rule for a translated record: reviewed (cross-checked or community-corrected),
 * a machine draft in an early-access locale, an early-access review hold, or a named approved English
 * fallback. Every i18n contract asks this function instead of restating the rule.
 */
internal fun releaseReady(locale: String, key: String, translated: TargetString): Boolean = when (translated.state) {
    TranslationState.MACHINE_CROSS_CHECKED, TranslationState.COMMUNITY_CORRECTED -> true
    TranslationState.MACHINE_DRAFT -> locale in AppLocale.EARLY_ACCESS_LOCALES
    TranslationState.ENGLISH_FALLBACK -> if (locale in AppLocale.REVIEWED_EARLY_ACCESS_LOCALES) {
        CLASS_C_SOURCE_HOLDS[key] == translated.sourceHash
    } else {
        (locale to key) in APPROVED_PROFILES_ENGLISH_FALLBACKS ||
            // The REST API setting has explicit English fallback records pending its translation pass.
            key in REST_API_PENDING_TRANSLATION ||
            // The Configure Gestures card has explicit English fallback records pending its translation pass.
            gesturesPendingTranslation(key) ||
            WAKE_CLIPS_PENDING_TRANSLATION.any(key::startsWith) ||
            // The retired Logs page's version-neutral text, pending its translation pass.
            key == "logs.management.central" ||
            // The Built-in renderer card's All panels lines; the translation pass that reviews them removes this.
            key.startsWith(RENDERER_CENTRAL_PENDING_TRANSLATION) ||
            // The System card's Keep ADB off note; the translation pass that reviews it removes this.
            key.startsWith(SYSTEM_CENTRAL_PENDING_TRANSLATION) ||
            EarlyAccessReviewHold.holds(locale, key, translated)
    }
}

// These source records need a copy or caller correction before the eight new locales can translate them.
private val CLASS_C_SOURCE_HOLDS = mapOf(
    "configure.auto_sleep.history_request_failed" to "77117c80b224f003219d4e592f4e03764d450b347dcde20f7bd0f619a902b136",
    "configure.auto_sleep.source_update_failed_http" to "87894782371124039cce663036e1b44b83600b868ef273e6ef61cd2bc1918fd7",
    "configure.auto_sleep.status_failed" to "8a9ff905ec7f7ef37e8dc061324da0890e5a41dbec04a19f2a360953f8e5de1f",
    "configure.dashboard.path_not_visible" to "7464a115e40c5a97c3999bdc9f2dbf984f4298a406b10766470f28e15667bcae",
    "configure.error.http" to "0b638daf70a6ba80fcd9b50cd3327832e0aea06ac8468a918ebe019140e937ac",
    "configure.voice.wake_clips.empty" to "6347c7dbfbda9a2dc25cb1a291900f8013220b770fb71d868d0a251c022be258",
    "dashboard.inspect.enable_in_companion" to "760752b57777587b23fb91a39c73f1865016cc24324d3bf3e64d4d55fb5fcc74",
    "dashboard.inspect.instructions" to "4d4bde17b98b24bd56c637a96ebcb90b9adc7cdfb9a6e43f14eead421735fed7",
    "dashboard.actions.failed_http" to "94ed1dd9dd4565ff3e5427a953b37e8c3ea3cdeab817a8864ecf7f5639d9a6d0",
    "dashboard.capability.note.pin_on_wake" to "4b4ec80d3e0a65dc7ef4148085e9e75ba67c8ecebbba3c7e76217aecae8b46a1",
    "dashboard.camera.action.enable" to "b5ba02397f9882f0957226dffeb565fed6081c3851f010523f56a31b0c5608f0",
    "dashboard.camera.action.encoder_unavailable" to "62374b18e506772270e18c91afafca04ccb240b69e763ad83de6b8350a21f082",
    "dashboard.camera.encoding.snapshot" to "17d887e88648cde718c676c471ba816a85ae2afa5d547081b9bdd0fb65e41def",
    "settings.camera_enabled.help" to "26cbf74a17b8917bdc37624458a557520a5289f5902c34ffba20f4c5fa408a0f",
    "settings.camera_enabled.summary" to "e65ab34035912691390aca7ec68d80e2400983b2ef83350e51ea36c4095a25a2",
    "dashboard.screenshot.tap_completed_capturing" to "08b636edf865023b936211d78b6f3ac24e1910c899049181c150e2e364291e88",
    "dashboard.screenshot.tap_completed_update_failed" to "9f8839beda97ba714d5e68159fd1c769ac8bfb6679c30d382ab68b89942a535d",
    "settings.voice_wake_clips_until.summary" to "28b8f1170f961ef7550a367f56e2fdad3c55ccb8ac2801e27a8c4a77af24d3b4",
    "setup.dashboard.path.unknown" to "e371a4824fa6f48df44ac47f2b2a6d4b9f7e16cffb36ccb5fe803d6dfe1dd816",
    "setup.identity.lead" to "acc139244fe4230509a2b21f2ad451c65787d637f60920f7d98f76afe9c14c2d",
    "setup.identity.panel_id.consequence" to "11391c9e4db33e3d19c5a78512029ed387422d250909887f45dc4564c19d14a4",
    "setup.identity.preview_intro" to "e7f49c706a6165932f89dfca00f5e5860835e3ac7a7152aba9652ba9a08be786",
    "setup.renderer.failure.explanation" to "89457edb6167b9b02c6b64d12b9b1816eb9f7fec76ba11facc009ebd59d1d9fa",
)

/** English records the Configure Gestures card added; the translation pass that reviews them removes this. */
internal fun gesturesPendingTranslation(key: String): Boolean =
    key.startsWith("configure.gestures.") || key == "configure.group.gestures" || key.startsWith("settings.gesture_overrides.")

/** English records the REST API setting added; the translation pass that reviews them removes this set. */
internal val REST_API_PENDING_TRANSLATION = setOf(
    "settings.rest_api.label",
    "settings.rest_api.help",
    // The API Explorer's network note, reworded when REST became off by default.
    "api.intro.network",
)
/** Keep wake clips on the Voice card; the translation pass that reviews these removes this set. */
private val WAKE_CLIPS_PENDING_TRANSLATION = listOf("configure.voice.wake_clips.", "settings.voice_wake_clips_until.")
/** English records the Built-in renderer card's All panels lines added; the translation pass removes this. */
private const val RENDERER_CENTRAL_PENDING_TRANSLATION = "configure.renderer.central."
/** English records the System card's All panels lines added; the translation pass removes this. */
private const val SYSTEM_CENTRAL_PENDING_TRANSLATION = "configure.system.central."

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

    @Test fun `reviewed early access requires reviewed text or a current source hold`() {
        val held = source.strings.getValue("setup.identity.lead")
        val fallback = TargetString(held.key, held.text, held.sourceHash, TranslationState.ENGLISH_FALLBACK)
        val rest = source.strings.getValue("settings.rest_api.label")
        val legacyFallback = TargetString(rest.key, rest.text, rest.sourceHash, TranslationState.ENGLISH_FALLBACK)

        assertTrue(releaseReady("da", held.key, fallback))
        assertFalse(releaseReady("da", held.key, fallback.copy(sourceHash = rest.sourceHash)))
        assertFalse(releaseReady("da", held.key, fallback.copy(state = TranslationState.MACHINE_DRAFT)))
        assertFalse(releaseReady("da", rest.key, legacyFallback))
        assertTrue(releaseReady("nl", rest.key, legacyFallback))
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
