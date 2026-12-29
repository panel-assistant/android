package io.panelassistant.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomNoiseMonitorTest {
    private val mic = FakeMicrophoneSource()
    private var enabled = false
    private var admitted = true
    private var adaptive = false
    private val published = mutableListOf<Int?>()
    private val claims = mutableListOf<Boolean>()
    private var clock = 0L
    private val players = PlaybackActivity(now = { clock })

    private val monitor = RoomNoiseMonitor(
        enabled = { enabled },
        admitted = { admitted },
        source = { mic },
        foreground = { claims += it; true },
        publish = { published += it },
        playedSince = players::playedSince,
        adaptiveEnabled = { adaptive },
        quietPercent = { 40 },
    )

    private fun frame(amplitude: Short) {
        mic.pushFrame(
            ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { i -> if (i % 2 == 0) amplitude else (-amplitude).toShort() },
            timestampNs = clock,
        )
        clock += 10_000_000L
    }

    private fun second(amplitude: Short) = repeat(100) { frame(amplitude) }

    @Test fun offByDefaultOpensNothing() {
        monitor.refresh()
        assertTrue(mic.leases.isEmpty())
    }

    @Test fun turningItOnTakesANoiseLeaseAndPublishesOnlyALevel() {
        enabled = true
        monitor.refresh()
        assertEquals(MicPurpose.NOISE, mic.activeLeases.single().purpose)
        assertEquals(listOf(true), claims)
        second(100)
        second(100)
        assertEquals(0, published.last())
    }

    @Test fun turningItOffOrMutingReleasesTheMicrophoneAndClearsTheReading() {
        enabled = true
        monitor.refresh()
        second(100)
        admitted = false
        monitor.refresh()
        assertTrue(mic.activeLeases.isEmpty())
        assertEquals(listOf(true, false), claims)
        assertNull(published.last())
        assertNull(monitor.level)
    }

    @Test fun aRecordingPageGetsTheMicrophoneUntilItIsDone() {
        enabled = true
        monitor.refresh()
        monitor.yieldToPage()
        assertTrue(mic.activeLeases.isEmpty())
        monitor.refresh()
        assertTrue(mic.activeLeases.isEmpty())
        monitor.resumeAfterPage()
        assertEquals(1, mic.activeLeases.size)
    }

    @Test fun speechPlaysAtThePanelVolumeUnlessAdaptiveVolumeIsOn() {
        enabled = true
        monitor.refresh()
        second(100)
        assertEquals(1f, monitor.speechGain(), 0f)
        adaptive = true
        assertEquals(0.4f, monitor.speechGain(), 1e-4f)
    }

    @Test fun aLateFrameFromARetiredLeaseNeverRepublishes() {
        enabled = true
        monitor.refresh()
        val retired = mic.activeLeases.single()
        second(100)
        admitted = false
        monitor.refresh()
        // A frame already in flight to the old consumer arrives after the stop.
        repeat(200) {
            retired.consumer.onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 5000 }, timestampNs = it * 10_000_000L))
        }
        assertNull(published.last())
        assertNull(monitor.level)
    }

    @Test fun yieldingToAPageClearsTheReading() {
        enabled = true
        monitor.refresh()
        second(100)
        assertEquals(0, monitor.level)
        monitor.yieldToPage()
        assertNull(published.last())
        assertNull(monitor.level)
    }

    @Test fun releaseForARouteRebuildClearsTheReadingAndRefreshTakesTheLeaseAgain() {
        enabled = true
        monitor.refresh()
        second(100)
        monitor.release()
        assertNull(monitor.level)
        assertTrue(mic.activeLeases.isEmpty())
        monitor.refresh()
        assertEquals(MicPurpose.NOISE, mic.activeLeases.single().purpose)
    }

    @Test fun notAdmittedTakesNoLeaseAndNoForegroundClaim() {
        enabled = true
        admitted = false
        monitor.refresh()
        assertTrue(mic.leases.isEmpty())
        assertTrue(claims.isEmpty())
    }

    @Test fun aHalfSecondOfThePanelsOwnSoundInsideOneWindowNeverRaisesTheReading() {
        enabled = true
        monitor.refresh()
        second(100)
        second(100)
        repeat(20) { frame(100) }
        players.set("announcement", true)
        repeat(50) { frame(20_000) }
        players.set("announcement", false)
        repeat(30) { frame(100) }
        second(100)
        assertEquals(listOf<Int?>(0), published.filterNotNull())
    }

    @Test fun anIdleRoomReadsAgainOnceThePanelStopsPlaying() {
        enabled = true
        monitor.refresh()
        players.set("announcement", true)
        second(100)
        second(100)
        assertTrue(published.filterNotNull().isEmpty())
        players.set("announcement", false)
        second(100)
        second(100)
        assertEquals(0, monitor.level)
    }

    @Test fun aVolumeChangeBeforeTheFirstReadingHoldsNothing() {
        adaptive = true
        enabled = true
        monitor.onManualVolumeChange()
        monitor.refresh()
        second(100)
        second(100)
        assertEquals(0.4f, monitor.speechGain(), 1e-4f)
    }

    @Test fun aVolumeChangeWithAReadingHoldsFullVolumeUntilTheRoomChanges() {
        adaptive = true
        enabled = true
        monitor.refresh()
        second(100)
        monitor.onManualVolumeChange()
        assertEquals(1f, monitor.speechGain(), 0f)
        repeat(3) { second(500) } // about 14 dB louder
        // The room moved well past the hold, but is not loud: the gain follows the reading again.
        val level = monitor.level!!
        assertTrue("read $level dB", level in 6..19)
        assertEquals(0.4f + 0.6f * level / 20f, monitor.speechGain(), 1e-4f)
    }

    @Test fun aHoldEndsOnTheReadingItselfNotOnTheNextReply() {
        adaptive = true
        enabled = true
        monitor.refresh()
        second(100)
        second(100)
        monitor.onManualVolumeChange()
        repeat(8) { second(10_000) } // loud, with no reply asked for
        repeat(30) { second(100) } // quiet again
        assertTrue(monitor.level!! < 6)
        assertEquals(0.4f + 0.6f * monitor.level!! / 20f, monitor.speechGain(), 1e-4f)
    }

    @Test fun overlappingPageGrantsKeepTheMicrophoneUntilTheLastEnds() {
        enabled = true
        monitor.refresh()
        monitor.yieldToPage()
        monitor.yieldToPage()
        monitor.resumeAfterPage()
        assertTrue("the second page still records", mic.activeLeases.isEmpty())
        monitor.refresh()
        assertTrue(mic.activeLeases.isEmpty())
        monitor.resumeAfterPage()
        assertEquals(MicPurpose.NOISE, mic.activeLeases.single().purpose)
        monitor.resumeAfterPage() // unpaired
        assertEquals(1, mic.activeLeases.size)
    }

    private fun loudRoomWithAHold(): Int {
        adaptive = true
        enabled = true
        monitor.refresh()
        repeat(3) { second(100) } // the quiet floor
        repeat(20) { second(2_000) } // the room gets loud and stays loud
        val loud = monitor.level!!
        assertTrue(loud >= 20)
        monitor.onManualVolumeChange()
        assertEquals(1f, monitor.speechGain(), 0f)
        return loud
    }

    @Test fun aPagePauseInALoudRoomKeepsTheReadingAndTheManualHold() {
        val loud = loudRoomWithAHold()
        monitor.yieldToPage()
        monitor.resumeAfterPage()
        second(2_000)
        // The room did not change: the floor survived, so the first reading is the room's, not 0 dB.
        assertEquals(loud.toDouble(), monitor.level!!.toDouble(), 3.0)
        assertEquals(1f, monitor.speechGain(), 0f)
    }

    @Test fun aRestartOfTheMicrophoneInALoudRoomKeepsTheReadingAndTheManualHold() {
        val loud = loudRoomWithAHold()
        monitor.release()
        monitor.refresh()
        second(2_000)
        assertEquals(loud.toDouble(), monitor.level!!.toDouble(), 3.0)
        assertEquals(1f, monitor.speechGain(), 0f)
    }

    @Test fun aHoldKeptOverAPauseStillEndsWhenTheRoomQuietens() {
        loudRoomWithAHold()
        monitor.yieldToPage()
        monitor.resumeAfterPage()
        repeat(30) { second(100) }
        assertTrue(monitor.level!! < 6)
        assertEquals(0.4f + 0.6f * monitor.level!! / 20f, monitor.speechGain(), 1e-4f)
    }

    @Test fun aWindowFromTheRetiredLeaseNeverMovesTheFloorOrEndsTheHold() {
        val loud = loudRoomWithAHold()
        val retired = mic.leases.last().consumer
        monitor.yieldToPage()
        // The old capture callback was still closing a window when the page took the microphone.
        repeat(100) { retired.onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME), MicrophoneSource.SAMPLE_RATE_HZ, clock)) }
        assertNull(monitor.level)
        monitor.resumeAfterPage()
        second(2_000)
        assertEquals(loud.toDouble(), monitor.level!!.toDouble(), 3.0)
        assertEquals(1f, monitor.speechGain(), 0f)
    }
}
