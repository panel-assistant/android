package io.panelassistant.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationStageTest {
    private val caller = EchoReference(aheadNs = 0L)
    private val opened = ArrayList<FakeCanceller>()
    private val stage = ConversationStage(caller, nanoTime = { 0L }, log = {}, open = { FakeCanceller().also(opened::add) })
    private val captured = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 100 }

    @Test
    fun nothingIsCleanedOrLoadedWhileNobodyTalks() {
        assertNull(stage.process(captured, 0L))
        assertEquals(0, opened.size)
    }

    @Test
    fun aConversationIsCleanedWithWhatThePanelPlaysAndTheCaptureIsLeftAlone() {
        val track = caller.open(MicrophoneSource.SAMPLE_RATE_HZ, 1)
        track.write(ShortArray(1_600) { 30 }, 0, 1_600)
        track.clock(sourceFrame = 0L, atNs = 0L)

        val cleaned = stage.process(captured, 20_000_000L)

        assertArrayEquals(ShortArray(captured.size) { 70 }, cleaned)
        assertArrayEquals("the wake word shares this array", ShortArray(captured.size) { 100 }, captured)
    }

    @Test
    fun theCallersPausesStayInsideOneConversationAndHangingUpEndsIt() {
        val track = caller.open(MicrophoneSource.SAMPLE_RATE_HZ, 1)
        repeat(3) { stage.process(captured, it * 10_000_000L) }
        assertEquals("what it learned about the room is kept", 1, opened.size)

        track.close()
        assertNull(stage.process(captured, 40_000_000L))
        assertEquals("the canceller is freed with the conversation", 1, opened[0].closes)

        caller.open(MicrophoneSource.SAMPLE_RATE_HZ, 1)
        stage.process(captured, 50_000_000L)
        assertEquals("the next one starts afresh", 2, opened.size)
        stage.close()
        assertEquals(1, opened[1].closes)
    }

    @Test
    fun withoutTheLibraryAConversationGoesOnAsCaptured() {
        var asked = 0
        val without = ConversationStage(caller, nanoTime = { 0L }, log = {}, open = { asked++; null })
        caller.open(MicrophoneSource.SAMPLE_RATE_HZ, 1)

        repeat(3) { assertNull(without.process(captured, it * 10_000_000L)) }

        assertEquals("it is not looked for again on every frame", 1, asked)
    }

    /** Takes the speaker's samples off the microphone's. */
    private class FakeCanceller : EchoCanceller {
        var closes = 0

        override fun process(samples: ShortArray, speaker: ShortArray?) {
            for (i in samples.indices) samples[i] = (samples[i] - (speaker?.get(i) ?: 0)).toShort()
        }

        override fun report() = ""

        override fun close() {
            closes++
        }
    }
}
