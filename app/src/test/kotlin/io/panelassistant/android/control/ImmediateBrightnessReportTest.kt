package io.panelassistant.android.control

import io.panelassistant.android.control.Happening.BacklightWritten
import io.panelassistant.android.control.Happening.HelperIs
import io.panelassistant.android.control.Step.Happens
import io.panelassistant.android.control.Step.OnAt
import io.panelassistant.android.control.Step.StatePass
import io.panelassistant.android.control.Step.Wait
import io.panelassistant.android.device.ScreenOff
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression tests for state-pass brightness reporting right after a level change: a state pass
 * must never capture or report a stale cached or mid-ramp backlight reading from before Android's
 * fade finished.
 */
class ImmediateBrightnessReportTest {
    @After fun restoreDashboard() { BuiltinDashboard.onScreenAwake(true) }

    private fun runTrace(traits: PanelTraits, vararg steps: Step): Pair<Failure?, List<String>> {
        val trace = mutableListOf<String>()
        val failure = ScreenSequenceRun(SequenceCase(traits, steps.toList()), OwnerView(), trace = { trace += it }).run()
        return failure to trace
    }

    private fun assertSequencePasses(traits: PanelTraits, vararg steps: Step) {
        val (failure, trace) = runTrace(traits, *steps)
        assertNull("failed with $failure\n${trace.joinToString("\n")}", failure)
    }

    @Test fun statePassWithinCacheWindowAfterLevelChangeReportsNewLevelNotOldOne() {
        // Exact funnel sequence: must never dip to reported=true/10 on the second state pass.
        val (failure, trace) = runTrace(
            PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = false, rampMs = 500L),
            Happens(HelperIs(Helper.REFUSES_WRITES)), Wait(56), OnAt(40), Wait(60), Wait(60), Wait(60),
        )
        assertNull("failed with $failure\n${trace.joinToString("\n")}", failure)
        val wrongReports = trace.filter { "STEPS Wait(seconds=60)" in it && "reported=true/40" !in it }
        org.junit.Assert.assertTrue(
            "expected every post-change Wait(60) to report 40, saw:\n${trace.joinToString("\n")}",
            wrongReports.isEmpty(),
        )

        // Same sequence with Wait(1) after OnAt(40) so OwnerView's steadyPasses reaches REPORT_PASSES=2 on pass 2.
        assertSequencePasses(
            PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = false, rampMs = 500L),
            Happens(HelperIs(Helper.REFUSES_WRITES)), Wait(56), OnAt(40), Wait(1), Wait(60), Wait(60),
        )
    }

    @Test fun statePassLandingMidRampAfterLevelChangeDoesNotCaptureHalfwayBaseline() {
        val (failure, trace) = runTrace(
            PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = false, rampMs = 2_000L),
            Happens(HelperIs(Helper.REFUSES_WRITES)), Wait(59), OnAt(40), Wait(60), Wait(60), Wait(60),
        )
        assertNull("failed with $failure\n${trace.joinToString("\n")}", failure)
        val wrongReports = trace.filter { "STEPS Wait(seconds=60)" in it && "reported=true/40" !in it }
        org.junit.Assert.assertTrue(
            "expected every post-change Wait(60) to report 40, saw:\n${trace.joinToString("\n")}",
            wrongReports.isEmpty(),
        )
    }

    @Test fun settledBaselineCapturedAfterRampSoFirmwareDimBeforeNextMinuteStillReports() {
        // 150 -> 40 (500 ms ramp), pass at +1 s skips mid-settle window, deferred capture records
        // settled 40 at +3 s, firmware dims node to 15 at +10 s -> next minute pass reports 15.
        val (failure, trace) = runTrace(
            PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = false, rampMs = 500L),
            Happens(HelperIs(Helper.REFUSES_WRITES)),
            OnAt(40), Wait(1), StatePass, Wait(9), Happens(BacklightWritten(15)), Wait(60),
        )
        assertNull("failed with $failure\n${trace.joinToString("\n")}", failure)
        val afterDim = trace.first { "STEPS Wait(seconds=60)" in it }
        org.junit.Assert.assertTrue(
            "expected firmware dim to 15 to be reported after settled baseline capture, saw:\n${trace.joinToString("\n")}",
            "reported=true/15" in afterDim,
        )
    }
}
