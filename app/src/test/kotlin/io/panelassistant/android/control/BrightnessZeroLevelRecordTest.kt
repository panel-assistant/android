package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant (as in state.ScreenLevelAcrossReplacementTest): a brightness-zero panel never goes dark again
 * before the level its next wake restores is durable, and a bare ON that an automatic off overtakes does
 * not leave a level the owner never set. Each process is a new [ScreenController] over one durable store
 * and one backlight; the earlier one is abandoned, not closed, as a killed process is.
 *
 * The re-blank is driven through [ScreenController.maintainBrightnessZeroOff], which PanelStateCore's
 * screen tick calls; the bare ON through [ScreenCommandPolicy.executeOn] wired as PanelCommandDispatcher
 * wires it.
 */
class BrightnessZeroLevelRecordTest {
    private class DurableStore : DisplacedScreenTimeout {
        var commits = true
        override var displacedMs = -1
        override var displacedStayOnMask = -1
        override var displacedOnLevel = -1
        override fun recordDisplacedOnLevel(level: Int): Boolean {
            if (commits) displacedOnLevel = level
            return commits
        }
    }

    private val store = DurableStore()
    private val backlight = FakeBacklight(90)
    private val power = FakeScreenPower()
    private val wakeTap = FakeWakeTap()
    private fun process() = ScreenController(
        backlight, power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO,
        nap = {}, displacedTimeout = store,
    )

    @Test fun aFirmwareRelightIsNotBlankedAgainUntilItsLevelIsDurableAndTheNextTickRetries() {
        val first = process()
        first.sleep()
        assertEquals(0, backlight.level)
        assertEquals(90, store.displacedOnLevel)

        store.commits = false
        backlight.level = 120  // the firmware raises the backlight under the off
        backlight.calls.clear()
        first.maintainBrightnessZeroOff()
        assertFalse("not dark again before 120 is durable: ${backlight.calls}", "raw:0" in backlight.calls)
        assertEquals(120, backlight.level)
        assertEquals(90, store.displacedOnLevel)

        store.commits = true
        first.maintainBrightnessZeroOff()
        assertEquals(0, backlight.level)
        assertEquals(120, store.displacedOnLevel)

        assertTrue("a replacing process relights it", process().recoverUnexpectedDark())
        assertEquals(120, backlight.level)
    }

    @Test fun anOutsideSettingWhileOffDoesNotReblankBeforeItsLevelIsDurable() {
        val first = process()
        first.sleep()
        val generation = first.currentOffGeneration()!!

        store.commits = false
        backlight.calls.clear()
        first.noteBrightnessWhileOff(generation, 150)
        assertFalse("not re-blanked before 150 is durable: ${backlight.calls}", "raw:0" in backlight.calls)
        assertEquals(90, store.displacedOnLevel)

        store.commits = true
        first.noteBrightnessWhileOff(generation, 150)
        assertTrue("positive outside setting re-blanks even while backlight still reads 0: ${backlight.calls}", "raw:0" in backlight.calls)
        assertEquals(150, store.displacedOnLevel)
    }

    @Test fun queuedOutsideSettingsPreserveTheLatestCommandedLevelOnWake() {
        val sc = process()
        sc.sleep()
        val generation = sc.currentOffGeneration()!!

        // Another app wrote 150 and then 200 before the observer callback for 150 drained.
        backlight.level = 200
        sc.noteBrightnessWhileOff(generation, 150)
        assertEquals(0, backlight.level)
        assertEquals(200, store.displacedOnLevel)

        assertTrue(sc.wake())
        assertEquals("wake must restore the newest outside choice (200), not the stale 150", 200, backlight.level)
    }

    @Test fun overlappingOutsideWriteAtEndOfSettleWindowStaysDarkAndPreservesLatestLevel() {
        val panel = SimulatedPanel(PanelTraits(route = ScreenOff.BRIGHTNESS_ZERO, androidLowest = 1, rampMs = 400L))
        val app = panel.startApp()
        var injectAtMs = Long.MAX_VALUE
        var injected = false
        val napWithOverlap: (Long) -> Unit = { ms ->
            if (!injected && panel.nowMs + ms >= injectAtMs) {
                val before = injectAtMs - panel.nowMs
                if (before > 0) app.nap(before)
                injected = true
                panel.happen(Happening.OtherAppBrightness(200))
                val after = ms - before
                if (after > 0) app.nap(after)
            } else {
                app.nap(ms)
            }
        }
        val sc = ScreenController(
            app.backlight, app.power, app.root, app.helper, app.wakeTap, ScreenOff.BRIGHTNESS_ZERO,
            nap = napWithOverlap, displacedTimeout = app.saved,
        )
        panel.offGeneration = sc::currentOffGeneration
        try {
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            panel.advance(60_000L)
            sc.maintainBrightnessZeroOff()
            panel.advance(2_000L)
            assertFalse("panel must be dark at +62s before outside write", panel.lit)

            // Write 150 now and inject 200 at +1900 ms (just before the 2 s settle window closes).
            injectAtMs = panel.nowMs + 1_900L
            panel.happen(Happening.OtherAppBrightness(150))
            val first = panel.outsideSettings.removeFirst()
            sc.noteBrightnessWhileOff(first.offGeneration!!, first.level)
            assertTrue("overlap write at +1900 ms must have been injected", injected)
            // Drain any queued second delivery the same way BrightnessSettingObserver's lane does.
            while (panel.outsideSettings.isNotEmpty()) {
                val next = panel.outsideSettings.removeFirst()
                next.offGeneration?.let { sc.noteBrightnessWhileOff(it, next.level) }
            }

            panel.advance(20_000L)
            assertFalse("panel must stay dark after overlapping 200 write at +1900 ms (level=${panel.level}, setting=${panel.setting})", panel.lit)
            assertEquals(0, panel.level)
            assertEquals(0, panel.setting)

            assertTrue(sc.wake())
            assertEquals("wake must restore the overlapping 200 level", 200, panel.setting)
        } finally {
            panel.letGo()
        }
    }

    @Test fun aBareOnOvertakenByAnAutomaticOffWakesAtTheOwnersLevel() {
        val sc = process()
        val delivered = ScreenCommandPolicy.executeOn(
            ScreenCommandPolicy.Command(on = true, brightness = null),
            ensureOn = { sc.ensureOn().also { sc.sleepAutomatically() } },
            setBrightness = { backlight.setBrightness(it); true },
            commandedLevel = backlight::getCommanded,
            noteLevel = sc::noteLevel,
            publish = {},
        )
        assertTrue(delivered)
        assertEquals("the automatic off went dark", 0, backlight.level)
        assertTrue(sc.wake())
        assertEquals("the same process relights at the owner's level", 90, backlight.level)
    }
}
