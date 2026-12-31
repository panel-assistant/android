package io.panelassistant.android.assist

import io.panelassistant.android.audio.PcmFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How well a panel heard a wake word, as it is compared with the other panels in the room. */
class VoiceLevelTest {
    /** One second of the room, then half a second of speech, as a microphone with [gain] hears them. */
    private fun heard(room: Int, speech: Int, gain: Int = 1): Float {
        val meter = VoiceLevelMeter(150)
        repeat(150) { frame ->
            val level = (if (frame < 100) room else speech) * gain
            meter.onFrame(PcmFrame(ShortArray(160) { if (it % 2 == 0) level.toShort() else (-level).toShort() }, timestampNs = 0L))
        }
        return requireNotNull(meter.reading()).aboveFloorDb
    }

    @Test fun `a louder microphone hears a wake word no better`() {
        assertEquals(heard(room = 30, speech = 1_000), heard(room = 30, speech = 1_000, gain = 8), 0.1f)
    }

    @Test fun `the nearer panel hears it better`() {
        assertTrue(heard(room = 30, speech = 3_000) > heard(room = 30, speech = 1_000) + 6f)
    }

    @Test fun `a microphone that gates the room to silence gains nothing by it`() {
        assertEquals(heard(room = 10, speech = 1_000), heard(room = 0, speech = 1_000), 0.5f)
    }
}
