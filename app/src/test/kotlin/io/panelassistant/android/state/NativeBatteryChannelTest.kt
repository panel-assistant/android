package io.panelassistant.android.state

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.sensors.AndroidBatteryTelemetry
import io.panelassistant.android.sensors.BatteryTelemetry
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Battery presence and live broadcast updates through the real [AndroidBatteryTelemetry],
 * production [PanelStateCore], and [PanelAssistantStateReporter] / [PanelAssistantChannelCatalog]:
 * batteryless fingerprints create zero descriptors in `hello`, while a real battery
 * (profile-declared or plausible, such as a Q8 Pro) gets exactly the five approved entities
 * and updates when a changed `ACTION_BATTERY_CHANGED` broadcast arrives.
 */
internal class NativeBatteryChannelTest : PanelRuntimeRig() {
    private val expectedFive = setOf(
        "battery_level", "battery_status", "external_power", "battery_temperature", "battery_health",
    )
    private val excluded = setOf("battery_voltage", "battery_current", "battery_power", "power_source")

    private class FakeBatteryIntent(private val telemetry: BatteryTelemetry) : Intent() {
        override fun getAction(): String = ACTION_BATTERY_CHANGED
        override fun hasExtra(name: String?): Boolean = name == BatteryManager.EXTRA_PRESENT
        override fun getBooleanExtra(name: String?, defaultValue: Boolean): Boolean =
            if (name == BatteryManager.EXTRA_PRESENT) telemetry.present else defaultValue
        override fun getIntExtra(name: String?, defaultValue: Int): Int = when (name) {
            BatteryManager.EXTRA_LEVEL -> telemetry.level
            BatteryManager.EXTRA_SCALE -> telemetry.scale
            BatteryManager.EXTRA_STATUS -> telemetry.status
            BatteryManager.EXTRA_PLUGGED -> telemetry.plugged
            BatteryManager.EXTRA_TEMPERATURE -> telemetry.temperature
            BatteryManager.EXTRA_VOLTAGE -> telemetry.voltage
            BatteryManager.EXTRA_HEALTH -> telemetry.health
            else -> defaultValue
        }
    }

    private class FakeBatteryContext(
        var sticky: Intent?,
        var failRegister: Boolean = false,
    ) : ContextWrapper(null) {
        var registeredReceiver: BroadcastReceiver? = null
        var registerCalls = 0
        var unregisterCalls = 0

        override fun getApplicationContext(): Context = this

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
            if (receiver != null) {
                if (failRegister) throw SecurityException("denied")
                registerCalls++
                registeredReceiver = receiver
            }
            return sticky
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            unregisterCalls++
            if (registeredReceiver === receiver) registeredReceiver = null
        }

        fun sendBroadcast(telemetry: BatteryTelemetry) {
            val intent = FakeBatteryIntent(telemetry)
            sticky = intent
            registeredReceiver?.onReceive(this, intent)
        }
    }

    private fun telemetryFor(
        telemetry: BatteryTelemetry,
        profileDeclared: Boolean? = null,
        powerSupplyNames: Set<String>? = null,
    ): Pair<FakeBatteryContext, AndroidBatteryTelemetry> {
        val ctx = FakeBatteryContext(FakeBatteryIntent(telemetry))
        val source = AndroidBatteryTelemetry(
            context = ctx,
            batteryDeclared = profileDeclared,
            powerSupplyNames = { powerSupplyNames },
        )
        return ctx to source
    }

    @Test(timeout = 90_000) fun sonoffNsPanel86BatterylessFingerprintOffersNoBatteryEntities() {
        val nspanel86 = BatteryTelemetry(
            present = true, level = 100, scale = 100,
            status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC,
            temperature = 424, voltage = 0, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val (_, source) = telemetryFor(
            nspanel86,
            profileDeclared = BundledProfileFixtures.bundledById.getValue("nspanel-pro").profile().batteryDeclared,
        )
        assertHelloBatteryChannels(source, expectedDescribed = emptySet(), expectedUnsupported = expectedFive)
    }

    @Test(timeout = 90_000) fun android14DeskPanelTestBatteryOffersNoBatteryEntities() {
        val deskPanel = BatteryTelemetry(
            present = true, level = 50, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 26, voltage = 3300, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val (_, withSysfs) = telemetryFor(
            deskPanel,
            profileDeclared = BundledProfileFixtures.bundledById.getValue("wf1589t").profile().batteryDeclared,
            powerSupplyNames = setOf("test_battery", "test_ac"),
        )
        assertHelloBatteryChannels(withSysfs, expectedDescribed = emptySet(), expectedUnsupported = expectedFive)

        // Same panel if SELinux blocks /sys/class/power_supply listing.
        val (_, withoutSysfs) = telemetryFor(deskPanel, profileDeclared = null, powerSupplyNames = null)
        assertHelloBatteryChannels(withoutSysfs, expectedDescribed = emptySet(), expectedUnsupported = expectedFive)
    }

    @Test(timeout = 90_000) fun lineageOsTestBatteryOffersNoBatteryEntities() {
        val lineage = BatteryTelemetry(
            present = true, level = 50, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 26, voltage = 3300, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val (_, source) = telemetryFor(lineage, profileDeclared = null, powerSupplyNames = setOf("test_battery"))
        assertHelloBatteryChannels(source, expectedDescribed = emptySet(), expectedUnsupported = expectedFive)
    }

    @Test(timeout = 90_000) fun q8ProStickyAndChangedBroadcastReachProductionReporter() {
        val initial = BatteryTelemetry(
            present = true, level = 94, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 246, voltage = 4170, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val (ctx, source) = telemetryFor(
            initial,
            profileDeclared = BundledProfileFixtures.bundledById.getValue("generic").profile().batteryDeclared,
            powerSupplyNames = setOf("battery", "usb"),
        )
        val rig = rig(battery = source)
        try {
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            rig.start()
            assertEquals(1, ctx.registerCalls)
            assertTrue(kotlinx.coroutines.runBlocking { rig.core.observeForNativeHello { true } })
            val offer = native.offer()
            assertEquals(expectedFive, offer.descriptors.map { it.channel }.filter { it in expectedFive || it in excluded }.toSet())
            assertEquals(emptySet<String>(), offer.unsupported.filter { it in expectedFive || it in excluded }.toSet())

            native.open(offer.descriptors, unknownGranted = true)
            val fullBegin = JSONObject(requireNotNull(native.next(1, "session", 0)))
            native.onResult(PanelAssistantReportResult.Acknowledged(1, emptyMap()), 0)
            // Drain full_end so the reporter transitions to delta mode.
            native.next(2, "session", 1)?.let { native.onResult(PanelAssistantReportResult.Acknowledged(2, emptyMap()), 1) }

            val initialObs = observationsByChannel(fullBegin)
            assertEquals(94.0, initialObs.getValue("battery_level").getDouble("value"), 0.001)
            assertEquals(false, initialObs.getValue("external_power").getBoolean("value"))
            assertEquals("discharging", initialObs.getValue("battery_status").getString("value"))
            assertEquals(24.6, initialObs.getValue("battery_temperature").getDouble("value"), 0.001)
            assertEquals("good", initialObs.getValue("battery_health").getString("value"))

            // Deliver a changed broadcast through the registered BroadcastReceiver.
            ctx.sendBroadcast(initial.copy(level = 95, status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC))
            val deltaObs = mutableMapOf<String, JSONObject>()
            val deadline = System.nanoTime() + 10_000_000_000L
            var msgId = 3L
            while (System.nanoTime() < deadline &&
                (deltaObs["battery_level"]?.optDouble("value") != 95.0 ||
                    deltaObs["external_power"]?.optBoolean("value") != true ||
                    deltaObs["battery_status"]?.optString("value") != "charging")
            ) {
                val frame = native.next(msgId, "session", msgId)
                if (frame != null) {
                    native.onResult(PanelAssistantReportResult.Acknowledged(msgId, emptyMap()), msgId)
                    deltaObs.putAll(observationsByChannel(JSONObject(frame)))
                    msgId++
                } else {
                    Thread.sleep(20)
                }
            }
            assertEquals(95.0, deltaObs.getValue("battery_level").getDouble("value"), 0.001)
            assertEquals(true, deltaObs.getValue("external_power").getBoolean("value"))
            assertEquals("charging", deltaObs.getValue("battery_status").getString("value"))
        } finally {
            rig.close()
        }
        assertEquals(1, ctx.unregisterCalls)
        assertNull(ctx.registeredReceiver)
    }

    private fun observationsByChannel(report: JSONObject): Map<String, JSONObject> {
        val arr = report.getJSONArray("observations")
        return (0 until arr.length()).map(arr::getJSONObject).associateBy { it.getString("channel") }
    }

    @Test(timeout = 90_000) fun metaPortalGoProfileDeclaresBatteryAndOffersAllFive() {
        val portalGo = BundledProfileFixtures.bundledById.getValue("meta-portal-go").profile()
        assertEquals(true, portalGo.batteryDeclared)
        val telemetry = BatteryTelemetry(
            present = true, level = 80, scale = 100,
            status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC,
            temperature = 290, voltage = 0, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        val (_, source) = telemetryFor(telemetry, profileDeclared = portalGo.batteryDeclared)
        assertHelloBatteryChannels(source, expectedDescribed = expectedFive, expectedUnsupported = emptySet())
    }

    @Test(timeout = 90_000) fun receiverLifecycleHandlesRepeatStartStopAndRegistrationFailure() {
        val q8Pro = BatteryTelemetry(
            present = true, level = 80, scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING, plugged = 0,
            temperature = 250, voltage = 4050, health = BatteryManager.BATTERY_HEALTH_GOOD,
        )
        // Repeat start is idempotent; stop unregisters cleanly; stale broadcasts are ignored.
        val (ctx, source) = telemetryFor(q8Pro, profileDeclared = null, powerSupplyNames = setOf("battery"))
        var changes = 0
        source.start { changes++ }
        source.start { changes++ }
        assertEquals(1, ctx.registerCalls)
        val staleListener = ctx.registeredReceiver!!
        source.stop()
        source.stop()
        assertEquals(1, ctx.unregisterCalls)
        assertNull(ctx.registeredReceiver)
        staleListener.onReceive(ctx, FakeBatteryIntent(q8Pro.copy(level = 79)))
        assertEquals(0, changes)

        // Failed registration leaves no leaked receiver and stop() stays safe.
        val failCtx = FakeBatteryContext(FakeBatteryIntent(q8Pro), failRegister = true)
        val failSource = AndroidBatteryTelemetry(failCtx, batteryDeclared = null, powerSupplyNames = { setOf("battery") })
        val failed = runCatching { failSource.start { changes++ } }
        assertTrue(failed.isFailure)
        assertNull(failCtx.registeredReceiver)
        failSource.stop()
        assertEquals(0, failCtx.unregisterCalls)
    }

    private fun assertHelloBatteryChannels(
        source: AndroidBatteryTelemetry,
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
