package io.panelassistant.android.audio

import io.panelassistant.android.config.SettingsRegistry
import kotlin.math.log10
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveVolumeTest {
    @Test fun quietRoomPlaysAtTheQuietShareAndALoudRoomAtThePanelVolume() {
        val a = AdaptiveVolume()
        assertEquals(0.4f, a.gain(0, 40), 1e-4f)
        assertEquals(0.7f, a.gain(10, 40), 1e-4f)
        assertEquals(1f, a.gain(20, 40), 1e-4f)
        assertEquals(1f, a.gain(55, 40), 1e-4f)
    }

    @Test fun byDefaultAQuietRoomIsOnlyALittleSofterAndRunningFansBarelyAtAll() {
        val quietPercent = requireNotNull(SettingsRegistry.spec("adaptive_volume_quiet_percent")).default.toInt()
        fun decibels(level: Int) = 20 * log10(AdaptiveVolume().gain(level, quietPercent))
        // Levels recorded in a real room on 2026-12-27: its quiet, and its fans about 12 dB above that.
        assertEquals(-3.1f, decibels(0), 0.1f)
        assertEquals(-1.1f, decibels(12), 0.1f)
    }

    @Test fun aManualChangeHoldsThePanelVolumeUntilTheNoiseMovesNoticeably() {
        val a = AdaptiveVolume()
        a.onManualChange(10)
        assertEquals(1f, a.gain(13, 40), 0f)
        assertEquals(1f, a.gain(5, 40), 0f)
        assertEquals(0.88f, a.gain(16, 40), 1e-4f)
        // Released: later small moves adapt again.
        assertEquals(0.85f, a.gain(15, 40), 1e-4f)
    }

    @Test fun noReadingPlaysAtThePanelVolume() {
        assertEquals(1f, AdaptiveVolume().gain(null, 40), 0f)
    }

    @Test fun anOutOfRangeQuietShareIsClamped() {
        assertEquals(1f, AdaptiveVolume().gain(0, 150), 0f)
        assertEquals(0f, AdaptiveVolume().gain(0, -5), 0f)
    }

    @Test fun aLoudSpellBetweenRepliesEndsTheHoldEvenIfTheRoomIsQuietAgainByTheNextReply() {
        val v = AdaptiveVolume()
        v.onManualChange(0)
        v.onLevel(20) // never asked for a gain while loud
        v.onLevel(0)
        assertEquals(0.4f, v.gain(0, 40), 1e-4f)
    }

    @Test fun noReadingLeavesAHoldInPlace() {
        val v = AdaptiveVolume()
        v.onManualChange(3)
        v.onLevel(null)
        assertEquals(1f, v.gain(3, 40), 0f)
    }
}
