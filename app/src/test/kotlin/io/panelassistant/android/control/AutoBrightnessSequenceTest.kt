package io.panelassistant.android.control

import java.util.TimeZone
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Random sequences of what a panel with automatic brightness goes through, run against the real classes and judged by
 * [AutoBrightnessModel]. A failure prints the shortest sequence that still breaks the same rule, with what was seen
 * after each step.
 *
 * The seeds are fixed, so an ordinary run is the same every time. For a deeper one, set the environment
 * variable `SEQUENCES` and give Gradle `--rerun`. Up to 20,000 is known to be clean.
 */
class AutoBrightnessSequenceTest {
    private val zone = TimeZone.getDefault()
    @Before fun fixedZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    @After fun ownZone() = TimeZone.setDefault(zone)

    @Test fun everySequenceKeepsTheRules() {
        val count = sequenceCount(usual = SEQUENCES)
        val found = linkedMapOf<String, String>()
        for (seed in 1L..count) {
            val case = AutoBrightnessSequenceGenerator(seed).next()
            val rule = brokenRule(case) ?: continue
            if (rule in found) continue
            found[rule] = describe(shrink(case) { brokenRule(it) == rule }, seed)
        }
        if (found.isNotEmpty()) fail("${found.size} broken rules in $count sequences\n\n" + found.values.joinToString("\n\n"))
    }

    /** What the screen happened to show when the app started is no hint of what the owner likes. */
    @Test fun theLevelFoundAtTheStartLeavesNoTrace() {
        for (seed in 1L..START_SEQUENCES) {
            val drawn = AutoBrightnessSequenceGenerator(seed).next()
            val case = drawn.copy(steps = drawn.steps.filter { it.touchesNoLevel() } + BrightnessStep.Wait(180))
            val (low, high) = listOf(40, 230).map {
                AutoBrightnessSequenceRun(case.copy(traits = case.traits.copy(startLevel = it))).finalLevel()
            }
            // Automatic control leaves a difference this small alone.
            assertTrue("seed $seed ended at $low after starting at 40 and at $high after 230\n$case", abs(low - high) < 4)
        }
    }

    /** The dashboard's flags belong to the whole JVM, so a run that ends dark must not leave them to the next test. */
    @Test fun aRunThatEndsDarkLeavesNoTrace() {
        val dark = AutoBrightnessSequenceRun(BrightnessCase(BrightnessTraits(), listOf(BrightnessStep.ScreenOff)), watch = { assertFalse(it.lit) })
        assertNull(dark.run())
        assertTrue(BuiltinDashboard.screenAwakeNow)
        assertFalse(BuiltinDashboard.keepScreenOnReleased)
    }

    /** In a calm room the app looks once a minute, but a clear change of light does not wait for that look. */
    @Test fun aClearChangeOfLightIsActedOnAtOnce() {
        for ((before, after) in listOf(0 to 1500, 1500 to 0)) {
            val late = (5..55 step 10).filterNot { second ->
                val seen = seenAfter(
                    BrightnessStep.Light(before), BrightnessStep.Wait(LEARNED_SECONDS + second), BrightnessStep.Light(after), BrightnessStep.Wait(5),
                )
                abs(seen.last().level - seen[seen.size - 2].level) >= 4
            }
            assertTrue("from $before to $after lux the level did not move within 5 s for changes $late s into the minute", late.isEmpty())
        }
    }

    /** Whatever becomes of the refused level itself, the next change of light is followed. */
    @Test fun aRefusedLevelDoesNotEndAutomaticControl() {
        val seen = seenAfter(
            BrightnessStep.Wait(700), BrightnessStep.WritesAccepted(false), BrightnessStep.Light(0), BrightnessStep.Wait(70),
            BrightnessStep.WritesAccepted(true), BrightnessStep.Light(1500), BrightnessStep.Wait(700),
        )
        assertTrue("the light went from 0 to 1500 lux and the level from ${seen[3].level} to ${seen.last().level}", seen.last().level - seen[3].level >= 40)
    }

    /** A touch that moves the level by less than anyone notices is not a wish for anything else. */
    @Test fun aNudgeDoesNotEndAChoice() {
        for (nudge in listOf(BrightnessStep.Slider(152), BrightnessStep.HomeAssistantSets(148), BrightnessStep.OtherApp(152))) {
            val seen = seenAfter(BrightnessStep.Slider(150), BrightnessStep.Wait(60), nudge, BrightnessStep.Wait(600))
            assertTrue("$nudge ended the choice of 150: $seen", seen.all { it.handChosen })
        }
    }

    private fun seenAfter(vararg steps: BrightnessStep): List<BrightnessSeen> {
        val seen = mutableListOf<BrightnessSeen>()
        val failure = AutoBrightnessSequenceRun(BrightnessCase(BrightnessTraits(), steps.toList()), watch = { seen += it }).run()
        assertNull("$failure", failure)
        return seen
    }

    private fun BrightnessStep.touchesNoLevel() = this is BrightnessStep.Light || this is BrightnessStep.LightDrifts ||
        this is BrightnessStep.Flash || this is BrightnessStep.HomeIs || this is BrightnessStep.Wait || this is BrightnessStep.Restart ||
        this is BrightnessStep.Minimum || this is BrightnessStep.Maximum || this is BrightnessStep.Limits

    private fun brokenRule(case: BrightnessCase): String? = AutoBrightnessSequenceRun(case).run()?.broken?.rule

    private fun describe(case: BrightnessCase, seed: Long): String {
        val lines = mutableListOf<String>()
        val failure = AutoBrightnessSequenceRun(case, trace = { lines += "    $it" }).run()!!
        return "${failure.broken.rule} (seed $seed): ${failure.broken.detail}\n${case.traits}\n" + lines.joinToString("\n")
    }

    private companion object {
        const val SEQUENCES = 700
        const val START_SEQUENCES = 40L
        /** For half an hour after a start the app only smooths the light, and a change may take a minute to show. */
        const val LEARNED_SECONDS = 2400
    }
}
