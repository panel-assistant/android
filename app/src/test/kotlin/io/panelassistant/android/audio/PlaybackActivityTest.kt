package io.panelassistant.android.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackActivityTest {
    private var clock = 10_000_000_000L
    private var chime = LongRange.EMPTY
    private val players = PlaybackActivity(now = { clock }, recent = { chime })

    @Test fun anySourceStillPlayingKeepsTheWindowOut() {
        val since = clock
        players.set("media", true)
        players.set("announcement", true)
        players.set("announcement", false)
        clock += 5_000_000_000L
        assertTrue(players.playedSince(clock))
        players.set("media", false)
        assertTrue("echo tail", players.playedSince(clock))
        clock += 600_000_000L
        assertFalse(players.playedSince(clock))
        assertTrue(players.playedSince(since))
    }

    @Test fun aStopForASourceThatNeverStartedIsNotASound() {
        players.set("media", false)
        assertFalse(players.playedSince(0))
    }

    @Test fun theWakeChimeCountsFromItsOwnTiming() {
        val since = clock
        chime = (clock + 100_000_000L)..(clock + 400_000_000L)
        clock += 1_000_000_000L
        assertTrue(players.playedSince(since))
        assertFalse(players.playedSince(clock))
    }

    @Test fun musicIsRoomSoundToTheNoiseReadingButDoesNotGateTheWakeWord() {
        val panel = PlaybackActivity(now = { clock }, listenedOver = setOf("media"))
        panel.set("media", true)
        assertFalse(panel.gatesWake)
        assertTrue("the noise reading still leaves the music out", panel.playedSince(clock))
        panel.set("announcement", true)
        assertTrue(panel.gatesWake)
        panel.set("announcement", false)
        assertFalse(panel.gatesWake)
    }
}
