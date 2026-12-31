package io.panelassistant.android.assist

import io.panelassistant.android.audio.GainStage
import io.panelassistant.android.audio.MicLease
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer

/**
 * The shared microphone, opened by a press at this panel for somebody else to hear: the mute check, the foreground
 * claim, the lease and the wake word stepping aside, taken together or not at all.
 */
internal class PressedMicrophone(
    private val muted: () -> Boolean,
    /** The panel has a microphone it may open, and its own check has not found it dead. */
    private val usable: () -> Boolean,
    private val source: () -> MicrophoneSource,
    /** Claim or drop the microphone foreground type for this feature alone. */
    private val foreground: (Boolean) -> Boolean,
    /** Pause the panel's own listening; false, changing nothing, while a turn or a sound plays or a page records. */
    private val pauseListening: () -> Boolean,
    private val resumeListening: () -> Unit,
    private val micGainDb: () -> Int = { 0 },
) {
    enum class Refusal { MUTED, UNAVAILABLE, BUSY }

    sealed interface Opening
    data class Refused(val why: Refusal) : Opening

    inner class Held internal constructor(private val lease: MicLease) : Opening, AutoCloseable {
        /** Called once, by whoever ends the feature that holds it. */
        override fun close() {
            lease.close()
            resumeListening()
            foreground(false)
            VoiceAttention.microphoneOn = false
        }
    }

    /** Whether a press could open it now, a mute apart. */
    fun ready(): Boolean = usable()

    /** Why a press now would be refused, as far as can be told without taking anything. */
    fun refusal(): Refusal? = if (muted()) Refusal.MUTED else if (!usable()) Refusal.UNAVAILABLE else null

    fun open(consumer: PcmConsumer): Opening {
        refusal()?.let { return Refused(it) }
        if (!foreground(true)) return Refused(Refusal.UNAVAILABLE)
        // The lease comes before the wake word lets go, so the hardware never closes in between.
        val lease = runCatching { source().lease(MicPurpose.INTERCOM, consumer = GainStage(consumer, micGainDb())) }.getOrNull()
        if (lease == null || !pauseListening()) {
            lease?.close()
            foreground(false)
            return Refused(if (lease == null) Refusal.UNAVAILABLE else Refusal.BUSY)
        }
        VoiceAttention.microphoneOn = true
        return Held(lease)
    }
}
