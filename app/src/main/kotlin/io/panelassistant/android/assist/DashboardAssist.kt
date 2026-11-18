package io.panelassistant.android.assist

import io.panelassistant.android.R
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The dashboard's own Assist button, handed to the panel's voice assistant as the Home Assistant Companion
 * app does: the frontend asks the app whether it hosts Assist (`config/get` → `hasAssist`) and, when it
 * does, sends `assist/show` instead of opening its own dialog, on `http://` and `https://` alike.
 *
 * The voice service serves it ([serveWith]) and withdraws it ([reset]); the dashboard reads [offered] when
 * it builds a page and calls [press] when the button is pressed. [offered] is true only where a voice turn
 * can run at all (the voice assistant is on and the panel has a microphone), so a panel that cannot listen
 * keeps Home Assistant's own dialog. Anything that stops one press (muted, busy, a page recording, an
 * assistant the panel does not run) answers that press instead, so pressing the button always does
 * something visible.
 *
 * Every press listens, whatever the page's `start_listening` says. Home Assistant's frontend asks a card's
 * Assist action not to listen by default, to offer typing; a wall panel is rarely typed on, and its button
 * stands in where the wake word is unreliable or awkward to say, so a press always opens the microphone.
 */
internal object DashboardAssist {
    fun interface Starter {
        fun start(): VoiceTestTrigger.Result
    }

    /** The frontend's name for the assistant its page last used, which the panel does not share. */
    const val LAST_USED = "last_used"

    /** A press named an assistant, which the panel cannot promise its turn runs. */
    const val OTHER_ASSISTANT_REASON = "the page asked for an assistant this panel's voice assistant does not run"

    @Volatile private var available: () -> Boolean = { false }
    @Volatile private var starter: Starter? = null
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** The voice service hosts the button: [offered] answers [whenOffered], a press starts [start]. */
    fun serveWith(whenOffered: () -> Boolean, start: Starter) {
        available = whenOffered
        starter = start
        changed()
    }

    /** The voice service is going away: pages built from now keep Home Assistant's own dialog. */
    fun reset() {
        available = { false }
        starter = null
        changed()
    }

    /**
     * Whether a press asking for [requested] runs on the panel. The page's last-used choice is its own memory,
     * so the panel's assistant answers it. Any assistant the page names ("preferred" or a pipeline) is declined:
     * the turn tells Panel Assistant only its wake word, which picks the pipeline from settings and a catalogue
     * the panel sees late, so the panel cannot promise the named assistant answers, and must not run another.
     */
    fun runs(requested: String?): Boolean = requested.isNullOrEmpty() || requested == LAST_USED

    /**
     * Whether the panel takes the button: its voice assistant is on, it has a microphone, and the panel's
     * own check of that microphone has not found it dead. A check still to run or running counts as usable;
     * a verdict that it is not rebuilds the page through [changed].
     */
    fun takesButton(voiceEnabled: Boolean, microphone: io.panelassistant.android.audio.MicrophoneStatus): Boolean =
        voiceEnabled && microphone.presence.offered &&
            microphone.check != io.panelassistant.android.audio.MicrophoneCheck.SILENT &&
            microphone.check != io.panelassistant.android.audio.MicrophoneCheck.NO_AUDIO

    /** A press that found a turn already running: its overlay is already on screen, so nothing more is shown. */
    fun alreadyVisible(result: VoiceTestTrigger.Result): Boolean =
        result is VoiceTestTrigger.Result.Accepted ||
            result == VoiceTestTrigger.Result.Refused(VoiceAssistantCoordinator.BUSY_REASON)

    /** Whether a page built now should hand its Assist button to the panel. */
    fun offered(): Boolean = runCatching { available() }.getOrDefault(false)

    /**
     * A press of the dashboard's Assist button: one voice turn on the assistant it asked for, listening
     * straight away. Blocking; call off the main thread.
     */
    fun press(pipelineId: String?): VoiceTestTrigger.Result {
        val start = starter ?: return VoiceTestTrigger.Result.Unavailable("the voice assistant is not running")
        return runCatching {
            if (!runs(pipelineId)) VoiceTestTrigger.Result.Refused(OTHER_ASSISTANT_REASON) else start.start()
        }.getOrElse { error -> VoiceTestTrigger.Result.Unavailable(error.javaClass.simpleName) }
    }

    /** What the panel says about a press: nothing where a turn's overlay shows, else why nothing listens. */
    fun notice(result: VoiceTestTrigger.Result): Int? = when {
        alreadyVisible(result) -> null
        result == VoiceTestTrigger.Result.Refused(OTHER_ASSISTANT_REASON) -> R.string.dashboard_assist_other_assistant
        else -> R.string.dashboard_assist_unavailable
    }

    /** What [offered] answers may have changed (a voice setting, the service starting or stopping). */
    fun changed() = listeners.forEach { runCatching { it() } }

    /** Hear [changed]; close the result to stop. */
    fun onChange(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }
}
