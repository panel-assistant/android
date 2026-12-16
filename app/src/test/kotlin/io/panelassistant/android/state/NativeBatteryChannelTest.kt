package io.panelassistant.android.state

import android.os.BatteryManager
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.sensors.BatteryTelemetry
import io.panelassistant.android.sensors.BatteryTelemetrySource
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Battery presence through the production state core and channel catalogue:
 * batteryless fingerprints create zero descriptors in `hello`, while a real battery
 * (profile-declared or plausible, such as a Q8 Pro) gets exactly the five approved entities.
 */
internal class NativeBatteryChannelTest : PanelRuntimeRig() {
    private val expectedFive = setOf(
        "battery_level", "battery_status", "external_power", "battery_temperature", "battery_health",
    )
    private val excluded = setOf("battery_voltage", "battery_current", "battery_power", "power_source")

    private fun fakeSource(
        telemetry: BatteryTelemetry,
        profileDeclared: Boolean? = null,
        powerSupplyNames: Set<String>? = null,
    ) = object : BatteryTelemetrySource {
        override val snapshot: BatteryTelemetry = telemetry
        override val present: Boolean = telemetry.isRealBattery(profileDeclared, powerSupplyNames)
        override fun start(onChange: () -> Unit) = Unit
        override fun stop() = Unit
    }

    @Test(timeout = 90_000) fun sonoffNsPanel86BatterylessFingerprintOffersNoBatteryEntities() {
        val nspanel86 = BatteryTelemetry(
            present = true, level = 100, scale = 100,
            status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC,
            temperature = 424, voltage = 0, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        assertHelloBatteryChannels(
            fakeSource(nspanel86, profileDeclared = BundledProfileFixtures.bundledById.getValue("nspanel-pro").profile().batteryDeclared),
            expectedDescribed = emptySet(),
            expectedUnsupported = expectedFive,
        )
    }

    @Test(timeout = 90_000) fun android14DeskPanelTestBatteryOffersNoBatteryEntities() {
        val deskPanel = BatteryTelemetry(
            present = true, level = 50, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 26, voltage = 3300, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        assertHelloBatteryChannels(
            fakeSource(deskPanel, profileDeclared = BundledProfileFixtures.bundledById.getValue("wf1589t").profile().batteryDeclared, powerSupplyNames = setOf("test_battery", "test_ac")),
            expectedDescribed = emptySet(),
            expectedUnsupported = expectedFive,
        )
        // Same panel if SELinux blocks /sys/class/power_supply listing.
        assertHelloBatteryChannels(
            fakeSource(deskPanel, profileDeclared = null, powerSupplyNames = null),
            expectedDescribed = emptySet(),
            expectedUnsupported = expectedFive,
        )
    }

    @Test(timeout = 90_000) fun lineageOsTestBatteryOffersNoBatteryEntities() {
        val lineage = BatteryTelemetry(
            present = true, level = 50, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 26, voltage = 3300, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        assertHelloBatteryChannels(
            fakeSource(lineage, profileDeclared = null, powerSupplyNames = setOf("test_battery")),
            expectedDescribed = emptySet(),
            expectedUnsupported = expectedFive,
        )
    }

    @Test(timeout = 90_000) fun q8ProLikeBatteryOffersExactlyTheFiveApprovedEntities() {
        val q8Pro = BatteryTelemetry(
            present = true, level = 94, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 246, voltage = 4170, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        assertHelloBatteryChannels(
            fakeSource(q8Pro, profileDeclared = BundledProfileFixtures.bundledById.getValue("generic").profile().batteryDeclared, powerSupplyNames = setOf("battery", "usb")),
            expectedDescribed = expectedFive,
            expectedUnsupported = emptySet(),
        )
    }

    @Test(timeout = 90_000) fun metaPortalGoProfileDeclaresBatteryAndOffersAllFive() {
        val portalGo = BundledProfileFixtures.bundledById.getValue("meta-portal-go").profile()
        assertEquals(true, portalGo.batteryDeclared)
        val telemetry = BatteryTelemetry(
            present = true, level = 80, scale = 100,
            status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC,
            temperature = 290, voltage = 0, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        assertHelloBatteryChannels(
            fakeSource(telemetry, profileDeclared = portalGo.batteryDeclared),
            expectedDescribed = expectedFive,
            expectedUnsupported = emptySet(),
        )
    }

    private fun assertHelloBatteryChannels(
        source: BatteryTelemetrySource,
        expectedDescribed: Set<String>,
        expectedUnsupported: Set<String>,
    ) {
        val rig = rig(battery = source)
        try {
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            rig.start()
            val offer = native.offer()
            val describedBattery = offer.descriptors.map { it.channel }.filter { it in expectedFive || it in excluded }.toSet()
            val unsupportedBattery = offer.unsupported.filter { it in expectedFive || it in excluded }.toSet()
            assertEquals("battery descriptors in hello", expectedDescribed, describedBattery)
            assertEquals("battery unsupported in hello", expectedUnsupported, unsupportedBattery)
            for (ch in excluded) {
                assertNull("$ch must not exist in channel catalogue", PanelAssistantChannelCatalog.describe(ch))
                assertFalse("$ch must not be offered", offer.descriptors.any { it.channel == ch })
            }
            assertTrue("unrelated screen channel stays described", offer.descriptors.any { it.channel == "screen" })
        } finally {
            rig.close()
        }
    }
}
