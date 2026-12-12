package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: a vendor-rpc panel relights at the level the process that darkened it would have used,
 * whichever process wakes it. The vendor is never asked to blank before that level is durable, and a
 * process starting on a lit panel, or on a dark one left by a build that kept no record, takes the
 * owner's positive brightness setting rather than a default.
 *
 * Each process is a new [ScreenController] over one durable store, one Android setting and one vendor
 * node; the earlier controller is abandoned, not closed, as a killed process is. The new process relights
 * through the never-blank guard's entry point.
 */
class VendorScreenLevelAcrossReplacementTest {
    /** The service's durable store, as Config keeps it: a refused commit stores nothing. */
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

    private class Panel(level: Int) {
        val store = DurableStore()
        val vendor = FakeVendorScreen(node = level, onLevel = 128)
        val backlight = SettingBacklight(vendor, setting = level)
        val power = FakeScreenPower()
        val wakeTap = FakeWakeTap()
        fun process() = ScreenController(
            backlight, power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap, ScreenOff.VENDOR_RPC,
            nap = {}, vendor = vendor, displacedTimeout = store,
        )
    }

    private val owner = 90

    @Test fun theSameProcessRelightsAtTheOwnersLevel() {
        val panel = Panel(owner)
        val sc = panel.process()
        sc.sleep()
        assertEquals(0, panel.vendor.node)
        sc.wake()
        assertEquals(owner, panel.backlight.setting)
    }

    @Test fun aReplacingProcessRelightsARecordedVendorDarkAtTheOwnersLevel() {
        val panel = Panel(owner)
        panel.process().sleep()
        assertEquals(0, panel.vendor.node)
        assertTrue("the guard relights it", panel.process().recoverUnexpectedDark())
        assertEquals(owner, panel.backlight.setting)
        assertTrue(panel.vendor.node > 0)
    }

    @Test fun aDarkLeftByABuildWithoutARecordRelightsAtTheRetainedSetting() {
        val panel = Panel(owner)
        panel.vendor.node = 0  // the older build's vendor off; Android's setting kept the owner's level
        assertTrue(panel.process().recoverUnexpectedDark())
        assertEquals(owner, panel.backlight.setting)
    }

    @Test fun aProcessStartingLitAfterAWakeTakesTheCurrentSettingNotTheOldRecord() {
        val panel = Panel(owner)
        val first = panel.process()
        first.sleep()
        first.wake()
        panel.backlight.setBrightness(200)  // the owner's later brightness, while lit
        val second = panel.process()
        panel.vendor.node = 0  // the vendor darkens by itself
        assertTrue(second.recoverUnexpectedDark())
        assertEquals(200, panel.backlight.setting)
    }

    /** Android's own sleep would blank it without a durable level too, so it is not the fallback here. */
    @Test fun anUnsavedVendorOffStaysInteractiveAtTheFloorWhicheverAndroidSleepIsAvailable() {
        for ((name, enable) in listOf<Pair<String, (FakeScreenPower) -> Unit>>(
            "screen timeout" to { it.canWrite = true },
            "device admin" to { it.adminActive = true },
        )) {
            val panel = Panel(owner)
            enable(panel.power)
            panel.store.commits = false
            val sc = panel.process()
            assertEquals(name, SleepOutcome.REFUSED, sc.sleep())
            assertTrue("$name: Android stays awake", panel.power.interactive)
            assertTrue("$name: held at the visible floor: ${panel.backlight.setting}", panel.backlight.setting in 1 until owner)
            assertFalse("$name: the vendor was never asked to blank", false in panel.vendor.calls)
        }
    }

    @Test fun aPhysicalVendorWakeEndsTheRecordSoALaterLitProcessTakesTheCurrentSetting() {
        val panel = Panel(owner)
        val first = panel.process()
        first.sleep()
        panel.vendor.node = 128  // someone woke it at the vendor's own control
        assertTrue("the physical wake is adopted", first.reconcilePhysicalWake())
        panel.backlight.setBrightness(200)  // the owner's later brightness, while lit
        val second = panel.process()
        panel.vendor.node = 0  // the vendor darkens by itself
        assertTrue(second.recoverUnexpectedDark())
        assertEquals(200, panel.backlight.setting)
    }

    @Test fun twoConsecutiveOffsTheFirstUnsavedRecordTheOwnersLevelNotTheFloor() {
        val panel = Panel(owner)
        val first = panel.process()
        panel.store.commits = false
        first.sleep()
        assertTrue("held at the visible floor: ${panel.backlight.setting}", panel.backlight.setting in 1 until owner)
        panel.store.commits = true
        first.sleep()
        assertEquals(0, panel.vendor.node)
        assertEquals(owner, panel.store.displacedOnLevel)
        assertTrue(panel.process().recoverUnexpectedDark())
        assertEquals(owner, panel.backlight.setting)
    }

    @Test fun anOwnerLevelSetWhileHeldAtTheFloorIsTheOneTheRetryRecords() {
        // Untouched floor: the retry keeps the level before the refused off. Otherwise the owner's newer level,
        // whether it moved the setting and the node together, the setting alone or the node alone.
        val changes: List<Pair<String, (Panel) -> Unit>> = listOf(
            "untouched" to { _ -> },
            "setting and node" to { p -> p.backlight.setBrightness(130) },
            "setting only" to { p -> p.backlight.setting = 130 },
            "node only" to { p -> p.vendor.node = 130 },
        )
        for ((change, move) in changes) {
            val expected = if (change == "untouched") owner else 130
            val panel = Panel(owner)
            val first = panel.process()
            panel.store.commits = false
            assertEquals(SleepOutcome.REFUSED, first.sleep())
            move(panel)
            panel.store.commits = true
            assertEquals(SleepOutcome.APPLIED, first.sleep())
            assertEquals("change=$change: recorded", expected, panel.store.displacedOnLevel)
            assertTrue(panel.process().recoverUnexpectedDark())
            assertEquals("change=$change: relit", expected, panel.backlight.setting)
        }
    }

    @Test fun anOffThatCannotRecordTheLevelNeverAsksTheVendorToBlankAndTheNextOffRetries() {
        val panel = Panel(owner)
        val first = panel.process()
        panel.store.commits = false
        first.sleep()
        assertFalse("the vendor was never asked to blank", false in panel.vendor.calls)
        assertTrue("never dark", panel.vendor.node > 0)
        assertFalse("no touch overlay over a visible dashboard", panel.wakeTap.armed)

        first.wake()
        panel.store.commits = true
        first.sleep()
        assertEquals(0, panel.vendor.node)
        assertTrue(panel.process().recoverUnexpectedDark())
        assertEquals(owner, panel.backlight.setting)
    }
}
