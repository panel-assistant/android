package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.platform.VendorScreen
import io.panelassistant.android.platform.VendorSetOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that a refused screen-off degraded to the visible never-blank floor keeps the
 * never-blank watchdog and vendor level holding active without adopting external darkness.
 */
class RefusedOffRecoveryTest {
    @After fun restoreDashboard() { BuiltinDashboard.onScreenAwake(true) }

    private fun wakingPower(inner: FakeScreenPower): ScreenPower =
        object : ScreenPower by inner {
            override fun pulseWake() { inner.pulseWake(); inner.interactive = true }
        }

    @Test fun refusedFloorDimKeepsNeverBlankActiveAndIgnoresExternalDarkConfirmation() {
        // 1. BRIGHTNESS_ZERO refused by missing wake window dims to 10; if firmware then writes
        //    backlight to 0, a state pass must not confirm it dark or freeze the dashboard, and
        //    recoverUnexpectedDark must relight the panel at 150.
        val bl = object : Backlight {
            var setting = 150
            var node = 150
            override fun getCommanded() = setting
            override fun getBrightness() = node
            override fun setBrightness(level: Int) { setting = level; node = level }
            override fun setBrightnessRaw(level: Int) { setting = level; node = level }
        }
        val localWakeTap = FakeWakeTap(canArm = false)
        val bz = ScreenController(
            bl, FakeScreenPower(interactive = true), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), localWakeTap, ScreenOff.BRIGHTNESS_ZERO, nap = {},
        )
        BuiltinDashboard.onScreenAwake(true)
        assertEquals(SleepOutcome.REFUSED, bz.sleep())
        assertEquals(10, bl.node)
        assertFalse(localWakeTap.armed)
        assertFalse("still lit at floor: dark check does not undo the dim", bz.recoverUnexpectedDark())
        assertEquals(10, bl.node)

        val offGen = bz.currentOffGeneration()
        bl.node = 0
        assertFalse("refused floor dim must not adopt external darkness as confirmed off", bz.noteObservedDark(offGen))
        assertFalse(bz.isConfirmedDark())
        assertTrue("dashboard stays unfrozen on unowned darkness", BuiltinDashboard.screenAwakeNow)
        assertTrue("never-blank watchdog must relight a panel darkened after a refused off", bz.recoverUnexpectedDark())
        assertEquals(150, bl.node)
        assertEquals(150, bl.setting)
        assertFalse(bz.isIntendedOff())

        // 2. VENDOR_RPC refused off that degraded to floor dim (vendor refuses + timeout/admin fail)
        //    keeps correcting vendor brightness drift without losing saved 150, and recovers if
        //    the backlight goes dark even when Android does not drive the node from the setting.
        var vendorNode = 150
        var vendorRefuses = true
        var androidDrivesNode = false
        val vendorBl = object : Backlight {
            var setting = 150
            override fun getCommanded() = setting
            override fun getBrightness() = vendorNode
            override fun setBrightness(level: Int) {
                if (androidDrivesNode && level != setting) vendorNode = level
                setting = level
            }
            override fun setBrightnessRaw(level: Int) {
                if (androidDrivesNode && level != setting) vendorNode = level
                setting = level
            }
        }
        val vendor = object : VendorScreen {
            override fun set(on: Boolean): Boolean = setOutcome(on) == VendorSetOutcome.ACCEPTED
            override fun reachable() = true
            override fun lit() = vendorNode > 0
            override fun level() = vendorNode
            override fun setOutcome(on: Boolean): VendorSetOutcome {
                if (vendorRefuses) return VendorSetOutcome.REFUSED
                if (!on) vendorNode = 0 else if (vendorNode <= 0) vendorNode = 128
                return VendorSetOutcome.ACCEPTED
            }
            override fun relight(level: Int): Boolean {
                if (vendorRefuses) return false
                vendorNode = level
                return true
            }
            override fun holdBrightness() = true
            override fun holdBrightness(whileHeld: () -> Unit): Boolean { whileHeld(); return true }
            override fun vendorDimmerActive() = false
        }
        val vendorPower = FakeScreenPower(interactive = true).apply {
            canWrite = true
            stayOnMask = 1
            canWriteSecure = false
            adminActive = false
        }
        val vendorSc = ScreenController(
            vendorBl, wakingPower(vendorPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = vendor, nap = {},
        )
        androidDrivesNode = true
        assertEquals(SleepOutcome.REFUSED, vendorSc.sleep())
        assertEquals(10, vendorBl.setting)
        assertEquals(10, vendorNode)

        // Vendor drifts node to 200 while floor dim holds: holdAgainstVendor restores floor 10
        // without overwriting saved 150.
        vendorRefuses = false
        vendorNode = 200
        vendorSc.holdAgainstVendor()
        assertEquals("vendor drift after refused floor dim must be corrected", 10, vendorNode)

        // External blank while Android does not drive the node: recoverUnexpectedDark relights via
        // vendor to pre-refusal 150 (not 10, and not failing because appliedOffRoute was BRIGHTNESS_ZERO).
        androidDrivesNode = false
        vendorNode = 0
        assertFalse(vendorSc.noteObservedDark(vendorSc.currentOffGeneration()))
        assertTrue(vendorSc.recoverUnexpectedDark())
        assertEquals(150, vendorNode)
        assertEquals(150, vendorBl.setting)
        assertFalse(vendorSc.isIntendedOff())

        // 3. KEYEVENT refused by PIN dims to 10; if Android later sleeps and wakes physically,
        //    reconcilePhysicalWake restores 150 and clears intendedOff.
        val keyBl = FakeBacklight(150)
        val keyPower = FakeScreenPower(interactive = true, deviceSecure = true)
        val keySc = ScreenController(
            keyBl, wakingPower(keyPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.KEYEVENT, nap = {},
        )
        assertEquals(SleepOutcome.REFUSED, keySc.sleep())
        assertEquals(10, keyBl.level)
        keyPower.interactive = false
        assertFalse(keySc.noteObservedDark(keySc.currentOffGeneration()))
        keyPower.interactive = true
        assertTrue(keySc.reconcilePhysicalWake())
        assertEquals(150, keyBl.level)
        assertFalse(keySc.isIntendedOff())
    }
}
