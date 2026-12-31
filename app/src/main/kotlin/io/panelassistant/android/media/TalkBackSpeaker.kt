package io.panelassistant.android.media

import io.panelassistant.android.audio.EchoReference
import io.panelassistant.android.audio.SpeechGain
import io.panelassistant.android.camera.MuLaw
import io.panelassistant.android.camera.TalkBack
import java.util.ArrayDeque

/**
 * Plays a caller's voice as it arrives, for a conversation: never behind the synchronised player's lead, and
 * never further behind than it must be.
 *
 * It starts [CUSHION_MS] behind so that uneven arrival is not heard, and rebuilds that cushion whenever it has
 * run dry. A panel's speaker stands still for its first 60 to 100 ms, and a hold-up on the network delivers what
 * it held back all at once; either would leave the conversation that much later for good. So while more than
 * [LATE_MS] waits, quiet moments are left out until it has caught up, and nothing past the cushion and [LIMIT_MS]
 * is kept.
 *
 * The speaker is held only while a voice arrives: [IDLE_MS] without any gives it back.
 */
internal class TalkBackSpeaker(
    /** Told what the speaker plays and when, so that the microphone sends a caller everything but their own voice. */
    private val caller: EchoReference,
    /** The panel's other sounds and its wake word step aside while a caller is heard. */
    private val onSounding: (Boolean) -> Unit,
    private val openOutput: () -> VoiceOutput = {
        AudioTrackOutput(MuLaw.RATE_HZ, channels = 1, bufferMs = BUFFER_MS, startMs = CUSHION_MS, gain = SpeechGain::now)
    },
    private val log: (String) -> Unit = {},
    private val idleMs: Long = IDLE_MS,
) : TalkBack {
    private val lock = Object()
    /** Voice that waits for the speaker to open and start: the last [LIMIT_MS] of it, however it was cut up. */
    private val arrived = ArrayDeque<ByteArray>()
    private var speaking = false
    private var stopped = false

    override fun play(voice: ByteArray) = synchronized(lock) {
        arrived.addLast(voice)
        while (arrived.size > 1 && arrived.sumOf { it.size } > LIMIT) arrived.removeFirst()
        if (!speaking) {
            speaking = true
            Thread(::speak, "talk-back").apply { isDaemon = true }.start()
        }
        lock.notifyAll()
    }

    override fun stop() = synchronized(lock) {
        arrived.clear()
        stopped = true
        lock.notifyAll()
    }

    /** The next piece of voice, or null when the caller has stopped or gone quiet. */
    private fun next(): ByteArray? = synchronized(lock) {
        val until = System.nanoTime() + idleMs * 1_000_000L
        while (arrived.isEmpty() && !stopped) {
            val left = (until - System.nanoTime()) / 1_000_000L
            if (left <= 0) break
            lock.wait(left)
        }
        stopped = false
        arrived.poll()
    }

    /** The one thread that plays: a voice that comes while it is letting go of the speaker is played by it too. */
    private fun speak() {
        do talk() while (synchronized(lock) { arrived.isNotEmpty().also { speaking = it } })
    }

    private fun talk() {
        var output: VoiceOutput? = null
        var heard: EchoReference.Track? = null
        var failed = false
        try {
            onSounding(true)
            val speaker = openOutput().also { output = it }
            val echo = caller.open(MuLaw.RATE_HZ, channels = 1).also { heard = it }
            var written = 0L
            fun write(samples: ShortArray) {
                val bytes = ByteArray(samples.size * 2)
                java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
                // What does not fit is beyond the limit, and is dropped.
                val taken = speaker.write(bytes, 0, bytes.size).also { check(it >= 0) { "the speaker failed ($it)" } } / 2
                echo.write(samples, 0, taken)
                written += taken
                speaker.finishNs(written, MuLaw.RATE_HZ)?.let { echo.clock(written, it) }
            }
            write(ShortArray(CUSHION))
            speaker.play()
            // Until it sounds it has room for the cushion and no more. The caller's first word waits in [arrived].
            val startBy = System.nanoTime() + LIMIT_MS * 1_000_000L
            while (speaker.playedFrames() == 0L && System.nanoTime() < startBy) Thread.sleep(START_POLL_MS)
            while (true) {
                val voice = next() ?: break
                val samples = ShortArray(voice.size) { MuLaw.decode(voice[it]) }
                val ahead = written - speaker.playedFrames()
                if (ahead <= 0) write(ShortArray(CUSHION))
                if (ahead > LATE && samples.all { kotlin.math.abs(it.toInt()) < QUIET }) continue
                write(samples)
            }
        } catch (error: Exception) {
            log("talk-back stopped: ${error.javaClass.simpleName}: ${error.message}")
            failed = true
        } finally {
            output?.let { runCatching { it.pause(); it.flush() }; runCatching { it.release() } }
            heard?.close()
            onSounding(false)
        }
        if (failed) {
            // Not at once again for every packet of a voice nobody can hear.
            Thread.sleep(idleMs)
            synchronized(lock) { arrived.clear() }
        }
    }

    companion object {
        const val CUSHION_MS = 60
        /** The cushion and one packet more. */
        const val LATE_MS = 80
        const val LIMIT_MS = 240

        /** So that all that waited for the speaker fits behind the cushion. */
        const val BUFFER_MS = CUSHION_MS + LIMIT_MS
        const val IDLE_MS = 2_000L
        private const val START_POLL_MS = 5L

        private const val CUSHION = MuLaw.RATE_HZ * CUSHION_MS / 1_000
        private const val LATE = MuLaw.RATE_HZ * LATE_MS / 1_000
        private const val LIMIT = MuLaw.RATE_HZ * LIMIT_MS / 1_000

        /** Below a voice, above the hiss of an open line: about -40 dBFS. */
        private const val QUIET = 330
    }
}
