package io.panelassistant.android.assist

import android.view.MotionEvent
import io.panelassistant.android.audio.AfterTouchSound
import io.panelassistant.android.audio.GainStage
import io.panelassistant.android.audio.MicLease
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.VoiceTurn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A person's broadcast spoken at this panel. The dashboard's Broadcast card asks; the panel opens its own
 * microphone and sends the sound to Panel Assistant on its own session. The page never receives any of it.
 *
 * **Invariant.** The microphone is open only from a press made while a finger is down on the dashboard, and by
 * a finger no tap of this app's own stands in for, until the first [close]: the finger lifted, the card's
 * button let go, the page gone, the dashboard paused, the screen off, the microphone muted, the session or its
 * audio over, or [LIMIT_MS]. [close] releases everything [talk] took, once, and the same press opens nothing more.
 *
 * A press that ends before Panel Assistant has taken it is withdrawn, and none of its sound leaves the panel.
 *
 * Called from the dashboard's main thread, the session and the settings alike, so every entry is synchronized.
 */
internal class PanelBroadcast(
    private val scope: CoroutineScope,
    private val voice: PanelAssistantVoice,
    private val muted: () -> Boolean,
    /** The panel has a microphone it may open, and its own check has not found it dead. */
    private val usable: () -> Boolean,
    private val source: () -> MicrophoneSource,
    /** Claim or drop the microphone foreground type for this feature alone. */
    private val foreground: (Boolean) -> Boolean,
    /** Pause the panel's own listening; false, changing nothing, while a sound plays or a page records. */
    private val pauseListening: () -> Boolean,
    private val resumeListening: () -> Unit,
    private val micGainDb: () -> Int = { 0 },
    private val appTapping: () -> Boolean = { InteractiveController.tapping },
) {
    /** Why the microphone closed, and what a press that had no answer yet is told. */
    enum class Cause(val reason: String) { LET_GO(TOUCH), FINGER_GONE(TOUCH), MUTED(PanelBroadcast.MUTED), OVER(UNAVAILABLE) }

    private inner class Talk(val turn: VoiceTurn, val page: (String) -> Unit) {
        var lease: MicLease? = null
        var listeningPaused = false
        var limit: Job? = null
        /** The page has had its answer; whether Panel Assistant took the sound is the turn's own fact. */
        var answered = false

        fun release() {
            limit?.cancel()
            lease?.close()
            if (listeningPaused) resumeListening()
            foreground(false)
        }
    }

    private var talk: Talk? = null
    private var finger = false
    private var landedMs = 0L

    /** This panel's entry id while it can send a broadcast, else null. */
    fun room(): String? = if (muted() || !usable()) null else voice.broadcastRoom()

    /** Every touch of the dashboard's window, before the page hears it; [atMs] is the event's own time. */
    @Synchronized
    fun touched(action: Int, atMs: Long) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                finger = !appTapping()
                landedMs = atMs
            }
            // Any finger lifting ends it: a second one resting on the screen must not hold the microphone open.
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> fingerGone()
        }
    }

    /** The finger was lifted, or the dashboard can no longer see it. */
    @Synchronized
    fun fingerGone() {
        finger = false
        close(Cause.FINGER_GONE)
    }

    /** The card's Talk button was pressed; [page] hears one answer, and [ENDED] if the panel closes the microphone itself. */
    @Synchronized
    fun talk(page: (String) -> Unit) {
        refusal(page)?.let { page(refused(it)) }
    }

    /** Open the microphone, or say why not and leave nothing behind. */
    private fun refusal(page: (String) -> Unit): String? {
        if (!finger || appTapping()) return TOUCH
        if (talk != null) return BUSY
        if (muted()) return MUTED
        if (!usable()) return UNAVAILABLE
        val turn = voice.beginBroadcast() ?: return UNAVAILABLE
        if (!foreground(true)) {
            turn.close()
            return UNAVAILABLE
        }
        val opening = Talk(turn, page)
        // The lease comes before the wake word lets go, so the hardware never closes in between.
        val sound = AfterTouchSound(GainStage(turn, micGainDb()), landedMs)
        opening.lease = runCatching { source().lease(MicPurpose.INTERCOM, consumer = sound) }.getOrNull()
        opening.listeningPaused = opening.lease != null && pauseListening()
        if (!opening.listeningPaused || !voice.sendBroadcast(turn)) {
            turn.close()
            opening.release()
            return if (opening.lease != null && !opening.listeningPaused) BUSY else UNAVAILABLE
        }
        talk = opening
        VoiceAttention.microphoneOn = true
        opening.limit = scope.launch {
            withTimeoutOrNull(LIMIT_MS) {
                if (turn.awaitStart()) accepted(opening)
                // Nothing but the end of the audio is ever said about it: a refusal, a lost session, or its end.
                turn.events.receive()
            }
            close(Cause.OVER, opening)
        }
        return null
    }

    @Synchronized
    private fun accepted(opened: Talk) {
        if (talk !== opened) return
        opened.answered = true
        opened.page(ACCEPTED)
    }

    /** Close the microphone if it is open: the one way every broadcast spoken here ends. */
    fun close(cause: Cause) = close(cause, null)

    @Synchronized
    private fun close(cause: Cause, only: Talk?) {
        val ended = talk ?: return
        if (only != null && only !== ended) return
        talk = null
        finger = false // one press opens the microphone once, so a resting finger cannot renew [LIMIT_MS]
        val taken = voice.endBroadcast(ended.turn)
        ended.release()
        VoiceAttention.microphoneOn = false
        // One answer, by what became of the sound: it may have been taken a moment before [accepted] could say so.
        if (!ended.answered) ended.page(if (taken) ACCEPTED else refused(cause.reason))
        if (cause != Cause.LET_GO) ended.page(ENDED)
    }

    companion object {
        /** The running service's, for the dashboard; null while there is none. */
        @Volatile
        var current: PanelBroadcast? = null

        const val BUSY = "busy"
        const val MUTED = "muted"
        const val TOUCH = "touch"
        const val UNAVAILABLE = "unavailable"

        /** The longest one press can keep the microphone open. */
        const val LIMIT_MS = 60_000L

        // What the page is told. Every value is an entry id or a word above, so none needs escaping.
        fun state(room: String?) = """{"type":"broadcastState","room":${room?.let { "\"$it\"" }}}"""
        fun refused(reason: String) = """{"type":"broadcastTalk","ok":false,"reason":"$reason"}"""
        const val ACCEPTED = """{"type":"broadcastTalk","ok":true}"""
        const val ENDED = """{"type":"broadcastEnded"}"""
    }
}
