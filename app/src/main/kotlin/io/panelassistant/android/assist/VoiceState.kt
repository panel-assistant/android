package io.panelassistant.android.assist

/** What the voice assistant is doing. Home Assistant sees it as the satellite entity's state. */
enum class VoiceState {
    OFF, IDLE, LISTENING, PROCESSING, RESPONDING, ERROR;

    val wireValue: String get() = name.lowercase()

    /** A turn is past its wake word: the assistant is listening, thinking or answering. */
    val inTurn: Boolean get() = this == LISTENING || this == PROCESSING || this == RESPONDING
}

/**
 * Single authoritative "what is the voice assistant doing right now" flag.
 *
 * The voice coordinator drives it via [set]. Default [VoiceState.OFF] — a panel with voice_enabled off, or
 * before any pipeline has run, reports OFF rather than an invented state. [setChangeListener] follows the
 * same pattern as `SensorReporter.setLearnedProximityListener`: the listener is expected to resolve the
 * CURRENT bridge generation (e.g. `runtime.observe()?.value`) rather than close over one, so a
 * bridge rebuild (reconfigure) never leaves a stale generation publishing.
 */
class VoiceStateAuthority {
    @Volatile private var state: VoiceState = VoiceState.OFF
    @Volatile private var listener: ((String?) -> Unit)? = null

    fun current(): VoiceState = state

    /** Report a transition. Notifies [setChangeListener]'s callback only on an actual change, so a
     *  coordinator that re-asserts the same phase every tick does not flood a state-converger publish. */
    @Synchronized
    fun set(next: VoiceState, stream: String? = null) {
        if (state == next) return
        state = next
        listener?.invoke(stream)
    }

    /** The stream for an announcement is known before its first sound reaches the speaker. */
    fun setChangeListener(onChange: (String?) -> Unit) {
        listener = onChange
    }
}
