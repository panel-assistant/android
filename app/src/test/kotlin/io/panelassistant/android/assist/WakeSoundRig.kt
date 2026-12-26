package io.panelassistant.android.assist

import android.media.SoundPool

/**
 * [VoiceAttention] with a wake sound loaded, so a test can see which cues sound it. `SoundPool.play` is final and
 * its stub always answers 0, a refusal; with no pool at all [VoiceAttention.cue] counts the sound as played.
 */
internal class WakeSoundRig(durationNs: Long = 946_000_000L) : AutoCloseable {
    private fun field(name: String) = VoiceAttention::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("DEPRECATION")
    private val refusing = SoundPool(1, 0, 0)
    private val values = mapOf("pool" to refusing, "wakeSound" to 1, "wakeSoundNs" to durationNs, "chime" to LongRange.EMPTY)
    private val before = values.keys.associateWith { field(it).get(VoiceAttention) }

    init {
        values.forEach { (name, value) -> field(name).set(VoiceAttention, value) }
    }

    fun audible(now: Boolean) = field("pool").set(VoiceAttention, if (now) null else refusing)

    /** The chime sounded since the last call; empty when none did. */
    fun takeChime(): LongRange = VoiceAttention.chime.also { field("chime").set(VoiceAttention, LongRange.EMPTY) }

    override fun close() {
        before.forEach { (name, value) -> field(name).set(VoiceAttention, value) }
        VoiceAttention.conversation.close()
        VoiceAttention.phase(VoiceState.IDLE)
    }
}
