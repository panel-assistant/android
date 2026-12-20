package io.panelassistant.android.audio

/**
 * What the panel will admit to the microphone, asked by whoever is about to hand it out.
 *
 * Three separate questions, deliberately. [webViewCaptureAllowed] is whether a dashboard page is
 * *permitted* to record at all; [yieldable] is whether everything holding the hardware right now is
 * the panel's own listening, which can step aside; [isIdle] is whether the hardware is *free*. A page
 * is granted the microphone only when it is permitted, the listening has stepped aside through
 * [pageYield], and the hardware has then been seen free.
 *
 * **The Android permission is not the opt-in.** Provisioning grants `RECORD_AUDIO` over adb because
 * a wall panel has nobody standing at it to answer a runtime dialog, so the platform permission is
 * simply present and says nothing about intent. The opt-in is the panel's "Dashboard microphone"
 * setting, on by default so the dashboard's own Assist button works out of the box on the curated
 * dashboard a panel shows, and off for an owner who would rather pages never record; the service wires it here
 * with [allowWebViewCaptureWhen]. Until the service does, the answer is a refusal, so a panel whose
 * service never started grants nothing. The permission still matters: an owner who takes it away
 * keeps the microphone off, which the grant checks separately.
 *
 * This is a seam, not a policy: it holds predicates rather than a source or a config, so the gate
 * has no dependency on how capture and its opt-in are wired up.
 */
object MicrophoneAdmission {

    /**
     * The shipped answers, each named once.
     *
     * They were written out twice — at the field and again in [reset] — until a mutation of the
     * declared default killed nothing: every test resets first, so the initializer had no assertion
     * of its own and the two copies were free to drift apart. One name, one place to change, and a
     * mutation of it is now visible to every test that asks what an unwired panel answers.
     */
    private val ALWAYS_IDLE: () -> Boolean = { true }

    /** No page may capture: the answer until the service wires the owner's setting. */
    private val REFUSE_WEB_VIEW_CAPTURE: () -> Boolean = { false }

    /** With nothing listening there is nothing to step aside; the idle check still decides. */
    private val NOTHING_TO_YIELD = object : PageMicrophoneYield {
        override fun yieldToPage(): Boolean = true
        override fun resumeAfterPage() = Unit
    }

    /**
     * Whether the shared microphone is free. Answers `true` until something points it at a real
     * [MicrophoneSource], which keeps the gate inert in a build where nothing leases the microphone.
     */
    @Volatile
    var isIdle: () -> Boolean = ALWAYS_IDLE
        private set

    /**
     * Whether everything holding the microphone is listening the panel can pause for a page: closed,
     * or held only by the wake word. A camera stream, an Assist turn or a calibration holds it in a
     * way a page must not interrupt.
     */
    @Volatile
    var yieldable: () -> Boolean = ALWAYS_IDLE
        private set

    /**
     * Whether a dashboard page may capture audio at all. Answers `false` until the service hands it
     * the owner's setting. Read [MicrophoneAdmission]'s note on why this is not the same question as
     * holding the Android permission.
     */
    @Volatile
    var webViewCaptureAllowed: () -> Boolean = REFUSE_WEB_VIEW_CAPTURE
        private set

    /** The panel's own listening, which steps aside while a page records. */
    @Volatile
    var pageYield: PageMicrophoneYield = NOTHING_TO_YIELD
        private set

    /** Answer [isIdle] and [yieldable] from a live source. */
    fun observe(source: MicrophoneSource) {
        isIdle = { source.state.value is MicState.Closed }
        yieldable = { source.state.value.onlyPausableHolders() }
    }

    /**
     * Hand the WebView opt-in decision to the feature that owns it: a real setting the owner can turn
     * off, never the mere presence of the Android permission.
     */
    fun allowWebViewCaptureWhen(predicate: () -> Boolean) {
        webViewCaptureAllowed = predicate
    }

    /** Name the listening that steps aside for a page. */
    fun yieldToPagesWith(listening: PageMicrophoneYield) {
        pageYield = listening
    }

    /** Restore the defaults: idle, nothing to yield, and no page may capture. */
    fun reset() {
        isIdle = ALWAYS_IDLE
        yieldable = ALWAYS_IDLE
        webViewCaptureAllowed = REFUSE_WEB_VIEW_CAPTURE
        pageYield = NOTHING_TO_YIELD
    }
}

/**
 * The panel's own listening, stepping aside while a dashboard page records.
 *
 * The panel has one microphone, and before Android 10 one capture at a time: while the wake word holds
 * it, a page's recorder fails to start (`NotReadableError`). So a page that is granted the microphone
 * first asks this to let go, and says when it is done.
 */
interface PageMicrophoneYield {
    /**
     * Release the microphone for a page and keep it released until [resumeAfterPage]. Returns false,
     * changing nothing, when the panel is using the microphone for something that must not be cut off
     * (an Assist turn, a microphone check, the owner's level meter). Repeating it is harmless.
     */
    fun yieldToPage(): Boolean

    /** The page has finished recording: listen again. Repeating it, or calling it unpaired, is harmless. */
    fun resumeAfterPage()
}

/** Closed, or open only for the wake word or room noise, which a page may pause; anything else holds it for real. */
internal fun MicState.onlyPausableHolders(): Boolean = when (this) {
    MicState.Closed -> true
    is MicState.Open -> holders.all { it.purpose.pausableByPage() }
    is MicState.Error -> holders.all { it.purpose.pausableByPage() }
}

private fun MicPurpose.pausableByPage() = this == MicPurpose.WAKE_WORD || this == MicPurpose.NOISE
