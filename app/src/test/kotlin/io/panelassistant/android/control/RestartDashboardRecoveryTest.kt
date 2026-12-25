package io.panelassistant.android.control

import io.panelassistant.android.control.Happening.AppKilled
import io.panelassistant.android.control.Happening.HelperIs
import io.panelassistant.android.control.Happening.Touch
import io.panelassistant.android.control.Step.Happens
import io.panelassistant.android.control.Step.Off
import io.panelassistant.android.control.Step.OnAt
import io.panelassistant.android.control.Step.StatePass
import io.panelassistant.android.control.Step.Wait
import io.panelassistant.android.device.ScreenOff
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies restart/adoption and bl_power cache invariants:
 * - every bl_power write clears the cached effective backlight reading,
 * - a confirmed-dark bl_power off with no helper reports OFF rather than staying ON,
 * - a lit panel never keeps a frozen dashboard past the next state pass, and
 * - giving up in adoptInheritedDark unfreezes the dashboard.
 */
class RestartDashboardRecoveryTest {
    @After fun restoreDashboard() { BuiltinDashboard.onScreenAwake(true) }

    @Test fun blPowerOffClearsCachedBacklightReadingAndReportsOffImmediately() {
        val seen = mutableListOf<Pair<Step, Seen>>()
        val watch = object : ScreenSequenceRules {
            override fun begin(traits: PanelTraits, seen: Seen) = Unit
            override fun check(phase: Phase, step: Step, before: Seen, after: Seen, result: StepResult): Broken? {
                if (phase == Phase.STEPS) seen += step to after
                return null
            }
            override fun phaseEnded(phase: Phase, seen: Seen): Broken? = null
        }
        val case = SequenceCase(
            PanelTraits(ScreenOff.SU_BLPOWER, poweredOffReadsZero = true),
            listOf(Happens(HelperIs(Helper.GONE)), StatePass, Off, StatePass),
        )
        assertNull(ScreenSequenceRun(case, OwnerView()).run())
        ScreenSequenceRun(case, watch).run()

        val afterOff = seen.first { it.first == Off }.second
        assertFalse("Off powered backlight down", afterOff.lit)
        assertEquals("Off with cleared cache must report OFF immediately, not stale cached 150", false, afterOff.reportedOn)
        val afterSecondPass = seen.last { it.first == StatePass }.second
        assertEquals("immediate state pass after bl_power off must report OFF", false, afterSecondPass.reportedOn)
    }

    @Test fun blPowerOffAndOnInvalidateCachedReadingEvenWithoutBrightnessWrite() {
        var poweredOff = false
        val setting = object : BrightnessSetting {
            override fun read() = 150
            override fun write(value: Int) = true
        }
        val blReadDaemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = true
            override fun send(cmd: String): String? =
                if (cmd == "BLREAD") "${if (poweredOff) 0 else 150} 255" else null
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val bl = BrightnessController(
            android.content.ContextWrapper(null),
            blReadDaemon,
            setting = setting,
        )
        val root = FakeRootShell(
            runResult = true,
            onRun = { cmd ->
                if ("echo 4" in cmd) poweredOff = true
                if ("echo 0" in cmd) poweredOff = false
            },
        )
        val sc = ScreenController(
            bl, FakeScreenPower(interactive = true), root, FakeDaemon(), FakeWakeTap(), ScreenOff.SU_BLPOWER, nap = {},
        )

        // Prime BrightnessController's 5 s effective cache with lit 150 before OFF.
        assertEquals(false, sc.observedDark())
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        // Cache must have been cleared by the bl_power=4 write so observedDark reads fresh 0 (true),
        // not stale cached 150 (suppressed to null while holdsBlPowerOff).
        assertEquals("bl_power off write must invalidate cached 150 reading", true, sc.observedDark())

        // Prime BrightnessController's 5 s effective cache with dark 0 before ON.
        assertEquals(0, bl.getBrightness())
        assertTrue("bl_power on write must invalidate cached 0 reading before completeWake checks observedDark", sc.wake())
        assertEquals(false, sc.observedDark())
        assertTrue(BuiltinDashboard.screenAwakeNow)
    }

    @Test fun confirmedDarkSuBlPowerWithoutHelperReportsOffAcrossOffAndRestart() {
        val seen = mutableListOf<Pair<Step, Seen>>()
        val watch = object : ScreenSequenceRules {
            override fun begin(traits: PanelTraits, seen: Seen) = Unit
            override fun check(phase: Phase, step: Step, before: Seen, after: Seen, result: StepResult): Broken? {
                if (phase == Phase.STEPS) seen += step to after
                return null
            }
            override fun phaseEnded(phase: Phase, seen: Seen): Broken? = null
        }
        val case = SequenceCase(
            PanelTraits(ScreenOff.SU_BLPOWER, poweredOffReadsZero = false),
            listOf(Happens(HelperIs(Helper.GONE)), Off, Happens(AppKilled), Wait(70)),
        )
        assertNull(ScreenSequenceRun(case, OwnerView()).run())
        ScreenSequenceRun(case, watch).run()

        val afterOff = seen.first { it.first == Off }.second
        assertFalse(afterOff.lit)
        assertEquals("confirmed-dark su bl_power off with no helper must report OFF", false, afterOff.reportedOn)

        val afterRestart = seen.first { it.first == Happens(AppKilled) }.second
        assertFalse(afterRestart.lit)
        assertEquals("adopted dark su bl_power off after restart must report OFF", false, afterRestart.reportedOn)

        val afterWait = seen.first { it.first == Wait(70) }.second
        assertFalse(afterWait.lit)
        assertEquals("adopted dark su bl_power off must stay reported OFF", false, afterWait.reportedOn)
    }

    @Test fun restartAndMilderTouchSequencesKeepDashboardAwakeWhenLit() {
        val cases = listOf(
            SequenceCase(
                PanelTraits(ScreenOff.SU_BLPOWER, poweredOffReadsZero = true),
                listOf(Off, Happens(HelperIs(Helper.REFUSES_ALL)), Happens(AppKilled), Wait(70), Happens(HelperIs(Helper.WORKS)), OnAt(60)),
            ),
            SequenceCase(
                PanelTraits(ScreenOff.SU_BLPOWER, poweredOffReadsZero = true),
                listOf(Happens(HelperIs(Helper.GONE)), Off, Wait(60), Happens(Touch), Wait(10), Wait(60)),
            ),
            SequenceCase(
                PanelTraits(ScreenOff.SU_BLPOWER, poweredOffReadsZero = false),
                listOf(Off, Happens(HelperIs(Helper.REFUSES_ALL)), Happens(AppKilled), Wait(70)),
            ),
        )
        for (case in cases) {
            assertNull("unexpected rule failure for $case", ScreenSequenceRun(case, OwnerView()).run())
        }
    }
}
