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

    /** A slider drag remembers the level it ended on, whether fast, ordinary or slow, and does not brighten in a darker room. */
    @Test fun aSliderDragRemembersWhereItEnded() {
        val ordinary = seenAfter(
            BrightnessStep.Slider(40, landsOn = 77), BrightnessStep.Wait(60), BrightnessStep.Light(60), BrightnessStep.Wait(120),
        )
        assertTrue("ordinary drag must stay hand-chosen: $ordinary", ordinary.all { it.handChosen })
        assertTrue("darker room must not brighten past 40: ${ordinary.last()}", ordinary.last().level <= 42)

        val slow = seenAfter(
            BrightnessStep.Slider(30, landsOn = 240), BrightnessStep.Wait(700), BrightnessStep.Wait(700),
        )
        assertTrue("slow drag must stay hand-chosen: $slow", slow.all { it.handChosen })
        assertTrue("slow drag must stay near 30, not return to 240: ${slow.last()}", abs(slow.last().level - 30) <= 10)

        // Realistic 60 Hz drags from the challenge table (2 s from 200 to 30; 1.2 s from 128 to 60).
        val drag2s = seenAfter(
            BrightnessStep.Slider(30, landsOn = 200, durationMs = 2_000L),
            BrightnessStep.Wait(60), BrightnessStep.Light(60), BrightnessStep.Wait(120),
        )
        assertTrue("2 s drag must stay hand-chosen: $drag2s", drag2s.all { it.handChosen })
        assertTrue("2 s drag must remember 30, not brighten: ${drag2s.last()}", drag2s.last().level <= 32)

        val drag1200ms = seenAfter(
            BrightnessStep.Slider(60, landsOn = 128, durationMs = 1_200L),
            BrightnessStep.Wait(60), BrightnessStep.Light(60), BrightnessStep.Wait(120),
        )
        assertTrue("1.2 s drag must stay hand-chosen: $drag1200ms", drag1200ms.all { it.handChosen })
        assertTrue("1.2 s drag must remember 60, not brighten: ${drag1200ms.last()}", drag1200ms.last().level <= 62)
    }

    /** A prior refused slider write does not mask a later real jump to the same level by another app. */
    @Test fun anotherAppJumpCountsAfterAnEarlierRefusedSliderWrite() {
        val seen = seenAfter(
            BrightnessStep.Permission(false),
            BrightnessStep.Slider(150),
            BrightnessStep.Wait(15_000),
            BrightnessStep.OtherApp(150),
        )
        assertTrue("OtherApp(150) over a screen still at 77 must count as chosen by hand: ${seen.last()}", seen.last().handChosen)
    }

    /** Small steps still add up from the level a fade ended on after the refine window closes. */
    @Test fun smallStepsAddUpFromTheLevelAFadeEndedOn() {
        val seen = seenAfter(
            BrightnessStep.OtherAppFades(30),
            BrightnessStep.Wait(60),
            BrightnessStep.HomeIs(0),
            BrightnessStep.OtherApp(33),
            BrightnessStep.OtherApp(35),
        )
        assertTrue("30 -> 33 -> 35 (+5 levels from where the fade ended) must count as chosen by hand: ${seen.last()}", seen.last().handChosen)
    }

    /** Small steps by another app accumulate into a hand-chosen level, and a level below 10 returns to limits after 4 hours. */
    @Test fun smallStepsByAnotherAppAddUpAndLowLevelExpiresIntoLimits() {
        val fade = seenAfter(BrightnessStep.OtherAppFades(110), BrightnessStep.Wait(60))
        assertTrue("fade must count as chosen by hand: $fade", fade.all { it.handChosen })
        assertTrue("fade must stay near 110: ${fade.last()}", abs(fade.last().level - 110) <= 4)

        val low = seenAfter(BrightnessStep.Light(0), BrightnessStep.OtherApp(5), BrightnessStep.Wait(15_000))
        assertFalse("low choice must expire after 4 hours: ${low.last()}", low.last().handChosen)
        assertTrue("level must return to visible limits: ${low.last()}", low.last().level >= AutoBrightnessModel.LOWEST_VISIBLE)
    }

    /** When an older choice could still govern after a rejected write, the model treats its age as unknown instead of restarting it. */
    @Test fun modelTreatsChoiceAgeAsUnknownAfterRejectedWriteOverOlderChoice() {
        val start = BrightnessSeen(lit = true, level = 128, automaticOn = true, minimum = 4, maximum = 100, handChosen = false)
        val model = AutoBrightnessModel(BrightnessTraits(), start)
        fun check(step: BrightnessStep, level: Int, handChosen: Boolean, seconds: Long = 0) = model.check(
            step,
            BrightnessResult(start.copy(level = level, handChosen = handChosen), seconds = seconds),
        )
        assertNull(check(BrightnessStep.Slider(200), level = 200, handChosen = true))
        assertNull(check(BrightnessStep.Wait(3_600), level = 200, handChosen = true, seconds = 3_600))
        assertNull(check(BrightnessStep.WritesAccepted(false), level = 200, handChosen = true))
        assertNull(check(BrightnessStep.Slider(60), level = 200, handChosen = true))
        // The older choice from t=0 expires after 4 hours (at t=14400), even though the rejected write was at t=3600.
        assertNull(check(BrightnessStep.Wait(10_800), level = 200, handChosen = false, seconds = 10_800))
    }

    /** An outside brightness write during a brightness-zero off is darkened immediately on a fresh backlight reading. */
    @Test fun anotherAppWritingDuringOffIsDarkenedAtOnce() {
        for (delay in listOf(0, 3)) {
            val steps = buildList {
                add(BrightnessStep.ScreenOff)
                if (delay > 0) add(BrightnessStep.Wait(delay))
                add(BrightnessStep.OtherApp(150))
                add(BrightnessStep.Wait(20))
            }
            val seen = mutableListOf<BrightnessSeen>()
            val failure = AutoBrightnessSequenceRun(
                BrightnessCase(BrightnessTraits(offIsLevelZero = true), steps),
                watch = { seen += it },
            ).run()
            assertNull("$failure", failure)
            assertFalse("panel must be dark immediately after OtherApp(150) at delay=$delay s: $seen", seen[seen.size - 2].lit)
            assertFalse("panel must stay dark after Wait(20) at delay=$delay s: $seen", seen.last().lit)
        }
        // Even if another app writes the same level the app itself wrote right before ScreenOff (seed 9372),
        // the live non-zero setting during an active off must still re-darken immediately.
        val sameLevel = mutableListOf<BrightnessSeen>()
        val sameFailure = AutoBrightnessSequenceRun(
            BrightnessCase(
                BrightnessTraits(offIsLevelZero = true),
                listOf(
                    BrightnessStep.Slider(110),
                    BrightnessStep.Wait(20),
                    BrightnessStep.Restart,
                    BrightnessStep.ScreenOff,
                    BrightnessStep.OtherApp(110),
                    BrightnessStep.Wait(20),
                ),
            ),
            watch = { sameLevel += it },
        ).run()
        assertNull("$sameFailure", sameFailure)
        assertFalse("panel must stay dark when another app writes a recently-owned level during off: $sameLevel", sameLevel.last().lit)

        // When the panel's backlight ramps (rampMs = 400), the setting observer runs before the first ramp step
        // moves the backlight above 0. Handling the positive setting cancels the ramp so the panel stays dark —
        // including when Android's own floor is 1, where writing setting 0 starts a ramp to 1 after the first node write.
        for ((lowest, ramp) in listOf(0 to 400L, 1 to 400L, 1 to 2_000L)) {
            val steps = listOf(
                BrightnessStep.ScreenOff,
                BrightnessStep.Wait(62),
                BrightnessStep.OtherApp(150),
                BrightnessStep.Wait(20),
            )
            val ramped = mutableListOf<BrightnessSeen>()
            val rampedFailure = AutoBrightnessSequenceRun(
                BrightnessCase(BrightnessTraits(offIsLevelZero = true), steps),
                watch = { ramped += it },
                rampMs = ramp,
                androidLowest = lowest,
            ).run()
            assertNull("lowest=$lowest rampMs=$ramp: $rampedFailure", rampedFailure)
            assertFalse("ramped panel must be dark after OtherApp(150) (lowest=$lowest rampMs=$ramp): $ramped", ramped[ramped.size - 2].lit)
            assertFalse("ramped panel must stay dark after Wait(20) (lowest=$lowest rampMs=$ramp): $ramped", ramped.last().lit)
        }
    }

    /** The first level set after a restart on a dark panel with no light reading yet counts as chosen and replaces any older choice. */
    @Test fun firstLevelSetAfterRestartOnDarkPanelReplacesOlderChoice() {
        val first = mutableListOf<BrightnessSeen>()
        val firstFailure = AutoBrightnessSequenceRun(
            BrightnessCase(
                BrightnessTraits(offIsLevelZero = true),
                listOf(
                    BrightnessStep.ChooseSensor(homeAssistant = true),
                    BrightnessStep.Restart,
                    BrightnessStep.ScreenOff,
                    BrightnessStep.HomeAssistantSets(255),
                ),
            ),
            watch = { first += it },
        ).run()
        assertNull("$firstFailure", firstFailure)
        assertTrue("first level on dark panel after restart must count as chosen: ${first.last()}", first.last().handChosen)

        val replaced = mutableListOf<BrightnessSeen>()
        val replacedFailure = AutoBrightnessSequenceRun(
            BrightnessCase(
                BrightnessTraits(offIsLevelZero = true),
                listOf(
                    BrightnessStep.ChooseSensor(homeAssistant = true),
                    BrightnessStep.Slider(200),
                    BrightnessStep.Wait(20),
                    BrightnessStep.Restart,
                    BrightnessStep.ScreenOff,
                    BrightnessStep.HomeAssistantSets(70),
                    BrightnessStep.Wait(5),
                    BrightnessStep.HomeAssistantSensor(live = true),
                    BrightnessStep.Wait(5),
                ),
            ),
            watch = { replaced += it },
        ).run()
        assertNull("$replacedFailure", replacedFailure)
        assertTrue("newer choice of 70 must stay hand-chosen: ${replaced.last()}", replaced.last().handChosen)
        assertTrue("screen must stay near 70 instead of returning to older 200: ${replaced.last()}", abs(replaced.last().level - 70) <= 30)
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
