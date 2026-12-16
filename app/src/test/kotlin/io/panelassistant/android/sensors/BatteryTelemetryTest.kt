package io.panelassistant.android.sensors

import android.os.BatteryManager
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.panelassistant.PanelAssistantValueTranslation
import io.panelassistant.android.panelassistant.PanelAssistantWireValue
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryTelemetryTest {
    private val q8Pro = BatteryTelemetry(
        present = true,
        level = 47,
        scale = 50,
        status = BatteryManager.BATTERY_STATUS_DISCHARGING,
        plugged = 0,
        temperature = 246,
        voltage = 4170,
        health = BatteryManager.BATTERY_HEALTH_GOOD,
    )

    @Test fun exposesOnlyTheFiveApprovedChannels() {
        assertEquals(
            setOf("battery_level", "battery_status", "external_power", "battery_temperature", "battery_health"),
            BatteryTelemetry.channels,
        )
        for (excluded in listOf("battery_voltage", "battery_current", "battery_power", "power_source")) {
            assertNull("$excluded must not be in the channel catalogue", PanelAssistantChannelCatalog.describe(excluded))
            assertNull("$excluded must not produce a value", q8Pro.value(excluded))
        }
        assertEquals("94.0", q8Pro.value("battery_level"))
        assertEquals("24.6", q8Pro.value("battery_temperature"))
        assertEquals("discharging", q8Pro.value("battery_status"))
        assertEquals("OFF", q8Pro.value("external_power"))
        assertEquals("good", q8Pro.value("battery_health"))
    }

    @Test fun fullBatteryCanStillBePluggedIn() {
        val full = q8Pro.copy(status = BatteryManager.BATTERY_STATUS_FULL, plugged = BatteryManager.BATTERY_PLUGGED_USB)
        assertEquals("full", full.value("battery_status"))
        assertEquals("ON", full.value("external_power"))
        assertEquals("discharging", q8Pro.value("battery_status"))
        assertEquals("OFF", q8Pro.value("external_power"))
    }

    @Test fun absentBatteryAndUnsupportedReadingsDoNotProduceValues() {
        for (channel in BatteryTelemetry.channels) {
            assertNull(channel, q8Pro.copy(present = false).value(channel))
        }
        val missing = q8Pro.copy(level = -1, voltage = 0, temperature = Int.MIN_VALUE, plugged = -1)
        for (channel in listOf("battery_level", "battery_temperature", "external_power")) {
            assertNull(channel, missing.value(channel))
        }
    }

    @Test fun plausibilityGateRejectsBatterylessFingerprintsAndAdmitsRealBattery() {
        val nspanel86 = BatteryTelemetry(
            present = true, level = 100, scale = 100,
            status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC,
            temperature = 424, voltage = 0, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val deskPanelTestBattery = BatteryTelemetry(
            present = true, level = 50, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 26, voltage = 3300, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val lineageTestBattery = BatteryTelemetry(
            present = true, level = 50, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 26, voltage = 3300, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )

        assertFalse("Sonoff NSPanel 86 (0 V) must be rejected", nspanel86.isRealBattery(profileDeclared = null))
        assertFalse(
            "Android 14 desk panel with test_battery sysfs must be rejected",
            deskPanelTestBattery.isRealBattery(profileDeclared = null, powerSupplyNames = setOf("test_battery", "test_ac")),
        )
        assertFalse(
            "Android 14 desk panel without sysfs access must still be rejected by constant reading",
            deskPanelTestBattery.isRealBattery(profileDeclared = null, powerSupplyNames = null),
        )
        assertFalse(
            "LineageOS test_battery panel must be rejected",
            lineageTestBattery.isRealBattery(profileDeclared = null, powerSupplyNames = setOf("test_battery")),
        )
        assertTrue(
            "Q8 Pro-like battery must pass plausibility",
            q8Pro.isRealBattery(profileDeclared = null, powerSupplyNames = setOf("battery", "usb")),
        )
        assertTrue(
            "Profile-declared battery (Portal Go) is admitted without plausibility filtering",
            nspanel86.isRealBattery(profileDeclared = true),
        )
        assertFalse(
            "Profile-declared battery still requires EXTRA_PRESENT == true",
            q8Pro.copy(present = false).isRealBattery(profileDeclared = true),
        )
        assertFalse(
            "Profile declaring battery=false suppresses even plausible readings",
            q8Pro.isRealBattery(profileDeclared = false),
        )
    }

    @Test fun androidUnknownEnumStateIsDistinctFromMissingTelemetry() {
        for (channel in listOf("battery_status", "battery_health")) {
            val descriptor = checkNotNull(PanelAssistantChannelCatalog.describe(channel))
            assertEquals(
                PanelAssistantWireValue.Known("unknown"),
                PanelAssistantValueTranslation.translate(descriptor, Observation.Known("unknown"), unknownGranted = true),
            )
            assertEquals(
                PanelAssistantWireValue.Unknown("not_readable"),
                PanelAssistantValueTranslation.translate(descriptor, Observation.NoReading(NoReadingReason.NOT_READABLE), unknownGranted = true),
            )
            assertEquals(
                PanelAssistantWireValue.Unavailable,
                PanelAssistantValueTranslation.translate(descriptor, Observation.NoReading(NoReadingReason.NOT_READABLE)),
            )
        }
    }
}
