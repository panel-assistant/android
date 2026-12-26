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
