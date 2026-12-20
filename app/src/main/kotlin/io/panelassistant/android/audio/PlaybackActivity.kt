package io.panelassistant.android.audio

/**
 * Whether the panel's own sounds played at any moment since a given time, from each sound's start and stop
 * rather than samples at window edges: a short sound wholly inside a measuring window still counts. A stop
 * extends the answer by [tailNs], the echo the room returns after the speaker falls silent.
 *
 * Only the app's own players report here (the announcement lane, the media player, the wake chime through
 * [recent]). Android's system-wide signals cannot serve: a dashboard page's WebView can hold a started
 * output track indefinitely (seen on a TPA10), which would discard every window. Sound a dashboard page
 * plays itself is therefore measured as room noise.
 *
 * Times are `System.nanoTime()`, the base of [PcmFrame.timestampNs]. Thread-safe.
 */
class PlaybackActivity(
    private val now: () -> Long = System::nanoTime,
    private val tailNs: Long = 500_000_000L,
    /** A sound timed by its owner, such as the wake chime: its start and end, or empty. */
    private val recent: () -> LongRange = { LongRange.EMPTY },
    /** Sources the wake word listens over, such as the media player's music. */
    private val listenedOver: Set<String> = emptySet(),
) {
    private val playing = mutableSetOf<String>()
    @Volatile private var gating = false
    @Volatile private var lastActiveNs = Long.MIN_VALUE

    /**
     * True while a sound the wake word must not hear plays: a spoken reply or a notification sound, which
     * would otherwise wake the panel with its own voice. Music from a [listenedOver] source does not count,
     * so the wake word still works over it and the turn it starts pauses the music. Lock-free read.
     */
    val gatesWake: Boolean get() = gating

    /** [source] started ([on]) or stopped playing. */
    @Synchronized
    fun set(source: String, on: Boolean) {
        val changed = if (on) playing.add(source) else playing.remove(source)
        gating = playing.any { it !in listenedOver }
        if (changed || on) lastActiveNs = now()
    }

    /** As [set], for a panel with one source. */
    fun changed(on: Boolean) = set("", on)

    /** True if any of the panel's sounds played at or after [sinceNs], including the echo tail after it. */
    @Synchronized
    fun playedSince(sinceNs: Long): Boolean {
        if (playing.isNotEmpty()) return true
        val last = lastActiveNs
        if (last != Long.MIN_VALUE && last + tailNs >= sinceNs) return true
        val timed = recent()
        return !timed.isEmpty() && timed.last + tailNs >= sinceNs && timed.first <= now()
    }
}
