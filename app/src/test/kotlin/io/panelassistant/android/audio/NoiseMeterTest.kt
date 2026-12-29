package io.panelassistant.android.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseMeterTest {
    private var t = 0L

    private fun tone(amplitude: Double): PcmFrame {
        val n = MicrophoneSource.SAMPLES_PER_FRAME
        val s = ShortArray(n) { (amplitude * sin(2 * PI * 440 * it / 16_000.0)).toInt().toShort() }
        return PcmFrame(s, timestampNs = t).also { t += 10_000_000 }
    }

    private fun feed(meter: NoiseMeter, amplitude: Double, seconds: Int) =
        repeat(seconds * 100) { meter.onFrame(tone(amplitude)) }

    @Test fun quietRoomReadsZeroAndALouderRoomReadsItsDifferenceFromTheFloor() {
        val levels = mutableListOf<Int>()
        val meter = NoiseMeter(smoothing = 1.0, onLevel = { levels += it })
        feed(meter, 100.0, 5)
        assertEquals(0, levels.single())
        feed(meter, 1000.0, 3) // ten times the amplitude is 20 dB
        assertEquals(20, meter.level)
    }

    @Test fun fansThatRunAllDayStillReadAsNoise() {
        // One 10 ms frame per window, so eight hours of one-second windows take a moment.
        val meter = NoiseMeter(windowMs = 10, onLevel = {})
        repeat(60) { meter.onFrame(tone(67.0)) } // about -57 dBFS: a real room at night, 2026-12-27
        repeat(8 * 3600) { meter.onFrame(tone(268.0)) } // its fans, 12 dB above that
        assertTrue("read ${meter.level} dB", meter.level!! in 8..12)
    }

    @Test fun aNoisierHomeBecomesTheNewQuietWithinDays() {
        val meter = NoiseMeter(windowMs = 10, onLevel = {})
        repeat(60) { meter.onFrame(tone(67.0)) }
        repeat(2 * 24 * 3600) { meter.onFrame(tone(268.0)) }
        assertTrue("read ${meter.level} dB", meter.level!! <= 3)
    }

    @Test fun aMeterOnAKeptBaselineCarriesOnFromTheRoomsFloor() {
        val baseline = NoiseBaseline()
        feed(NoiseMeter(smoothing = 1.0, baseline = baseline, onLevel = {}), 100.0, 3)
        val next = NoiseMeter(smoothing = 1.0, baseline = baseline, onLevel = {})
        feed(next, 1000.0, 1)
        assertEquals(20, next.level)
        // Without the baseline the first window is the floor: a loud room reads as quiet.
        val fresh = NoiseMeter(smoothing = 1.0, onLevel = {})
        feed(fresh, 1000.0, 1)
        assertEquals(0, fresh.level)
    }

    @Test fun aReleasedMetersLastWindowLeavesTheBaselineAlone() {
        val baseline = NoiseBaseline()
        val retired = NoiseMeter(smoothing = 1.0, baseline = baseline, onLevel = {})
        feed(retired, 100.0, 3)
        baseline.release(retired)
        feed(retired, 1.0, 2) // a capture callback still in flight after its lease was retired
        val next = NoiseMeter(smoothing = 1.0, baseline = baseline, onLevel = {})
        feed(next, 1000.0, 1)
        assertEquals(20, next.level)
    }

    // The panel's players on the frames' own clock, with the default 500 ms echo tail.
    private val players = PlaybackActivity(now = { t })

    @Test fun thePanelsOwnPlaybackNeverRaisesTheReading() {
        val levels = mutableListOf<Int>()
        val meter = NoiseMeter(smoothing = 1.0, playedSince = players::playedSince, onLevel = { levels += it })
        feed(meter, 100.0, 3)
        players.changed(true)
        feed(meter, 20_000.0, 5)
        // Playback stops mid-window: the window it played in is discarded.
        repeat(50) { meter.onFrame(tone(20_000.0)) }
        players.changed(false)
        repeat(50) { meter.onFrame(tone(20_000.0)) }
        // The echo tail just after playback is ignored too.
        repeat(40) { meter.onFrame(tone(20_000.0)) }
        repeat(60) { meter.onFrame(tone(100.0)) }
        feed(meter, 100.0, 3)
        assertEquals(listOf(0), levels)
    }

    @Test fun playbackStartingMidWindowDiscardsThatWindow() {
        val levels = mutableListOf<Int>()
        val meter = NoiseMeter(smoothing = 1.0, playedSince = players::playedSince, onLevel = { levels += it })
        feed(meter, 100.0, 2)
        repeat(50) { meter.onFrame(tone(20_000.0)) }
        players.changed(true)
        repeat(50) { meter.onFrame(tone(20_000.0)) }
        assertEquals(listOf(0), levels)
    }

    @Test fun aShortSoundWhollyInsideOneWindowDiscardsThatWindow() {
        // 500 ms of the panel's own sound inside one second, idle at both edges.
        val levels = mutableListOf<Int>()
        val meter = NoiseMeter(smoothing = 1.0, playedSince = players::playedSince, onLevel = { levels += it })
        feed(meter, 100.0, 2)
        repeat(20) { meter.onFrame(tone(100.0)) }
        players.changed(true)
        repeat(50) { meter.onFrame(tone(20_000.0)) }
        players.changed(false)
        repeat(30) { meter.onFrame(tone(100.0)) }
        assertEquals(listOf(0), levels)
        assertEquals(0, meter.level)
    }

    @Test fun windowsAfterTheEchoTailCountAgain() {
        val levels = mutableListOf<Int>()
        val meter = NoiseMeter(smoothing = 1.0, playedSince = players::playedSince, onLevel = { levels += it })
        feed(meter, 100.0, 2)
        players.changed(true)
        feed(meter, 100.0, 1)
        players.changed(false)
        feed(meter, 100.0, 1) // inside the tail
        feed(meter, 1000.0, 2) // a louder room, well after it
        assertEquals(listOf(0, 20), levels)
    }

    @Test fun smallChangesAreNotReported() {
        val levels = mutableListOf<Int>()
        val meter = NoiseMeter(smoothing = 1.0, onLevel = { levels += it })
        feed(meter, 1000.0, 2)
        feed(meter, 1200.0, 3) // about 1.6 dB
        assertEquals(listOf(0), levels)
    }

    @Test fun aMicrophoneThatGoesSilentDoesNotMoveTheRoomsQuietLevel() {
        val meter = NoiseMeter(onLevel = {})
        feed(meter, 100.0, 5)
        feed(meter, 0.0, 30) // muted, or held by another app
        feed(meter, 100.0, 10)
        assertEquals(0, meter.level)
        feed(meter, 1000.0, 30)
        assertEquals(20, meter.level)
    }

    @Test fun aMicrophoneThatIsSilentBetweenSoundsReadsQuietAgainAfterEach() {
        val meter = NoiseMeter(onLevel = {})
        feed(meter, 0.0, 5)
        assertEquals("nothing heard yet", 0, meter.level)
        feed(meter, 100.0, 5)
        feed(meter, 1000.0, 10)
        assertTrue("read ${meter.level} dB", meter.level!! >= 17)
        feed(meter, 0.0, 20)
        assertTrue("read ${meter.level} dB", meter.level!! <= 3)
    }
}
