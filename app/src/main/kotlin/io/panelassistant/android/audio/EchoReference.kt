package io.panelassistant.android.audio

/**
 * What the panel plays of the other end during a conversation, as the echo canceller needs to hear it.
 *
 * Whoever plays the caller opens a [Track] when the conversation starts and closes it once the last sound has
 * left the speaker; an open track is what tells [ConversationStage] that a conversation is on. It writes its
 * PCM here as it hands it to its `AudioTrack`, and reports through [Track.clock] which of those frames the
 * speaker is presenting now. The capture stage asks [frameAt] for the 10 ms the speaker presents a little after
 * a microphone frame was read. That frame was captured before it was read, so the canceller gets each sound
 * before its echo reaches the microphone, the only order it can use, and its own delay estimator finds the
 * rest. A player must therefore write at least 90 ms ahead of the speaker, or the reference has gaps.
 *
 * Writers and the capture thread never wait on each other for long: each track's history is a ring
 * guarded by its own monitor, held only for array copies.
 */
class EchoReference(
    /**
     * How far after a microphone frame's read time the speaker sample handed back is presented. The
     * reference must reach the canceller no later than its echo; the input latency already puts the echo
     * behind the read time, and this adds margin. The sum is the delay the canceller estimates (it searches
     * about 500 ms). The players write about 200 ms ahead of the speaker, so this much is always available.
     */
    private val aheadNs: Long = DEFAULT_AHEAD_NS,
) {
    private val tracks = java.util.concurrent.CopyOnWriteArrayList<Track>()

    /** A new playback at [sampleRate] Hz with [channels] interleaved channels; close it when playback ends. */
    fun open(sampleRate: Int, channels: Int): Track = Track(sampleRate, channels).also { tracks.add(it) }

    /**
     * The 10 ms (16 kHz mono) the speaker presents [aheadNs] after [captureNs], summed across every
     * open track, or null when nothing is playing then.
     */
    fun frameAt(captureNs: Long): ShortArray? {
        val at = captureNs + aheadNs
        var mix: IntArray? = null
        for (track in tracks) {
            mix = track.addTo(at, mix)
        }
        val summed = mix ?: return null
        return ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { i ->
            summed[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /** True while any track is open: a conversation is on. */
    val playing: Boolean get() = tracks.isNotEmpty()

    /** One playback's PCM history, kept at 16 kHz mono, and the clock that places it in time. */
    inner class Track internal constructor(private val sampleRate: Int, private val channels: Int) : AutoCloseable {
        init {
            require(sampleRate in 8_000..192_000 && channels in 1..8) { "unsupported PCM format" }
        }

        private val lock = Any()
        private val ring = ShortArray(HISTORY_SAMPLES)

        /** 16 kHz samples written so far; sample n lives at ring[n % size] and is source frame n × rate / 16000. */
        private var written = 0L
        // Distance in source frames from the previous source frame to the next 16 kHz sample; the first
        // output sample sits exactly on source frame 0.
        private var phase = 1.0
        private var previous = 0

        @Volatile private var anchor: ReferenceAnchor? = null
        @Volatile private var closed = false

        /**
         * Append [frames] interleaved PCM16 frames from [pcm] starting at [offset] samples, in the order
         * they go to the speaker. Downmixed to mono and resampled to 16 kHz by linear interpolation, which
         * is enough for a reference: the canceller models the room, not the waveform's fine detail.
         */
        fun write(pcm: ShortArray, offset: Int, frames: Int) {
            if (closed || frames <= 0) return
            val step = sampleRate.toDouble() / MicrophoneSource.SAMPLE_RATE_HZ
            synchronized(lock) {
                for (frame in 0 until frames) {
                    var sum = 0
                    val base = offset + frame * channels
                    for (c in 0 until channels) sum += pcm[base + c]
                    val current = sum / channels
                    // Emit every 16 kHz sample that falls between the previous source frame and this one.
                    while (phase <= 1.0) {
                        val value = previous + ((current - previous) * phase)
                        ring[(written % HISTORY_SAMPLES).toInt()] = value.toInt().toShort()
                        written++
                        phase += step
                    }
                    phase -= 1.0
                    previous = current
                }
            }
        }

        /**
         * The speaker is presenting source frame [sourceFrame] at [atNs] (`System.nanoTime` base). Called by
         * the player from `AudioTrack.getTimestamp`, or its playback head when no timestamp is available
         * yet; a head position runs ahead of the speaker by the output latency, which only makes the
         * reference earlier and so stays usable.
         */
        fun clock(sourceFrame: Long, atNs: Long) {
            anchor = ReferenceAnchor(sourceFrame, atNs)
        }

        /** The next 16 kHz sample to hand the reader, or -1 before the first read or after a gap. */
        private var cursor = -1L

        /**
         * The reader's 10 ms from this track, contiguous with the previous one. Microphone frames arrive in
         * bursts, so their read times jitter by tens of milliseconds; placing each frame by its own read time
         * jumbled the reference so badly that the canceller found nothing to cancel. The clock
         * only re-places the reference when it has drifted beyond [SLACK_SAMPLES]. One reader at a time: the
         * shared microphone's capture thread.
         */
        internal fun addTo(atNs: Long, into: IntArray?): IntArray? {
            val clock = anchor ?: return into
            val sourceFrame = clock.sourceFrame + (atNs - clock.atNs) * sampleRate / 1_000_000_000L
            val placed = sourceFrame * MicrophoneSource.SAMPLE_RATE_HZ / sampleRate
            val count = MicrophoneSource.SAMPLES_PER_FRAME
            synchronized(lock) {
                val start = if (cursor >= 0 && kotlin.math.abs(placed - cursor) <= SLACK_SAMPLES) cursor else placed
                // Before the first sample, after the last one written, or already overwritten: silence.
                if (start < 0 || start + count > written || written - start > HISTORY_SAMPLES) {
                    cursor = -1L
                    return into
                }
                val out = into ?: IntArray(count)
                for (i in 0 until count) out[i] += ring[((start + i) % HISTORY_SAMPLES).toInt()].toInt()
                cursor = start + count
                return out
            }
        }

        override fun close() {
            closed = true
            tracks.remove(this)
        }
    }

    companion object {
        /** Speaker history kept per track: two seconds, well past the canceller's search. */
        const val HISTORY_SAMPLES = MicrophoneSource.SAMPLE_RATE_HZ * 2

        /**
         * 80 ms. Measured on one panel against its own music: with the reference at the read time minus
         * 120 ms the echo led the reference by 84 ms and nothing was cancelled; at plus 80 ms the reference
         * led the echo by about 148 ms and the canceller locked on.
         */
        const val DEFAULT_AHEAD_NS = 80_000_000L

        /**
         * How far the speaker clock may disagree with the contiguous reference before it is re-placed: 100 ms,
         * above the read-time jitter of bursty capture and well inside the canceller's delay search.
         */
        const val SLACK_SAMPLES = MicrophoneSource.SAMPLE_RATE_HZ / 10
    }
}

/** Source frame [sourceFrame] was at the speaker at [atNs]. */
private class ReferenceAnchor(val sourceFrame: Long, val atNs: Long)
