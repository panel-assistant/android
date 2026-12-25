package io.panelassistant.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualBrightnessAuthorityTest {
    @Test fun bootCountIsReadOncePerAuthorityLifetime() {
        var reads = 0
        val subject = ManualBrightnessAuthority(Store(), { wall }, { elapsed }, { reads++; boot })
        subject.capture(180, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src")
        repeat(1_000) { subject.evaluate(100, "ctx", "src") }
        assertEquals(1, reads)
    }

    @Test fun androidObserverUsesThePriorAppliedLevelNotTheAlreadyChangedSetting() {
        assertEquals(100, priorAppliedBrightness(BrightnessPreferenceOrigin.ANDROID_SYSTEM, 180, 100, 90))
        assertEquals(180, priorAppliedBrightness(BrightnessPreferenceOrigin.HOME_ASSISTANT, 180, 100, 90))
    }

    private class Store(initial: ManualBrightnessPreferenceRecord? = null) : ManualBrightnessPreferenceStore {
        var value = initial
        var saves = 0
        var clears = 0
        override fun load() = value
        override fun save(record: ManualBrightnessPreferenceRecord) { value = record; saves++ }
        override fun clear() { value = null; clears++ }
    }

    private var wall = 1_000_000L
    private var elapsed = 50_000L
    private var boot = 7

    private fun authority(store: Store = Store()) = ManualBrightnessAuthority(
        store = store,
        wallClockMs = { wall },
        elapsedRealtimeMs = { elapsed },
        bootCount = { boot },
    )

    @Test fun explicitLevelWinsAtCaptureAndAutoRetainsTwentyPercentOfLaterChanges() {
        val subject = authority()
        assertTrue(subject.capture(200, 100, 100, BrightnessPreferenceOrigin.HOME_ASSISTANT, "ctx", "src"))

        assertEquals(200, subject.evaluate(100, "ctx", "src").finalTarget)
        assertEquals(220, subject.evaluate(200, "ctx", "src").finalTarget)
        assertEquals(0.20, subject.evaluate(200, "ctx", "src").autoAuthority, 0.0001)
    }

    @Test fun automaticMaximumDoesNotRestrictExplicitManualPreference() {
        val cappedAutomatic = AdaptiveLuxCurve.rawBrightness(10_000.0,
            maximumBrightness = AdaptiveLuxCurve.percentToBrightness(40))
        val subject = authority()
        assertTrue(subject.capture(255, cappedAutomatic, cappedAutomatic,
            BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src"))
        val captured = subject.evaluate(cappedAutomatic, "ctx", "src")
        assertEquals(255, captured.finalTarget)
        assertEquals(cappedAutomatic, captured.automaticTarget)
        elapsed += ManualBrightnessAuthority.DURATION_MS
        assertEquals(cappedAutomatic, subject.evaluate(cappedAutomatic, "ctx", "src").finalTarget)
    }

    @Test fun smoothFadeHasSixtyPercentAuthorityAtTwoHoursAndFullAtFour() {
        val store = Store()
        val subject = authority(store)
        subject.capture(200, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src")

        elapsed += ManualBrightnessAuthority.DURATION_MS / 2
        val half = subject.evaluate(200, "ctx", "src")
        assertEquals(210, half.finalTarget)
        assertEquals(0.60, half.autoAuthority, 0.0001)

        elapsed += ManualBrightnessAuthority.DURATION_MS / 2
        val expired = subject.evaluate(200, "ctx", "src")
        assertFalse(expired.active)
        assertEquals(200, expired.finalTarget)
        assertTrue(store.clears > 0)
    }

    @Test fun repeatedCommandReplacesRatherThanAccumulates() {
        val store = Store()
        val subject = authority(store)
        subject.capture(200, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src")
        elapsed += 1_000
        subject.capture(80, 120, 200, BrightnessPreferenceOrigin.HOME_ASSISTANT, "ctx", "src")

        val state = subject.evaluate(120, "ctx", "src")
        assertEquals(80, state.finalTarget)
        assertEquals(BrightnessPreferenceOrigin.HOME_ASSISTANT, state.origin)
        assertEquals(2, store.saves)
    }

    @Test fun tinyCommandDoesNotCreatePreference() {
        val store = Store()
        val subject = authority(store)
        assertFalse(subject.capture(102, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src"))
        assertFalse(subject.evaluate(100, "ctx", "src").active)
        assertEquals(0, store.saves)
    }

    @Test fun contextOrSourceChangeFailsClosed() {
        val store = Store()
        val subject = authority(store)
        subject.capture(180, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src")

        assertFalse(subject.evaluate(100, "other", "src").active)
        assertNull(store.value)
    }

    @Test fun sameBootUsesMonotonicTimeAndRebootUsesPlausibleWallTime() {
        val store = Store()
        var subject = authority(store)
        subject.capture(180, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src")
        wall -= 500_000
        elapsed += 60_000
        assertTrue(subject.evaluate(100, "ctx", "src").active)

        wall = 1_000_000L + 120_000
        boot++
        subject = authority(store)
        assertTrue(subject.evaluate(100, "ctx", "src").active)
    }

    @Test fun invalidWallClockAfterRebootExpiresRecord() {
        val store = Store()
        var subject = authority(store)
        subject.capture(180, 100, 100, BrightnessPreferenceOrigin.ANDROID_SYSTEM, "ctx", "src")
        boot++
        wall -= 1

        subject = authority(store)
        assertFalse(subject.evaluate(100, "ctx", "src").active)
        assertNull(store.value)
    }

    @Test fun smoothDragAtAnySpeedRemembersExactFinalLevelWithoutExtendingExpiry() {
        val store = Store()
        val subject = authority(store)
        // Simulate a 2 s smooth drag from 200 to 30 in 1-2 level frames (60 Hz), starting from 128.
        var anchor = 128
        val frames = (0..120).map { i -> 200 - (170 * i) / 120 }
        for (level in frames) {
            elapsed += 17L
            val outcome = subject.captureOutcome(level, 128, anchor, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src")
            if (outcome != ManualBrightnessCaptureOutcome.IGNORED) anchor = level
        }
        assertEquals(30, subject.evaluate(128, "ctx", "src").finalTarget)

        // A small refinement inside the window does not reset expiry; a nudge after the window is ignored.
        val capturedAt = elapsed
        elapsed += 500L
        assertEquals(
            ManualBrightnessCaptureOutcome.REFINED,
            subject.captureOutcome(29, 128, anchor, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src"),
        )
        assertEquals(29, subject.evaluate(128, "ctx", "src").finalTarget)
        elapsed = capturedAt + ManualBrightnessAuthority.REFINE_WINDOW_MS + 1_000L
        assertEquals(
            ManualBrightnessCaptureOutcome.IGNORED,
            subject.captureOutcome(31, 128, 29, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src"),
        )
        assertEquals(29, subject.evaluate(128, "ctx", "src").finalTarget)
    }

    @Test fun refinementNeverRunsAfterAutomaticBrightnessMovedTheScreenAway() {
        val subject = authority()
        assertEquals(
            ManualBrightnessCaptureOutcome.CAPTURED,
            subject.captureOutcome(150, 100, 100, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src"),
        )
        // Automatic control moved screen to 180 on brighter room; a 1-level nudge at 181 must not
        // overwrite requestedLevel with 181 against the old autoTargetAtStart=100.
        assertEquals(
            ManualBrightnessCaptureOutcome.IGNORED,
            subject.captureOutcome(181, 250, 180, BrightnessPreferenceOrigin.PANEL_CONTROLS, "ctx", "src"),
        )
        assertEquals(180, subject.evaluate(250, "ctx", "src").finalTarget)
    }

    @Test fun androidLevelBelowVisibleFloorUsesActualDeltaForDeadband() {
        val subject = authority()
        assertEquals(
            ManualBrightnessCaptureOutcome.CAPTURED,
            subject.captureOutcome(5, 12, 12, BrightnessPreferenceOrigin.ANDROID_SYSTEM, "ctx", "src"),
        )
        assertTrue(subject.evaluate(12, "ctx", "src").active)
    }
}
