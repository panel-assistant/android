package io.panelassistant.android.camera

/**
 * Which voice is played when more than one arrives: the last to start speaking and, once that one is quiet,
 * whoever still speaks.
 *
 * Voices are told apart by the source number in their packets, not by connection. go2rtc sends two callers over
 * one connection, and after a caller vanishes it opens a new connection for them that never carries a word.
 */
internal class Callers(private val clockUs: () -> Long) {
    /** When each voice of the last [QUIET_US] was last heard. */
    private val heardAt = HashMap<Int, Long>()
    private var talker: Int? = null
    private var talkerFrom: Any? = null

    /** A packet of [voice] came over the connection [from]: whether to play it. */
    @Synchronized
    fun plays(voice: Int, from: Any): Boolean {
        val now = clockUs()
        heardAt.values.removeAll { now - it > QUIET_US }
        if (voice !in heardAt && heardAt.size >= MAX_VOICES) return false
        val starts = heardAt.put(voice, now) == null
        if (starts || talker !in heardAt) talker = voice
        if (talker != voice) return false
        talkerFrom = from
        return true
    }

    /** The connection the voice being played comes over; null when nobody has been heard for [QUIET_US]. */
    @Synchronized
    fun connection(): Any? = talkerFrom.takeIf { heardAt[talker]?.let { clockUs() - it <= QUIET_US } == true }

    /** The connection [from] has closed or paused: whether that ends the voice being played. */
    @Synchronized
    fun gone(from: Any): Boolean {
        if (talkerFrom !== from) return false
        talker = null
        talkerFrom = null
        return true
    }

    private companion object {
        const val QUIET_US = 1_000_000L
        /** Far more than people who call at once; a connection that numbers every packet anew costs no more than this. */
        const val MAX_VOICES = 16
    }
}
