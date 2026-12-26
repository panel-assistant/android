package io.panelassistant.android.assist

/**
 * The soft sound a panel makes between the end of a command and its answer, so silence never reads as a command
 * lost. [VoiceConversation.waitingChanged] starts and stops it: every way out of a turn leaves the wait, so none can
 * leave it sounding.
 */
internal class ThinkingSound(
    /** The owner's setting, and the panel's sound not muted; read as each wait starts. */
    private val wanted: () -> Boolean,
    private val play: () -> Boolean,
    private val stop: () -> Unit,
    /** Told while it sounds, so the room noise reading leaves it out as it does the panel's other sounds. */
    private val onSounding: (Boolean) -> Unit,
) {
    private var sounding = false

    @Synchronized
    fun waiting(on: Boolean) {
        val next = on && wanted()
        if (next == sounding || (next && !play())) return
        if (!next) stop()
        sounding = next
        onSounding(next)
    }
}
