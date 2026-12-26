package io.panelassistant.android.http

import io.panelassistant.android.PanelCommandDispatcher
import io.panelassistant.android.config.SettingsRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneldServerConfigWiringTest {
    @Test fun httpRoutesEveryApplicableLiveSettingThroughTheSharedDispatcher() {
        val registryKeys = SettingsRegistry.liveApplyKeys()
        val expectedKeys = setOf(
            "auto_brightness", "auto_brightness_ha_entity", "auto_brightness_minimum_percent", "auto_brightness_maximum_percent",
            "adb_keep_off", "auto_brightness_response_percent", "auto_sleep", "auto_sleep_touch_delay_seconds", "bluetooth_proxy",
            "cpu_governor", "dashboard_fullscreen", "dashboard_idle_return_min", "dashboard_theme", "ha_area", "ha_time_sync", "home_dashboard", "kiosk_lock",
            "microphone_mute",
            "navbar_mode", "network_adb", "presence_mode", "prevent_idle_dim", "room_lights_presence", "silence_boot_chime", "stop_firmware_log_recorder",
            "touch_sound", "usb_adb_persist", "voice_enabled", "wake_on_wave", "watchdog_enabled",
            "zigbee_router", "zigbee_supervision", "room_noise_sensor", "adaptive_volume", "adaptive_volume_quiet_percent",
        )

        assertEquals(expectedKeys, registryKeys.toSet())
        assertEquals(registryKeys, PaneldServer.HTTP_LIVE_KEYS)
        assertEquals(expectedKeys, PanelCommandDispatcher.APPLY_SETTING_KEYS)
        assertTrue(registryKeys.all { SettingsRegistry.spec(it)?.readOnly == false })
    }
}
