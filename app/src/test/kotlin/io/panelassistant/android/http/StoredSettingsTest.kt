package io.panelassistant.android.http

import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.profile.BundledProfileFixtures
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * An owner's settings survive an upgrade, an import, a full restore and a rollback. The fixtures are real
 * panels' stores and exports with their private values replaced. Every value they held that changes is listed here.
 *
 * Two pairs do not come from a panel running the release they stand for:
 * - `schema-17-1.0.0-line` is a stand-in for 1.0.0, of which no store was kept. A panel wrote it with version code 2366,
 *   a build shortly before the release whose settings and database code is byte for byte that of tag v1.0.0.
 * - `v1.0.11` was written by the settings code of tag v1.0.11 in a plain test, not by a panel: an empty store took one
 *   set of an owner's choices through that release's own upgrade, settings commit and export.
 */
class StoredSettingsTest {
    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResource("/fixtures/settings/$name")) { "no fixture $name" }.readText()

    private fun store(version: String): List<String> = fixture("store-$version.jsonl").lines().filter(String::isNotEmpty)

    private fun byKey(rows: List<String>): Map<String, String> = rows.map(::JSONArray)
        .associate { it.getString(0) to "${it.getString(1)} ${it.getString(2)}" }

    /** What became of each value held before; values added beside them are left out. */
    private fun lost(before: Map<String, String>, after: Map<String, String>): Map<String, String> =
        before.filter { (key, value) -> after[key] != value }.toSortedMap().mapValues { (key, value) -> "$value -> ${after[key]}" }

    private fun upgraded(version: String) = upgraded(store(version))

    private fun upgraded(rows: List<String>): Pair<Map<String, String>, Map<String, String>> =
        StoredSettingsPanel(rows).use { panel ->
            panel.upgrade()
            val once = panel.rows()
            panel.upgrade()
            assertEquals("a second start changes nothing", once, panel.rows())
            val before = byKey(rows)
            lost(before, byKey(once)) to byKey(once).filterKeys { it !in before }.toSortedMap()
        }

    private val startupMarkers = listOf(
        "boot_chime_silenced", "prevent_idle_dim_applied", "startup_settle_migrated_v1", "touch_sound_settled",
        "wave_switch_migrated",
    ).associate { "device_local_$it" to "boolean 1" }

    @Test fun an_upgrade_from_1_0_keeps_every_value() {
        val wave = mapOf("device_local_wave_switch_migrated" to "boolean 1", "gesture_overrides" to "string {\"wave\":\"none\"}")
        assertEquals("1.0.1", emptyMap<String, String>() to startupMarkers + wave, upgraded("v1.0.1"))
        assertEquals("1.0.3", emptyMap<String, String>() to wave, upgraded("v1.0.3"))
        assertEquals("1.0.11", emptyMap<String, String>() to wave + ("gesture_overrides" to "string {\"wave\":\"wake\"}"), upgraded("v1.0.11"))
    }

    @Test fun an_upgrade_from_schema_17_replaces_only_the_auto_sleep_source() {
        val expected = mapOf("auto_sleep_source" to "string home_assistant -> null", "config_schema" to "int 17 -> int 19") to
            startupMarkers + ("gesture_overrides" to "string {\"wave\":\"none\"}") + ("presence_mode" to "string home_assistant")
        assertEquals("1.0.1 candidate", expected, upgraded("schema-17"))
        assertEquals("1.0.0", expected, upgraded("schema-17-1.0.0-line"))
    }

    /** The 1.0.0 stand-in relabelled as the schema 16 of the 1.0.0 candidates. */
    @Test fun an_upgrade_from_schema_16_replaces_only_the_auto_sleep_source() {
        val relabelled = store("schema-17-1.0.0-line").map { if (it == """["config_schema","int","17"]""") """["config_schema","int","16"]""" else it }
        assertEquals(
            mapOf("auto_sleep_source" to "string home_assistant -> null", "config_schema" to "int 16 -> int 19") to
                startupMarkers + ("gesture_overrides" to "string {\"wave\":\"none\"}") + ("presence_mode" to "string home_assistant"),
            upgraded(relabelled),
        )
    }

    @Test fun an_upgrade_from_schema_14_drops_only_retired_settings_and_shows_home_assistant_navigation() {
        val (lost, added) = upgraded("schema-14")
        assertEquals("boolean 1 -> boolean 0", lost["dashboard_native_kiosk"])
        assertEquals("int 14 -> int 19", lost["config_schema"])
        assertEquals(
            listOf(
                "auto_sleep_source", "dashboard_overscroll", "device_local_legacy_aid_bridge_pending_v1",
                "ha_expose_camera_enabled", "kiosk_companion_packages", "last_discovery_version", "mqtt_address_family",
                "mqtt_broker", "mqtt_password", "mqtt_update_shape_companion", "mqtt_update_shape_paneld", "mqtt_user",
                "panel_assistant_authority", "panel_assistant_mqtt_discovery", "panel_assistant_update_owner_seen_ms",
            ),
            lost.filterValues { it.endsWith("-> null") }.keys.toList(),
        )
        assertEquals(17, lost.size)
        assertEquals(
            startupMarkers + ("gesture_overrides" to "string {\"wave\":\"wake\"}") +
                ("network_address_family" to "string Automatic") + ("presence_mode" to "string home_assistant"),
            added,
        )
    }

    /** A default the panel's profile decides is what an untouched panel exports, and is never stored. */
    @Test fun a_new_panel_stores_no_default_and_exports_its_profiles() {
        fun fresh(profile: String?): Pair<Map<String, String>, List<String>> = StoredSettingsPanel().use { panel ->
            profile?.let { panel.config.attachProfile(BundledProfileFixtures.profile(it)) }
            panel.upgrade()
            panel.exported() to panel.rows()
        }
        val (plain, plainRows) = fresh(null)
        assertEquals(
            mapOf(
                "config_schema" to "int 19", "dashboard_native_kiosk" to "boolean 0", "dashboard_network_warning" to "boolean 1",
                "device_local_boot_chime_silenced" to "boolean 0", "device_local_prevent_idle_dim_applied" to "boolean 0",
                "device_local_startup_settle_migrated_v1" to "boolean 1", "device_local_touch_sound_settled" to "boolean 0",
                "device_local_wave_switch_migrated" to "boolean 1", "friendly_name" to "string Test panel",
                "gesture_overrides" to "string {}", "panel_id" to "string test_panel",
            ),
            byKey(plainRows),
        )
        val expected = mapOf(
            "generic" to emptyMap(),
            "meta-portal-10-gen2" to mapOf("navbar_mode" to "Swipe reveal", "dashboard_zoom" to "85", "voice_enabled" to "true"),
            "wf1589t" to mapOf("navbar_mode" to "Native", "voice_enabled" to "true"),
        )
        expected.forEach { (profile, differs) ->
            val (exported, rows) = fresh(profile)
            assertEquals(profile, differs, exported.filter { (key, value) -> plain[key] != value })
            assertEquals("$profile stores nothing of its own", plainRows, rows)
        }
    }

    /** What the panel would export instead of each value it was given, by import and by full restore. */
    private fun taken(version: String, onto: List<String> = emptyList()) = takenText(fixture("export-$version.json"), onto)

    private fun takenText(text: String, onto: List<String> = emptyList()): Map<String, Map<String, String>> {
        val bundle = requireNotNull(ConfigBundle.parse(text))
        val ways = linkedMapOf<String, StoredSettingsPanel.() -> String>(
            "import" to { import(text) }, "backup" to { restoreBackup(bundle) },
        )
        return ways.mapValues { (way, take) ->
            StoredSettingsPanel(onto).use { panel ->
                panel.upgrade()
                assertEquals(way, ACCEPTED, panel.take())
                lost(bundle.values, panel.exported())
            }
        }
    }

    private fun same(changes: Map<String, String>) = mapOf("import" to changes, "backup" to changes)

    private val logShipping = mapOf(
        "log_ship_enabled" to "true -> null", "log_ship_host" to "logs.example.test -> null", "log_ship_port" to "514 -> null",
        "log_ship_protocol" to "syslog-tcp -> null", "log_ship_system_enabled" to "true -> null",
    )

    // Turning the learner on starts its own observation, even when a backup carries a finished one.
    private val learningRestarts = "dashboard_entity_learning_applied" to "true -> false"

    @Test fun a_1_0_6_export_comes_back_but_for_log_shipping() {
        val retired = logShipping + mapOf(
            "log_ship_enabled" to "false -> null", "log_ship_host" to " -> null",
            "log_ship_protocol" to "syslog-udp -> null", "log_ship_system_enabled" to "false -> null",
        )
        val changes = taken("v1.0.6")
        assertEquals(retired + learningRestarts, changes["backup"])
        // An import drops a client id that comes without its token.
        assertEquals(retired + learningRestarts + ("ha_client_id" to "https://ha.example.test/ -> "), changes["import"])
        // A panel that is signed in keeps its own.
        val signedIn = retired + ("ha_client_id" to "https://ha.example.test/ -> https://panel.example.test/")
        assertEquals("over another panel's settings", same(signedIn), taken("v1.0.6", store("v1.0.1")))
    }

    @Test fun a_1_0_1_export_comes_back_but_for_log_shipping() = assertEquals(same(logShipping), taken("v1.0.1"))

    @Test fun a_1_0_0_line_export_comes_back_but_for_retired_settings() = assertEquals(
        same(logShipping + mapOf("log_ship_system_enabled" to "false -> null", "auto_sleep_source" to "home_assistant -> null")),
        taken("schema-17-1.0.0-line"),
    )

    @Test fun a_1_0_11_export_comes_back_but_for_log_shipping() = assertEquals(
        same(logShipping + ("log_ship_system_enabled" to "false -> null")), taken("v1.0.11"),
    )

    @Test fun a_schema_17_export_comes_back_but_for_retired_settings() = assertEquals(
        same(logShipping + learningRestarts + ("auto_sleep_source" to "home_assistant -> null")),
        taken("schema-17"),
    )

    @Test fun a_schema_14_export_comes_back_but_for_retired_settings() = assertEquals(
        same(
            logShipping + learningRestarts + mapOf(
                "auto_sleep_source" to "home_assistant -> null", "dashboard_native_kiosk" to "true -> false",
                "dashboard_overscroll" to "false -> null", "ha_expose_camera_enabled" to "true -> null",
                "kiosk_companion_packages" to "com.example.companion -> null", "log_ship_system_enabled" to "false -> null",
                "mqtt_address_family" to "Automatic -> null", "mqtt_broker" to "tcp://ha.example.test:1883 -> null",
                "mqtt_password" to "example-password -> null", "mqtt_user" to "example -> null",
            ),
        ),
        taken("schema-14"),
    )

    /** A value other than the default for every setting an export carries, so none can pass by being skipped. */
    private fun everySettingChanged(): ConfigBundle {
        val examples = mapOf(
            "panel_id" to "other_panel", "friendly_name" to "Other panel", "manufacturer" to "Example", "model" to "Example Model",
            "ha_area" to "Example Room", "gesture_overrides" to "{\"wave\":\"wake\"}", "home_dashboard" to "/example-dashboard/0",
            "auto_brightness_minimum_percent" to "20", "auto_brightness_maximum_percent" to "60",
            "auto_brightness_ha_entity" to "sensor.example_light_level", "dashboard_package" to "com.example.dashboard",
            "launcher_package" to "com.example.launcher", "tame_vendor_packages" to "com.example.launcher com.example.vendor",
            "ha_url" to "https://ha.example.test", "ha_token" to "example-access-token", "ha_token_expiry" to "1893456000",
            "ha_refresh_token" to "example-refresh-token", "ha_client_id" to "https://ha.example.test/",
            // This panel has no navigation bar of its own to choose.
            "navbar_mode" to "Swipe reveal",
            // "Keep ADB off", which this turns on, refuses it.
            "usb_adb_persist" to "false",
            // Longer than the 16 KiB any other text setting may hold, in the order the panel saves it.
            "dashboard_entity_overrides" to (1..1_200).map { "+sensor.example_reading_$it" }.sorted().joinToString("\n"),
            "voice_wake_words" to "[\"hey_jarvis\"]", "voice_pipelines" to "{\"hey_jarvis\":\"example-pipeline\"}",
            "voice_require_speech" to "[\"hey_jarvis\"]",
        )
        // A certificate must be a real one, and the owner's own switches are never in an export.
        val left = SettingsRegistry.ownerOnlyKeys + "ha_trusted_certificates"
        val settings = SettingsRegistry.settable().filterNot { it.transient || it.key in left }.associate { spec ->
            val value = examples[spec.key] ?: when (spec.type) {
                SettingType.BOOL -> (spec.default != "true").toString()
                SettingType.ENUM -> spec.options.last { it != spec.default }
                SettingType.INT, SettingType.FLOAT ->
                    listOfNotNull(spec.max, spec.min).first { it != spec.default.toDouble() }.toBigDecimal().toBigInteger().toString()
                else -> error("add an example of ${spec.key}")
            }
            spec.key to (SettingValue.validate(spec, value) as Validation.Ok).normalized
        }
        val shared = SettingsRegistry.persistedExposureDefaults().mapValues { (_, default) -> (!default).toString() }
        return ConfigBundle(ConfigBundle.KIND_CONFIG, SettingsRegistry.SCHEMA, "2026-01-01T00:00:00Z", "ha-paneld", settings + shared)
    }

    @Test fun every_setting_survives_an_import_a_backup_and_a_rollback() {
        val bundle = everySettingChanged()
        assertEquals(same(mapOf(learningRestarts)), takenText(bundle.serialize()))
        StoredSettingsPanel().use { panel ->
            panel.upgrade()
            assertEquals(ACCEPTED, panel.restoreBackup(bundle))
            val before = panel.exported()
            // "Automatic" would ask Android for its language, which a plain test does not have.
            assertEquals(ACCEPTED, panel.import(fixture("export-v1.0.6.json").replace("\"ui_language\": \"auto\"", "\"ui_language\": \"en\"")))
            assertEquals(RESTORED, panel.rollBack())
            assertEquals(emptyMap<String, String>(), lost(before, panel.exported()))
        }
    }

    /** An export that turns the learner on claims a finished one when it is taken again; nothing else moves. */
    @Test fun a_second_import_changes_nothing_but_the_learners_claim() {
        val claimed = mapOf("dashboard_entity_learning_applied" to "boolean 0 -> boolean 1")
        val expected = mapOf("schema-14" to claimed, "schema-17" to claimed, "schema-17-1.0.0-line" to emptyMap(), "v1.0.1" to emptyMap(),
            "v1.0.6" to claimed, "v1.0.11" to emptyMap())
        val changes = expected.mapValues { (version, _) ->
            StoredSettingsPanel().use { panel ->
                panel.upgrade()
                assertEquals(ACCEPTED, panel.import(fixture("export-$version.json")))
                val once = byKey(panel.rows())
                assertEquals(ACCEPTED, panel.import(fixture("export-$version.json")))
                lost(once, byKey(panel.rows()))
            }
        }
        assertEquals(expected, changes)
    }

    /**
     * A rollback gives back every value but one: a restored Area counts as the owner's, the safe reading of a
     * revision that does not say who chose it. It also stores the defaults the panel had only followed, and
     * counts one more change of auto-sleep. The stored Wake on wave row, which only the upgrade reads, keeps the
     * import's value: the panel's wave is in its gesture choices.
     */
    @Test fun rolling_back_an_import_gives_the_panel_its_own_settings_again() {
        val area = "device_local_ha_area_user_override" to "boolean 0 -> boolean 1"
        val unread = "wake_on_wave" to "boolean 1 -> boolean 0"
        val expected = mapOf("schema-14" to mapOf(area, unread), "schema-17" to mapOf(area),
            "schema-17-1.0.0-line" to mapOf(area), "v1.0.1" to mapOf(area), "v1.0.11" to mapOf(unread))
        val changes = expected.mapValues { (version, _) ->
            StoredSettingsPanel(store(version)).use { panel ->
                panel.upgrade()
                val before = byKey(panel.rows())
                // Changing to "Automatic" would ask Android for its language, which a plain test does not have.
                val language = panel.exported()["ui_language"]
                assertEquals(ACCEPTED, panel.import(fixture("export-v1.0.6.json").replace("\"ui_language\": \"auto\"", "\"ui_language\": \"$language\"")))
                assertEquals(RESTORED, panel.rollBack())
                lost(before, byKey(panel.rows())) - "auto_sleep_generation_v1"
            }
        }
        assertEquals(expected, changes)
    }

    /** The owner chose nothing, so going back to before an update must leave what the panel's profile decided. */
    @Test fun rolling_back_an_update_keeps_the_defaults_of_the_panels_profile() {
        val changes = listOf("generic", "wf1589t", "meta-portal-10-gen2").associateWith { profile ->
            StoredSettingsPanel().use { panel ->
                panel.config.attachProfile(BundledProfileFixtures.profile(profile))
                panel.upgrade()
                val before = panel.exported()
                panel.recordBeforeUpdate()
                assertEquals(RESTORED, panel.rollBack())
                lost(before, panel.exported())
            }
        }
        assertEquals(changes.mapValues { emptyMap<String, String>() }, changes)
    }

    private companion object {
        const val ACCEPTED = "applied errors=[] warnings=[]"
        const val RESTORED = "restored errors=[] warnings=[]"
    }
}
