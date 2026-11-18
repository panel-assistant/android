package io.panelassistant.android.assist

import java.util.concurrent.CopyOnWriteArraySet

/**
 * The dashboard's own Assist button, handed to the panel's voice assistant as the Home Assistant Companion
 * app does: the frontend asks the app whether it hosts Assist (`config/get` → `hasAssist`) and, when it
 * does, sends `assist/show` instead of opening its own dialog, on `http://` and `https://` alike.
 *
 * The voice service serves it ([serveWith]) and withdraws it ([reset]); the dashboard reads [offered] when
 * it builds a page and calls [start] when the button is pressed. [offered] is true only where a voice turn
 * can run at all (the voice assistant is on and the panel has a microphone), so a panel that cannot listen
 * keeps Home Assistant's own dialog. Anything that stops one press (muted, busy, a page recording) answers
 * that press instead, so pressing the button always does something visible.
 */
internal object DashboardAssist {
    fun interface Starter {
        fun start(): VoiceTestTrigger.Result
    }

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

    /** Whether a page built now should hand its Assist button to the panel. */
    fun offered(): Boolean = runCatching { available() }.getOrDefault(false)

    /** Start one voice turn for a press of the dashboard's Assist button. Blocking; call off the main thread. */
    fun start(): VoiceTestTrigger.Result =
        starter?.let { runCatching { it.start() }.getOrElse { error -> VoiceTestTrigger.Result.Unavailable(error.javaClass.simpleName) } }
            ?: VoiceTestTrigger.Result.Unavailable("the voice assistant is not running")

    /** What [offered] answers may have changed (a voice setting, the service starting or stopping). */
    fun changed() = listeners.forEach { runCatching { it() } }

    /** Hear [changed]; close the result to stop. */
    fun onChange(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }
}
