package io.panelassistant.android.control

import io.panelassistant.android.control.BrightnessStep.ChooseSensor
import io.panelassistant.android.control.BrightnessStep.HomeAssistantSensor
import io.panelassistant.android.control.BrightnessStep.HomeAssistantSets
import io.panelassistant.android.control.BrightnessStep.Light
import io.panelassistant.android.control.BrightnessStep.OtherApp
import io.panelassistant.android.control.BrightnessStep.OtherAppFades
import io.panelassistant.android.control.BrightnessStep.Restart
import io.panelassistant.android.control.BrightnessStep.ScreenOff
import io.panelassistant.android.control.BrightnessStep.Slider
import io.panelassistant.android.control.BrightnessStep.Wait
import io.panelassistant.android.control.BrightnessStep.WritesAccepted
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    /** Another app moves the level little by little. */
    @Test fun aFadeByAnotherAppIsNotTakenAsChosenByHand() = stillBreaks(
        KnownBrightnessFault.SMALL_STEPS_NOT_COUNTED, "a level set from outside counts as chosen by hand",
        OtherAppFades(110),
    )

    /** The app remembers where the finger came down, and twenty minutes later the screen goes back there. */
    @Test fun aSlowDragIsRememberedWhereItBegan() = stillBreaks(
        KnownBrightnessFault.SMALL_STEPS_NOT_COUNTED, "in a calm room the level only drifts",
        Slider(30, landsOn = 240), Wait(700), Wait(700),
    )

    /** A drag from 77 to 40 in a third of a second is not noticed at all: as the room gets darker, the screen gets brighter. */
    @Test fun anOrdinaryDragIsNotTakenAsChosenByHand() {
        val steps = arrayOf(Slider(40, landsOn = 77), Wait(60), Light(60), Wait(120))
        stillBreaks(KnownBrightnessFault.SMALL_STEPS_NOT_COUNTED, "a level set from outside counts as chosen by hand", *steps)
        var last = 0
        AutoBrightnessSequenceRun(BrightnessCase(BrightnessTraits(), steps.toList()), watch = { last = it.level }).run()
        assertTrue("the level is $last", last > 40 + 10)
    }

    @Test fun aRefusedLevelIsNotTriedAgain() = stillBreaks(
        KnownBrightnessFault.REFUSED_LEVEL_FORGOTTEN, "a refused level is tried again",
        Wait(700), WritesAccepted(false), Light(0), Wait(700), WritesAccepted(true), Wait(180),
    )

    @Test fun anotherAppLightsAnOffScreenUntilTheNextPass() = stillBreaks(
        KnownBrightnessFault.OFF_SCREEN_STAYS_LIT, "an off screen stays off",
        ScreenOff, OtherApp(150), Wait(20), offIsLevelZero = true,
    )

    @Test fun aLevelTooLowToSeeOutlivesTheFourHours() = stillBreaks(
        KnownBrightnessFault.TOO_LOW_LEVEL_MISREAD, "automatic control brings the level within the limits",
        Light(0), OtherApp(5), Wait(15_000),
    )

    @Test fun theFirstLevelOnADarkScreenIsNotTakenAsChosenByHand() = stillBreaks(
        KnownBrightnessFault.FIRST_LEVEL_FROM_DARK_NOT_COUNTED, "a level set from outside counts as chosen by hand",
        ChooseSensor(homeAssistant = true), Restart, ScreenOff, HomeAssistantSets(255), offIsLevelZero = true,
    )

    /** The level asked for is even undone, by a choice made before the restart. */
    @Test fun theFirstLevelOnADarkScreenGivesWayToAnOlderChoice() = stillBreaks(
        KnownBrightnessFault.FIRST_LEVEL_FROM_DARK_NOT_COUNTED, "a level chosen by hand still weighs most for a while",
        ChooseSensor(homeAssistant = true), Slider(200), Wait(20), Restart, ScreenOff, HomeAssistantSets(70), Wait(5),
        HomeAssistantSensor(live = true), Wait(5), offIsLevelZero = true,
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
