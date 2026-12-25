package io.panelassistant.android.control

import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/**
 * Random sequences of what happens around a panel, run against the real Auto-sleep and judged by [AutoSleepOwnerView].
 * A failure prints the shortest sequence that still breaks the same rule, ready to be copied into a test of its own.
 *
 * The seeds are fixed, so an ordinary run is the same every time. For a deeper one, set the environment
 * variable `SEQUENCES` and give Gradle `--rerun`. Up to 20,000 is known to be clean.
 */
class AutoSleepSequenceTest {
    @Test fun touchOnly() = explore(Watching.TOUCH_ONLY)
    @Test fun panelSensor() = explore(Watching.PANEL_SENSOR)
    @Test fun homeAssistant() = explore(Watching.HOME_ASSISTANT)

    private fun explore(watching: Watching) {
        val count = sequenceCount(usual = SEQUENCES)
        val found = linkedMapOf<String, String>()
        for (seed in 1L..count) {
            val case = SleepCaseGenerator(watching, seed).next()
            val rule = AutoSleepSequenceRun(case).run()?.broken?.rule ?: continue
            if (rule in found) continue
            found[rule] = describe(shrink(case) { AutoSleepSequenceRun(it).run()?.broken?.rule == rule }, seed)
        }
        if (found.isNotEmpty()) fail("${found.size} broken rules with $watching in $count sequences\n\n" + found.values.joinToString("\n\n"))
    }

    private fun describe(case: SleepCase, seed: Long): String {
        val lines = mutableListOf<String>()
        val failure = AutoSleepSequenceRun(case, trace = { lines += "    $it" }).run()!!
        return "${failure.broken.rule} (seed $seed): ${failure.broken.detail}\n$case\n" + lines.joinToString("\n")
    }

    private companion object { const val SEQUENCES = 4_000 }
}

/** Draws [SleepCase]s. The same seed always gives the same case. */
internal class SleepCaseGenerator(private val watching: Watching, seed: Long) {
    // java.util.Random's sequence is fixed by its specification, so a seed keeps its meaning on every JVM.
    private val random = Random(seed)

    private fun chance(percent: Int) = random.nextInt(100) < percent
    private fun <T> any(vararg of: T): T = of[random.nextInt(of.size)]
    private fun delay() = any(5, 30, 30, 120, 900)

    fun next(): SleepCase {
        val case = drawn()
        if (watching != Watching.HOME_ASSISTANT || !chance(10)) return case
        // A light that changes while the feed is away, for long enough that the screen is due to go off.
        val at = random.nextInt(case.steps.size - QUESTIONS.size + 1)
        val gap = listOf(SleepStep.FeedLost, light(), SleepStep.Wait(any(240, 605)), SleepStep.FeedBack)
        return case.copy(steps = case.steps.take(at) + gap + case.steps.drop(at))
    }

    private fun drawn() = SleepCase(
        settings = SleepSettings(on = chance(90), watching = watching, touchDelaySeconds = delay(), lightsCount = chance(70)),
        steps = List(2 + random.nextInt(MAX_STEPS - 1)) { step() } + QUESTIONS,
        suggestedDelayMinutes = any(10, 10, 22, 45),
        learnedDays = if (watching == Watching.HOME_ASSISTANT && chance(40)) any(1, 4, 7) else 0,
        wakeBeforeTouch = chance(50),
        wakeNoticedLate = chance(30),
        offFailsFor = any(*OffFault.entries.toTypedArray()),
    )

    private fun presence() = any(Presence.SOMEONE, Presence.SOMEONE, Presence.NOBODY, Presence.NOBODY, Presence.UNKNOWN)
    private fun light() = SleepStep.RoomLight(random.nextInt(2), any(Lamp.ON, Lamp.ON, Lamp.OFF, Lamp.OFF, Lamp.UNAVAILABLE))

    private fun step(): SleepStep = when (random.nextInt(100)) {
        in 0..24 -> SleepStep.Wait(any(1, 4, 6, 31, 121, 240, 310, 605, 901, 1_330, 3_700))
        in 25..34 -> SleepStep.Touch
        in 35..46 -> if (watching == Watching.PANEL_SENSOR || watching != Watching.HOME_ASSISTANT && chance(50) || chance(20)) SleepStep.PanelSees(presence())
            else SleepStep.HomeAssistantSees(presence())
        in 47..56 -> light()
        in 57..59 -> SleepStep.LightOvertaken(light(), any(SleepStep.OwnerOff, SleepStep.OwnerOff, SleepStep.OwnerOn, SleepStep.Touch))
        in 60..63 -> SleepStep.FeedLost
        in 64..67 -> SleepStep.FeedBack
        68 -> SleepStep.NoDevice
        in 69..70 -> SleepStep.DevicesCheckedAgain
        in 71..77 -> SleepStep.OwnerOff
        in 78..80 -> SleepStep.OwnerOn
        in 81..83 -> SleepStep.OffWorks(chance(40))
        in 84..86 -> SleepStep.WakeWorks(chance(50))
        in 87..89 -> SleepStep.AutoSleep(chance(60))
        in 90..91 -> SleepStep.TouchDelay(delay())
        92 -> SleepStep.Watch(any(*Watching.entries.toTypedArray()))
        in 93..94 -> SleepStep.LightsCount(chance(60))
        in 95..97 -> SleepStep.AppKilled
        else -> SleepStep.ClockMoved(any(-1, 1, 3, -400, 400))
    }

    companion object {
        private const val MAX_STEPS = 14

        /** What every run is asked at its end: with everything working and nobody near, does the panel sleep and wake? */
        private val QUESTIONS = listOf(
            SleepStep.OffWorks(true), SleepStep.WakeWorks(true), SleepStep.PanelSees(Presence.NOBODY),
            SleepStep.HomeAssistantSees(Presence.NOBODY), SleepStep.RoomLight(0, Lamp.OFF), SleepStep.RoomLight(1, Lamp.OFF),
            SleepStep.FeedBack, SleepStep.Touch, SleepStep.Wait(3_700), SleepStep.Touch,
        )
    }
}

/** The shortest and plainest case for which [stillFails] holds. */
internal fun shrink(case: SleepCase, stillFails: (SleepCase) -> Boolean): SleepCase {
    var best = case
    do {
        val before = best
        best = best.copy(steps = shortest(best.steps, SleepStep::simpler) { stillFails(best.copy(steps = it)) })
        for (plain in PLAIN) {
            val plainer = best.plain()
            if (plainer != best && stillFails(plainer)) best = plainer
        }
    } while (best != before)
    return best
}

private val PLAIN: List<SleepCase.() -> SleepCase> = listOf(
    { copy(offFailsFor = OffFault.TOUCH_WINDOW) },
    { copy(wakeNoticedLate = false) },
    { copy(wakeBeforeTouch = false) },
    { copy(learnedDays = 0) },
    { copy(suggestedDelayMinutes = 10) },
    { copy(settings = settings.copy(lightsCount = false)) },
    { copy(settings = settings.copy(on = true)) },
    { copy(settings = settings.copy(touchDelaySeconds = 30)) },
)

/** Plainer steps that may show the same fault, plainest first. */
private fun SleepStep.simpler(): List<SleepStep> = when (this) {
    is SleepStep.Wait -> listOf(1, 31, 310, 605).filter { it < seconds }.map { SleepStep.Wait(it) }
    is SleepStep.LightOvertaken -> listOf(then, light)
    is SleepStep.RoomLight -> if (which == 0) emptyList() else listOf(copy(which = 0))
    is SleepStep.ClockMoved -> if (days in -1..1) emptyList() else listOf(copy(days = if (days < 0) -1 else 1))
    is SleepStep.TouchDelay -> if (seconds == 30) emptyList() else listOf(copy(seconds = 30))
    else -> emptyList()
}
