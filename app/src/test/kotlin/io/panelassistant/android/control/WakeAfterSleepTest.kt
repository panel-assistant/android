package io.panelassistant.android.control

import io.panelassistant.android.control.Happening.AndroidSleeps
import io.panelassistant.android.control.Step.Happens
import io.panelassistant.android.control.Step.OnAt
import io.panelassistant.android.control.Step.StatePass
import io.panelassistant.android.control.Step.Wait
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.ScreenPower
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies that a wake right after Android slept is never judged by a backlight reading cached
 * while the panel was asleep.
 */
class WakeAfterSleepTest {
    @After fun restoreDashboard() { BuiltinDashboard.onScreenAwake(true) }

    @Test fun anOnStraightAfterAPassThatFoundAndroidAsleepIsAccepted() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            val case = SequenceCase(
                PanelTraits(route),
                listOf(Happens(AndroidSleeps), Wait(5), StatePass, OnAt(60)),
            )
            val trace = mutableListOf<String>()
            val failure = ScreenSequenceRun(case, OwnerView(), trace = { trace += it }).run()
            assertNull("$route failed: $failure\n${trace.joinToString("\n")}", failure)
        }
    }

    @Test fun completeWakeDropsCachedZeroReadingBeforeJudgingLitAfterPulseWake() {
        // Simulates a panel where Android slept (actual_brightness reads 0 while noninteractive)
        // and a state pass cached 0 right before On runs; bl_power is already 0, and pulseWake
        // wakes Android (restoring actual_brightness to 150) without writing a new brightness level.
        var interactive = false
        val power = object : ScreenPower by FakeScreenPower(interactive = false) {
            override fun isInteractive() = interactive
            override fun pulseWake() { interactive = true }
        }
        val blReadDaemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String? = when (cmd) {
                "BLREAD" -> "${if (interactive) 150 else 0} 255"
                "BLPOWER" -> "0"
                "SCREEN ON" -> "OK"
                else -> null
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        // Case 1: DAEMON_BLPOWER with settings unwritable (or no brightness write needed) —
        // restoreLoweredBrightness cannot clear cache by writing, yet pulseWake restores light.
        val readOnlySetting = object : BrightnessSetting {
            override fun read() = 150
            override fun write(value: Int) = false
        }
        val blReadOnly = BrightnessController(
            android.content.ContextWrapper(null),
            blReadDaemon,
            setting = readOnlySetting,
        )
        val scBlPower = ScreenController(
            blReadOnly, power, FakeRootShell(available = false, runResult = false),
            blReadDaemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER, nap = {},
        )
        // Prime the 5 s cache with 0 while Android is asleep.
        assertEquals(true, scBlPower.observedDark())
        assertEquals(
            "wake must drop the asleep 0 cache after pulseWake before judging lit",
            WakeOutcome.WOKEN,
            scBlPower.ensureOn(60),
        )

        // Case 2: DAEMON_BLPOWER with writable settings must not mistake asleep actual_brightness=0
        // for a zeroed backlight and write stale 150 before pulseWake wakes Android.
        interactive = false
        var writes = 0
        val countingSetting = object : BrightnessSetting {
            var level = 150
            override fun read() = level
            override fun write(value: Int): Boolean { writes++; level = value; return true }
        }
        val blCounting = BrightnessController(
            android.content.ContextWrapper(null),
            blReadDaemon,
            setting = countingSetting,
        )
        val scNoExtraWrite = ScreenController(
            blCounting, power, FakeRootShell(available = false, runResult = false),
            blReadDaemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER, nap = {},
        )
        assertEquals(true, scNoExtraWrite.observedDark())
        assertEquals(WakeOutcome.WOKEN, scNoExtraWrite.ensureOn(60))
        assertEquals("wake from Android sleep must not rewrite brightness before pulseWake", 0, writes)

        // Case 3: A Backlight whose cache holds 0 from Android sleep and whose wake does not write
        // brightness (e.g. a no-op setBrightness on a read-only panel or cached reading across
        // pulseWake) must have invalidateCache() called after pulseWake before observedLit().
        interactive = false
        var cached: Int? = null
        val cachedBl = object : Backlight {
            override fun getCommanded() = 150
            override fun getBrightness(): Int {
                if (cached == null) cached = if (interactive) 150 else 0
                return cached!!
            }
            override fun invalidateCache() { cached = null }
            override fun setBrightness(level: Int) = Unit
            override fun setBrightnessRaw(level: Int) = Unit
        }
        val scCached = ScreenController(
            cachedBl, power, FakeRootShell(available = false, runResult = false),
            blReadDaemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER, nap = {},
        )
        assertEquals(true, scCached.observedDark())
        assertEquals(WakeOutcome.WOKEN, scCached.ensureOn())
    }
}
