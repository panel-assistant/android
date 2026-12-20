package io.panelassistant.android.audio

/**
 * One dashboard page's turn with the microphone, from its permission request to the moment it stops
 * recording.
 *
 * **Invariant.** While a page holds or is waiting for the microphone, the panel's own listening has
 * stepped aside ([PageMicrophoneYield.yieldToPage] answered true and [PageMicrophoneYield.resumeAfterPage]
 * has not yet been called), and every path out of that state calls `resumeAfterPage` exactly once.
 *
 * Android tells the WebView's owner when a page asks for the microphone but never when it stops using
 * it, so the end is read from the platform's list of active recordings ([recording]): once the page's
 * recorder has been seen and then stays gone for [quietMs], or never appears within [startGraceMs] of
 * the grant, the page is done and the listening resumes. The hardware has to be seen free ([idle])
 * before the grant, because before Android 10 a page's recorder cannot start while the wake word's is
 * still closing.
 *
 * Not thread-safe: the owner drives it from one thread (the dashboard's main thread), calling [tick]
 * every [POLL_MS] while [active].
 */
internal class PageMicrophoneSession(
    private val listening: () -> PageMicrophoneYield,
    private val yieldable: () -> Boolean,
    private val idle: () -> Boolean,
    private val recording: () -> Boolean,
    private val nowMs: () -> Long,
    private val idleWaitMs: Long = IDLE_WAIT_MS,
    private val startGraceMs: Long = START_GRACE_MS,
    private val quietMs: Long = QUIET_MS,
) {
    enum class Decision {
        /** Grant the page now. */
        GRANT,

        /** Keep the request open and [tick] again. */
        WAIT,

        /** Deny the page: the microphone is held by something that must not be interrupted. */
        REFUSE,

        /** Nothing for the request to do (only from [tick] while the page holds the microphone). */
        KEEP,

        /** The page has finished; the panel is listening again. */
        RELEASED,
    }

    private sealed class Phase {
        object None : Phase()
        class Waiting(val deadlineMs: Long, val yielded: PageMicrophoneYield) : Phase()
        class Granted(var grantedAtMs: Long, val yielded: PageMicrophoneYield) : Phase() {
            var seen = false
            var quietSinceMs: Long? = null
        }
    }

    private var phase: Phase = Phase.None

    /** True from an accepted request until the page is done or [end] is called. */
    val active: Boolean get() = phase !is Phase.None

    /** True while the page has been granted the microphone, as opposed to waiting for it. */
    val granted: Boolean get() = phase is Phase.Granted

    /** A page that the admission already permits asks for the microphone. */
    fun request(): Decision = when (val current = phase) {
        is Phase.Granted -> {
            // A second request from a page already recording: same turn, its grace starts again.
            current.grantedAtMs = nowMs()
            current.quietSinceMs = null
            Decision.GRANT
        }
        is Phase.Waiting -> Decision.WAIT
        Phase.None -> {
            val yielded = listening()
            if (!yieldable() || !yielded.yieldToPage()) {
                Decision.REFUSE
            } else {
                phase = Phase.Waiting(nowMs() + idleWaitMs, yielded)
                tick()
            }
        }
    }

    /** Advance on the owner's timer. */
    fun tick(): Decision = when (val current = phase) {
        Phase.None -> Decision.KEEP
        is Phase.Waiting -> when {
            idle() -> {
                phase = Phase.Granted(nowMs(), current.yielded)
                Decision.GRANT
            }
            nowMs() >= current.deadlineMs -> {
                finish(current.yielded)
                Decision.REFUSE
            }
            else -> Decision.WAIT
        }
        is Phase.Granted -> {
            val now = nowMs()
            if (recording()) {
                current.seen = true
                current.quietSinceMs = null
                Decision.KEEP
            } else if (current.seen) {
                val since = current.quietSinceMs ?: now.also { current.quietSinceMs = it }
                if (now - since >= quietMs) { finish(current.yielded); Decision.RELEASED } else Decision.KEEP
            } else if (now - current.grantedAtMs >= startGraceMs) {
                finish(current.yielded)
                Decision.RELEASED
            } else {
                Decision.KEEP
            }
        }
    }

    /**
     * The page is gone (its request was cancelled, it navigated away, its renderer died, the dashboard
     * was destroyed). Resumes the listening if this session had paused it; harmless otherwise.
     */
    fun end() {
        when (val current = phase) {
            Phase.None -> Unit
            is Phase.Waiting -> finish(current.yielded)
            is Phase.Granted -> finish(current.yielded)
        }
    }

    private fun finish(yielded: PageMicrophoneYield) {
        phase = Phase.None
        yielded.resumeAfterPage()
    }

    companion object {
        const val POLL_MS = 250L

        /** How long a request waits for the wake word's recorder to stop and release before it is refused. */
        const val IDLE_WAIT_MS = 2_000L

        /** A granted page that never starts recording within this is treated as done. */
        const val START_GRACE_MS = 10_000L

        /** A recorder gone this long has stopped, not restarted between two Assist turns. */
        const val QUIET_MS = 1_500L
    }
}
