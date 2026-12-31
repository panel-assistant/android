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

    @Test fun vendorRefusedFloorDimDarkenedStillRecoversThroughAndroidWhenVendorStillRefuses() {
        var vendorNode: Int? = 150
        var vendorRefuses = true
        var androidDrivesNode = true
        val vendorBl = object : Backlight {
            var setting = 150
            override fun getCommanded() = setting
            override fun getBrightness() = vendorNode ?: setting
            override fun setBrightness(level: Int) {
                if (androidDrivesNode && level != setting && vendorNode != null) vendorNode = level
                setting = level
            }
            override fun setBrightnessRaw(level: Int) {
                if (androidDrivesNode && level != setting && vendorNode != null) vendorNode = level
                setting = level
            }
        }
        val vendor = object : VendorScreen {
            override fun set(on: Boolean): Boolean = setOutcome(on) == VendorSetOutcome.ACCEPTED
            override fun reachable() = true
            override fun lit() = vendorNode?.let { it > 0 }
            override fun level() = vendorNode
            override fun setOutcome(on: Boolean): VendorSetOutcome {
                if (vendorRefuses) return VendorSetOutcome.REFUSED
                if (!on) vendorNode = 0 else if ((vendorNode ?: 0) <= 0) vendorNode = 128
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
        val sc = ScreenController(
            vendorBl, wakingPower(vendorPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = vendor, nap = {},
        )

        // 1. Fresh vendor OFF refused while lit + Android sleep fails -> known floor refusal (10),
        //    then panel goes dark while vendor is still reachable and refusing ON: Android stepping
        //    relights the panel to 150 and verifies lit before clearing intendedOff.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, vendorBl.setting)
        assertEquals(10, vendorNode)
        vendorNode = 0
        assertTrue("working Android restore must recover dark panel after known floor refusal", sc.recoverUnexpectedDark())
        assertEquals(150, vendorBl.setting)
        assertEquals(150, vendorNode)
        assertFalse(sc.isIntendedOff())

        // 2. Same known floor refusal + external dark, but Android does not drive the node (or node
        //    is unreadable) while vendor refuses: fallback is unverified and must not claim ON.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        androidDrivesNode = false
        vendorNode = 0
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertTrue(sc.isIntendedOff())
        vendorNode = null
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertTrue(sc.isIntendedOff())

        // 3. Control: a real vendor OFF (not a floor refusal), or a repeat OFF that degraded to
        //    floor without dismissing the earlier vendor overlay, must still refuse Android fallback
        //    while the vendor is reachable and refusing ON, even when Android drives the node.
        androidDrivesNode = true
        vendorNode = 150
        vendorBl.setting = 150
        vendorRefuses = false
        val wakeTap = FakeWakeTap()
        val scControl = ScreenController(
            vendorBl, wakingPower(vendorPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), wakeTap, ScreenOff.VENDOR_RPC, vendor = vendor, nap = {},
        )
        assertEquals(SleepOutcome.APPLIED, scControl.sleep())
        assertEquals(0, vendorNode)
        vendorRefuses = true
        assertEquals(WakeOutcome.ACTUATION_FAILED, scControl.ensureOn())
        assertEquals("must not step Android brightness behind an active vendor overlay", 0, vendorNode)
        assertTrue(scControl.isIntendedOff())

        // Repeat OFF without wake window after an applied vendor OFF while vendor refuses
        // dismissal must keep the earlier dark off and its valid wake tap intact rather than
        // dimming to floor or falling back behind Stargate's overlay.
        wakeTap.canArm = false
        assertEquals(SleepOutcome.REFUSED, scControl.sleep())
        assertEquals("repeat off while vendor refuses dismissal must keep panel dark", 0, vendorNode)
        assertTrue("earlier wake tap must remain armed", wakeTap.armed)
        assertEquals(WakeOutcome.ACTUATION_FAILED, scControl.ensureOn())
        assertTrue(scControl.isIntendedOff())
        assertFalse("physical wake must not clear ownership while dark/refused", scControl.reconcilePhysicalWake())
        assertTrue(scControl.isIntendedOff())

        // Even if the node becomes lit externally while Stargate's overlay may still be up, both
        // explicit and physical wakes must still require vendor dismissal, including across
        // further repeat OFFs, and succeed only once the vendor dismisses it.
        vendorNode = 150
        assertEquals("lit node must not bypass vendor ON while overlay may remain", WakeOutcome.ACTUATION_FAILED, scControl.ensureOn())
        assertTrue(scControl.isIntendedOff())
        assertFalse("physical wake must not clear ownership while vendor refuses dismissal", scControl.reconcilePhysicalWake())
        assertTrue(scControl.isIntendedOff())

        // Further repeat OFFs (both without wake tap and with wake tap while vendor still refuses)
        // must keep the possible overlay rather than forgetting it and treating themselves as fresh.
        assertEquals(SleepOutcome.REFUSED, scControl.sleep())
        assertEquals(WakeOutcome.ACTUATION_FAILED, scControl.ensureOn())
        assertFalse(scControl.reconcilePhysicalWake())
        assertTrue(scControl.isIntendedOff())

        wakeTap.canArm = true
        assertEquals(SleepOutcome.REFUSED, scControl.sleep())
        assertEquals(WakeOutcome.ACTUATION_FAILED, scControl.ensureOn())
        assertFalse(scControl.reconcilePhysicalWake())
        assertTrue(scControl.isIntendedOff())

        // Once the vendor accepts dismissal again, explicit wake dismisses and restores 150.
        vendorRefuses = false
        assertEquals(WakeOutcome.WOKEN, scControl.ensureOn())
        assertEquals(150, vendorBl.setting)
        assertEquals(150, vendorNode)
        assertFalse(scControl.isIntendedOff())

        // Repeat OFF without wake window while vendor refuses keeps the original wake tap valid
        // once the vendor recovers, and physical wake after an external relight also dismisses cleanly.
        assertEquals(SleepOutcome.APPLIED, scControl.sleep())
        vendorRefuses = true
        wakeTap.canArm = false
        assertEquals(SleepOutcome.REFUSED, scControl.sleep())
        assertEquals(0, vendorNode)
        assertTrue(wakeTap.armed)
        vendorRefuses = false
        wakeTap.fireTap()
        assertEquals(150, vendorBl.setting)
        assertEquals(150, vendorNode)
        assertFalse(scControl.isIntendedOff())

        wakeTap.canArm = true
        assertEquals(SleepOutcome.APPLIED, scControl.sleep())
        vendorRefuses = true
        vendorNode = 10
        assertFalse(scControl.reconcilePhysicalWake())
        vendorRefuses = false
        assertTrue(scControl.reconcilePhysicalWake())
        assertEquals(150, vendorBl.setting)
        assertEquals(150, vendorNode)
        assertFalse(scControl.isIntendedOff())
    }

    @Test fun blPowerWakeAfterFloorDimAndOutsideChangeRespectsLatestOwnerLevel() {
        val bl = object : Backlight {
            var setting = 150
            var node = 150
            override fun getCommanded() = setting
            override fun getBrightness() = node
            override fun getFreshBrightness() = node
            override fun setBrightness(level: Int) { setting = level; node = level }
            override fun setBrightnessRaw(level: Int) { setting = level; node = level }
        }
        val wakeTap = FakeWakeTap(canArm = false)
        val daemon = FakeDaemon(mapOf("BLPOWER" to "0", "SCREEN ON" to "OK"))
        val sc = ScreenController(
            bl, wakingPower(FakeScreenPower(interactive = true)), FakeRootShell(available = false, runResult = false),
            daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {},
        )

        // 1. Floor dim to 10, then external change to 80 (both setting and node): SCREEN ON keeps 80.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, bl.setting)
        bl.setting = 80
        bl.node = 80
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals("bl_power wake after floor dim must keep owner's newer 80", 80, bl.setting)
        assertEquals(80, bl.node)

        // 2. Floor dim to 10 (saved 80 -> raise to 150 first), setting moved to 90 while node still
        //    reads 10 (or 0): SCREEN ON respects floorRestoreLevel and writes 90, not stale 150.
        bl.setBrightness(150)
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, bl.setting)
        bl.setting = 90
        bl.node = 10
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals("bl_power wake with setting 90 and floor node 10 must write 90", 90, bl.setting)
        assertEquals(90, bl.node)

        // 3. Control: floor dim to 10 with no outside change still restores pre-refusal 150.
        bl.setBrightness(150)
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, bl.setting)
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals("bl_power wake still at floor 10 restores saved 150", 150, bl.setting)
        assertEquals(150, bl.node)
    }
}
