package io.panelassistant.android.control

import io.panelassistant.android.panelassistant.CommandValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Home Assistant screen command: a missing brightness stays absent, and an ON is sequenced so a
 * lit panel is never re-woken while an explicit brightness is still applied.
 */
class ScreenCommandPolicyTest {

    // --- parse: absent is absent ---
    @Test fun bareOnCarriesNoBrightness() {
        val command = ScreenCommandPolicy.parse(CommandValue.Light(on = true))
        assertTrue(command.on)
        assertNull("a missing brightness must not become zero or a default", command.brightness)
    }

    @Test fun explicitBrightnessIsFlooredAndCapped() {
        assertEquals(BrightnessController.MIN_VISIBLE, ScreenCommandPolicy.parse(CommandValue.Light(true, 0)).brightness)
        assertEquals(255, ScreenCommandPolicy.parse(CommandValue.Light(true, 900)).brightness)
        assertEquals(128, ScreenCommandPolicy.parse(CommandValue.Light(true, 128)).brightness)
    }

    @Test fun offIsOffWhateverElseIsSent() {
        assertFalse(ScreenCommandPolicy.parse(CommandValue.Light(false, 200)).on)
    }

    // --- executeOn sequencing ---
    private class Run(outcome: WakeOutcome, commanded: Int = 180) {
        val log = mutableListOf<String>()
        val delivered: (ScreenCommandPolicy.Command) -> Boolean = { command ->
            ScreenCommandPolicy.executeOn(
                command,
                ensureOn = { log += "ensureOn"; outcome },
                setBrightness = { log += "set:$it"; true },
                commandedLevel = { log += "commanded"; commanded },
                noteLevel = { log += "note:$it" },
                publish = { log += "publish:$it" },
            )
        }
    }

    @Test fun alreadyOnBareOnPublishesTheCommandedLevelAndWritesNothing() {
        val run = Run(WakeOutcome.ALREADY_ON, commanded = 180)
        assertTrue(run.delivered(ScreenCommandPolicy.Command(on = true, brightness = null)))
        assertEquals(listOf("ensureOn", "commanded", "note:180", "publish:180"), run.log)
    }

    @Test fun alreadyOnExplicitBrightnessIsStillApplied() {
        val run = Run(WakeOutcome.ALREADY_ON)
        assertTrue(run.delivered(ScreenCommandPolicy.Command(on = true, brightness = 42)))
        assertEquals(listOf("ensureOn", "set:42", "note:42", "publish:42"), run.log)
    }

    @Test fun trueOffToOnBareRestoresThenPublishesTheCommandedLevel() {
        val run = Run(WakeOutcome.WOKEN, commanded = 90)
        assertTrue(run.delivered(ScreenCommandPolicy.Command(on = true, brightness = null)))
        assertEquals(listOf("ensureOn", "commanded", "note:90", "publish:90"), run.log)
    }

    @Test fun bareOnNeverPublishesZeroEvenWhenNothingWasCommanded() {
        val run = Run(WakeOutcome.WOKEN, commanded = 0)
        assertTrue(run.delivered(ScreenCommandPolicy.Command(on = true, brightness = null)))
        // The zero reading reaches noteLevel, which ignores it: an off that raced in is not the owner's level.
        assertEquals(listOf("ensureOn", "commanded", "note:0", "publish:1"), run.log)
    }

    @Test fun controllerFailureAppliesAndPublishesNothing() {
        val run = Run(WakeOutcome.ACTUATION_FAILED)
        assertFalse(run.delivered(ScreenCommandPolicy.Command(on = true, brightness = 42)))
        assertEquals(listOf("ensureOn"), run.log)
    }
}
