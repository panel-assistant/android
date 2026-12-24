package io.panelassistant.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shortest sequence for each [SleepDefect], as the random sequences found it. A test here fails once the app no
 * longer shows the fault; remove it then, together with its [SleepDefect].
 */
class AutoSleepSequenceDefectTest {
    /** The owner turns the screen off, taps it on again and walks away. */
    @Test fun `a tap after the owner's off, and the screen stays on`() = shows(
        SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF, "goes off when the delay has passed",
        SleepStep.OwnerOff, SleepStep.Touch, SleepStep.Wait(3_600),
    )

    /**
     * News that would hold a lit screen on, heard during the owner's off, is enough, whatever Auto-sleep watches; it
     * takes no touch. Here the room reports nobody, and later the owner turns the screen on.
     */
    @Test fun `the room empties during the owner's off, and the screen stays on`() = shows(
        SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF, "goes off when the delay has passed",
        SleepStep.HomeAssistantSees(Presence.SOMEONE), SleepStep.OwnerOff, SleepStep.HomeAssistantSees(Presence.NOBODY),
        SleepStep.OwnerOn, SleepStep.Wait(3_600), watching = Watching.HOME_ASSISTANT,
    )

    /** Where touch alone counts, a room light going off does the same. */
    @Test fun `a room light goes off during the owner's off, and the screen stays on`() = shows(
        SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF, "goes off when the delay has passed",
        SleepStep.RoomLight(0, Lamp.ON), SleepStep.OwnerOff, SleepStep.RoomLight(0, Lamp.OFF), SleepStep.Wait(600),
        SleepStep.OwnerOn, SleepStep.Wait(3_600),
    )

    @Test fun `a restart lights the screen while the presence device gives no reading`() = shows(
        SleepDefect.RESTART_LIGHTS_WITHOUT_A_READING, "stays off until there is a reason to come on",
        SleepStep.OwnerOff, SleepStep.HomeAssistantSees(Presence.UNKNOWN), SleepStep.AppKilled, watching = Watching.HOME_ASSISTANT,
    )

    @Test fun `a restart lights the screen because a room light is on`() = shows(
        SleepDefect.COUNTDOWN_BEHIND_A_DARK_SCREEN, "stays off until there is a reason to come on",
        SleepStep.RoomLight(0, Lamp.ON), SleepStep.OwnerOff, SleepStep.AppKilled,
    )

    @Test fun `a returning feed turns the screen off under a room light that came on meanwhile`() = shows(
        SleepDefect.RETURNING_FEED_IGNORES_A_LIGHT, "stays on while it should",
        SleepStep.FeedLost, SleepStep.RoomLight(0, Lamp.ON), SleepStep.Wait(605), SleepStep.FeedBack,
        watching = Watching.HOME_ASSISTANT,
    )

    @Test fun `a second off that is refused leaves a screen no touch wakes`() = OffFault.entries.forEach {
        shows(
            SleepDefect.REFUSED_OFF_STRANDS_A_DARK_SCREEN, "a touch wakes",
            SleepStep.OwnerOff, SleepStep.OffWorks(false), SleepStep.OwnerOff, SleepStep.OffWorks(true), SleepStep.Touch, offFailsFor = it,
        )
    }

    @Test fun `a second off that is refused leaves a screen no on wakes`() = shows(
        SleepDefect.REFUSED_OFF_STRANDS_A_DARK_SCREEN, "the owner's on wakes",
        SleepStep.OwnerOff, SleepStep.OffWorks(false), SleepStep.OwnerOff, SleepStep.OffWorks(true), SleepStep.OwnerOn,
    )

    private fun shows(
        defect: SleepDefect, rule: String, vararg steps: SleepStep,
        watching: Watching = Watching.TOUCH_ONLY, offFailsFor: OffFault = OffFault.TOUCH_WINDOW,
    ) {
        val case = SleepCase(SleepSettings(watching = watching), steps.toList(), offFailsFor = offFailsFor)
        val failure = AutoSleepSequenceRun(case, SleepDefect.entries.toSet() - defect).run()
        assertEquals("the app may no longer show this fault", steps.lastIndex to rule, failure?.let { it.stepIndex to it.broken.rule })
        assertNull("the random sequences pass this fault over", AutoSleepSequenceRun(case).run())
    }
}
