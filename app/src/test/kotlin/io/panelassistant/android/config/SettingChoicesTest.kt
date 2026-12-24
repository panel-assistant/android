package io.panelassistant.android.config

import io.panelassistant.android.PresenceMode
import io.panelassistant.android.audio.CaptureDownmix
import io.panelassistant.android.audio.CaptureRoute
import io.panelassistant.android.camera.CameraResolution
import io.panelassistant.android.device.profile.MICROPHONE_CAPTURE_SOURCES
import io.panelassistant.android.util.AddressFamilyPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/** The code that acts on a choice understands exactly the choices the setting offers. */
class SettingChoicesTest {
    @Test fun everyOfferedChoiceIsOneTheRunningCodeKnows() {
        val understood = mapOf(
            PresenceMode.KEY to PresenceMode.entries.map { it.wire },
            SettingsRegistry.ADDRESS_FAMILY_KEY to AddressFamilyPolicy.entries.map { it.configValue },
            "camera_resolution" to CameraResolution.entries.map { it.wire },
            "voice_audio_source" to MICROPHONE_CAPTURE_SOURCES
                .map { CaptureRoute.sourceName(CaptureRoute.audioSourceFor(it)) },
            "voice_capture_rate" to listOf(CaptureRoute.AUTO) + CaptureRoute.SUPPORTED_RATES_HZ.map(Int::toString),
            "voice_capture_channels" to listOf(CaptureRoute.AUTO) + CaptureRoute.SUPPORTED_CHANNELS.map(Int::toString),
            "voice_capture_downmix" to listOf(CaptureRoute.AUTO) + CaptureDownmix.entries.map { it.wireValue },
        )
        assertEquals(understood, understood.mapValues { (key, _) -> SettingsRegistry.spec(key)?.options })
    }
}
