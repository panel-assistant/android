package io.panelassistant.android.media

import io.panelassistant.android.camera.MuLaw
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How far behind a caller is heard, and when the speaker is given back. Sound is told apart by its level. */
class TalkBackSpeakerTest {
    /** Takes [capacity] frames ahead of what a test says has been played. */
    private class Speaker(private val capacity: Int = 1_920) : VoiceOutput {
        val samples = ArrayList<Int>()
        @Volatile var played = 0L
        @Volatile var released = false
        override fun play() = Unit
        override fun write(data: ByteArray, offset: Int, length: Int): Int = synchronized(samples) {
            val room = (capacity - (samples.size - played)).toInt().coerceIn(0, length / 2)
            val shorts = java.nio.ByteBuffer.wrap(data, offset, length).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            repeat(room) { samples += shorts.get().toInt() }
            room * 2
        }
        override fun pause() = Unit
        override fun flush() = Unit
        override fun stop() = Unit
        override fun release() { released = true }
        override fun playedFrames() = played
        override fun finishNs(written: Long, rate: Int): Long? = null
        val written get() = synchronized(samples) { samples.size }
    }

    private val opened = CopyOnWriteArrayList<Speaker>()
    private val sounding = CopyOnWriteArrayList<Boolean>()

    private fun speaker(idleMs: Long = 60_000L) =
        TalkBackSpeaker(onSounding = { sounding += it }, openOutput = { Speaker().also { opened += it } }, idleMs = idleMs)

    private fun loud() = ByteArray(160) { MuLaw.encode(8_000) }
    private fun quiet() = ByteArray(160) { MuLaw.encode(100) }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(2)
        }
    }

    private fun TalkBackSpeaker.sayAndWait(voice: ByteArray, writtenAfter: Int) {
        play(voice)
        await("$writtenAfter samples") { opened.lastOrNull()?.written == writtenAfter }
    }

    @Test fun aVoiceStartsSixtyMillisecondsBehindAndTakesThatCushionAgainWhenItRanDry() {
        val talk = speaker()
        talk.sayAndWait(loud(), 480 + 160)
        assertEquals("silence first", List(480) { 0 }, opened.single().samples.take(480))
        talk.sayAndWait(loud(), 480 + 320)
        opened.single().played = 800
        talk.sayAndWait(loud(), 800 + 480 + 160)
        assertEquals(List(480) { 0 }, opened.single().samples.subList(800, 1_280))
        talk.stop()
    }

    @Test fun afterAHoldUpItCatchesUpInTheQuietMomentsAndKeepsEveryLoudOne() {
        val talk = speaker()
        talk.sayAndWait(loud(), 640)
        talk.sayAndWait(loud(), 800)
        talk.sayAndWait(loud(), 960)
        talk.sayAndWait(loud(), 1_120)
        // 140 ms wait now: this quiet moment is left out, and the word after it follows at once.
        talk.play(quiet())
        talk.sayAndWait(loud(), 1_280)
        assertTrue(opened.single().samples.drop(480).all { it > 7_000 })
        // Caught up: a quiet moment is played again.
        opened.single().played = 700
        talk.sayAndWait(quiet(), 1_440)
        talk.stop()
    }

    @Test fun nothingIsKeptPastTheLimit() {
        val talk = speaker()
        talk.sayAndWait(loud(), 640)
        for (written in 800..1_920 step 160) talk.sayAndWait(loud(), written)
        talk.play(loud())
        opened.single().played = 160
        talk.sayAndWait(loud(), 1_920 + 160)
        talk.stop()
    }

    @Test fun theSpeakerIsGivenBackWhenTheCallerStopsOrGoesQuietAndTakenAgainForTheNextVoice() {
        val talk = speaker()
        talk.sayAndWait(loud(), 640)
        talk.stop()
        await("the speaker back") { sounding.toList() == listOf(true, false) }
        assertTrue(opened.single().released)

        talk.play(loud())
        await("the speaker again") { opened.size == 2 && opened.last().written == 640 }
        assertEquals(listOf(true, false, true), sounding.toList())
        talk.stop()

        val idle = speaker(idleMs = 50)
        idle.play(loud())
        await("a caller gone quiet") { opened.size == 3 && opened.last().released }
        await("nothing sounding") { sounding.last() == false }
    }
}
