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

/**
 * The one release-readiness rule for a translated record: reviewed (cross-checked or community-corrected),
 * a machine draft in an early-access locale, an early-access review hold, or a named approved English
 * fallback. Every i18n contract asks this function instead of restating the rule.
 */
internal fun releaseReady(locale: String, key: String, translated: TargetString): Boolean = when (translated.state) {
    TranslationState.MACHINE_CROSS_CHECKED, TranslationState.COMMUNITY_CORRECTED -> true
    TranslationState.MACHINE_DRAFT -> locale in AppLocale.EARLY_ACCESS_LOCALES
    TranslationState.ENGLISH_FALLBACK -> if (key in HA_TIME_PENDING_TRANSLATION) {
        // This feature is explicitly English only until its translation pass.
        true
    } else if (key in setOf("install.apk.panel_confirmation", "install.apk.awaiting_panel_tap")) {
        // Attended APK upload copy awaits the next planned translation pass.
        true
    } else if (key in ZIGBEE_JOIN_PENDING_TRANSLATION) {
        // The Install radio card's Zigbee join outcome row awaits its translation pass.
        true
    } else if (key in ACCESSIBILITY_LOCK_PENDING_TRANSLATION) {
        // The accessibility lock-screen screen-off diagnostics notes await their translation pass.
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
    "configure.auto_sleep.history_request_failed" to "77117c80b224f003219d4e592f4e03764d450b347dcde20f7bd0f619a902b136",
    "configure.auto_sleep.lights_none_in_area" to "7163877124482df56540b6e9754c7c4aa873b56ebe73cad039bda1fb789115a0",
    "configure.auto_sleep.lights_save_failed" to "600acc2fdf74ee096a49df2d22e52b39327827d6a4fbb6807d292c2049cefd59",
    "configure.auto_sleep.not_learned" to "99a78a5ae37fb889fc91bffd2877ac8c3cd3781288354cb278f4619a05c9ea4a",
    "configure.auto_sleep.panel_reconnecting" to "ea27e92ae4067d4f065ca5a4cc381d869d9a955c6f2fdbf658491cb79c5bed3a",
    "configure.auto_sleep.sensors_save_failed" to "8a6e7cb4d77b0e4c381253d461449d25d7661efa7f6144e59630b4cb3e8db0a4",
    "configure.auto_sleep.source_update_failed" to "20f147602e00214857ab0183b98da66b0977d11a22395d2052ac093f796c6050",
    "configure.auto_sleep.source_update_failed_http" to "87894782371124039cce663036e1b44b83600b868ef273e6ef61cd2bc1918fd7",
    "configure.auto_sleep.status_failed" to "8a9ff905ec7f7ef37e8dc061324da0890e5a41dbec04a19f2a360953f8e5de1f",
    "configure.camera.not_enumerated" to "331f1ddebf379a9351bf10e42bf20b13e6cb055eca836a67be47d20c0dd65c5e",
    "configure.dashboard.path_not_visible" to "7464a115e40c5a97c3999bdc9f2dbf984f4298a406b10766470f28e15667bcae",
    "configure.error.http" to "0b638daf70a6ba80fcd9b50cd3327832e0aea06ac8468a918ebe019140e937ac",
    "configure.error.network" to "9556f262b2a69e7e8150850a01cc520a268fbde7b022fad59e0850df2b355d6f",
    "configure.proximity.detail.local" to "ff3e4e04eb0ec954515fa15931aa7054f7e9b9506c9319cb3cf03544822ac207",
    "configure.proximity.message.touch_until_ready" to "4f35417beb53edd5c6cf243e99715270cd1b458e0f0c5fbd8c92db6377409d07",
    "configure.proximity.no_source.detail" to "99d78923cc8f2ddc3779dc461178e7979607ef37b34afe5d1e18e3d27166e4c0",
    "configure.proximity.setup.local" to "8f6597024bf8630ed4a363b1614be8f5feb965be8e1b86ff1b7b6569710454b7",
    "configure.proximity.setup.no_source" to "3289aebbf56f13839cce39ea69f9f957ef682f9a52b1b92d1b2513ad36a74748",
    "configure.proximity.setup.rejected" to "55ddb5d1f8e307a60e0209ba1f8c9082649275d810a70313b26e9f96db673413",
    "configure.proximity.setup.required" to "971684a549196212c949dbd0bfff1671dcd4cac05c51f873413aae1ecc0450e6",
    "configure.save.refused" to "efd0fb5c5d944eaf6a7e4ebb5b08b47cc65284f06ee919bb04e2777a1e27538e",
    "configure.voice.wake_clips.empty" to "6347c7dbfbda9a2dc25cb1a291900f8013220b770fb71d868d0a251c022be258",
    "configure.voice.wake_clips.keeping" to "888d8461b80c266c6ae1d1ea5bf5a2942df05de15d58ae4a50992ec945e40de3",
    "dashboard.actions.failed_http" to "94ed1dd9dd4565ff3e5427a953b37e8c3ea3cdeab817a8864ecf7f5639d9a6d0",
    "dashboard.actions.failed_network" to "2b0dade9b2c0baf781c16069035169f50760e7c1fc1dd275c5b3b034a6e00cd0",
    "dashboard.banner.proximity_learning.touch_available" to "903915dd8ee56238ac39ddd50edf407ff66796e29173afbeb3da700f6838c234",
    "dashboard.camera.action.enable" to "b5ba02397f9882f0957226dffeb565fed6081c3851f010523f56a31b0c5608f0",
    "dashboard.camera.action.encoder_unavailable" to "62374b18e506772270e18c91afafca04ccb240b69e763ad83de6b8350a21f082",
    "dashboard.camera.encoding.snapshot" to "17d887e88648cde718c676c471ba816a85ae2afa5d547081b9bdd0fb65e41def",
    "dashboard.camera.error.no_answer" to "e311f42e351214caade4db0e83fa99c77150c0e7a088d8524ed74f7f7a584d12",
    "dashboard.capability.note.pin_on_wake" to "4b4ec80d3e0a65dc7ef4148085e9e75ba67c8ecebbba3c7e76217aecae8b46a1",
    "dashboard.controls.input_required" to "41af12319dcb350491ba5326995add52a1145052811e1d8dc1bb958a074587fd",
    "dashboard.inspect.enable_in_companion" to "760752b57777587b23fb91a39c73f1865016cc24324d3bf3e64d4d55fb5fcc74",
    "dashboard.inspect.instructions" to "4d4bde17b98b24bd56c637a96ebcb90b9adc7cdfb9a6e43f14eead421735fed7",
    "dashboard.inspect.start_failed" to "6d35dd65046d7633824867470f051411b6013e6a7be45a3677d6f2e4862b4cfd",
    "dashboard.performance.peak_core" to "0f520be08837255e92703ad37a957c7f2f582b4ac22156400a7c3b48853b6020",
    "dashboard.performance.samples_note" to "df85a9a8e2c841f096ebb91613aef0a0c812609d2534a6256da3402fb372dd9e",
    "dashboard.responsiveness.heap_churn" to "842308abc8a73d056c45c4a0f01d1ac06217ee529e0adf91c77f9bfb38be6f7d",
    "dashboard.screenshot.tap_completed_capturing" to "08b636edf865023b936211d78b6f3ac24e1910c899049181c150e2e364291e88",
    "dashboard.screenshot.tap_completed_update_failed" to "9f8839beda97ba714d5e68159fd1c769ac8bfb6679c30d382ab68b89942a535d",
    "dashboard.support_report.failed" to "6910cdfb64c55f077093204950ce6801af9a3d7a6e01b9ee40196bf91f8a3277",
    "dashboard.top_processes.needs_root" to "81a61a7141f718dbaecd630bafd4b3c1d7f8db6bd98585e2380b27b0d861b043",
    "entities.apply.failed" to "db995af502a14773306243a2cf53a61ea0cd39bbe303ab0d2740bf9717d0511f",
    "entities.issue.kiosk-mode-dynamic-javascript.recommendation" to "16bfc9f542e706bd0fb6dffd6cbda316c8c1e2de53fbca3309e06eb4a72c0070",
    "entities.issue.selector-registry-incomplete.summary" to "1660048cec84e73c46fb601b775b6d846b48ca9c8eb24814e284160122d69420",
    "entities.issues.summary.blocking.one" to "1ed24d833a9feffcd89e12012907cfbea22abcb1f3ccfb9245a0257ddc2029e1",
    "entities.issues.summary.blocking.other" to "0e6a436a7951f68a9e48943e5c0fa5174c889d4bbac1b837f8edb99e9bf4a45e",
    "entities.issues.summary.blocking_allowed.one" to "50df7415c958b6dc777ca19c433e4cfc0bfb40379d9a0e66dd5c757fd459fb87",
    "entities.issues.summary.blocking_allowed.other" to "f2a1fd998a48a160086d8fa2e5914f6332e5d946e87caeb217abba365bffada3",
    "entities.policy.note" to "057787a0d21860cbb6efd521e5059d84221464d94381451cd29615f0a7f0c740",
    "entities.reset.failed" to "58468d4a827c6964aed84bda2d797fb1ef5d0162ff99b65c9bdcf9489147ca6a",
    "entities.scan.blocked.one" to "03419581172c169e5d109b2d8d4a2c95e69c824ee077ae4a678703cad540ef24",
    "entities.scan.blocked.other" to "c7d400c1aba614c65e828a9c8b803646f29cf74f2475a1258f70874d6f387891",
    "entities.scan.complete_unchanged" to "700d9dd54f5cbdb25b1daf336f7ac7afc0bd5713f4e109c8065af376a65b2033",
    "entities.scan.failed" to "b0daf47f06fda541769b292ad485375f029e47f9f4ac708df8accba0daf5ef5e",
    "entities.scan.still_running" to "51b0e7bee9d55f665313c9c424bfa6f481d09d04cba3f63c144a1990111a0d1f",
    "entities.table.review.note" to "96035cee159d53cfff753798302c0d73e6ff3552be2aca08d4003359264efbbe",
    "install.apk.dynamic.start_failed" to "dc0f7e1538e7e57b8ca4f6f0955123148d7d27999fb76ffbfd197f6d2f10c1f0",
    "install.apk.security_future_auth" to "56e615ce71344c71a91105c99eb7f66925d8af8316ec1938f60eba17238be309",
    "install.apk.security_warning" to "80705f000b7eea37fd3ac7d2a71bd56b067ab318ecef4b6eeff8af9f6b8bfdb3",
    "install.audit.description" to "1f0badfb07dade0f2e55b2e777f6b2f670f8fb38c5e9fa1445fed2f0fb5b800e",
    "install.backup.dynamic.export_downloaded_secrets" to "ae37ceaa873c24a5a3c68d5b18cab8d6eee930d43ef2d924224163f1dc31a3b3",
    "install.backup.dynamic.form_failed" to "0f9e7ca0d08107ef88aedb80e715ab09e5dda9b112b46c38465003c2f23f3aa1",
    "install.backup.dynamic.import_changed" to "32278e4a67374659ec954df5b64136502a99a4b380bc0af724744f9233f11b1b",
    "install.backup.dynamic.restore_start_failed" to "d4a3fc81ca2d38a5e54bd5775b77cfc85b11a8749f42befac9de38c9e68f9bd6",
    "install.display.result.failed" to "9085a4a51781ac21a82a34b13505d3e35804e0f4f70796c3f7a3dac6db41224a",
    "install.progress.companion_repair_failed" to "92a679238687c0cdd237e2ff98b2d869b1548ab549cbc8fe7af648513d75a598",
    "install.progress.companion_repair_started" to "4276c988935676d019df70392456fdc509504aeec1ce065aff7c24fdfa85f09c",
    "install.progress.start_failed" to "9103311cc720bc97d955427612ff27b35a1f903804906cd576e5bd7155170d8d",
    "install.tame.hand_back.description" to "e27d15826d370f6cfd6bc1466f8e32e4d3ad4cba7c9cb667272e159113943990",
    "install.tame.hand_back.failed" to "6c9f87a31f1499cbf6a865211a7ee725207affa224f4257af92b067cbeab8118",
    "install.tame.hand_back.scope" to "b9cb065b203403ed171a476f9f380cbd0a71dfc58adf14536b66ca4c3cd75d7d",
    "install.tame.hand_back.warning" to "8b16c4d51ccdd47fca4d075d3bd39208e6edb450a07bec2cd4c90dbfea65b867",
    "install.uninstall.dynamic.confirm" to "7a0a791ef3c4ca2a78a7daadfbc80fb864e90f34ddd590d076f7100f6f122e77",
    "install.uninstall.dynamic.request_failed" to "794548f29d319b9d3ed5f813f3af7385c7844e8226ff9db9f440fa992a21f08f",
    "oauth.callback.stale" to "453e015499c34d971376e4670845e3b60943c834fdd580b9731ff407b4352467",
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
    "runtime.mdns.stale_address" to "8677f10a52a47c0e7df96907de1da8b86cd875d30bb03b25092a3d63c725157c",
    "runtime.power_safety.ack.endpoint_failed" to "8db0a9affb0f9ccc6412f17d2e0e8a38c47fd0f4ba8e7692b3031b628a68a4e2",
    "runtime.power_safety.repair.endpoint_failed" to "00806a21056ce5e3b5faab1e9e31ac1d324b0fef358891ee76b07f9dbfca386c",
    "runtime.zigbee.warning.containment_failed" to "88cf537529fee87a4b905a65852ef15cc37dfae417d97c8947252bc92fc972ec",
    "settings.camera_enabled.help" to "26cbf74a17b8917bdc37624458a557520a5289f5902c34ffba20f4c5fa408a0f",
    "settings.camera_enabled.summary" to "e65ab34035912691390aca7ec68d80e2400983b2ef83350e51ea36c4095a25a2",
    "settings.voice_wake_clips_until.help" to "41f54f9c2954db6b07004fd6635fe0756fa2e57bddd1b2030b160458845e5ac1",
    "settings.voice_wake_clips_until.summary" to "28b8f1170f961ef7550a367f56e2fdad3c55ccb8ac2801e27a8c4a77af24d3b4",
    "settings.wake_on_wave.help" to "71dd28fb047a8aae73292b1975f5d7b6cbe3ccf7ec49d6c32bc992e4b7596bf7",
    "setup.dashboard.path.unknown" to "e371a4824fa6f48df44ac47f2b2a6d4b9f7e16cffb36ccb5fe803d6dfe1dd816",
    "setup.identity.lead" to "acc139244fe4230509a2b21f2ad451c65787d637f60920f7d98f76afe9c14c2d",
    "setup.identity.panel_id.consequence" to "11391c9e4db33e3d19c5a78512029ed387422d250909887f45dc4564c19d14a4",
    "setup.identity.preview_intro" to "e7f49c706a6165932f89dfca00f5e5860835e3ac7a7152aba9652ba9a08be786",
    "setup.renderer.failure.explanation" to "89457edb6167b9b02c6b64d12b9b1816eb9f7fec76ba11facc009ebd59d1d9fa",
    "shell.dashboard_substitute.detail" to "1b33b87eed8112b692093bb12c893c73a31240400c3723a583c424a796b6f221",
    "shell.new_version.installed" to "ba41dd76206c00c1648a9704b306fe5c3904d846b8bed0954010aa897f185f47",
    "shell.runtime.ha_network.banner_severe" to "a0604e58e3dc82e450c3d696c5cae33f4449228cf6246c592677dd3743c9e1dc",
    "shell.runtime.ha_network.banner_warning" to "fb7cc6147f03ef52ad2f09f02f66dc4980cec9d33e72ed47df1251d72d8ebfed",
)

/** English records the Configure Gestures card added; the translation pass that reviews them removes this. */
internal fun gesturesPendingTranslation(key: String): Boolean =
    key.startsWith("configure.gestures.") || key == "configure.group.gestures" || key.startsWith("settings.gesture_overrides.")

/** English records the REST API setting added; the translation pass that reviews them removes this set. */
internal val HA_TIME_PENDING_TRANSLATION = setOf(
    "settings.ha_time_sync.label", "settings.ha_time_sync.summary", "settings.ha_time_sync.help",
    "runtime.ha_time.title", "runtime.ha_time.detail",
)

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

/** English the Zigbee join outcome row added to the Install radio card; the translation pass that reviews them removes this set. */
private val ZIGBEE_JOIN_PENDING_TRANSLATION = setOf("install.radio.last_join") +
    listOf("cancelled", "send_failed", "waiting", "not_received", "no_reply", "searching", "search_ended", "joined", "unobserved")
        .map { "install.radio_join.$it" }

/** English the accessibility lock-screen off driver added to diagnostics capabilities; the translation pass that reviews them removes this set. */
private val ACCESSIBILITY_LOCK_PENDING_TRANSLATION = setOf(
    "dashboard.capability.note.accessibility_lock",
    "dashboard.capability.note.accessibility_lock_wake",
    "dashboard.capability.note.dim_accessibility_lock_grant",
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
