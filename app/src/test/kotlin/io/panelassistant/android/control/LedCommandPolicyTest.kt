package io.panelassistant.android.control

import io.panelassistant.android.hardware.LedEffects
import io.panelassistant.android.panelassistant.CommandValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedCommandPolicyTest {
    @Test fun commandClampsEveryPublicChannel() {
        val desired = LedCommandPolicy.command(
            CommandValue.Light(on = true, brightness = 999, rgb = Triple(-10, 128, 300), effect = "pulse"),
            LedCommandPolicy.Desired(on = false),
        )

        assertEquals(255, desired.brightness)
        assertEquals(0, desired.red)
        assertEquals(128, desired.green)
        assertEquals(255, desired.blue)
        assertEquals(LedEffects.Effect.PULSE, desired.effect)
    }

    @Test fun omittedColorAndBrightnessReuseThePreviousSolidValues() {
        val previous = LedCommandPolicy.Desired(true, 70, 10, 20, 30)

        val desired = LedCommandPolicy.command(CommandValue.Light(on = true, effect = "blink"), previous)

        assertEquals(previous.copy(effect = LedEffects.Effect.BLINK), desired)
    }

    @Test fun offClearsPersistedColorAndEffect() {
        val desired = LedCommandPolicy.command(
            CommandValue.Light(on = false),
            LedCommandPolicy.Desired(true, 70, 10, 20, 30, LedEffects.Effect.STROBE),
        )

        assertFalse(desired.on)
        assertEquals("0,0,0,0,0", desired.storedColor())
        assertEquals("", desired.storedEffect())
    }

    @Test fun storedStateIsClampedAndMalformedStateFailsOff() {
        assertEquals(
            LedCommandPolicy.Desired(true, 255, 0, 20, 255, LedEffects.Effect.BLINK),
            LedCommandPolicy.stored("1,999,-2,20,300", "blink"),
        )
        assertFalse(LedCommandPolicy.stored("1,2,3", "pulse").on)
    }

    @Test fun stateIsUnknownUntilActuationAndEffectOwnershipAreConfirmed() {
        val effect = LedCommandPolicy.Desired(true, 70, 10, 20, 30, LedEffects.Effect.STROBE)

        assertNull(LedCommandPolicy.statePayload(effect, false, LedEffectController.Status.RUNNING))
        assertNull(LedCommandPolicy.statePayload(effect, true, LedEffectController.Status.FAILED))
        assertTrue(
            JSONObject(LedCommandPolicy.statePayload(effect, true, LedEffectController.Status.RUNNING)!!)
                .getString("effect") == "strobe",
        )
    }

    @Test fun confirmedOffAndSolidProduceBoundedState() {
        assertEquals(
            "OFF",
            JSONObject(
                LedCommandPolicy.statePayload(
                    LedCommandPolicy.Desired(on = false),
                    true,
                    LedEffectController.Status.IDLE,
                )!!,
            ).getString("state"),
        )
        val solid = LedCommandPolicy.Desired(true, 255, 1, 2, 3)
        val json = JSONObject(LedCommandPolicy.statePayload(solid, true, LedEffectController.Status.IDLE)!!)
        assertEquals(255, json.getInt("brightness"))
        assertEquals(3, json.getJSONObject("color").getInt("b"))
    }

    @Test fun onOffAndMonochromeCapabilitiesShapeCommandsAndStatePayloads() {
        val onOffRgb = LedCommandPolicy.command(
            CommandValue.Light(on = true, brightness = 40, rgb = Triple(255, 0, 128)),
            LedCommandPolicy.Desired(on = false),
            colorCapable = true,
            brightnessCapable = false,
        )
        assertEquals(255, onOffRgb.brightness)
        assertEquals(LedEffects.Frame.Rgb(255, 0, 128), LedCommandPolicy.restingFrame(onOffRgb, brightnessCapable = false))
        val onOffRgbJson = JSONObject(
            LedCommandPolicy.statePayload(onOffRgb, true, LedEffectController.Status.IDLE, colorCapable = true, brightnessCapable = false)!!,
        )
        assertEquals("rgb", onOffRgbJson.getString("color_mode"))
        assertFalse(onOffRgbJson.has("brightness"))
        assertEquals(128, onOffRgbJson.getJSONObject("color").getInt("b"))

        val monoBrightness = LedCommandPolicy.command(
            CommandValue.Light(on = true, brightness = 90, rgb = Triple(10, 20, 30)),
            LedCommandPolicy.Desired(on = false),
            colorCapable = false,
            brightnessCapable = true,
        )
        assertEquals(Triple(255, 255, 255), Triple(monoBrightness.red, monoBrightness.green, monoBrightness.blue))
        val monoJson = JSONObject(
            LedCommandPolicy.statePayload(monoBrightness, true, LedEffectController.Status.IDLE, colorCapable = false, brightnessCapable = true)!!,
        )
        assertEquals("brightness", monoJson.getString("color_mode"))
        assertEquals(90, monoJson.getInt("brightness"))
        assertFalse(monoJson.has("color"))

        val monoOnOffJson = JSONObject(
            LedCommandPolicy.statePayload(monoBrightness, true, LedEffectController.Status.IDLE, colorCapable = false, brightnessCapable = false)!!,
        )
        assertEquals("ON", monoOnOffJson.getString("state"))
        assertFalse(monoOnOffJson.has("brightness"))
        assertFalse(monoOnOffJson.has("color"))

        // Stored RGB state replayed after switching to monochrome normalizes channels to full white so
        // brightness is not attenuated by the stale RGB triplet.
        val replayedMono = LedCommandPolicy.stored("1,128,32,0,0", "", colorCapable = false, brightnessCapable = true)
        assertEquals(LedCommandPolicy.Desired(true, 128, 255, 255, 255), replayedMono)
        assertEquals(LedEffects.Frame.Rgb(128, 128, 128), LedCommandPolicy.restingFrame(replayedMono, brightnessCapable = true))

        // Stored dim state replayed on an on/off RGB LED normalizes brightness to 255.
        val replayedOnOff = LedCommandPolicy.stored("1,40,255,0,0", "", colorCapable = true, brightnessCapable = false)
        assertEquals(LedCommandPolicy.Desired(true, 255, 255, 0, 0), replayedOnOff)
        assertEquals(LedEffects.Frame.Rgb(255, 0, 0), LedCommandPolicy.restingFrame(replayedOnOff, brightnessCapable = false))
    }
}
