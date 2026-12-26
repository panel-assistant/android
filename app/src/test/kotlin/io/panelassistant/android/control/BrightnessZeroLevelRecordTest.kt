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

    @Test fun initialOffSettlesDarkThroughAndroidRampAndRefusesWhenHelperCannotBlank() {
        val working = SimulatedPanel(PanelTraits(route = ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 1_300L))
        try {
            val app = working.startApp()
            val sc = ScreenController(
                app.backlight, app.power, app.root, app.helper, app.wakeTap, ScreenOff.BRIGHTNESS_ZERO,
                nap = app::nap, displacedTimeout = app.saved, elapsedRealtimeMs = { working.nowMs },
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            working.advance(5_000L)
            assertFalse("panel must stay dark after initial off without waiting for a minute pass", working.lit)
            assertEquals(0, working.level)
        } finally {
            working.letGo()
        }

        val helperless = SimulatedPanel(PanelTraits(route = ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 1_300L))
        try {
            helperless.happen(Happening.HelperIs(Helper.GONE))
            val app = helperless.startApp()
            val sc = ScreenController(
                app.backlight, app.power, app.root, app.helper, app.wakeTap, ScreenOff.BRIGHTNESS_ZERO,
                nap = app::nap, displacedTimeout = app.saved, elapsedRealtimeMs = { helperless.nowMs },
            )
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertTrue("clamping panel without helper remains visibly lit", helperless.lit)
            assertEquals(10, helperless.level)
        } finally {
            helperless.letGo()
        }
    }

    @Test fun outsideWriteMidOffSettleExtendsWindowWhenSettingsUnwritableAndRespectsSaveFailure() {
        val panel = SimulatedPanel(PanelTraits(route = ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 2_000L))
        try {
            val app = panel.startApp()
            var injected = false
            val sc = ScreenController(
                app.backlight, app.power, app.root, app.helper, app.wakeTap, ScreenOff.BRIGHTNESS_ZERO,
                nap = { ms ->
                    if (!injected && panel.nowMs + ms >= 2_500L) {
                        val before = 2_500L - panel.nowMs
                        if (before > 0) app.nap(before)
                        injected = true
                        panel.happen(Happening.SettingsWritable(false))
                        panel.happen(Happening.OtherAppBrightness(180))
                        val after = ms - before
                        if (after > 0) app.nap(after)
                    } else {
                        app.nap(ms)
                    }
                },
                displacedTimeout = app.saved,
                elapsedRealtimeMs = { panel.nowMs },
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue("mid-settle outside write must have been injected", injected)
            panel.advance(5_000L)
            assertFalse("panel must stay dark through the outside write's 2 s ramp (level=${panel.level})", panel.lit)
            assertEquals(180, app.saved.displacedOnLevel)
        } finally {
            panel.letGo()
        }

        val unsaved = SimulatedPanel(PanelTraits(route = ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 1_300L))
        try {
            val app = unsaved.startApp()
            var injected = false
            val sc = ScreenController(
                app.backlight, app.power, app.root, app.helper, app.wakeTap, ScreenOff.BRIGHTNESS_ZERO,
                nap = { ms ->
                    if (!injected && unsaved.nowMs + ms >= 500L) {
                        val before = 500L - unsaved.nowMs
                        if (before > 0) app.nap(before)
                        injected = true
                        unsaved.happen(Happening.SavesWork(false))
                        unsaved.happen(Happening.OtherAppBrightness(180))
                        val after = ms - before
                        if (after > 0) app.nap(after)
                    } else {
                        app.nap(ms)
                    }
                },
                displacedTimeout = app.saved,
                elapsedRealtimeMs = { unsaved.nowMs },
            )
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertTrue("mid-settle save failure must not re-blank over unsaved 180", injected)
            assertEquals(180, unsaved.setting)
            assertEquals(150, app.saved.displacedOnLevel)
        } finally {
            unsaved.letGo()
        }
    }

    @Test fun outsideWriteRacingRightAfterRawZeroChecksDurableLevelBeforeBlanking() {
        for (savesWork in listOf(false, true)) {
            val panel = SimulatedPanel(PanelTraits(route = ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 400L))
            try {
                val app = panel.startApp()
                var raced = false
                val racingBacklight = object : Backlight by app.backlight {
                    override fun setBrightnessRaw(level: Int) {
                        app.backlight.setBrightnessRaw(level)
                        if (!raced && level == 0) {
                            raced = true
                            panel.happen(Happening.SavesWork(savesWork))
                            panel.happen(Happening.OtherAppBrightness(180))
                        }
                    }
                }
                val sc = ScreenController(
                    racingBacklight, app.power, app.root, app.helper, app.wakeTap, ScreenOff.BRIGHTNESS_ZERO,
                    nap = app::nap, displacedTimeout = app.saved, elapsedRealtimeMs = { panel.nowMs },
                )
                val outcome = sc.sleep()
                assertTrue("outside 180 must have raced right after raw zero", raced)
                if (!savesWork) {
                    assertEquals(SleepOutcome.REFUSED, outcome)
                    assertEquals("unsaved 180 must stay lit and not be blanked", 180, panel.setting)
                    assertEquals("durable store still holds 150", 150, app.saved.displacedOnLevel)
                } else {
                    assertEquals(SleepOutcome.APPLIED, outcome)
                    panel.advance(5_000L)
                    assertFalse("saved 180 settles dark", panel.lit)
                    assertEquals("durable store recorded 180 before blanking", 180, app.saved.displacedOnLevel)
                }
            } finally {
                panel.letGo()
            }
        }
    }

    @Test fun slowBacklightReadsCountAgainstSettleDeadline() {
        var clockMs = 1_000L
        var lastWriteMs = Long.MIN_VALUE
        var reads = 0
        val slowClampingBacklight = object : Backlight {
            var setting = 150
            override fun getBrightness(): Int {
                reads++
                clockMs += 500L
                return 10
            }
            override fun getCommanded(): Int = setting
            override fun settleRemainingMs(): Long {
                if (lastWriteMs == Long.MIN_VALUE) return 0L
                val elapsed = clockMs - lastWriteMs
                return if (elapsed in 0L until BrightnessController.RAMP_SETTLE_MS) BrightnessController.RAMP_SETTLE_MS - elapsed else 0L
            }
            override fun setBrightness(level: Int) { setting = level }
            override fun setBrightnessRaw(level: Int) {
                if (setting != level) lastWriteMs = clockMs
                setting = level
            }
        }
        val start = clockMs
        val sc = ScreenController(
            slowClampingBacklight, FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
            ScreenOff.BRIGHTNESS_ZERO, nap = { clockMs += it }, displacedTimeout = store, elapsedRealtimeMs = { clockMs },
        )
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        val elapsed = clockMs - start
        assertTrue("slow BLREADs must count against the 3 s settle deadline (elapsed=${elapsed}ms, reads=$reads)", elapsed <= 4_500L)
    }
}
