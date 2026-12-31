package io.panelassistant.android.assist

import io.panelassistant.android.control.sequenceCount
import io.panelassistant.android.control.shortest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/**
 * Random orders of what happens to a panel's voice assistant, its Broadcast button and its calls, run against the real
 * ones and judged by [VoiceOwnerView]. A failure prints the shortest order that still breaks the same rule, ready to be
 * copied into a test of its own.
 *
 * The seeds are fixed, so an ordinary run is the same every time. For a deeper one, set the environment
 * variable `SEQUENCES` and give Gradle `--rerun`. Up to 150,000 is known to be clean.
 */
class VoiceSequenceTest {
    // Two presses that sent nothing on a real panel, played as they came.

    @Test fun `a press is heard soon after a touch woke the dark screen, though the dashboard hears of it late`() = everyPressHeard(
        1, VoiceStep.Lit(false), VoiceStep.Wait(11_000), VoiceStep.HoldsTalk(), VoiceStep.Wait(1_370),
        VoiceStep.HoldsTalk(), VoiceStep.Wait(50), VoiceStep.LetsGo, VoiceStep.Wait(1_300),
        VoiceStep.HoldsTalk(lateMs = 430), VoiceStep.Wait(1_490), VoiceStep.LetsGo, VoiceStep.Wait(2_000),
    )

    @Test fun `a press is heard soon after the last broadcast`() = everyPressHeard(
        2, VoiceStep.HoldsTalk(), VoiceStep.Wait(1_600), VoiceStep.LetsGo, VoiceStep.Wait(1_800),
        VoiceStep.HoldsTalk(), VoiceStep.Wait(1_160), VoiceStep.LetsGo, VoiceStep.Wait(2_000),
    )

    @Test fun `the glow follows a Broadcast and an incoming ring but not an outgoing call`() {
        val case = VoiceCase(listOf(
            VoiceStep.BroadcastArrives, VoiceStep.Wait(3_000),
            VoiceStep.CallArrives, VoiceStep.Wait(4_500), VoiceStep.Declines, VoiceStep.Wait(500),
            VoiceStep.Calls, VoiceStep.Wait(500), VoiceStep.OtherHangsUp, VoiceStep.AllEnds,
        ))
        val run = VoiceSequenceRun(case)
        assertNull(run.run()?.let { describe(case, 0) })
        assertTrue("sound: BROADCAST" in run.reached && "sound: CHIME" in run.reached)
    }

    @Test fun `no order of events breaks a rule`() {
        val count = sequenceCount(usual = SEQUENCES)
        val found = linkedMapOf<String, String>()
        val reached = sortedSetOf<String>()
        for (seed in 1L..count) {
            val case = VoiceCaseGenerator(seed).next()
            val run = VoiceSequenceRun(case)
            val rule = run.run()?.broken?.rule
            reached += run.reached
            if (rule == null || rule in found) continue
            found[rule] = describe(shrink(case) { VoiceSequenceRun(it).run()?.broken?.rule == rule }, seed)
        }
        if (found.isNotEmpty()) fail("${found.size} broken rules in $count orders\n\n" + found.values.joinToString("\n\n"))
        assertTrue("reached only $reached", reached.containsAll(MUST_REACH))
    }

    private fun everyPressHeard(presses: Int, vararg steps: VoiceStep) {
        for (cardWaits in listOf(true, false)) {
            val case = VoiceCase(steps.toList(), cardWaits)
            val run = VoiceSequenceRun(case)
            assertNull(run.run()?.let { describe(case, 0) })
            assertEquals(presses, run.pressesHeard)
        }
    }

    private fun describe(case: VoiceCase, seed: Long): String {
        val lines = mutableListOf<String>()
        val failure = VoiceSequenceRun(case, trace = { lines += "    $it" }).run()!!
        return "${failure.broken.rule} (seed $seed): ${failure.broken.detail}\n$case\n" + lines.joinToString("\n")
    }

    private companion object {
        const val SEQUENCES = 1_200

        /** A clean search says nothing about what no order came to. */
        val MUST_REACH = listOf(
            "Assist button", "broadcast heard", "call answered", "call heard", "listens", "page records", "stop word",
            "sound: ANNOUNCEMENT", "sound: BROADCAST", "sound: CHIME", "sound: REPLY", "sound: RING",
        )
    }
}

/** Draws [VoiceCase]s. The same seed always gives the same case. */
internal class VoiceCaseGenerator(seed: Long) {
    // java.util.Random's sequence is fixed by its specification, so a seed keeps its meaning on every JVM.
    private val random = Random(seed)

    private fun chance(percent: Int) = random.nextInt(100) < percent
    private fun <T> any(vararg of: T): T = of[random.nextInt(of.size)]

    fun next() = VoiceCase(List(2 + random.nextInt(MAX_STEPS - 1)) { happens() + listOfNotNull(gap()) }.flatten() + QUESTIONS, cardWaits = chance(50))

    /** One step, or what mostly follows one another, with whatever else the next ones bring in between. */
    private fun happens(): List<VoiceStep> = when (random.nextInt(100)) {
        in 0..11 -> listOf(talk(), VoiceStep.Wait(any(50, 100, 100, 200, 700, 1_300, 1_500)), VoiceStep.LetsGo)
        in 12..14 -> listOfNotNull(VoiceStep.Calls, gap(), VoiceStep.OtherAnswers)
        in 15..17 -> listOfNotNull(VoiceStep.CallArrives, gap(), VoiceStep.AnswersCall)
        in 18..20 -> listOfNotNull(VoiceStep.Answers(Answering.ASKS), gap(), VoiceStep.WakeWord, VoiceStep.Wait(5_000))
        else -> listOf(step())
    }

    private fun talk() = VoiceStep.HoldsTalk(any(0, 0, 0, 430))

    private fun gap() = if (chance(25)) null else VoiceStep.Wait(any(10, 50, 100, 200, 350, 700, 1_500, 2_100, 3_000, 5_000, 16_000))

    private fun step(): VoiceStep = when (random.nextInt(100)) {
        in 0..10 -> VoiceStep.WakeWord
        in 11..15 -> VoiceStep.SaysStop
        in 16..19 -> VoiceStep.AssistButton
        in 20..22 -> VoiceStep.TapsCard
        in 23..24 -> VoiceStep.StopGesture
        in 25..33 -> talk()
        in 34..42 -> VoiceStep.LetsGo
        in 43..45 -> VoiceStep.Muted(true)
        in 46..48 -> VoiceStep.Muted(false)
        in 49..50 -> VoiceStep.Lit(false)
        in 51..52 -> VoiceStep.Lit(true)
        53 -> VoiceStep.VoiceOn(false)
        in 54..55 -> VoiceStep.VoiceOn(true)
        in 56..57 -> VoiceStep.Reload
        in 58..60 -> VoiceStep.PageRecords(true)
        in 61..62 -> VoiceStep.PageRecords(false)
        in 63..64 -> VoiceStep.Connected(false)
        in 65..67 -> VoiceStep.Connected(true)
        68 -> VoiceStep.HomeAssistantRestarts
        in 69..75 -> VoiceStep.Answers(any(*Answering.entries.toTypedArray()))
        in 76..78 -> VoiceStep.Takes(any(*Taking.entries.toTypedArray(), Taking.SLOWLY))
        in 79..81 -> VoiceStep.Announces(asks = chance(40))
        in 82..83 -> VoiceStep.BroadcastArrives
        in 84..85 -> VoiceStep.TimerRings
        86 -> VoiceStep.LinksWork(chance(60))
        in 87..88 -> VoiceStep.Calls
        in 89..90 -> VoiceStep.OtherAnswers
        in 91..92 -> VoiceStep.CallArrives
        in 93..95 -> VoiceStep.AnswersCall
        96 -> VoiceStep.Declines
        in 97..98 -> VoiceStep.HangsUp
        else -> VoiceStep.OtherHangsUp
    }

    companion object {
        private const val MAX_STEPS = 12

        /** What every run is asked at its end: once everything was ended, do the wake word and a press still work? */
        val QUESTIONS = listOf(
            VoiceStep.AllEnds,
            VoiceStep.WakeWord, VoiceStep.Wait(7_000), VoiceStep.HoldsTalk(), VoiceStep.Wait(1_500), VoiceStep.LetsGo, VoiceStep.Wait(3_000),
        )
    }
}

/** The shortest and plainest case for which [stillFails] holds. */
internal fun shrink(case: VoiceCase, stillFails: (VoiceCase) -> Boolean): VoiceCase {
    val short = case.copy(steps = shortest(case.steps, VoiceStep::simpler) { stillFails(case.copy(steps = it)) })
    return short.copy(cardWaits = true).takeIf(stillFails) ?: short
}

/** Plainer steps that may show the same fault, plainest first. */
private fun VoiceStep.simpler(): List<VoiceStep> = when (this) {
    is VoiceStep.Wait -> listOf(100, 700, 3_000, 5_000).filter { it < ms }.map { VoiceStep.Wait(it) }
    is VoiceStep.HoldsTalk -> if (lateMs == 0) emptyList() else listOf(VoiceStep.HoldsTalk())
    is VoiceStep.Announces -> if (asks) listOf(VoiceStep.Announces(false)) else emptyList()
    else -> emptyList()
}
