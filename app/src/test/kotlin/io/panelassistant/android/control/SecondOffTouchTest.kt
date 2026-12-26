package io.panelassistant.android.control

import io.panelassistant.android.control.Happening.AndroidSleeps
import io.panelassistant.android.control.Happening.AppKilled
import io.panelassistant.android.control.Happening.DeviceAdmin
import io.panelassistant.android.control.Happening.HelperIs
import io.panelassistant.android.control.Happening.SavesWork
import io.panelassistant.android.control.Happening.SettingsWritable
import io.panelassistant.android.control.Happening.Touch
import io.panelassistant.android.control.Happening.VendorIs
import io.panelassistant.android.control.Happening.WakeWindowAllowed
import io.panelassistant.android.control.Step.Happens
import io.panelassistant.android.control.Step.Off
import io.panelassistant.android.control.Step.On
import io.panelassistant.android.control.Step.Wait
import io.panelassistant.android.device.ScreenOff
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Replays from `deeper-model.diff` and boundary cases ensuring a refused repeat off never leaves a
 * stale touch window on a lit panel, never strands a dark panel without a valid touch window, and
 * dismisses an active vendor off before falling back to Android sleep.
 */
class SecondOffTouchTest {
    @After fun restoreDashboard() { BuiltinDashboard.onScreenAwake(true) }

    private fun assertSequencePasses(traits: PanelTraits, vararg steps: Step) {
        val trace = mutableListOf<String>()
        val failure = ScreenSequenceRun(SequenceCase(traits, steps.toList()), OwnerView(), trace = { trace += it }).run()
        assertNull("failed with $failure\n${trace.joinToString("\n")}", failure)
    }

    @Test fun brightnessZeroSecondOffWithoutTouchWindowNeverStrandsOrSwallowsTouch() {
        assertSequencePasses(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
            Off, Happens(WakeWindowAllowed(false)), Off, Happens(WakeWindowAllowed(true)), Happens(Touch),
        )
    }

    @Test fun vendorSecondOffWithoutTouchWindowEndsVendorOffBeforeAndroidSleep() {
        assertSequencePasses(
            PanelTraits(ScreenOff.VENDOR_RPC),
            Off, Happens(WakeWindowAllowed(false)), Off, Happens(WakeWindowAllowed(true)), Wait(60), On, Wait(52),
        )
    }

    @Test fun brightnessZeroSecondOffWhileAsleepOrUnsavedOrClampedKeepsValidTouch() {
        // Dark under first off + Android slept + second off without wake window: touch must still work.
        assertSequencePasses(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
            Off, Happens(AndroidSleeps), Happens(WakeWindowAllowed(false)), Off,
            Happens(WakeWindowAllowed(true)), Happens(Touch),
        )
        // Clamped visible first off (armed wake window while lit) + second off without wake window:
        // stale wake window must be removed so touch reaches the dashboard.
        assertSequencePasses(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO, lowestLevel = 12),
            Off, Happens(WakeWindowAllowed(false)), Off, Happens(WakeWindowAllowed(true)), Happens(Touch),
        )
        // Dark under first off + saves fail + settings unwritable + second off: keeps dark with renewed touch.
        assertSequencePasses(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
            Off, Happens(SavesWork(false)), Happens(SettingsWritable(false)), Off,
            Happens(SavesWork(true)), Happens(SettingsWritable(true)), Happens(Touch),
        )
        // Dark under first off + no wake window + settings unwritable & helper gone: cannot light
        // floor, so keeps earlier dark off and its valid wake tap intact.
        assertSequencePasses(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
            Off, Happens(HelperIs(Helper.GONE)), Happens(SettingsWritable(false)), Happens(WakeWindowAllowed(false)), Off,
            Happens(SettingsWritable(true)), Happens(WakeWindowAllowed(true)), Happens(Touch),
        )
        // Dark under first off on a ramping panel without helper: second off without wake window
        // starts ramping to floor while keeping the earlier wake tap valid until touch or wake.
        assertSequencePasses(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO, androidLowest = 0, rampMs = 2_000L),
            Happens(HelperIs(Helper.GONE)), Off, Wait(3), Happens(WakeWindowAllowed(false)), Off,
            Happens(WakeWindowAllowed(true)), Wait(3), Happens(Touch),
        )
    }

    @Test fun vendorSecondOffWithoutTouchWindowWhileVendorRefusesKeepsEarlierOffAndTouch() {
        // Vendor refuses dismissal: must NOT sleep Android behind vendor's overlay or invalidate tap.
        assertSequencePasses(
            PanelTraits(ScreenOff.VENDOR_RPC),
            Off, Happens(VendorIs(Vendor.REFUSES)), Happens(WakeWindowAllowed(false)), Off,
            Happens(VendorIs(Vendor.WORKS)), Happens(WakeWindowAllowed(true)), Wait(60), On, Wait(52),
        )
        assertSequencePasses(
            PanelTraits(ScreenOff.VENDOR_RPC),
            Off, Happens(VendorIs(Vendor.REFUSES)), Happens(SettingsWritable(false)), Happens(DeviceAdmin(false)),
            Happens(WakeWindowAllowed(false)), Off,
            Happens(VendorIs(Vendor.WORKS)), Happens(SettingsWritable(true)), Happens(DeviceAdmin(true)),
            Happens(WakeWindowAllowed(true)), Happens(Touch), Wait(52),
        )
        // Inherited dark vendor off after restart + off without wake window also dismisses vendor
        // before handing over to Android sleep so ON stays lit past the vendor minute tick.
        assertSequencePasses(
            PanelTraits(ScreenOff.VENDOR_RPC),
            Off, Happens(AppKilled), Happens(WakeWindowAllowed(false)), Off,
            Happens(WakeWindowAllowed(true)), Wait(60), On, Wait(52),
        )
        // Vendor unreachable during second off without wake window falls back to Android sleep,
        // keeping possible-overlay ownership so ON still dismisses the vendor once it returns.
        assertSequencePasses(
            PanelTraits(ScreenOff.VENDOR_RPC),
            Off, Happens(VendorIs(Vendor.GONE)), Happens(WakeWindowAllowed(false)), Off,
            Happens(VendorIs(Vendor.WORKS)), Happens(WakeWindowAllowed(true)), Wait(60), On, Wait(52),
        )
    }
}
