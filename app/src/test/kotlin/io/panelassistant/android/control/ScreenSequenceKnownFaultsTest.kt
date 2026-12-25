package io.panelassistant.android.control

import io.panelassistant.android.control.Happening.AndroidSleeps
import io.panelassistant.android.control.Happening.AppKilled
import io.panelassistant.android.control.Happening.BacklightReadable
import io.panelassistant.android.control.Happening.BacklightWritten
import io.panelassistant.android.control.Happening.DeviceAdmin
import io.panelassistant.android.control.Happening.HelperIs
import io.panelassistant.android.control.Happening.Pin
import io.panelassistant.android.control.Happening.PowerKey
import io.panelassistant.android.control.Happening.SettingsWritable
import io.panelassistant.android.control.Happening.Touch
import io.panelassistant.android.control.Happening.VendorIs
import io.panelassistant.android.control.Happening.WakeWindowAllowed
import io.panelassistant.android.control.OwnerView.KnownFault
import io.panelassistant.android.control.Step.AutoOff
import io.panelassistant.android.control.Step.Happens
import io.panelassistant.android.control.Step.Off
import io.panelassistant.android.control.Step.On
import io.panelassistant.android.control.Step.OnAt
import io.panelassistant.android.control.Step.Slider
import io.panelassistant.android.control.Step.Wait
import io.panelassistant.android.device.ScreenOff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shortest sequences for each [KnownFault]. A test here fails once its fault is gone: then remove the test together
 * with the fault, so that [ScreenSequenceTest] holds the app to the rule from then on.
 */
class ScreenSequenceKnownFaultsTest {
    @Test fun aVendorThatRefusesLeavesALitPanelThatIgnoresTouches() = stillBreaks(
        KnownFault.REFUSED_VENDOR_OFF_COUNTS_AS_DONE, "off-told-truly", PanelTraits(ScreenOff.VENDOR_RPC),
        Happens(VendorIs(Vendor.REFUSES)), Off,
    )

    @Test fun aSecondOffWithoutItsTouchWindowStrandsTheBacklight() = stillBreaks(
        KnownFault.OFF_FORGETS_POWERED_OFF_BACKLIGHT, "tap-lights", PanelTraits(ScreenOff.DAEMON_BLPOWER),
        Off, Happens(WakeWindowAllowed(false)), Off,
    )

    @Test fun oneOffWhoseReplyIsLostStrandsTheBacklight() = stillBreaks(
        KnownFault.OFF_FORGETS_POWERED_OFF_BACKLIGHT, "tap-lights", PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = false),
        Happens(HelperIs(Helper.LOSES_REPLY)), Off, Happens(HelperIs(Helper.WORKS)), Happens(Touch),
    )

    @Test fun aTouchWithoutTheHelperCountsAsAWake() = stillBreaks(
        KnownFault.UNPROVEN_WAKE_DISARMS_TOUCH, "dark-keeps-touch", PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = false),
        Off, Happens(HelperIs(Helper.GONE)), Happens(Touch),
    )

    @Test fun theLevelIsNotReportedAfterARefusedOff() = stillBreaks(
        KnownFault.REFUSED_OFF_STILL_COUNTS_AS_OFF, "level-reported", PanelTraits(ScreenOff.KEYEVENT),
        Happens(Pin(true)), AutoOff, Wait(60), Wait(60), Wait(60),
    )

    @Test fun aPanelThatGoesDarkAfterARefusedOffStaysDark() = stillBreaks(
        KnownFault.REFUSED_OFF_STILL_COUNTS_AS_OFF, "dark-and-dead", PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
        Happens(WakeWindowAllowed(false)), Off, Happens(BacklightWritten(0)), Happens(WakeWindowAllowed(true)), Wait(120),
    )

    @Test fun theShortScreenTimeoutStays() = stillBreaks(
        KnownFault.FAILED_RESTORE_IS_NOT_RETRIED, "screen-timeout-kept", PanelTraits(ScreenOff.SCREEN_TIMEOUT),
        Off, Happens(SettingsWritable(false)), Happens(Touch), Happens(SettingsWritable(true)), Happens(PowerKey), Happens(Touch),
    )

    @Test fun aSecondOffKeepsTheLowestLevelForTheNextWake() = stillBreaks(
        KnownFault.LOWEST_LEVEL_OUTLIVES_NEXT_OFF, "level-stays", PanelTraits(ScreenOff.DEVICE_ADMIN),
        Happens(DeviceAdmin(false)), Off, Happens(DeviceAdmin(true)), Off, Happens(Touch),
    )

    @Test fun aPanelThatWentDarkByItselfComesBackAtAnOldLevel() = stillBreaks(
        KnownFault.WAKE_USES_AN_OLDER_LEVEL, "wake-level", PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
        On, Slider(60), Happens(BacklightWritten(0)), Wait(60),
    )

    @Test fun aPanelThatAndroidPutToSleepComesBackAtAnOldLevel() = stillBreaks(
        KnownFault.WAKE_USES_AN_OLDER_LEVEL, "wake-level", PanelTraits(ScreenOff.BRIGHTNESS_ZERO),
        On, Slider(60), Happens(AndroidSleeps), On,
    )

    @Test fun aVendorPanelThatAndroidPutToSleepKeepsItsTouchWindowAfterTheWake() = stillBreaks(
        KnownFault.WAKE_FROM_ANDROID_SLEEP_KEEPS_TOUCH, "on-gives-touch-back", PanelTraits(ScreenOff.VENDOR_RPC),
        Happens(AndroidSleeps), On,
    )

    @Test fun aRestartWhileTheHelperRefusesLeavesTheDashboardFrozen() = stillBreaks(
        KnownFault.FAILED_TAKEOVER_FREEZES_DASHBOARD, "lit-dashboard-runs", PanelTraits(ScreenOff.SU_BLPOWER, poweredOffReadsZero = true),
        Off, Happens(HelperIs(Helper.REFUSES_ALL)), Happens(AppKilled), Wait(70), Happens(HelperIs(Helper.WORKS)), OnAt(60),
    )

    /** A run is no longer judged once it meets a known fault, so a healthy off must not count as one. */
    @Test fun aVendorThatStillFadesOutMeetsNoKnownFault() = meetsNone(
        PanelTraits(ScreenOff.VENDOR_RPC, vendorFadeMs = 300), Happens(BacklightReadable(false)), Off,
    )

    @Test fun aSecondOffAtTheLowestLevelMeetsNoKnownFault() = meetsNone(
        PanelTraits(ScreenOff.SU_BLPOWER), Step.AutoLevel(10), Off, Off,
    )

    private fun meetsNone(traits: PanelTraits, vararg steps: Step) {
        val rules = OwnerView()
        assertNull(ScreenSequenceRun(SequenceCase(traits, steps.toList()), rules).run())
        assertNull(rules.met)
    }

    private fun stillBreaks(fault: KnownFault, rule: String, traits: PanelTraits, vararg steps: Step) {
        val case = SequenceCase(traits, steps.toList())
        val seen = mutableListOf<String>()
        val failure = ScreenSequenceRun(case, OwnerView(KnownFault.entries.toSet() - fault), trace = { seen += it }).run()
        assertEquals("$fault did not show. If it was fixed, remove it and this test.\n${seen.joinToString("\n")}\n", rule, failure?.broken?.rule)
        assertNull("$fault is not excused.", ScreenSequenceRun(case, OwnerView()).run())
    }
}
