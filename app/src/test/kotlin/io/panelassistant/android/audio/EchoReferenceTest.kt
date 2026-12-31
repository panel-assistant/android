package io.panelassistant.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the echo canceller is told the speaker plays. Times are `System.nanoTime` values; with no offset,
 * a frame asked for at time T is the 10 ms the speaker presented from T on.
 */
class EchoReferenceTest {

    private val samplesPerFrame = MicrophoneSource.SAMPLES_PER_FRAME

    @Test
    fun theFrameIsWhatTheSpeakerPresentedAtThatTime() {
        val echo = EchoReference(aheadNs = 0L)
        val track = echo.open(sampleRate = 16_000, channels = 1)
        track.write(ramp(1_000), 0, 1_000)
        track.clock(sourceFrame = 0L, atNs = 1_000_000_000L)

        // 20 ms after frame 0 was at the speaker, it is presenting frame 320.
        val frame = echo.frameAt(1_020_000_000L)

        assertArrayEquals(ShortArray(samplesPerFrame) { (320 + it).toShort() }, frame)
    }

    @Test
    fun theReferenceRunsAheadOfTheMicrophoneRead() {
        val echo = EchoReference(aheadNs = 30_000_000L)
        val track = echo.open(16_000, 1)
        track.write(ramp(2_000), 0, 2_000)
        track.clock(0L, 0L)

        // A microphone frame read at 50 ms gets what the speaker presents at 80 ms.
        assertArrayEquals(ShortArray(samplesPerFrame) { (1_280 + it).toShort() }, echo.frameAt(50_000_000L))
    }

    @Test
    fun burstyReadTimesStillHandBackContiguousSpeakerAudio() {
        val echo = EchoReference(aheadNs = 0L)
        val track = echo.open(16_000, 1)
        track.write(ramp(16_000), 0, 16_000)
        track.clock(0L, 0L)

        // Capture delivers frames in bursts: three read within a millisecond, then a 30 ms wait.
        val readTimesMs = listOf(100.0, 100.3, 100.6, 130.0, 130.3, 130.6, 160.0, 160.4, 160.7)
        val heard = readTimesMs.flatMap { ms -> echo.frameAt((ms * 1_000_000).toLong())!!.toList() }

        assertEquals("every 10 ms frame follows the previous one exactly", ShortArray(heard.size) { (1_600 + it).toShort() }.toList(), heard)
    }

    @Test
    fun aRealClockJumpRePlacesTheReference() {
        val echo = EchoReference(aheadNs = 0L)
        val track = echo.open(16_000, 1)
        track.write(ramp(16_000), 0, 16_000)
        track.clock(0L, 0L)
        echo.frameAt(100_000_000L)

        // The speaker clock now says playback is 300 ms further on (an underrun skipped audio, say).
        track.clock(8_000L, 200_000_000L)

        assertArrayEquals(ShortArray(samplesPerFrame) { (8_000 + 1_600 + it).toShort() }, echo.frameAt(300_000_000L))
    }

    @Test
    fun stereoAt48kHzIsDownmixedAndResampledTo16kHzMono() {
        val echo = EchoReference(aheadNs = 0L)
        val track = echo.open(48_000, 2)
        // Left 300, right 100 everywhere: mono 200, whatever the resampling.
        val frames = 4_800
        val pcm = ShortArray(frames * 2) { if (it % 2 == 0) 300 else 100 }
        track.write(pcm, 0, frames)
        track.clock(0L, 0L)

        val frame = echo.frameAt(10_000_000L)!!

        assertTrue("every sample is the mono mix", frame.all { it == 200.toShort() })
    }

    @Test
    fun resamplingKeepsTheTimeline() {
        val echo = EchoReference(aheadNs = 0L)
        val track = echo.open(48_000, 1)
        // Source frame n holds n / 3, so 16 kHz sample k (source frame 3k) holds k.
        val frames = 9_600
        track.write(ShortArray(frames) { (it / 3).toShort() }, 0, frames)
        track.clock(0L, 0L)

        assertArrayEquals(ShortArray(samplesPerFrame) { (1_600 + it).toShort() }, echo.frameAt(100_000_000L))
    }

    @Test
    fun nothingPlayingMeansNoReference() {
        val echo = EchoReference(aheadNs = 0L)
        assertNull("no track", echo.frameAt(0L))
        assertFalse(echo.playing)

        val track = echo.open(16_000, 1)
        assertTrue(echo.playing)
        assertNull("a track with no clock yet is not placed in time", echo.frameAt(0L))
        track.write(ramp(800), 0, 800)
        track.clock(0L, 1_000_000_000L)
        assertNull("before its first sample", echo.frameAt(999_000_000L))
        assertNull("past the last sample written", echo.frameAt(1_045_000_000L))

        track.close()
        assertFalse(echo.playing)
        assertNull("a closed track no longer plays", echo.frameAt(1_010_000_000L))
    }

    @Test
    fun historyOlderThanTheRingIsSilence() {
        val echo = EchoReference(aheadNs = 0L)
        val track = echo.open(16_000, 1)
        val total = EchoReference.HISTORY_SAMPLES + 1_000
        track.write(ramp(total), 0, total)
        track.clock(0L, 0L)

        assertNull("overwritten", echo.frameAt(0L))
        assertArrayEquals(
            "the newest second is still there",
            ShortArray(samplesPerFrame) { ramp(total)[total - samplesPerFrame + it] },
            echo.frameAt((total - samplesPerFrame) * 62_500L),
        )
    }

    @Test
    fun overlappingSoundsAreSummedAndClipped() {
        val echo = EchoReference(aheadNs = 0L)
        val a = echo.open(16_000, 1)
        val b = echo.open(16_000, 1)
        a.write(ShortArray(800) { 1_000 }, 0, 800)
        b.write(ShortArray(800) { 30_000 }, 0, 800)
        a.clock(0L, 0L)
        b.clock(0L, 0L)
        val c = echo.open(16_000, 1)
        c.write(ShortArray(800) { 2_000 }, 0, 800)
        c.clock(0L, 0L)

        val frame = echo.frameAt(0L)!!

        assertEquals("clipped at full scale rather than wrapped", Short.MAX_VALUE, frame[0])
        b.close()
        assertEquals("the remaining sounds sum", 3_000.toShort(), echo.frameAt(0L)!![0])
    }

    private fun ramp(count: Int) = ShortArray(count) { (it % 30_000).toShort() }
}
