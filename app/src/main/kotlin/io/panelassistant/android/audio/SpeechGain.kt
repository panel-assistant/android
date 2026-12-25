package io.panelassistant.android.audio

import android.media.AudioAttributes

/** What a sound on the announcement lane is, which decides the channel and the gain it plays at. */
enum class SpeechKind {
    /** A reply or announcement: the panel volume, adapted to the room's noise. */
    SPEECH,

    /** A chime such as a timer: the panel volume, never adapted. */
    CHIME,

    /**
     * Someone speaking to the panel live: the alarm channel at the profile's own gain, so it is heard while
     * the panel is muted or turned down, without changing any system volume.
     */
    BROADCAST;

    /** The `AudioAttributes` usage a stream of this kind plays on. */
    val usage: Int get() = if (this == BROADCAST) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA
}

/**
 * The gain applied to the assistant's replies and announcements as each starts, 0..1 of the volume of the
 * channel it plays on. Media never reads it. The service points [current] at its [RoomNoiseMonitor]; until
 * then it is 1.
 */
object SpeechGain {
    const val DEFAULT_BROADCAST_GAIN = 0.3f

    /**
     * The least share of the profile's gain a broadcast keeps in a quiet room. The owner's quiet-room setting
     * is for replies and may be zero; someone speaking to the room must still be heard.
     */
    const val BROADCAST_QUIET_FLOOR = 0.5f

    @Volatile var current: () -> Float = { 1f }

    /** The profile's gain for a live broadcast (`hardware.broadcast_gain`), which the service supplies. */
    @Volatile var broadcast: () -> Float = { DEFAULT_BROADCAST_GAIN }

    fun now(): Float = runCatching { current() }.getOrDefault(1f).coerceIn(0f, 1f)

    /**
     * What the stream the playback lane is starting is. Set by the lane's streamed run just before it plays.
     * The lane plays one at a time, and a stream's output opens only once its own run has begun to play it.
     */
    @Volatile var streamKind: SpeechKind = SpeechKind.SPEECH

    /** The gain for a streamed output of [kind] starting now. */
    fun forStream(kind: SpeechKind): Float = when (kind) {
        SpeechKind.SPEECH -> now()
        SpeechKind.CHIME -> 1f
        SpeechKind.BROADCAST -> (broadcast() * now().coerceAtLeast(BROADCAST_QUIET_FLOOR)).coerceIn(0f, 1f)
    }
}
