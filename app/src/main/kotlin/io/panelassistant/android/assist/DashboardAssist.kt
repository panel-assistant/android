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

    /**
     * The assistant a panel turn runs, as Panel Assistant resolves it: the first active wake word's pipeline,
     * or Home Assistant's preferred one ([pipeline] null) where that names none or one that is gone.
     * [preferred] is Home Assistant's preferred pipeline id, null where Panel Assistant has not said.
     */
    data class Turn(val pipeline: String?, val preferred: String?, val known: Boolean = true)

    /** The frontend's name for the assistant its page last used, which the panel does not share. */
    const val LAST_USED = "last_used"

    /** The frontend's name for Home Assistant's preferred assistant. */
    const val PREFERRED = "preferred"

    /** A press named an assistant other than the one a panel turn runs. */
    const val OTHER_ASSISTANT_REASON = "the page asked for an assistant this panel's voice assistant does not run"

    @Volatile private var available: () -> Boolean = { false }
    @Volatile private var turn: () -> Turn = { Turn(null, null) }
    @Volatile private var starter: Starter? = null
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /**
     * The voice service hosts the button: [offered] answers [whenOffered], [turnRuns] says which assistant a
     * turn runs, and a press for that assistant starts [start].
     */
    fun serveWith(whenOffered: () -> Boolean, turnRuns: () -> Turn, start: Starter) {
        available = whenOffered
        turn = turnRuns
        starter = start
        changed()
    }

    /** The voice service is going away: pages built from now keep Home Assistant's own dialog. */
    fun reset() {
        available = { false }
        turn = { Turn(null, null) }
        starter = null
        changed()
    }

    /**
     * Mirrors Panel Assistant's choice of pipeline for a turn that no wake word started (`assist_satellite.py`,
     * the run's pipeline): the first active wake word's pipeline where the catalogue still lists it, else the
     * preferred one. Without a catalogue the turn is not [Turn.known]: a named pipeline may be gone, so no
     * press that names one can be matched to it.
     */
    fun turnOf(active: List<String>, pipelines: Map<String, String>, catalog: AssistPipelineCatalog?): Turn {
        val named = active.firstOrNull()?.let { pipelines[it] }.orEmpty()
        val preferred = catalog?.preferredId?.takeIf { it.isNotBlank() }
        val present = named.isNotBlank() && named != preferred && (catalog == null || catalog.pipelines.any { it.id == named })
        return Turn(named.takeIf { present }, preferred, known = catalog != null)
    }

    /**
     * Whether a press asking for [requested] gets the assistant [turn] runs. The page's last-used choice is
     * its own memory, so the panel's assistant answers it; "preferred" and a named pipeline must be the one
     * the turn runs, and a press the panel cannot match is declined rather than run on another assistant.
     * Without a catalogue only "preferred" can match, and only where no wake word names a pipeline at all.
     */
    fun runs(requested: String?, turn: Turn): Boolean {
        val asked = when (requested) {
            null, "", LAST_USED -> return true
            PREFERRED -> null
            else -> if (!turn.known) return false else requested
        }.let { if (it != null && it == turn.preferred) null else it }
        return asked == turn.pipeline
    }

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
            if (!runs(pipelineId, turn())) VoiceTestTrigger.Result.Refused(OTHER_ASSISTANT_REASON) else start.start()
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
