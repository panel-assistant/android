package io.panelassistant.android.http

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.Migrations
import io.panelassistant.android.config.SettingsRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 1.0.9 or 1.0.10 backup carries one config value for every settable, non-transient setting those
 * releases defined, Keep USB ADB on included. Restore is all or nothing, so each of those keys must be
 * one this release still accepts (or drops on migration), or the owner's backup is refused outright.
 */
class RestorePlanMaintenanceBackupTest {

    /** The config keys the 1.0.10 backup builder writes: its settable specs, less transient and entity-state keys. */
    private val maintenanceBackupKeys = listOf(
        "adb_keep_off",
        "auto_brightness",
        "auto_brightness_ha_entity",
        "auto_brightness_maximum_percent",
        "auto_brightness_minimum_percent",
        "auto_brightness_response_percent",
        "auto_sleep",
        "auto_sleep_touch_delay_seconds",
        "camera_enabled",
        "camera_exposure",
        "camera_fps",
        "camera_kbps",
        "camera_resolution",
        "dark_mode",
        "dashboard_entity_auto_runtime",
        "dashboard_entity_auto_static",
        "dashboard_entity_learning",
        "dashboard_fullscreen",
        "dashboard_idle_return_min",
        "dashboard_native_kiosk",
        "dashboard_network_warning",
        "dashboard_package",
        "dashboard_theme",
        "dashboard_zoom",
        "friendly_name",
        "ha_area",
        "ha_client_id",
        "ha_refresh_token",
        "ha_token",
        "ha_token_expiry",
        "ha_url",
        "home_dashboard",
        "keep_awake",
        "kiosk_lock",
        "launcher_package",
        "log_ship_enabled",
        "log_ship_host",
        "log_ship_port",
        "log_ship_protocol",
        "log_ship_system_enabled",
        "manufacturer",
        "model",
        "navbar_mode",
        "network_adb",
        "network_address_family",
        "panel_id",
        "presence_mode",
        "prevent_idle_dim",
        "room_temp_offset",
        "silence_boot_chime",
        "tame_vendor_packages",
        "touch_sound",
        "ui_language",
        "usb_adb_persist",
        "voice_audio_source",
        "voice_capture_channels",
        "voice_capture_downmix",
        "voice_capture_rate",
        "voice_enabled",
        "voice_mic_gain_db",
        "voice_pipelines",
        "voice_sensitivity",
        "voice_stop_word",
        "voice_wake_words",
        "wake_on_wave",
        "watchdog_enabled",
            "zigbee_router"

    )

    /** The Home Assistant exposure flags the same builder writes, one per setting 1.0.10 could expose. */
    private val maintenanceExposureKeys = listOf(
        "ha_expose_auto_brightness",
        "ha_expose_auto_sleep",
        "ha_expose_auto_sleep_activity",
        "ha_expose_cpu_governor",
        "ha_expose_dashboard_idle_return_min",
        "ha_expose_dashboard_theme",
        "ha_expose_diag_boot",
        "ha_expose_diag_cpu",
        "ha_expose_diag_ip",
        "ha_expose_diag_memory",
        "ha_expose_diag_soc_temp",
        "ha_expose_diag_wifi_outages_24h",
        "ha_expose_diag_wifi_rssi",
        "ha_expose_diag_wifi_ssid",
        "ha_expose_humidity",
        "ha_expose_illuminance",
        "ha_expose_kiosk_lock",
        "ha_expose_navbar_mode",
        "ha_expose_network_adb",
        "ha_expose_presence_mode",
        "ha_expose_proximity",
        "ha_expose_proximity_level",
        "ha_expose_room_humidity",
        "ha_expose_room_temp",
        "ha_expose_screen",
        "ha_expose_temperature",
        "ha_expose_touch_sound",
        "ha_expose_volume",
        "ha_expose_wake_on_wave",
    )

    private val legacyValues = mapOf(
        "log_ship_enabled" to "false",
        "log_ship_system_enabled" to "false",
        "log_ship_host" to "",
        "log_ship_port" to "514",
        "log_ship_protocol" to "udp",
    )

    private fun maintenanceBackup(usbAdbPersist: String): Map<String, String> =
        maintenanceBackupKeys.associateWith { key ->
            when (key) {
                "usb_adb_persist" -> usbAdbPersist
                "panel_id" -> "alpha"
                in legacyValues -> legacyValues.getValue(key)
                else -> SettingsRegistry.spec(key)?.default ?: ""
            }
        } + maintenanceExposureKeys.associateWith { "false" }

    private fun plan(archived: Map<String, String>): RestoreSettingsDecision {
        val (migrated, _) = Migrations.migrate(SettingsRegistry.SCHEMA, archived)
        return planRestoreSettings(migrated, null)
    }

    @Test fun `a 1_0_10 Meta Portal backup with Keep USB ADB on restores`() {
        val decision = plan(maintenanceBackup(usbAdbPersist = "true"))

        assertTrue("backup must restore, errors were ${decision.errors}", decision.errors.isEmpty())
        assertEquals("true", decision.accepted["usb_adb_persist"])
        assertEquals("alpha", decision.accepted["panel_id"])
        maintenanceExposureKeys.forEach { assertEquals(" is restored", "false", decision.accepted[it]) }
        legacyValues.keys.forEach { assertFalse("$it is dropped on migration", decision.accepted.containsKey(it)) }
    }

    @Test fun `Keep ADB off skips only the conflicting USB choice on a capable Portal`() {
        val portal = Capabilities(canPersistUsbAdb = true)
        fun restore(usb: String, keepOff: Boolean): RestoreConfigPlan {
            val decision = plan(maintenanceBackup(usb))
            return RestoreConfigPlan(decision.accepted, emptyList(), decision.errors)
                .withAvailableLiveSettings(portal, keepOff)
        }
        val filtered = restore("true", keepOff = true)
        assertTrue(filtered.errors.isEmpty())
        assertEquals("alpha", filtered.values["panel_id"])
        assertFalse("usb_adb_persist" in filtered.values)
        assertTrue("usb_adb_persist" in filtered.skipped)
        assertTrue(filtered.warnings.any { it.startsWith("usb_adb_persist:") && "Keep ADB off" in it })
        assertEquals("false", restore("false", keepOff = true).values["usb_adb_persist"])
        assertEquals("true", restore("true", keepOff = false).values["usb_adb_persist"])
    }

    @Test fun `a restored Keep ADB off choice conflicts only if the panel can apply it`() {
        val decision = plan(maintenanceBackup("true") + ("adb_keep_off" to "true"))
        val archive = RestoreConfigPlan(decision.accepted, emptyList(), decision.errors)
        val capable = Capabilities(networkAdb = true, canPersistUsbAdb = true)
        val locked = archive.withAvailableLiveSettings(capable)
        assertEquals("true", locked.values["adb_keep_off"])
        assertFalse("usb_adb_persist" in locked.values)
        assertTrue(locked.warnings.any { it.startsWith("usb_adb_persist:") && "Keep ADB off" in it })

        val usbOnly = archive.withAvailableLiveSettings(Capabilities(canPersistUsbAdb = true))
        assertTrue("adb_keep_off" in usbOnly.skipped)
        assertEquals("true", usbOnly.values["usb_adb_persist"])
    }

    @Test fun `a 1_0_10 backup from any other panel restores and its Keep USB ADB off is not skipped`() {
        val decision = plan(maintenanceBackup(usbAdbPersist = "false"))

        assertTrue("backup must restore, errors were ${decision.errors}", decision.errors.isEmpty())
        assertEquals("false", decision.accepted["usb_adb_persist"])
        val nonPortal = Capabilities()
        assertFalse(
            "the off value is a safe no-op on a panel that cannot keep USB ADB on",
            "usb_adb_persist" in unavailableRestoreSettings(mapOf("usb_adb_persist" to "false"), nonPortal),
        )
        assertTrue(
            "an on value is skipped where the panel cannot keep USB ADB on",
            "usb_adb_persist" in unavailableRestoreSettings(mapOf("usb_adb_persist" to "true"), nonPortal),
        )
    }
}
