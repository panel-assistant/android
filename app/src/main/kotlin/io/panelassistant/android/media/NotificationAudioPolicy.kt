package io.panelassistant.android.media

internal enum class NotificationAudioRoute { MEDIA, ALARM }

/** Uses normalized owner-set stream levels, where a muted stream reports zero. */
internal class NotificationAudioPolicy(
    private val interruptionAllowed: () -> Boolean,
    private val mediaVolume: () -> Double,
    private val alarmVolume: () -> Double,
) {
    fun alarmPlaybackAllowed(): Boolean = interruptionAllowed() && mediaVolume() > 0 && alarmVolume() > 0

    fun route(critical: Boolean): NotificationAudioRoute? {
        if (!interruptionAllowed()) return null
        val media = mediaVolume()
        if (media <= 0) return null
        return if (critical && alarmVolume() > media) NotificationAudioRoute.ALARM else NotificationAudioRoute.MEDIA
    }
}
