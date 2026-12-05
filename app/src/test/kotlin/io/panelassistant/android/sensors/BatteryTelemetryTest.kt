package io.panelassistant.android.sensors

import android.os.BatteryManager
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.panelassistant.PanelAssistantValueTranslation
import io.panelassistant.android.panelassistant.PanelAssistantWireValue
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryTelemetryTest {
    private val battery = BatteryTelemetry(
        present = true,
        level = 47,
        scale = 50,
        status = BatteryManager.BATTERY_STATUS_DISCHARGING,
        plugged = 0,
        temperature = 246,
        voltage = 4170,
        health = BatteryManager.BATTERY_HEALTH_GOOD,
        current = -748_000,
    )

    @Test fun measurementsUseAndroidUnitsAndSignedNetPower() {
        assertEquals("94.0", battery.value("battery_level"))
        assertEquals("24.6", battery.value("battery_temperature"))
        assertEquals("4.17", battery.value("battery_voltage"))
        assertEquals("-748.0", battery.value("battery_current"))
        assertEquals(-3.11916, battery.value("battery_power")!!.toDouble(), 0.000001)
        val charging = battery.copy(current = 748_000)
        assertEquals(3.11916, charging.value("battery_power")!!.toDouble(), 0.000001)
        assertEquals("0.0", battery.copy(current = 0).value("battery_current"))
    }

    @Test fun fullBatteryCanStillBePluggedIn() {
        val full = battery.copy(status = BatteryManager.BATTERY_STATUS_FULL, plugged = BatteryManager.BATTERY_PLUGGED_USB)
        assertEquals("full", full.value("battery_status"))
        assertEquals("ON", full.value("external_power"))
        assertEquals("usb", full.value("power_source"))
        assertEquals("discharging", battery.value("battery_status"))
        assertEquals("OFF", battery.value("external_power"))
        assertEquals("none", battery.value("power_source"))
        assertEquals("other", full.copy(plugged = 8).value("power_source"))
    }

    @Test fun absentBatteryAndUnsupportedReadingsDoNotProduceValues() {
        for (channel in BatteryTelemetry.channels) {
            assertNull(channel, battery.copy(present = false).value(channel))
        }
        val missing = battery.copy(level = -1, voltage = 0, temperature = Int.MIN_VALUE, current = Int.MIN_VALUE, plugged = -1)
        for (channel in listOf("battery_level", "battery_voltage", "battery_temperature", "battery_current",
            "battery_power", "external_power", "power_source")) {
            assertNull(channel, missing.value(channel))
        }
        assertNull(battery.copy(current = Int.MIN_VALUE).value("battery_power"))
        assertNull(battery.copy(voltage = 0).value("battery_power"))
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
