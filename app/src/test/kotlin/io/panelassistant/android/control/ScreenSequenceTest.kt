package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * Random sequences of what a panel goes through, run against the real [ScreenController] on a [SimulatedPanel] and
 * judged by [OwnerView]. A failure prints the shortest sequence that still breaks the same rule, ready to be copied
 * into a test of its own.
 *
 * The seeds are fixed, so an ordinary run is the same every time. For a deeper one, set the environment variable
 * `SEQUENCES` and give Gradle `--rerun`. Up to 20,000 is known to be clean. Far beyond that, rare failures turn up that
 * nobody has judged yet: each may be a fault of the app or of the model.
 */
class ScreenSequenceTest {
    @Test fun daemonBlPower() = explore(ScreenOff.DAEMON_BLPOWER)
    @Test fun suBlPower() = explore(ScreenOff.SU_BLPOWER)
    @Test fun brightnessZero() = explore(ScreenOff.BRIGHTNESS_ZERO)
    @Test fun keyevent() = explore(ScreenOff.KEYEVENT)
    @Test fun screenTimeout() = explore(ScreenOff.SCREEN_TIMEOUT)
    @Test fun deviceAdmin() = explore(ScreenOff.DEVICE_ADMIN)
    @Test fun accessibilityLock() = explore(ScreenOff.ACCESSIBILITY_LOCK)
    @Test fun vendorRpc() = explore(ScreenOff.VENDOR_RPC)

    /** The owner moves the brightness while a refused off holds the panel low; the off after that must save it. */
    @Test fun anOffAfterARefusedOneSavesTheNewerLevel() {
        var last: Seen? = null
        val watch = object : ScreenSequenceRules {
            override fun begin(traits: PanelTraits, seen: Seen) = Unit
            override fun check(phase: Phase, step: Step, before: Seen, after: Seen, result: StepResult): Broken? {
                if (phase == Phase.STEPS) last = after
                return null
            }
            override fun phaseEnded(phase: Phase, seen: Seen): Broken? = null
        }
        val steps = listOf(
            Step.Happens(Happening.WakeWindowAllowed(false)), Step.Off, Step.Wait(60), Step.Happens(Happening.BacklightWritten(140)),
            Step.Happens(Happening.WakeWindowAllowed(true)), Step.Wait(70), Step.Off, Step.On,
        )
        ScreenSequenceRun(SequenceCase(PanelTraits(ScreenOff.BRIGHTNESS_ZERO), steps), watch).run()
        assertEquals(140, last?.level)
    }

    /** A brightness-zero off stays dark through Android's brightness ramp and does not bounce back to Android's floor. */
    @Test fun aBrightnessZeroOffStaysDarkThroughAndroidsRamp() {
        val traits = PanelTraits(ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 1_300L)
        for (steps in listOf(
            listOf(Step.Off, Step.Wait(1)),
            listOf(Step.Later(Happening.BacklightWritten(140), 7), Step.Off, Step.Wait(1)),
            listOf(Step.Happens(Happening.OtherAppBrightness(0)), Step.Off, Step.Wait(1)),
        )) {
            val case = SequenceCase(traits, steps)
            val failure = runCase(case)
            if (failure != null) fail(describe(case, 0L))
        }
        val unreadableWake = SequenceCase(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO, androidLowest = 0, rampMs = 400L),
            listOf(
                Step.Happens(Happening.HelperIs(Helper.LOSES_REPLY)),
                Step.Happens(Happening.BacklightReadable(false)),
                Step.Off,
                Step.Happens(Happening.Touch),
            ),
        )
        if (runCase(unreadableWake) != null) fail(describe(unreadableWake, 0L))

        val degradedSuWake = SequenceCase(
            PanelTraits(ScreenOff.DAEMON_BLPOWER, hasRoot = true, androidLowest = 0, rampMs = 400L),
            listOf(
                Step.Happens(Happening.HelperIs(Helper.REFUSES_ALL)),
                Step.Happens(Happening.BacklightReadable(false)),
                Step.Off,
                Step.Happens(Happening.Touch),
            ),
        )
        if (runCase(degradedSuWake) != null) fail(describe(degradedSuWake, 0L))

        val positiveOutsideRamp = SequenceCase(
            PanelTraits(ScreenOff.BRIGHTNESS_ZERO, androidLowest = 10, rampMs = 400L),
            listOf(
                Step.Happens(Happening.OtherAppBrightness(180)),
                Step.Happens(Happening.SettingsWritable(false)),
                Step.Off,
                Step.Wait(1),
            ),
        )
        if (runCase(positiveOutsideRamp) != null) fail(describe(positiveOutsideRamp, 0L))
    }

    /** Unrooted/helperless bl_power panels accept lit HA brightness and wake cleanly from degraded brightness-zero off. */
    @Test fun helperlessUnrootedBlPowerAcceptsLitBrightnessAndWakesFromBrightnessZeroOff() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            for (wakeStep in listOf(Step.Happens(Happening.Touch), Step.On)) {
                val ownerView = OwnerView()
                val observed = mutableListOf<Triple<Step, Seen, StepResult>>()
                val watch = object : ScreenSequenceRules {
                    override fun begin(traits: PanelTraits, seen: Seen) = ownerView.begin(traits, seen)
                    override fun check(phase: Phase, step: Step, before: Seen, after: Seen, result: StepResult): Broken? {
                        if (phase == Phase.STEPS) observed += Triple(step, after, result)
                        return ownerView.check(phase, step, before, after, result)
                    }
                    override fun phaseEnded(phase: Phase, seen: Seen): Broken? = ownerView.phaseEnded(phase, seen)
                }
                val steps = listOf(
                    Step.OnAt(180),
                    Step.Off,
                    wakeStep,
                    Step.OnAt(120),
                    Step.On,
                )
                val case = SequenceCase(PanelTraits(route, hasRoot = false, hasHelper = false, androidLowest = 0), steps)
                val failure = ScreenSequenceRun(case, watch).run()
                if (failure != null) fail(describe(case, 0L))

                val ctx = "$route wake=$wakeStep"
                val (_, litAfterOnAt, onAtResult) = observed[0]
                assertEquals("$ctx: lit OnAt(180) must be accepted without helper/root", true, onAtResult.accepted)
                assertEquals("$ctx: lit OnAt(180) must raise brightness", 180, litAfterOnAt.level)
                assertEquals("$ctx: lit OnAt(180) keeps dashboard touchable", TouchDoes.REACHES_DASHBOARD, litAfterOnAt.touch)
                assertEquals("$ctx: lit OnAt(180) keeps dashboard running", true, litAfterOnAt.dashboardRuns)

                val (_, afterOff, offResult) = observed[1]
                assertEquals("$ctx: degraded brightness-zero Off must apply", true, offResult.accepted)
                assertEquals("$ctx: degraded Off darkens backlight", false, afterOff.lit)
                assertEquals("$ctx: degraded Off zeroes setting", 0, afterOff.setting)
                assertEquals("$ctx: degraded Off arms touch wake", TouchDoes.WAKES_THROUGH_APP, afterOff.touch)
                assertEquals("$ctx: degraded Off freezes dashboard", false, afterOff.dashboardRuns)

                val (_, afterWake, wakeResult) = observed[2]
                if (wakeStep == Step.On) {
                    assertEquals("$ctx: On after degraded Off must be accepted", true, wakeResult.accepted)
                }
                assertEquals("$ctx: wake must relight backlight", true, afterWake.lit)
                assertEquals("$ctx: wake must restore saved brightness", 180, afterWake.level)
                assertEquals("$ctx: wake must disarm touch overlay", TouchDoes.REACHES_DASHBOARD, afterWake.touch)
                assertEquals("$ctx: wake must resume dashboard", true, afterWake.dashboardRuns)

                val (_, afterSecondOnAt, secondOnAtResult) = observed[3]
                assertEquals("$ctx: post-wake OnAt(120) must be accepted", true, secondOnAtResult.accepted)
                assertEquals("$ctx: post-wake OnAt(120) sets brightness", 120, afterSecondOnAt.level)

                val (_, afterBareOn, bareOnResult) = observed[4]
                assertEquals("$ctx: post-wake bare On must be accepted", true, bareOnResult.accepted)
                assertEquals("$ctx: post-wake bare On keeps brightness", 120, afterBareOn.level)
                assertEquals("$ctx: post-wake bare On keeps touchable", TouchDoes.REACHES_DASHBOARD, afterBareOn.touch)
                assertEquals("$ctx: post-wake bare On keeps dashboard running", true, afterBareOn.dashboardRuns)
            }
        }
    }

    private fun explore(route: ScreenOff) {
        val count = sequenceCount(usual = 2_000)
        val found = linkedMapOf<String, String>()
        var shortened = 0
        for (seed in 1L..count) {
            val case = ScreenSequenceGenerator(route, seed).next()
            val failure = runCase(case) ?: continue
            // One fault breaks a rule in many sequences, and one rule can be broken by several faults.
            if (++shortened > MAX_SHORTENED || found.size >= MAX_REPORTED) break
            val shortest = shrink(case) { again -> runCase(again).let { it?.broken?.rule == failure.broken.rule && it.phase == failure.phase } }
            found.getOrPut("${failure.broken.rule} ${failure.phase} ${shortest.steps}") { describe(shortest, seed) }
        }
        if (found.isNotEmpty()) fail("${found.size} different failures on $route in $count sequences\n\n" + found.values.joinToString("\n\n"))
    }

    private fun runCase(case: SequenceCase): Failure? = ScreenSequenceRun(case, OwnerView()).run()

    private fun describe(case: SequenceCase, seed: Long): String {
        val lines = mutableListOf<String>()
        val failure = ScreenSequenceRun(case, OwnerView(), trace = { lines += "    $it" }).run()!!
        return "${failure.broken.rule} at ${failure.phase} (seed $seed): ${failure.broken.detail}\n$case\n" + lines.joinToString("\n")
    }

    private companion object {
        const val MAX_SHORTENED = 200
        const val MAX_REPORTED = 20
    }
}
