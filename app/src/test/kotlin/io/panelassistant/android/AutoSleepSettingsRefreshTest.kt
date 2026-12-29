package io.panelassistant.android

import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.SystemClock
import io.panelassistant.android.control.AutoSleepController
import io.panelassistant.android.control.AutoSleepLearnedLease
import io.panelassistant.android.control.AutoSleepLearning
import io.panelassistant.android.control.AutoSleepLocalEvidence
import io.panelassistant.android.control.AutoSleepManagerHandle
import io.panelassistant.android.control.AutoSleepRoomLightsHandle
import io.panelassistant.android.control.AutoSleepRuntimeConfig
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.sensors.proximityReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A settings change hands Auto sleep the panel's presence again. It must be the presence the reporter still holds,
 * because someone who comes back while a clear reading is held causes no new report to correct it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoSleepSettingsRefreshTest {
    @Test fun someoneWhoComesBackDuringTheHoldKeepsTheScreenOn() = panel {
        hand(near = true)
        wait(seconds = 60)
        hand(near = false)
        wait(seconds = 1)
        enableAutoSleep()
        assertFalse("a wake check still reads the sensor itself", reporter.proximityPresenceNear())
        wait(seconds = 1)
        hand(near = true)
        wait(seconds = SLEEP_DELAY_S + 60)
        assertFalse("the screen slept with someone at the panel", screen.isIntendedOff())
        assertEquals("source_active", status("reason"))
    }

    @Test fun someoneAtThePanelWhoChangesTheSettingKeepsTheScreenOn() = panel {
        hand(near = true)
        enableAutoSleep()
        wait(seconds = SLEEP_DELAY_S + 60)
        assertFalse("the screen slept with someone at the panel", screen.isIntendedOff())
        assertEquals("source_active", status("reason"))
    }

    @Test fun someoneWhoLeavesStillStartsTheCountdown() = panel {
        hand(near = true)
        wait(seconds = 60)
        hand(near = false)
        wait(seconds = 1)
        enableAutoSleep()
        wait(seconds = SLEEP_DELAY_S - 10)
        assertFalse("the screen slept early", screen.isIntendedOff())
        wait(seconds = 30)
        assertTrue("the screen stayed on with nobody there", screen.isIntendedOff())
    }

    @Test fun aSensorLostDuringTheHoldIsUnavailableAndNotPresence() = panel {
        hand(near = true)
        wait(seconds = 60)
        hand(near = false)
        wait(seconds = 1)
        hal.emit(Float.NaN)
        enableAutoSleep()
        assertEquals("source_unavailable", status("phase"))
    }

    private fun panel(play: Panel.() -> Unit) {
        SystemClock.beginSensorTest()
        val panel = Panel()
        try { panel.play() } finally {
            panel.close()
            SystemClock.endSensorTest()
        }
    }

    /** The service's display owner over the real reporter and Auto sleep, on one virtual clock. */
    private class Panel {
        private val clock = TestCoroutineScheduler()
        private val dispatcher = StandardTestDispatcher(clock)
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private var enabled = false
        private var raw = 0f
        val hal = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val reporter = proximityReporter(hal)
        val screen = ScreenController(
            FakeBacklight(), FakeScreenPower(), FakeRootShell(),
            FakeDaemon(mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK", "BLPOWER" to "0")),
            FakeWakeTap(), ScreenOff.DAEMON_BLPOWER,
        )
        private val autoSleep = AutoSleepController(
            scope = scope,
            screen = screen,
            configuration = { AutoSleepRuntimeConfig(enabled, "https://ha", source = "panel") },
            learning = NothingLearned,
            subscribeToTouches = { null },
            onScreenChanged = {},
            onProjectionChanged = {},
            elapsedRealtime = SystemClock::elapsedRealtime,
            epochMillis = { 0L },
            workerDispatcher = dispatcher,
            sourceManagerFactory = { AutoSleepManagerHandle(configure = {}, close = {}) },
            roomLightsFactory = { AutoSleepRoomLightsHandle.NONE },
        )
        private val display = ServiceDisplay(
            service = android.content.ContextWrapper(null), scope = scope,
            teardownBoundary = ServiceTeardownBoundary(), config = { error("unused") },
            profile = { error("unused") }, runtime = { error("unused") }, runtimeInstalled = { false },
            liveSettingAuthority = { error("unused") }, haLinks = { error("unused") },
            sensors = { reporter }, sensorsReady = { true }, controls = { error("unused") },
        )

        init {
            ServiceDisplay::class.java.getDeclaredField("autoSleep").apply { isAccessible = true }.set(display, autoSleep)
            // The service's forwarding of a presence report to Auto sleep.
            reporter.start(onLux = {}, onProximity = { near, _, _ ->
                autoSleep.noteProximityState(near.takeIf { reporter.proximityPresenceReady() })
            })
            assertTrue(autoSleep.start())
            repeat(8) { hal.emit(0f); wait(seconds = 1) }
        }

        fun hand(near: Boolean) {
            raw = if (near) 1f else 0f
            hal.emit(raw)
            clock.runCurrent()
        }

        fun enableAutoSleep() {
            enabled = true
            assertTrue(display.refreshAutoSleepPresence())
            clock.runCurrent()
        }

        /** The sensor repeats its reading now and then, so its silence is never taken for a loss. */
        fun wait(seconds: Int) = repeat(seconds) { second ->
            SystemClock.advanceSensorTest(1_000L)
            clock.advanceTimeBy(1_000L)
            if (second % 10 == 9) hal.emit(raw)
            clock.runCurrent()
        }

        fun status(key: String): String = JSONObject(autoSleep.statusJson()).getString(key)

        fun close() {
            runCatching { reporter.stop().get() }
            scope.cancel()
            clock.runCurrent()
        }
    }

    private object NothingLearned : AutoSleepLearning {
        override fun learnedLease(partition: String, baseLeaseMs: Long) = AutoSleepLearnedLease(baseLeaseMs, 0, 0, baseLeaseMs)
        override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) = Unit
        override fun recordCorrection(partition: String, floorMs: Long) = Unit
        override fun flush() = Unit
    }

    private companion object {
        /** Auto sleep's shortest delay after the last presence. */
        const val SLEEP_DELAY_S = 600
    }
}
