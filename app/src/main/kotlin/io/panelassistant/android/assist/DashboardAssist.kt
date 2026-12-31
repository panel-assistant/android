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
        fun start(pipelineId: String?): VoiceTestTrigger.Result

        /** End the exchange the card shows. Called on the main thread, so it must not block. */
        fun end() {}
    }

    /** The frontend's name for the assistant its page last used, which the panel does not share. */
    const val LAST_USED = "last_used"

    /** A press named an assistant that the current Panel Assistant session cannot select. */
    const val OTHER_ASSISTANT_REASON = "the page asked for an assistant this panel's voice assistant does not run"

    @Volatile private var available: (() -> Boolean)? = null
    @Volatile private var starter: Starter? = null
    @Volatile private var microphone: () -> Boolean = { true }
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** The voice service hosts the button: [offered] answers [whenOffered], a press starts [start]. */
    fun serveWith(whenOffered: () -> Boolean, hasMicrophone: () -> Boolean = { true }, start: Starter) {
        available = whenOffered
        microphone = hasMicrophone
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
     * Whether the panel has a microphone, so voice settings to show. The frontend asks once per page, so until
     * the voice service has said, a panel is taken to have one: a wrong yes only opens the settings page.
     */
    fun hasMicrophone(): Boolean = runCatching { microphone() }.getOrDefault(true)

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

    /**
     * Whether a page built now should hand its Assist button to the panel. A cold start draws its first page
     * long before the voice service is ready to say, so until then the answer is what it last was,
     * [remembered]. A page built on the wrong answer is loaded again when the service corrects it.
     */
    fun offered(remembered: () -> Boolean = { false }): Boolean = runCatching { (available ?: remembered)() }.getOrDefault(false)

    /** The running voice service's own answer, or null while there is none to remember. */
    fun answered(): Boolean? = if (starter == null) null else offered()

    /**
     * A press of the dashboard's Assist button: one voice turn on the assistant it asked for, listening
     * straight away. Blocking; call off the main thread.
     */
    fun press(pipelineId: String?): VoiceTestTrigger.Result {
        val start = starter ?: return VoiceTestTrigger.Result.Unavailable("the voice assistant is not running")
        return runCatching {
            start.start(pipelineId?.takeIf { it.isNotEmpty() && it != LAST_USED })
        }.getOrElse { error -> VoiceTestTrigger.Result.Unavailable(error.javaClass.simpleName) }
    }

    /** A tap on the conversation card: end the exchange it shows. */
    fun end() {
        starter?.end()
    }

    /** What the panel says about a press: nothing where a turn's overlay shows, else why nothing listens. */
    fun notice(result: VoiceTestTrigger.Result): Int? = when {
        alreadyVisible(result) -> null
        result == VoiceTestTrigger.Result.Refused(OTHER_ASSISTANT_REASON) -> R.string.dashboard_assist_cannot_choose_assistant
        else -> when ((result as? VoiceTestTrigger.Result.Refused)?.reason ?: (result as? VoiceTestTrigger.Result.Unavailable)?.reason) {
            VoiceAssistantCoordinator.MUTED_REASON -> R.string.dashboard_assist_muted
            VoiceAssistantCoordinator.PAGE_REASON -> R.string.dashboard_assist_page_using_microphone
            else -> R.string.dashboard_assist_not_started
        }
    }

    /** What [offered] answers may have changed (a voice setting, the service starting or stopping). */
    fun changed() = listeners.forEach { runCatching { it() } }

    /** Hear [changed]; close the result to stop. */
    fun onChange(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }
}
