package io.panelassistant.android.media

import io.panelassistant.android.audio.EchoReference
import io.panelassistant.android.camera.MuLaw
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How far behind a caller is heard, and when the speaker is given back. Sound is told apart by its level. */
class TalkBackSpeakerTest {
    /**
     * Takes [capacity] frames ahead of what a test says has been played. One that [startsSlowly] is as Android's:
     * it takes the cushion and no more until it plays, which is the third time it is asked.
     */
    private class Speaker(
        private val capacity: Int = MuLaw.RATE_HZ * TalkBackSpeaker.BUFFER_MS / 1_000,
        private val broken: Boolean = false,
        private val startsSlowly: Boolean = false,
    ) : VoiceOutput {
        private var asked = 0
        val samples = ArrayList<Int>()
        @Volatile var played = 0L
        @Volatile var released = false
        /** Writes it had no room for at all. */
        @Volatile var refused = 0
        override fun play() = Unit
        override fun write(data: ByteArray, offset: Int, length: Int): Int = synchronized(samples) {
            if (broken) return -6
            val most = if (startsSlowly && played == 0L) 480 else capacity
            val room = (most - (samples.size - played)).toInt().coerceIn(0, length / 2)
            val shorts = java.nio.ByteBuffer.wrap(data, offset, length).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            repeat(room) { samples += shorts.get().toInt() }
            if (room == 0) refused++
            room * 2
        }
        override fun pause() = Unit
        override fun flush() = Unit
        override fun stop() = Unit
        override fun release() { released = true }
        override fun playedFrames(): Long {
            if (startsSlowly && ++asked == 3) played = 1
            return played
        }
        /** The first sound leaves this speaker at time 0. */
        override fun finishNs(written: Long, rate: Int): Long? = written * 1_000_000_000L / rate
        val written get() = synchronized(samples) { samples.size }
    }

    private val opened = CopyOnWriteArrayList<Speaker>()
    private val sounding = CopyOnWriteArrayList<Boolean>()
    private val caller = EchoReference(aheadNs = 0L)

    private fun speaker(idleMs: Long = 60_000L) =
        TalkBackSpeaker(caller, onSounding = { sounding += it }, openOutput = { Speaker().also { opened += it } }, idleMs = idleMs)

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

    @Test fun theFirstWordWaitsForASpeakerThatIsSlowToStart() {
        val talk = TalkBackSpeaker(caller, onSounding = {}, openOutput = { Speaker(startsSlowly = true).also { opened += it } })
        talk.play(loud())
        await("the first word") { opened.singleOrNull()?.written == 480 + 160 }
        assertTrue(opened.single().samples.drop(480).all { it > 7_000 })
        assertEquals("none of it was lost", 0, opened.single().refused)
        talk.stop()
    }

    /** 240 ms wait, whatever a client puts into one packet; of more than that, the oldest goes. */
    @Test fun whatIsSaidWhileTheSpeakerOpensIsKeptBySoundAndNotByPackets() {
        for (size in listOf(80, 160, 320)) {
            opened.clear()
            val opening = CountDownLatch(1)
            val talk = TalkBackSpeaker(
                caller, onSounding = {}, openOutput = { opening.await(); Speaker(startsSlowly = true).also { opened += it } },
            )
            val said = List(1_920 / size + 1) { ByteArray(size) { _ -> MuLaw.encode((1_000 * (it + 1)).toShort()) } }
            said.forEach(talk::play)
            opening.countDown()
            await("all of it, in packets of $size") { opened.singleOrNull()?.written == 480 + 1_920 }
            assertEquals(said.drop(1).flatMap { it.map { sound -> MuLaw.decode(sound).toInt() } }, opened.single().samples.drop(480))
            assertEquals(0, opened.single().refused)
            talk.stop()
        }
    }

    @Test fun afterAHoldUpItCatchesUpInTheQuietMomentsAndKeepsEveryLoudOne() {
        val talk = speaker()
        talk.sayAndWait(loud(), 640)
        talk.sayAndWait(loud(), 800)
        // 100 ms wait now: this quiet moment is left out, and the word after it follows at once.
        talk.play(quiet())
        talk.sayAndWait(loud(), 960)
        assertTrue(opened.single().samples.drop(480).all { it > 7_000 })
        // Caught up: a quiet moment is played again.
        opened.single().played = 400
        talk.sayAndWait(quiet(), 1_120)
        talk.stop()
    }

    @Test fun nothingIsKeptPastTheLimit() {
        val talk = speaker()
        talk.sayAndWait(loud(), 640)
        for (written in 800..2_400 step 160) talk.sayAndWait(loud(), written)
        talk.play(loud())
        await("a word too many") { opened.single().refused == 1 }
        opened.single().played = 160
        talk.sayAndWait(loud(), 2_400 + 160)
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

    @Test fun aSpeakerThatFailsIsGivenBackAndTheNextVoiceTriesAgain() {
        val logged = CopyOnWriteArrayList<String>()
        fun failingFirst(idleMs: Long) = TalkBackSpeaker(
            caller, onSounding = { sounding += it }, openOutput = { Speaker(broken = opened.isEmpty()).also { opened += it } },
            log = { logged += it }, idleMs = idleMs,
        )
        // Given back at once: this one would not try again for a minute.
        val pausing = failingFirst(idleMs = 60_000)
        pausing.play(loud())
        await("the panel's other sounds back") { sounding.toList() == listOf(true, false) }
        assertTrue("$logged", logged.single().endsWith("the speaker failed (-6)"))
        assertTrue(opened.single().released)
        assertFalse("nothing is left for the canceller to wait for", caller.playing)
        pausing.play(loud())
        Thread.sleep(50)
        assertEquals("not tried again for every word", 1, opened.size)

        opened.clear()
        val talk = failingFirst(idleMs = 50)
        talk.play(loud())
        await("the next voice, after the pause") {
            if (opened.size == 1) talk.play(loud())
            opened.size == 2 && opened.last().written >= 640
        }
        assertEquals("$logged", 2, logged.size)
        talk.stop()
    }

    /** The microphone's next 10 ms, read in order as it is captured: how loud the canceller is told the speaker is [ms] in. */
    private fun toldAt(ms: Int): Int {
        var frame: ShortArray? = null
        await("what plays at $ms ms") { caller.frameAt(ms * 1_000_000L).also { frame = it } != null }
        return frame!!.average().toInt()
    }

    @Test fun theMicrophoneIsToldWhatTheSpeakerPlaysAndWhenUntilItIsGivenBack() {
        assertFalse(caller.playing)
        val talk = speaker()
        talk.sayAndWait(loud(), 640)
        assertTrue(caller.playing)
        for (ms in 0 until 60 step 10) assertTrue("the cushion, $ms ms in", toldAt(ms) in -100..100)
        assertTrue("the word", toldAt(60) > 7_000)

        // A word the full speaker refuses is not told either: only what is heard can come back.
        for (written in 800..2_400 step 160) talk.sayAndWait(loud(), written)
        talk.play(loud())
        await("a word too many") { opened.single().refused == 1 }
        opened.single().played = 160
        talk.sayAndWait(ByteArray(160) { MuLaw.encode(-8_000) }, 2_400 + 160)
        for (ms in 70 until 300 step 10) assertTrue("$ms ms in", toldAt(ms) > 7_000)
        assertTrue("the word after the lost one", toldAt(300) < -7_000)

        talk.stop()
        await("the conversation's end") { !caller.playing }
    }
}
