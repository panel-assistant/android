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
    "configure.action.failed" to "4acca2deec62ac51cb2dd452216e9edf6e7b8b46625982f24c6c9395c1e57443",
    "configure.auto_sleep.lights_none_in_area" to "7163877124482df56540b6e9754c7c4aa873b56ebe73cad039bda1fb789115a0",
    "configure.auto_sleep.lights_save_failed" to "600acc2fdf74ee096a49df2d22e52b39327827d6a4fbb6807d292c2049cefd59",
    "configure.auto_sleep.not_learned" to "99a78a5ae37fb889fc91bffd2877ac8c3cd3781288354cb278f4619a05c9ea4a",
    "configure.auto_sleep.panel_reconnecting" to "ea27e92ae4067d4f065ca5a4cc381d869d9a955c6f2fdbf658491cb79c5bed3a",
    "configure.auto_sleep.sensors_save_failed" to "8a6e7cb4d77b0e4c381253d461449d25d7661efa7f6144e59630b4cb3e8db0a4",
    "configure.auto_sleep.source_update_failed" to "20f147602e00214857ab0183b98da66b0977d11a22395d2052ac093f796c6050",
    "configure.auto_sleep.source_update_failed_http" to "87894782371124039cce663036e1b44b83600b868ef273e6ef61cd2bc1918fd7",
    "configure.camera.not_enumerated" to "331f1ddebf379a9351bf10e42bf20b13e6cb055eca836a67be47d20c0dd65c5e",
    "configure.error.http" to "0b638daf70a6ba80fcd9b50cd3327832e0aea06ac8468a918ebe019140e937ac",
    "configure.error.network" to "9556f262b2a69e7e8150850a01cc520a268fbde7b022fad59e0850df2b355d6f",
    "configure.proximity.detail.local" to "ff3e4e04eb0ec954515fa15931aa7054f7e9b9506c9319cb3cf03544822ac207",
    "configure.proximity.message.touch_until_ready" to "4f35417beb53edd5c6cf243e99715270cd1b458e0f0c5fbd8c92db6377409d07",
    "configure.proximity.no_source.detail" to "99d78923cc8f2ddc3779dc461178e7979607ef37b34afe5d1e18e3d27166e4c0",
    "configure.proximity.setup.rejected" to "55ddb5d1f8e307a60e0209ba1f8c9082649275d810a70313b26e9f96db673413",
    "configure.save.refused" to "efd0fb5c5d944eaf6a7e4ebb5b08b47cc65284f06ee919bb04e2777a1e27538e",
    "dashboard.actions.failed_http" to "94ed1dd9dd4565ff3e5427a953b37e8c3ea3cdeab817a8864ecf7f5639d9a6d0",
    "dashboard.actions.failed_network" to "2b0dade9b2c0baf781c16069035169f50760e7c1fc1dd275c5b3b034a6e00cd0",
    "dashboard.camera.action.encoder_unavailable" to "62374b18e506772270e18c91afafca04ccb240b69e763ad83de6b8350a21f082",
    "dashboard.camera.encoding.snapshot" to "17d887e88648cde718c676c471ba816a85ae2afa5d547081b9bdd0fb65e41def",
    "dashboard.camera.error.no_answer" to "e311f42e351214caade4db0e83fa99c77150c0e7a088d8524ed74f7f7a584d12",
    "dashboard.controls.input_required" to "41af12319dcb350491ba5326995add52a1145052811e1d8dc1bb958a074587fd",
    "dashboard.inspect.enable_in_companion" to "760752b57777587b23fb91a39c73f1865016cc24324d3bf3e64d4d55fb5fcc74",
    "dashboard.inspect.instructions" to "4d4bde17b98b24bd56c637a96ebcb90b9adc7cdfb9a6e43f14eead421735fed7",
    "dashboard.inspect.start_failed" to "6d35dd65046d7633824867470f051411b6013e6a7be45a3677d6f2e4862b4cfd",
    "dashboard.performance.peak_core" to "0f520be08837255e92703ad37a957c7f2f582b4ac22156400a7c3b48853b6020",
    "dashboard.performance.samples_note" to "df85a9a8e2c841f096ebb91613aef0a0c812609d2534a6256da3402fb372dd9e",
    "dashboard.screenshot.tap_completed_capturing" to "08b636edf865023b936211d78b6f3ac24e1910c899049181c150e2e364291e88",
    "dashboard.support_report.failed" to "6910cdfb64c55f077093204950ce6801af9a3d7a6e01b9ee40196bf91f8a3277",
    "dashboard.top_processes.needs_root" to "81a61a7141f718dbaecd630bafd4b3c1d7f8db6bd98585e2380b27b0d861b043",
    "entities.apply.failed" to "db995af502a14773306243a2cf53a61ea0cd39bbe303ab0d2740bf9717d0511f",
    "entities.issue.selector-registry-incomplete.summary" to "1660048cec84e73c46fb601b775b6d846b48ca9c8eb24814e284160122d69420",
    "entities.policy.note" to "057787a0d21860cbb6efd521e5059d84221464d94381451cd29615f0a7f0c740",
    "entities.reset.failed" to "58468d4a827c6964aed84bda2d797fb1ef5d0162ff99b65c9bdcf9489147ca6a",
    "entities.scan.blocked.one" to "03419581172c169e5d109b2d8d4a2c95e69c824ee077ae4a678703cad540ef24",
    "entities.scan.blocked.other" to "c7d400c1aba614c65e828a9c8b803646f29cf74f2475a1258f70874d6f387891",
    "entities.scan.complete_unchanged" to "700d9dd54f5cbdb25b1daf336f7ac7afc0bd5713f4e109c8065af376a65b2033",
    "entities.scan.failed" to "b0daf47f06fda541769b292ad485375f029e47f9f4ac708df8accba0daf5ef5e",
    "entities.scan.still_running" to "51b0e7bee9d55f665313c9c424bfa6f481d09d04cba3f63c144a1990111a0d1f",
    "entities.table.review.note" to "96035cee159d53cfff753798302c0d73e6ff3552be2aca08d4003359264efbbe",
    "install.apk.dynamic.start_failed" to "dc0f7e1538e7e57b8ca4f6f0955123148d7d27999fb76ffbfd197f6d2f10c1f0",
    "install.backup.dynamic.export_downloaded_secrets" to "ae37ceaa873c24a5a3c68d5b18cab8d6eee930d43ef2d924224163f1dc31a3b3",
    "install.backup.dynamic.form_failed" to "0f9e7ca0d08107ef88aedb80e715ab09e5dda9b112b46c38465003c2f23f3aa1",
    "install.backup.dynamic.import_changed" to "32278e4a67374659ec954df5b64136502a99a4b380bc0af724744f9233f11b1b",
    "install.display.result.failed" to "9085a4a51781ac21a82a34b13505d3e35804e0f4f70796c3f7a3dac6db41224a",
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
    "setup.renderer.failure.explanation" to "89457edb6167b9b02c6b64d12b9b1816eb9f7fec76ba11facc009ebd59d1d9fa",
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
