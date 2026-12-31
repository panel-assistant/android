package io.panelassistant.android.audio

/**
 * The gain applied to the assistant's replies and announcements as each starts, 0..1 of the panel volume.
 * Media never reads it. The service points [current] at its [RoomNoiseMonitor]; until then it is 1.
 */
object SpeechGain {
    @Volatile var current: () -> Float = { 1f }

    fun now(): Float = runCatching { current() }.getOrDefault(1f).coerceIn(0f, 1f)

    /**
     * Whether the stream the playback lane is starting is a reply or announcement (true), or a chime such as
     * a timer or a person's broadcast (false), which play at the panel volume. Set by the lane's streamed run just before it plays; the lane plays one at a time.
     */
    @Volatile var streamAdaptive: Boolean = true

    /** The gain for the streamed output starting now. */
    fun forStream(): Float = if (streamAdaptive) now() else 1f
}
