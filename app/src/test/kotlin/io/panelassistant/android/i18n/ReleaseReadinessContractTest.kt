package io.panelassistant.android.i18n

import io.panelassistant.android.testsupport.TestSources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun approvedClassCSourceHold(locale: String, key: String, translated: TargetString): Boolean =
    locale in AppLocale.REVIEWED_EARLY_ACCESS_LOCALES &&
        translated.state == TranslationState.ENGLISH_FALLBACK && CLASS_C_SOURCE_HOLDS[key] == translated.sourceHash

/** Auto-sleep's line while the panel has no Area; the translation pass removes this. */
private const val NO_AREA_PENDING_TRANSLATION = "configure.auto_sleep.no_area_touch_delay"

/** English records rewritten or added since the last translation pass, with the English each one was judged at. */
internal val FAILURE_MESSAGES_PENDING_TRANSLATION: Map<String, String> by lazy {
    checkNotNull(object {}.javaClass.getResource("/i18n/failure-messages-pending-translation.txt")).readText()
        .lines().filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { it.substringBefore(' ') to it.substringAfter(' ') }
}

/**
 * The one release-readiness rule for a translated record: reviewed (cross-checked or community-corrected),
 * a machine draft in an early-access locale, an early-access review hold, or a named approved English
 * fallback. Every i18n contract asks this function instead of restating the rule.
 */
internal fun releaseReady(locale: String, key: String, translated: TargetString): Boolean = when (translated.state) {
    TranslationState.MACHINE_CROSS_CHECKED, TranslationState.COMMUNITY_CORRECTED -> true
    TranslationState.MACHINE_DRAFT -> locale in AppLocale.EARLY_ACCESS_LOCALES
    TranslationState.ENGLISH_FALLBACK -> if (
        key == NO_AREA_PENDING_TRANSLATION ||
        FAILURE_MESSAGES_PENDING_TRANSLATION[key] == translated.sourceHash ||
        key in setOf("install.apk.panel_confirmation", "install.apk.awaiting_panel_tap")
    ) {
        // Attended APK upload and Auto-sleep without an Area await the next translation pass.
        true
    } else if (locale in AppLocale.REVIEWED_EARLY_ACCESS_LOCALES) {
        approvedClassCSourceHold(locale, key, translated)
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
    "configure.auto_sleep.lights_none_in_area" to "7163877124482df56540b6e9754c7c4aa873b56ebe73cad039bda1fb789115a0",
    "configure.auto_sleep.not_learned" to "99a78a5ae37fb889fc91bffd2877ac8c3cd3781288354cb278f4619a05c9ea4a",
    "configure.save.refused" to "efd0fb5c5d944eaf6a7e4ebb5b08b47cc65284f06ee919bb04e2777a1e27538e",
    "dashboard.controls.input_required" to "41af12319dcb350491ba5326995add52a1145052811e1d8dc1bb958a074587fd",
    "dashboard.inspect.instructions" to "4d4bde17b98b24bd56c637a96ebcb90b9adc7cdfb9a6e43f14eead421735fed7",
    "dashboard.performance.peak_core" to "0f520be08837255e92703ad37a957c7f2f582b4ac22156400a7c3b48853b6020",
    "dashboard.performance.samples_note" to "df85a9a8e2c841f096ebb91613aef0a0c812609d2534a6256da3402fb372dd9e",
    "dashboard.screenshot.tap_completed_capturing" to "08b636edf865023b936211d78b6f3ac24e1910c899049181c150e2e364291e88",
    "dashboard.support_report.failed" to "6910cdfb64c55f077093204950ce6801af9a3d7a6e01b9ee40196bf91f8a3277",
    "entities.scan.complete_unchanged" to "700d9dd54f5cbdb25b1daf336f7ac7afc0bd5713f4e109c8065af376a65b2033",
    "entities.table.review.note" to "96035cee159d53cfff753798302c0d73e6ff3552be2aca08d4003359264efbbe",
    "install.backup.dynamic.export_downloaded_secrets" to "ae37ceaa873c24a5a3c68d5b18cab8d6eee930d43ef2d924224163f1dc31a3b3",
    "install.backup.dynamic.import_changed" to "32278e4a67374659ec954df5b64136502a99a4b380bc0af724744f9233f11b1b",
    "install.tame.hand_back.description" to "e27d15826d370f6cfd6bc1466f8e32e4d3ad4cba7c9cb667272e159113943990",
    "install.tame.hand_back.scope" to "b9cb065b203403ed171a476f9f380cbd0a71dfc58adf14536b66ca4c3cd75d7d",
    "install.uninstall.dynamic.confirm" to "7a0a791ef3c4ca2a78a7daadfbc80fb864e90f34ddd590d076f7100f6f122e77",
    "profiles.issue.activation-incompatible-selection-restored" to "fd0e4b32d184f43c16eaa6ea15b71220d22ef08b981fbc7fa1ea6a91649ad176",
    "profiles.issue.activation-unhealthy-rollback-persist-failed" to "1c2aabbdfab8feac68aa16d4b4b9fbf5ba991dd914d224a6a1ebf2ebc1454c5f",
    "profiles.issue.activation-unresolved-rollback-persist-failed" to "303a062ea735aa8195a477d0f494c33265e1fc2178264ab832415caf4c69d9b8",
    "profiles.issue.activation-unresolved-selection-restored" to "932b768d27abb75b12fbb230d7c7ee8e4898b52789fcbe24c14867fa23ba7580",
    "profiles.issue.catalog-fallback-invalid-emergency-used" to "7956b121f11112bebb98fee152debc5f1ad804cb336313b30034782411bd1a37",
    "profiles.issue.duplicate-evdev-mapping" to "95499e918aee9a0de72a1197a435e816a17fca968293c6f192d13cb9006144ce",
    "profiles.issue.linux-input-code-range" to "4ae0390463ddc4d4b97295ad5c9e8d31194bb86972c6e07ea9827cb724b713fd",
    "profiles.issue.pinned-revision-retired" to "f82d5f3d830fb2872cc2374f3f79f5d320d75c91176eeaee4484f9c833f1a62a",
    "profiles.result.activation-rolled-back-incompatible" to "f693f5afa79729e2869e2eba6e2bc2ef5745b7602b47d89becba4dd10a7257cc",
    "profiles.result.activation-rolled-back-unresolved" to "8b837640804bd7c728bc2b49109329b4df4b4aba221a92fbfe05b9c5713925bf",
    "profiles.result.destructive-operation-in-progress" to "358ffb5e6d4003b76ec8953d1f30de939ef8a81ccea330528e7e20265b5fe53b",
    "runtime.mdns.not_running" to "01a513fea56bed79f9fcc15d4eef742b1ca0205a07be76f2c652a9e8c5d2a7d9",
    "runtime.power_safety.ack.endpoint_failed" to "8db0a9affb0f9ccc6412f17d2e0e8a38c47fd0f4ba8e7692b3031b628a68a4e2",
    "runtime.power_safety.repair.endpoint_failed" to "00806a21056ce5e3b5faab1e9e31ac1d324b0fef358891ee76b07f9dbfca386c",
    "settings.wake_on_wave.help" to "71dd28fb047a8aae73292b1975f5d7b6cbe3ccf7ec49d6c32bc992e4b7596bf7",
    "shell.new_version.installed" to "ba41dd76206c00c1648a9704b306fe5c3904d846b8bed0954010aa897f185f47",
)

/** English records the Configure Gestures card added; the translation pass that reviews them removes this. */
internal fun gesturesPendingTranslation(key: String): Boolean =
    key.startsWith("configure.gestures.") || key == "configure.group.gestures" || key.startsWith("settings.gesture_overrides.")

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
                    translated == null && isOptionalPluralKey(key, source.strings.keys) -> null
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
        val lead = source.strings.getValue("setup.identity.lead")
        val leadFallback = TargetString(lead.key, lead.text, lead.sourceHash, TranslationState.ENGLISH_FALLBACK)
        assertFalse(releaseReady("da", lead.key, leadFallback))

        val held = source.strings.getValue("setup.dashboard.path.unknown")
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
