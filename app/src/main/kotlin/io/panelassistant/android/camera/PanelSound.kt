package io.panelassistant.android.camera

import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.audio.PolyphaseResampler

/** Where a client's voice goes. Called on that client's reader thread, so neither call may block. */
interface TalkBack {
    /** 20 ms or so of mu-law, in the order it arrived. */
    fun play(voice: ByteArray)

    /** Whoever was talking has gone. */
    fun stop()
}

/** Sound without a picture, as the server sees it: always ready, and with no camera to open. */
internal object NoPicture : CameraStreamSource {
    override fun acquireStream(request: StreamRequest): StreamAdmission = StreamAdmission.Granted(AutoCloseable {}, params = null, session = 0L)
    override fun requestKeyFrame() = Unit
}

/**
 * The sound a panel serves without a picture: a conversation's microphone as it comes, and silence at the same
 * pace the rest of the time.
 *
 * **Invariant.** It holds no microphone and cannot open one, so no connection can. A conversation that somebody
 * opened by a press at this panel leases the microphone itself and names this as a consumer; its mute check and
 * its end stop the frames, and the listener hears silence again.
 *
 * The silence is not optional: go2rtc gives up on a source that sends nothing for five seconds.
 */
internal class PanelSound(private val clockUs: () -> Long) : CameraAudioSource, PcmConsumer {
    override val format = RtpAudio.PCMU

    private val lock = Object()

    /** Microphone sound at 8 kHz that has not been sent yet; null while nobody listens. Guarded by [lock]. */
    private var waiting: ArrayDeque<Short>? = null
    private var resampler = resampler()
    private val halved = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME)

    override fun available() = true

    override fun start(output: (unit: ByteArray, ptsUs: Long) -> Unit, retired: () -> Unit): AutoCloseable {
        val mine = ArrayDeque<Short>()
        synchronized(lock) { waiting = mine }
        val thread = Thread({ send(mine, output) }, "panel-sound").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        return AutoCloseable {
            synchronized(lock) { if (waiting === mine) waiting = null }
            thread.interrupt()
        }
    }

    private fun send(sound: ArrayDeque<Short>, output: (ByteArray, Long) -> Unit) {
        // When the next unit is due, which is also its timestamp: the units follow on from each other.
        var dueUs = clockUs()
        var untilUs = dueUs
        try {
            while (true) {
                val voice = voice(sound, untilUs)
                val now = clockUs()
                if (now - dueUs > LATE_US) dueUs = now
                output(voice ?: ByteArray(UNIT_SAMPLES) { MuLaw.SILENCE }, dueUs)
                dueUs += UNIT_US
                // A microphone that is a little late is waited for, so no silence is put into a word.
                untilUs = if (voice == null) dueUs else maxOf(dueUs, now + PATIENCE_US)
            }
        } catch (_: InterruptedException) {
            // Closed.
        }
    }

    /** One unit of microphone sound as soon as there is one, or null when there is none by [untilUs]. */
    private fun voice(sound: ArrayDeque<Short>, untilUs: Long): ByteArray? = synchronized(lock) {
        while (sound.size < UNIT_SAMPLES) {
            val leftUs = untilUs - clockUs()
            if (leftUs <= 0) return null
            lock.wait(leftUs / 1_000L + 1)
        }
        ByteArray(UNIT_SAMPLES) { MuLaw.encode(sound.removeFirst()) }
    }

    override fun onFrame(frame: PcmFrame): Unit = synchronized(lock) {
        val sound = waiting ?: return
        val count = resampler.process(frame.samples, frame.samples.size, halved)
        for (i in 0 until count) sound.addLast(halved[i])
        // More than this waits only after a hold-up, and would be delay for the rest of the conversation.
        while (sound.size > MAX_WAITING) sound.removeFirst()
        lock.notifyAll()
    }

    override fun onDropped(count: Int) = synchronized(lock) {
        waiting?.clear()
        resampler = resampler()
    }

    private fun resampler() = PolyphaseResampler(MicrophoneSource.SAMPLE_RATE_HZ, MuLaw.RATE_HZ)

    private companion object {
        const val UNIT_SAMPLES = 160
        const val UNIT_US = 20_000L
        const val PATIENCE_US = 60_000L
        const val LATE_US = 100_000L

        /** 100 ms. */
        const val MAX_WAITING = 800
    }
}
