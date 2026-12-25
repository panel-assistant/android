package io.panelassistant.android.control

import io.panelassistant.android.control.BrightnessStep.Light
import io.panelassistant.android.control.BrightnessStep.Wait
import io.panelassistant.android.control.BrightnessStep.WritesAccepted
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The shortest sequence for each [KnownBrightnessFault]. A test here fails once its fault is gone: then remove the test
 * together with the fault, so that [AutoBrightnessSequenceTest] holds the app to the rule from then on.
 */
class AutoBrightnessSequenceKnownFaultsTest {
    private val zone = TimeZone.getDefault()
    @Before fun fixedZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    @After fun ownZone() = TimeZone.setDefault(zone)

    @Test fun aRefusedLevelIsNotTriedAgain() = stillBreaks(
        KnownBrightnessFault.REFUSED_LEVEL_FORGOTTEN, "a refused level is tried again",
        Wait(700), WritesAccepted(false), Light(0), Wait(700), WritesAccepted(true), Wait(180),
    )

    private fun stillBreaks(fault: KnownBrightnessFault, rule: String, vararg steps: BrightnessStep, offIsLevelZero: Boolean = false) {
        val case = BrightnessCase(BrightnessTraits(offIsLevelZero = offIsLevelZero), steps.toList())
        val seen = mutableListOf<String>()
        val failure = AutoBrightnessSequenceRun(case, KnownBrightnessFault.entries.toSet() - fault, trace = { seen += it }).run()
        assertEquals(
            "$fault did not show. If it was fixed, remove it and this test.\n${seen.joinToString("\n")}\n", rule, failure?.broken?.rule,
        )
    }
}
