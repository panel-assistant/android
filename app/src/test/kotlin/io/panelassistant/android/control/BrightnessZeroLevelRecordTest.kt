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
