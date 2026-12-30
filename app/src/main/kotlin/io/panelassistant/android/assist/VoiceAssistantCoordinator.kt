package io.panelassistant.android.assist

import io.panelassistant.android.assist.wakeword.LoadedWakeWordModel
import io.panelassistant.android.assist.wakeword.SpeechGate
import io.panelassistant.android.audio.GainStage
import io.panelassistant.android.audio.MicLease
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneCheck
import io.panelassistant.android.audio.MicrophoneGain
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSelfCheck
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.audio.PageCaptureYield
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.VoiceTurn
import io.panelassistant.android.panelassistant.WakeClaim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** The voice settings the coordinator acts on, parsed once per (re)start. */
data class VoiceSettings(
    val enabled: Boolean,
    /** Wake-word model ids to arm, in order. */
    val wakeWords: List<String>,
    /** Wake-word model id to Assist pipeline id; an absent or blank value means the preferred pipeline. */
    val pipelines: Map<String, String>,
    /** Decibels of pre-amplification for the pipeline audio only; the wake-word listener never sees it. */
    val micGainDb: Int = 0,
    /** Saying "stop" ends what the panel is saying; it listens only while the wake word is armed. */
    val stopWord: Boolean = false,
) {
    companion object {
        /** Tolerant of malformed JSON: the registry validates on write, but a hand-edited store must not crash the service. */
        fun parse(
            enabled: Boolean,
            wakeWordsJson: String?,
            pipelinesJson: String?,
            micGainDb: Int = 0,
            stopWord: Boolean = false,
        ): VoiceSettings {
            val words = runCatching {
                val array = JSONArray(wakeWordsJson ?: "[]")
                (0 until array.length()).mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
            }.getOrDefault(emptyList()).distinct()
            val map = runCatching {
                val obj = JSONObject(pipelinesJson ?: "{}")
                obj.keys().asSequence().associateWith { obj.optString(it) }
            }.getOrDefault(emptyMap())
            return VoiceSettings(
                enabled,
                words,
                map,
                micGainDb.coerceIn(MicrophoneGain.MIN_DB, MicrophoneGain.MAX_DB),
                stopWord,
            )
        }
    }
}

/**
 * A wake-word activation as the coordinator sees it: which model fired, the phrase it is trained on, the
 * capture time of the frame that completed it, which measures how soon the command audio attaches, and the
 * window mean that fired it against its cutoff and how far the sound stood above the room, null where the
 * engine reports none.
 */
data class WakeWordActivation(
    val modelId: String,
    val phrase: String,
    val heardAtNs: Long = 0L,
    val probability: Float? = null,
    val cutoff: Float? = null,
    val aboveFloorDb: Float? = null,
)

/** Arms the microWakeWord engine on the bundled or imported models [load] can acquire. */
internal class MicroWakeWordEngineFactory(
    private val load: (String) -> LoadedWakeWordModel?,
    private val log: (String) -> Unit = {},
    /** The `voice_sensitivity` setting, read each time the listener is armed. */
    private val sensitivity: () -> String? = { null },
    /**
     * Loads the speech check each time the listener is armed, so each wake says whether anyone was heard
     * saying it; it returns null when the check cannot run here. Null for no speech check at all.
     */
    private val speechModel: (() -> LoadedWakeWordModel?)? = null,
    /**
     * The wake words the speech check holds when nobody was heard saying them (`voice_require_speech`), read
     * each time the listener is armed. For the others it only measures: each fire line says what it heard and
     * whether it would have held.
     */
    private val speechHolds: () -> Set<String>,
) : WakeWordEngineFactory {
    override fun create(modelIds: List<String>, onActivation: (WakeWordActivation) -> Unit): WakeWordEngine? {
        val models = ArrayList<LoadedWakeWordModel>()
        var speech: SpeechGate? = null
        try {
            modelIds.mapNotNullTo(models, load)
            if (models.isEmpty()) return null
            val holds = speechHolds().intersect(models.mapTo(HashSet()) { it.config.id })
            speechModel?.let { loadSpeech ->
                speech = loadSpeech()?.let(::SpeechGate)
                log(
                    when {
                        speech == null -> "wake word speech check unavailable; wakes fire without it"
                        holds.isNotEmpty() -> "wake word speech check armed for ${holds.sorted().joinToString(", ")}"
                        else -> "wake word speech check measuring; wakes fire without it"
                    },
                )
            }
            // What the listener received over the last 1.5 s, carried on each line below so a wake that fires
            // or falls short can be told apart from a microphone that hears the room too quietly or clipped.
            val received = VoiceLevelMeter(RECEIVED_LEVEL_FRAMES)
            fun level() = received.reading()?.describe() ?: "level unknown"
            fun speechHeard(hit: io.panelassistant.android.assist.wakeword.WakeWordHit) =
                "speech ${score(hit.speech ?: 0f)} " + (hit.speechAgoMs?.let { "heard $it ms before" } ?: "not heard") +
                    hit.speechPeak?.let { ", peak ${score(it)}" }.orEmpty() + if (hit.wouldHold) ", would hold" else ""
            val detector = io.panelassistant.android.assist.wakeword.WakeWordDetector(
                models,
                { hit ->
                    val heard = hit.speech?.let { ", ${speechHeard(hit)}" }.orEmpty()
                    log("wake word ${hit.modelId} fired at ${score(hit.probability)} (cutoff ${score(hit.cutoff)}), ${level()}$heard")
                    onActivation(
                        WakeWordActivation(
                            hit.modelId, hit.phrase, hit.timestampNs, hit.probability, hit.cutoff, received.reading()?.aboveFloorDb,
                        ),
                    )
                },
                maxActive = models.size,
                nearMiss = { id, mean -> log("wake word $id heard at ${score(mean)}, short of its cutoff, ${level()}") },
                cutoffOffset = io.panelassistant.android.assist.wakeword.WakeWordDetector.cutoffOffset(sensitivity()),
                speech = speech,
                holdWithoutSpeech = holds,
                held = { hit ->
                    log(
                        "wake word ${hit.modelId} held at ${score(hit.probability)} (cutoff ${score(hit.cutoff)}), nobody speaking, " +
                            "${level()}, ${speechHeard(hit)}",
                    )
                },
            )
            return object : WakeWordEngine {
                override fun onFrame(frame: io.panelassistant.android.audio.PcmFrame) {
                    received.onFrame(frame)
                    detector.onFrame(frame)
                }

                override fun onDropped(count: Int) = detector.onDropped(count)

                // Back from a turn: what the meter and the detector held from before it is stale.
                override fun onResumed() {
                    received.reset()
                    detector.onResumed()
                }

                override fun listenToScores(listener: io.panelassistant.android.assist.wakeword.WakeWordScoreListener?) {
                    detector.scoreListener = listener
                }

                override fun close() = detector.close()
            }
        } catch (failure: Throwable) {
            models.forEach { runCatching { it.close() } }
            speech?.let { runCatching { it.close() } }
            throw failure
        }
    }

    private companion object {
        /** 1.5 s of 10 ms frames. */
        const val RECEIVED_LEVEL_FRAMES = 150

        /** Two decimals whatever the panel's language, for the log lines a scorer reads back. */
        fun score(value: Float) = String.format(java.util.Locale.ROOT, "%.2f", value)
    }
}

/** One conversation turn as the satellite asks Home Assistant for it. */
internal data class VoiceTurnRequest(
    /** The wake word that started the conversation, which names its pipeline; null for one Home Assistant started. */
    val wakeWordId: String?,
    /** A later turn of the same conversation, where nobody said the wake word again. */
    val continued: Boolean = false,
    /** When the wake word was heard, `System.nanoTime()` base; 0 when no wake word started this turn. */
    val heardAtNs: Long = 0L,
    /** A dashboard press can choose a pipeline for every turn of its conversation. */
    val pipelineId: String? = null,
    /** Already taking command frames on the wake listener's delivery thread. */
    val verificationTurn: VoiceTurn? = null,
    /** How well this panel heard a wake word that others in the room listen for; null when it answers without asking. */
    val claim: WakeClaim? = null,
    /** With a [claim]: this panel answers, so show and sound that it listens. False when it no longer may. */
    val answer: () -> Boolean = { true },
)

/** An armed wake-word listener: a microphone consumer that reports activations until closed. */
interface WakeWordEngine : PcmConsumer, AutoCloseable {
    /** Hand every scored window mean to [listener], or stop with null; an engine without scores ignores it. */
    fun listenToScores(listener: io.panelassistant.android.assist.wakeword.WakeWordScoreListener?) {}
}

/**
 * Builds an engine for the requested bundled model ids, or returns null when no engine can run here
 * (no native library for this ABI, no bundled model, nothing requested). A null engine leaves the
 * feature in tap-to-talk mode: nothing holds the microphone until a run is asked for.
 */
fun interface WakeWordEngineFactory {
    fun create(modelIds: List<String>, onActivation: (WakeWordActivation) -> Unit): WakeWordEngine?

    companion object {
        val NONE = WakeWordEngineFactory { _, _ -> null }
    }
}

/** One conversation turn: Home Assistant runs the pipeline, the panel streams and plays. */
internal fun interface AssistRunner {
    /** [onReply] hears the reply's text as it is written, before it is spoken. */
    suspend fun run(
        request: VoiceTurnRequest,
        attachAudio: (PcmConsumer) -> AutoCloseable,
        playback: AssistPlayback,
        onReply: (String) -> Unit,
    ): AssistOutcome
}

/**
 * Panel Assistant's timer sound, sent as the announcement itself when a timer with no name rings
 * (`TIMER_FINISHED_URL` in its assist_satellite.py). A chime: it never follows adaptive volume.
 */
internal fun isTimerSound(url: String): Boolean = url.substringBefore('?').endsWith("/timer_finished.flac")

/** Something Home Assistant asked the panel to say, as the coordinator plays it. */
internal data class VoiceAnnouncement(
    val url: String,
    val preannounceUrl: String?,
    /** Listen for an answer afterwards, as for `start_conversation`. */
    val listenAfter: Boolean,
    /**
     * The stream id if Panel Assistant streams the announcement, chime and speech together; null plays
     * [preannounceUrl] and [url] as before.
     */
    val stream: String? = null,
    /** The announcement's text, when Panel Assistant sends it. */
    val text: String? = null,
    /** Called once the announcement has played, or could not be; true when the owner stopped it. */
    val done: (stopped: Boolean) -> Unit,
) {
    /**
     * A ringing timer: Panel Assistant's timer sound alone, or before a named timer's name. It plays at the
     * panel volume, never adapted, whether by URL or streamed (where the sound and the name are one stream).
     */
    val isTimer: Boolean get() = isTimerSound(url) || preannounceUrl?.let(::isTimerSound) == true
}

/**
 * Owns the voice assistant's lifecycle on the panel: arms the wake-word engine on the shared
 * microphone, turns an activation (or a tap-to-talk trigger) into one Assist pipeline run, plays the
 * reply, follows a continued conversation for a bounded number of turns, and reports the phase
 * through [VoiceStateAuthority].
 *
 * Microphone discipline: the engine holds one `WAKE_WORD` lease while idle; a run pauses that lease
 * and takes its own `ASSIST` lease so the capture never stops between the wake word and the
 * utterance. No code here blocks the calling thread; every wait is a coroutine on [scope].
 *
 * Foreground policy: the microphone foreground-service type is claimed immediately before a lease is
 * taken and released as soon as no lease remains, through [foregroundMicrophone], so the type is
 * never held over a closed device. Android 14 refuses that claim when the
 * app is in the background, so a refused claim is retried on a bounded timer rather than treated as
 * terminal, and is retried immediately by [retryStart] when the panel's own activity comes forward.
 *
 * Microphone proof: a [MicrophonePresence.PROVEN] microphone arms at once. An
 * [MicrophonePresence.UNPROVEN] one is first leased for a [MicrophoneSelfCheck], and the wake word arms
 * only when it passes; a failed check leaves the setting on and the panel reporting `error` with the
 * reason in [microphoneStatus], and runs again when voice is turned off and on, when the audio source
 * changes, or at the next start of the service.
 *
 * Owner mute: while [ownerMuted] holds, nothing here takes a microphone lease. Announcements still play,
 * but no turn listens after them, and muting is never a verdict on the microphone; see [microphoneMuteChanged].
 */
class VoiceAssistantCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val settings: () -> VoiceSettings,
    private val microphone: () -> MicrophonePresence,
    private val source: () -> MicrophoneSource?,
    private val engineFactory: WakeWordEngineFactory,
    private val runnerFactory: () -> AssistRunner,
    private val playback: AssistPlayback,
    private val foregroundMicrophone: (Boolean) -> Boolean,
    private val state: VoiceStateAuthority,
    private val foregroundRetryMs: Long = DEFAULT_FOREGROUND_RETRY_MS,
    private val maxConversationTurns: Int = DEFAULT_MAX_CONVERSATION_TURNS,
    /** Shows the room that the panel has started listening: a chime, and a ripple on screen. */
    /** Named with the wake word whose pipeline is listening; a turn without one uses the first armed. */
    private val attention: (wakeWordId: String?, chime: Boolean) -> Unit = { _, _ -> },
    /** Told whenever [microphoneStatus] changes, so Home Assistant and Configure can say why. */
    private val onMicrophoneStatus: () -> Unit = {},
    private val checkTimeoutMs: Long = MicrophoneSelfCheck.TIMEOUT_MS,
    /**
     * The microphone is muted, by the owner's setting or by Android; [microphoneMuteChanged] is called when
     * either changes.
     */
    private val muted: () -> Boolean = { false },
    /**
     * The owner's own microphone mute, part of [muted]. Unlike Android's, it closes the panel's capture: the
     * wake word is disarmed and nothing here listens until it is turned off.
     */
    private val ownerMuted: () -> Boolean = { false },
    /** A fresh stop-word model for one run, or null where none can run. */
    private val stopWordModel: () -> LoadedWakeWordModel? = { null },
    private val log: (String) -> Unit = {},
    /** How long the owner's level meter holds the microphone after the browser's last heartbeat. */
    private val levelLeaseMs: Long = DEFAULT_LEVEL_LEASE_MS,
    /** How long one wake-word test listens. */
    private val wakeTestMs: Long = DEFAULT_WAKE_TEST_MS,
    /** Wall-clock milliseconds, for when the last command ended. */
    private val clock: () -> Long = System::currentTimeMillis,
    private val supportsPipelineSelection: () -> Boolean = { false },
    /** Keeps the sound of each wake that starts a conversation, while the owner collects wake clips. */
    private val wakeClips: WakeClips? = null,
    private val voice: PanelAssistantVoice? = null,
    /** True when platform AEC is armed on the active capture session; when false, local playback gates wake-word capture. */
    private val platformAecArmed: () -> Boolean = { false },
    /** Authoritative local playback activity (media or announcements), read lock-free by the wake-word gate. */
    private val playbackActive: () -> Boolean = { false },
) : AutoCloseable, VoiceDiagnosticsControl, PageCaptureYield {

    private val lock = Any()
    private var armed = false
    private var engine: WakeWordEngine? = null
    private var wakeLease: MicLease? = null
    private var clipTap: WakeClips.Tap? = null

    /** Watches [wakeLease]'s consumer for the resume that follows a paused turn; one per armed listener. */
    private var resumeWatch: ResumeWatch? = null
    private var runJob: Job? = null
    private class AnnouncementRequest(val announcement: VoiceAnnouncement) {
        val stopped = AtomicBoolean(false)
    }

    // Register on receipt, before a coroutine can suspend waiting for the previous run to drain.
    private var pendingAnnouncement: AnnouncementRequest? = null
    private var activeAnnouncement: AnnouncementRequest? = null
    private var retryJob: Job? = null
    private var foregroundClaimed = false
    private val closed = AtomicBoolean(false)

    // The capture check of an unproven microphone: the source it judged, its verdict, and the job still
    // capturing, if any. A new source object (another audio source) is a new microphone to check.
    private var checkedSource: MicrophoneSource? = null
    private var check = MicrophoneCheck.NOT_RUN
    private var checkDetail: String? = null
    private var checkJob: Job? = null

    // Bumped whenever the listener is replaced or torn down. A callback carries the generation it was
    // armed with, so a hit delivered by an engine that has since been closed or replaced is refused
    // instead of starting a run for a listener the panel no longer has.
    private var engineGeneration = 0L

    // Settings that arrived while a run was in flight. Reconfiguring underneath a run would close the
    // paused wake lease and open an unpaused one alongside the run's own, putting two consumers on one
    // capture; the run's teardown applies this instead.
    private var pendingReconfigure = false

    // Dashboard pages recording (or about to): while any is, the listener stays disarmed and nothing here
    // opens the microphone. Every arming path goes through armEngineLocked, which is where this is
    // honoured, so a settings change, a retry or the source coming free cannot re-arm underneath a page.
    // A count, not a flag: a replaced dashboard's page may still be finishing while the new one asks.
    private var pageHolds = 0
    private val pageHeld: Boolean get() = pageHolds > 0

    // The owner's mute has kept the listener down, so turning it off must arm again. Android's mute never
    // disarms, which is how its changes are told apart from the owner's.
    private var ownerMuteHeld = false

    // The owner's diagnostics: one browser session at a time owns the level meter and the wake-word test.
    private var diagnosticsSession: String? = null
    private var levelMeter: VoiceLevelMeter? = null
    private var levelLease: io.panelassistant.android.audio.MicLease? = null
    private var levelDeadlineNs = 0L
    private var levelJob: Job? = null
    private var wakeTest: WakeTest? = null
    private var wakeTestJob: Job? = null
    private var lastWakeTest = WakeTestReading.IDLE
    // In memory only, for the owner: never in /diag, a log or a backup, and gone when voice is turned off.
    private var lastCommand: LastCommand? = null
    private var lastAudio: CommandAudio? = null

    /** The run in progress still waits to hear whether this panel answers its wake word. */
    private var undecided = false

    // True from the moment a run is admitted until its capture attachment has been closed. The
    // microphone foreground-service type must outlive that attachment: dropping it while the run is
    // still unwinding tells the platform the microphone is closed while it is still being read.
    // A run occupies the coordinator from admission until its own cleanup has finished, cancellation
    // included. Only the run that set this clears it, and nothing else is admitted meanwhile: one
    // owner at a time is what makes the shared microphone claim, the phase the panel reports and the
    // capture attachment unambiguous, without any of them needing to be reasoned about separately.

    /** True while the wake-word engine holds the microphone. */
    val listening: Boolean get() = synchronized(lock) { wakeLease != null }

    /** True while a pipeline run is in flight. */
    val running: Boolean get() = synchronized(lock) { runJob != null }

    /**
     * The microphone as every surface reports it; the check is reported only for an unproven one, and
     * never while it is muted, when silence is the owner's choice rather than a verdict on the hardware.
     */
    fun microphoneStatus(): MicrophoneStatus {
        val presence = microphone()
        if (presence == MicrophonePresence.ABSENT) return MicrophoneStatus(presence)
        if (muted()) return MicrophoneStatus(presence, muted = true)
        if (presence != MicrophonePresence.UNPROVEN) return MicrophoneStatus(presence)
        return synchronized(lock) { MicrophoneStatus(presence, check, checkDetail) }
    }

    /**
     * The mute changed, the owner's or Android's; safe to call more than once for one change.
     *
     * The owner's mute closes the panel's own capture and keeps it closed: the level meter ends, a check in
     * progress is abandoned (a passed one stands), the wake word is disarmed, and a turn still listening is
     * cancelled, while a reply already being spoken finishes and no turn follows it. Turning it off arms
     * again, without checking a microphone whose check passed.
     *
     * Android's mute leaves the wake word armed, to hear again on unmute. It abandons an unproven
     * microphone's check and any failed verdict, which would only have measured the mute; unmuting checks
     * it again, so voice listens once it passes.
     */
    fun microphoneMuteChanged() {
        if (closed.get()) return
        if (ownerMuted()) {
            val listeningRun = synchronized(lock) {
                ownerMuteHeld = true
                endDiagnosticsLocked()
                // Disarmed before the check is abandoned, so the cancelled check's own cleanup, which closes
                // its lease, is what lets the foreground claim go.
                disarmLocked()
                if (check != MicrophoneCheck.PASSED) abandonCheckLocked()
                if (armed && runJob == null) state.set(VoiceState.IDLE)
                // A turn sets LISTENING under this lock, so a turn starting now is either seen here or refused.
                // One still waiting to hear which panel answers gives way to the others.
                runJob?.takeIf { undecided || state.current() == VoiceState.LISTENING }
            }
            listeningRun?.cancel()
            return
        }
        val rearm = synchronized(lock) {
            ownerMuteHeld.also { ownerMuteHeld = false } && armed
        }
        if (rearm) {
            // Arming loads the wake-word model, so it runs on the coordinator's scope, never on the caller's thread.
            scope.launch { if (!closed.get()) start() }
            return
        }
        val recheck = synchronized(lock) {
            if (!armed || microphone() != MicrophonePresence.UNPROVEN) {
                false
            } else if (muted()) {
                // A passed check stands: the wake word stays armed and hears again on unmute.
                if (check != MicrophoneCheck.PASSED) {
                    abandonCheckLocked()
                    state.set(VoiceState.IDLE)
                }
                false
            } else {
                // During a run, start() leaves the check for the run's end.
                check != MicrophoneCheck.PASSED
            }
        }
        if (recheck) start()
    }

    /**
     * Apply the current settings: arm when enabled on a panel offering a microphone, otherwise stand
     * down. Safe to call repeatedly; a settings change is applied by calling it again.
     */
    fun start() {
        if (closed.get()) return
        val current = settings()
        if (!current.enabled || !microphone().offered) {
            stop()
            return
        }
        synchronized(lock) {
            armed = true
            if (runJob != null) {
                // Apply it when the run drains, not underneath it.
                pendingReconfigure = true
                return
            }
            disarmLocked()
            armEngineLocked(current)
        }
    }

    /** Retry a start that the platform refused, for a caller that knows the app just came forward. */
    fun retryStart() {
        val shouldRetry = synchronized(lock) { armed && wakeLease == null && engine == null && runJob == null }
        if (shouldRetry) start()
    }

    /** Stand down: cancel any run, release the microphone, drop the foreground claim, report `off`. */
    fun stop() {
        val job: Job?
        synchronized(lock) {
            armed = false
            retryJob?.cancel()
            retryJob = null
            // Deliberately not cleared here. The run clears it when its cleanup has drained, so a
            // replacement cannot be admitted alongside a run that is still holding capture.
            job = runJob
            checkJob?.cancel()
            checkedSource = null
            setCheckLocked(MicrophoneCheck.NOT_RUN, null)
            endDiagnosticsLocked()
            lastWakeTest = WakeTestReading.IDLE
            lastCommand = null
            lastAudio = null
            disarmLocked()
        }
        job?.cancel()
        state.set(VoiceState.OFF)
    }

    /**
     * The media player's Stop ends the playing announcement and withdraws any announcement waiting
     * to play. Both are reported stopped, and neither opens a follow-up microphone.
     */
    fun ownerStopped() {
        val pending = synchronized(lock) {
            pendingAnnouncement.also {
                pendingAnnouncement = null
                val run = runJob
                val active = activeAnnouncement
                if (run != null && active != null) {
                    stopHeard(run, active.stopped)
                    active.announcement.stream?.let(playback::retireStream)
                }
            }
        }
        pending?.finishPending(stopped = true)
    }

    /** The Stop Assist gesture: end the turn, announcement or timer under way, and withdraw a waiting announcement. */
    internal fun stopAssist() {
        ownerStopped()
        synchronized(lock) { runJob?.let { stopHeard(it, AtomicBoolean()) } }
    }

    /** The run whose exchange the card shows. Outside the lock, so a tap can name it from the main thread. */
    @Volatile private var conversing: Job? = null

    /**
     * The owner tapped the card. Names its exchange now and answers the work that ends it, as the stop word does,
     * whatever its phase. That work waits for the lock, and by then the panel may be saying something else, which
     * it leaves alone.
     */
    internal fun endTurn(): () -> Unit {
        val run = conversing
        return { if (run != null) stopHeard(run, AtomicBoolean()) }
    }

    /** Press-to-talk: start one run with the panel's existing pipeline selection. */
    fun trigger(): VoiceTestTrigger.Result = trigger(pipelineId = null)

    internal fun triggerDashboardAssist(pipelineId: String?): VoiceTestTrigger.Result {
        if (pipelineId != null && !supportsPipelineSelection()) {
            return VoiceTestTrigger.Result.Refused(DashboardAssist.OTHER_ASSISTANT_REASON)
        }
        return trigger(pipelineId)
    }

    private fun trigger(pipelineId: String?): VoiceTestTrigger.Result {
        if (closed.get()) return VoiceTestTrigger.Result.Unavailable("voice assistant is shut down")
        val current = settings()
        if (!current.enabled) return VoiceTestTrigger.Result.Refused("voice assistant is disabled")
        val status = microphoneStatus()
        if (!status.presence.offered) return VoiceTestTrigger.Result.Unavailable("this panel has no microphone")
        if (status.muted) return VoiceTestTrigger.Result.Unavailable(MUTED_REASON)
        if (synchronized(lock) { pageHeld }) return VoiceTestTrigger.Result.Refused(PAGE_REASON)
        when (status.check) {
            MicrophoneCheck.RUNNING -> return VoiceTestTrigger.Result.Refused("the panel is still checking its microphone")
            MicrophoneCheck.SILENT -> return VoiceTestTrigger.Result.Unavailable(SILENT_REASON)
            MicrophoneCheck.NO_AUDIO -> return VoiceTestTrigger.Result.Unavailable(NO_AUDIO_REASON)
            else -> Unit
        }
        return when (beginRun(activation = null, current, generation = null, pipelineId = pipelineId)) {
            RunAdmission.STARTED -> VoiceTestTrigger.Result.Accepted
            RunAdmission.BUSY -> VoiceTestTrigger.Result.Refused(BUSY_REASON)
            // The platform refused the microphone foreground service, which on recent Android happens
            // whenever the panel asks from the background. Saying "busy" would send the operator
            // looking for a run that does not exist. It says to try again rather than promising a
            // retry: nothing here retains the request, and no wake-word listener ships to rearm it.
            RunAdmission.FOREGROUND_REFUSED ->
                VoiceTestTrigger.Result.Unavailable("the panel could not claim the microphone; bring the dashboard forward and try again")
            RunAdmission.NOT_ELIGIBLE -> VoiceTestTrigger.Result.Refused("the voice assistant is not listening")
        }
    }

    /**
     * A dashboard page wants the microphone: let go of it unless a turn, a microphone check or the owner's
     * level meter is using it, which a page must not cut off. The wake word stays disarmed until
     * [resumeAfterPage]; the hardware closes once its lease is the last one released.
     */
    override fun yieldToPage(): Boolean {
        synchronized(lock) {
            if (closed.get()) return true
            if (runJob != null || checkJob != null || levelLease != null) return false
            pageHolds += 1
            if (wakeLease != null || engine != null) {
                endWakeTestLocked()
                disarmLocked()
                log("voice: wake word paused for a dashboard page")
            }
            if (armed) state.set(VoiceState.IDLE)
        }
        return true
    }

    /** As [yieldToPage], for a broadcast spoken at this panel, which also waits its turn behind a page that is recording. */
    fun yieldToBroadcast(): Boolean = synchronized(lock) { !pageHeld && yieldToPage() }

    /**
     * The page has stopped recording: once no page holds the microphone, arm again from the settings now
     * current. Arming loads the wake-word model, so it runs on the coordinator's scope, never on the
     * dashboard's main thread that calls this.
     */
    override fun resumeAfterPage() {
        val rearm = synchronized(lock) {
            if (pageHolds == 0) return
            pageHolds -= 1
            pageHolds == 0 && armed
        }
        if (rearm) {
            log("voice: wake word resumed after a dashboard page")
            scope.launch { if (!closed.get()) start() }
        }
    }

    /** Why a run was or was not admitted; the press-to-talk caller reports each of these differently. */
    private enum class RunAdmission { STARTED, BUSY, FOREGROUND_REFUSED, NOT_ELIGIBLE }

    /**
     * Cancels this feature and waits within [timeoutMs] for its run to release its capture lease.
     * The service separately drains the shared source after every feature has stopped.
     */
    fun shutdown(timeoutMs: Long): Boolean {
        if (!closed.compareAndSet(false, true)) return true
        // The run and a capture check each hold a lease until their own cleanup has run.
        val (jobs, pending) = synchronized(lock) {
            (listOfNotNull(runJob, checkJob) to pendingAnnouncement).also { pendingAnnouncement = null }
        }
        pending?.finishPending(stopped = false)
        stop()
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        val drained = jobs.isEmpty() || runBlocking {
            withTimeoutOrNull(remainingMs(deadline)) { jobs.forEach { it.join() } } != null
        }
        // The service owns the source. Only this feature's wake-word/Assist leases are ours to
        // release; a camera STREAM lease must survive a voice restart or stand-down.
        return drained
    }

    private fun remainingMs(deadlineNanos: Long): Long =
        ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)

    override fun close() {
        shutdown(DEFAULT_CLOSE_TIMEOUT_MS)
    }

    /** A hit from the listener armed at [generation]; refused once that listener has been replaced. */
    private fun onActivation(generation: Long, activation: WakeWordActivation) {
        // The owner is testing the wake word: count the hit instead of starting a run for it.
        val (swallowed, tap) = synchronized(lock) {
            val test = wakeTest
            if (test != null && generation == engineGeneration) test.fired += 1
            (test != null) to clipTap.takeIf { generation == engineGeneration }
        }
        if (swallowed) return
        // Taken here, on the capture thread inside the hit's frame, and kept only if the hit starts a run.
        val clip = tap?.take(activation)
        beginRun(activation, settings(), generation, clip = clip)
    }

    /** A media player announcement Panel Assistant streams: played like a satellite announcement, wake word paused. */
    internal fun announceStreamedMedia(url: String, stream: String): Boolean =
        queueAnnouncement(VoiceAnnouncement(url, null, listenAfter = false, done = {}, stream = stream))

    /**
     * Play what Home Assistant asked the panel to say, replacing whatever it was saying or hearing: Home
     * Assistant has already ended that pipeline. The wake-word listener is paused for the playback, so the
     * panel never wakes itself; with [VoiceAnnouncement.listenAfter] a turn follows, as after a wake word.
     */
    internal fun announce(announcement: VoiceAnnouncement) {
        if (!queueAnnouncement(announcement)) announcement.done(false)
    }

    private fun queueAnnouncement(announcement: VoiceAnnouncement): Boolean {
        val request = AnnouncementRequest(announcement)
        val displaced = synchronized(lock) {
            if (closed.get()) return false
            pendingAnnouncement.also { pendingAnnouncement = request }
        }
        displaced?.finishPending(stopped = false)
        scope.launch {
            repeat(ANNOUNCE_ADMISSION_ATTEMPTS) {
                val previous = synchronized(lock) {
                    if (pendingAnnouncement !== request) return@launch
                    runJob
                }
                previous?.cancelAndJoin()
                when (beginRun(activation = null, settings(), null, request)) {
                    RunAdmission.STARTED -> return@launch
                    RunAdmission.BUSY -> Unit
                    else -> return@launch
                }
            }
        }.invokeOnCompletion {
            val stillPending = synchronized(lock) {
                (pendingAnnouncement === request).also { if (it) pendingAnnouncement = null }
            }
            if (stillPending) request.finishPending(stopped = false)
        }
        return true
    }

    private fun AnnouncementRequest.finishPending(stopped: Boolean) {
        announcement.stream?.let(playback::retireStream)
        announcement.done(stopped)
    }

    private fun finishActiveAnnouncement(request: AnnouncementRequest, retire: Boolean) {
        synchronized(lock) { if (activeAnnouncement !== request) return }
        try {
            if (retire) request.announcement.stream?.let(playback::retireStream)
            request.announcement.done(request.stopped.get())
        } finally {
            synchronized(lock) { activeAnnouncement = null }
        }
    }

    /**
     * Returns false when the run was refused: one is already in flight, the coordinator has stood
     * down or shut down, the setting is off, or the caller belongs to a superseded listener. The
     * admission decision is taken inside the lock so a callback cannot pass a check that a concurrent
     * stop has already invalidated.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun beginRun(
        activation: WakeWordActivation?,
        current: VoiceSettings,
        generation: Long?,
        request: AnnouncementRequest? = null,
        pipelineId: String? = null,
        clip: WakeClipTake? = null,
    ): RunAdmission {
        // Playing an announcement needs no microphone; listening afterwards does, and an announcement
        // still plays where the microphone has not proven itself.
        val announcement = request?.announcement
        val usable = microphoneStatus().usable
        if (announcement == null && !usable) return RunAdmission.NOT_ELIGIBLE
        var listens = announcement == null || (announcement.listenAfter && usable)
        val mic = obtainSource()
        if (listens && mic == null) return RunAdmission.NOT_ELIGIBLE
        val registered = CompletableDeferred<Unit>()
        synchronized(lock) {
            if (closed.get()) return RunAdmission.NOT_ELIGIBLE
            if (request != null && pendingAnnouncement !== request) return RunAdmission.NOT_ELIGIBLE
            if (runJob != null) return RunAdmission.BUSY
            if (generation != null && (generation != engineGeneration || !armed)) return RunAdmission.NOT_ELIGIBLE
            // A hit scored from audio heard before the last turn, which the listener has not yet been told
            // ended, is a leftover of that turn rather than a new wake.
            if (generation != null && resumeWatch?.behind == true) {
                log("wake word hit from audio heard before the last turn ended; ignored")
                return RunAdmission.NOT_ELIGIBLE
            }
            if (listens && !current.enabled) return RunAdmission.NOT_ELIGIBLE
            if (pageHeld || ownerMuted()) {
                // A page is recording, or the owner has muted the microphone: an announcement still plays,
                // but nothing here listens.
                if (announcement == null) return RunAdmission.NOT_ELIGIBLE
                listens = false
            }
            if (listens && !claimForegroundLocked()) {
                state.set(VoiceState.ERROR)
                return RunAdmission.FOREGROUND_REFUSED
            }
            // The stop word needs the microphone while nothing else hears it; the wake word's lease is what
            // holds the panel's claim to it, so a panel not listening for its wake word has no stop word.
            val hearsStop = current.stopWord && wakeLease != null && mic != null
            // The detector fires inside the final pre-roll frame. Keep its queue, including any frames
            // already captured behind that one, and switch its single consumer before this callback returns.
            val claim = activation?.takeIf { voice != null && it.modelId in voice.sharedWakeWords }
                ?.let { WakeClaim(it.aboveFloorDb ?: 0f, it.probability ?: 0f) }
            undecided = claim != null
            // The next command starts here: a verified one is captured from this line on, before its run begins.
            // One another panel may answer is not yet this panel's.
            if (request == null && claim == null) lastAudio = null
            val verification = activation?.let { resumeWatch?.beginVerification(it, current.micGainDb, claim) }
            if (verification == null) {
                wakeLease?.pause()
            } else {
                resumeWatch?.command = GainStage(verification, current.micGainDb)
            }
            // After the pause: a resume the listener hears late, from before this turn, cannot clear it.
            if (wakeLease != null) resumeWatch?.behind = true
            if (request != null) {
                pendingAnnouncement = null
                activeAnnouncement = request
            }
            // Even if Stop cancels before dispatch, the admitted run must release its seat and report.
            runJob = scope.launch(start = CoroutineStart.ATOMIC) {
                var failed = false
                var commandFollowed = false
                var stop: StopWord? = null
                val stopped = request?.stopped ?: AtomicBoolean(false)
                try {
                    withContext(NonCancellable) { registered.await() }
                    coroutineContext.ensureActive()
                    // Not taken once the owner has muted; one taken before stays for the reply, its capture held shut.
                    stop = if (hearsStop && mic != null && !ownerMuted()) stopWord(mic, coroutineContext.job, stopped) else null
                    val speaker = stop?.let { heardBy(it.listener) } ?: playback
                    if (request != null) {
                        val accepted = request.announcement
                        accepted.text?.let { stop?.listener?.reply(it) }
                        state.set(VoiceState.RESPONDING)
                        val played = runCatching {
                            coroutineContext.ensureActive()
                            val stream = accepted.stream
                            if (stream != null) {
                                // Panel Assistant's end decides whether to listen, within what the event allowed.
                                val played = if (accepted.isTimer) speaker.playStreamChime(stream) else speaker.playStream(stream)
                                if (!played) listens = false
                            } else {
                                // The chime follows its announcement's volume (maintainer, 2026-12-05: "Chime follows
                                // the announcement volume"), as it must when streamed with the speech; a timer does not.
                                accepted.preannounceUrl?.let { if (accepted.isTimer) speaker.playChime(it) else speaker.play(it) }
                                coroutineContext.ensureActive()
                                if (accepted.isTimer) speaker.playChime(accepted.url) else speaker.play(accepted.url)
                            }
                        }
                        finishActiveAnnouncement(request, retire = played.isFailure)
                        if (accepted.stream != null && played.isFailure) listens = false
                        played.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    }
                    if (listens && mic != null) {
                        // An announcement stopped as it ended must not go on to listen.
                        coroutineContext.ensureActive()
                        failed = !converse(mic, activation, current, speaker, stop?.listener, pipelineId, verification, claim) { turn ->
                            if (!turn.heard.isNullOrBlank()) commandFollowed = true
                        }
                    }
                } finally {
                    try {
                        // Also covers cancellation before the runner can take ownership of the turn.
                        verification?.close()
                        stop?.close()
                    } finally {
                        try {
                            if (request != null) finishActiveAnnouncement(request, retire = true)
                        } finally {
                            try {
                                if (clip != null) wakeClips?.finished(clip, commandFollowed)
                            } finally {
                                finishRun(failed)
                            }
                        }
                    }
                }
            }
        }
        registered.complete(Unit)
        return RunAdmission.STARTED
    }

    private fun finishRun(failed: Boolean) {
        synchronized(lock) {
            // This run owns the shared state until its cleanup drains.
            runJob = null
            undecided = false
            if (pendingReconfigure) {
                pendingReconfigure = false
                // The run's foreground claim carries over to the listener it arms; it is released below if unused.
                disarmLocked(keepForeground = true)
                if (armed) armEngineLocked(settings())
            }
            val lease = wakeLease
            // A failure stays visible as `error` until the next run replaces it.
            val rest = if (failed) VoiceState.ERROR else VoiceState.IDLE
            if (lease != null) {
                // Even a verified turn cancelled before attachment must deliver a resume before scoring again.
                if (resumeWatch?.command != null) lease.pause()
                lease.resume()
                state.set(rest)
            } else {
                // A capture check still running holds the claim; its own completion arms or releases it.
                if (levelLease == null && checkJob == null) releaseForegroundLocked()
                state.set(if (armed) rest else VoiceState.OFF)
            }
        }
    }

    /**
     * The wake listener as its lease delivers to it. [behind] is set once a turn has paused the lease and cleared once
     * the listener has heard the resume, so a frame the delivery thread took before the pause, and scores after
     * the turn has already ended, cannot start a run of its own.
     */
    private inner class ResumeWatch(
        private val listener: PcmConsumer,
        private val tap: WakeClips.Tap?,
    ) : PcmConsumer by listener {
        @Volatile var behind = false
        @Volatile var command: PcmConsumer? = null
        private var playbackGated = false
        private var request: PanelAssistantVoice.Verification? = null

        fun beginVerification(hit: WakeWordActivation, gainDb: Int, claim: WakeClaim?): VoiceTurn? {
            val grant = request ?: return null
            if (grant.phrases[hit.modelId] != hit.phrase) return null
            val samples = tap?.preRoll(gainDb) ?: return null
            return voice?.begin(hit.modelId, continued = false, preRoll = samples, requestedBy = grant, claim = claim)
        }

        override fun onFrame(frame: io.panelassistant.android.audio.PcmFrame) {
            command?.let { return it.onFrame(frame) }
            val current = voice?.verification
            if (tap != null && current !== request) {
                // A new request starts after the recorder's unread audio and the delivery queue.
                // The lease already enforces that boundary on resume, including resampler history.
                if (current != null) {
                    synchronized(lock) {
                        if (resumeWatch !== this || behind || wakeLease == null) return
                        wakeLease?.pause()
                        wakeLease?.resume()
                    }
                }
                request = current
                tap.verifying = current != null
                if (current != null) return
            }
            if (playbackActive() && !platformAecArmed()) {
                playbackGated = true
                return
            }
            if (playbackGated) {
                playbackGated = false
                listener.onResumed()
            }
            listener.onFrame(frame)
        }

        override fun onResumed() {
            try {
                command = null
                playbackGated = false
                listener.onResumed()
            } finally {
                behind = false
            }
        }
    }

    /** The stop word for one run, heard from its start: it cancels [run] and silences what [run] is playing. */
    private inner class StopWord(
        mic: MicrophoneSource,
        model: LoadedWakeWordModel,
        run: Job,
        stopped: AtomicBoolean,
    ) : AutoCloseable {
        val listener = StopWordListener(model, state::current, onStop = { stopHeard(run, stopped) }, log)
        private val lease = mic.lease(MicPurpose.WAKE_WORD, consumer = listener)

        override fun close() {
            lease.close()
            listener.close()
        }
    }

    private fun stopWord(mic: MicrophoneSource, run: Job, stopped: AtomicBoolean): StopWord? =
        stopWordModel()?.let { StopWord(mic, it, run, stopped) }

    /** [playback] as one run uses it, with the stop word told each time a sound starts. */
    private fun heardBy(stop: StopWordListener) = object : AssistPlayback {
        override suspend fun play(url: String) {
            stop.playbackStarted()
            playback.play(url)
        }

        override suspend fun playStream(streamId: String): Boolean {
            stop.playbackStarted()
            return playback.playStream(streamId)
        }

        override suspend fun playChime(url: String) {
            stop.playbackStarted()
            playback.playChime(url)
        }

        override suspend fun playStreamChime(streamId: String): Boolean {
            stop.playbackStarted()
            return playback.playStreamChime(streamId)
        }

        override fun silence() = playback.silence()
    }

    /**
     * The owner said stop. Mark [run] stopped before cancelling it and silencing its sound. The run's
     * cleanup cancels the Home Assistant pipeline and gives back the microphone and panel media.
     */
    private fun stopHeard(run: Job, stopped: AtomicBoolean) {
        // Under the lock, so no later run can have been admitted and started a sound of its own. Cancelled
        // first, so a run that sees its sound end already knows it was stopped, not finished.
        synchronized(lock) {
            if (runJob !== run) return
            stopped.set(true)
            run.cancel()
            playback.silence()
        }
    }

    /** Returns false when the exchange ended in a reportable error. */
    private suspend fun converse(
        mic: MicrophoneSource,
        activation: WakeWordActivation?,
        current: VoiceSettings,
        speaker: AssistPlayback,
        stop: StopWordListener?,
        pipelineId: String?,
        verification: VoiceTurn?,
        claim: WakeClaim?,
        /** Hears the first turn's record, the one the wake word started. */
        onFirstTurn: (VoiceTurnRecord) -> Unit = {},
    ): Boolean {
        var request = VoiceTurnRequest(
            activation?.modelId, heardAtNs = activation?.heardAtNs ?: 0L, pipelineId = pipelineId,
            verificationTurn = verification, claim = claim,
        )
        var turns = 0
        var answering = false

        // The owner's mute ends the conversation before its next turn, and before the cue, which would
        // promise a listen that does not come.
        fun answer(): Boolean {
            if (ownerMuted()) return false
            // Cued first, so the listening tint that the state change raises already has this pipeline's colour.
            attention(request.wakeWordId ?: current.wakeWords.firstOrNull(), request.verificationTurn == null)
            synchronized(lock) {
                // Again with the phase, which a mute arriving now reads to cancel a listening turn.
                if (ownerMuted()) return false
                lastAudio = null
                undecided = false
                state.set(VoiceState.LISTENING)
            }
            answering = true
            return true
        }
        while (true) {
            conversing = currentCoroutineContext().job
            if (request.claim == null && !answer()) return true
            val outcome = runnerFactory().run(
                if (request.claim == null) request else request.copy(answer = ::answer),
                // Closing the attachment is the panel's own signal that it has stopped listening and is
                // waiting on Home Assistant, which is the only phase boundary observable from here.
                attachAudio = { consumer ->
                    val lease = if (request.verificationTurn != null) {
                        AutoCloseable { synchronized(lock) { wakeLease?.pause() } }
                    } else {
                        mic.lease(MicPurpose.ASSIST, consumer = GainStage(consumer, current.micGainDb))
                    }
                    AutoCloseable {
                        lease.close()
                        if (answering) state.set(VoiceState.PROCESSING)
                    }
                },
                playback = speaker,
                onReply = { text -> stop?.reply(text) },
            )
            outcome.turn?.let {
                if (turns == 0) onFirstTurn(it)
                record(request, activation, it, outcome.audio)
            }
            val error = outcome.error
            if (error != null) return error.silent
            turns += 1
            if (!outcome.continueConversation || turns >= maxConversationTurns) return true
            request = request.copy(continued = true, heardAtNs = 0L, verificationTurn = null, claim = null)
        }
    }

    private fun obtainSource(): MicrophoneSource? = source()

    /** Keep [turn] as the last command, while voice is still on; the wake score belongs to the turn it woke. */
    private fun record(request: VoiceTurnRequest, activation: WakeWordActivation?, turn: VoiceTurnRecord, audio: ByteArray?) {
        val woke = activation?.takeIf { !request.continued }
        synchronized(lock) {
            if (!armed) return
            val at = clock()
            lastAudio = audio?.takeIf { it.isNotEmpty() }?.let { CommandAudio(at, it) }
            lastCommand = LastCommand(
                at = at,
                wakeWord = request.wakeWordId,
                wakeScore = woke?.probability,
                heard = turn.heard,
                reply = turn.reply,
                outcome = turn.outcome,
                code = turn.code,
                listenMs = turn.listenMs,
            )
        }
    }

    /** The live scores of one wake-word test, fed from the capture thread. */
    private inner class WakeTest(val endsAtNs: Long) : io.panelassistant.android.assist.wakeword.WakeWordScoreListener {
        @Volatile var model: String? = null
        @Volatile var peak: Float? = null
        @Volatile var cutoff: Float? = null
        var fired = 0

        override fun onScore(modelId: String, mean: Float, cutoff: Float) {
            val best = peak
            if (best == null || mean > best) {
                model = modelId
                this.cutoff = cutoff
                peak = mean
            } else if (model == modelId) {
                this.cutoff = cutoff
            }
        }

        fun reading(state: String, nowNs: Long) = WakeTestReading(
            state = state,
            model = model ?: settings().wakeWords.firstOrNull(),
            peak = peak,
            cutoff = cutoff,
            fired = fired,
            remainingMs = if (state == "running") ((endsAtNs - nowNs) / 1_000_000L).coerceAtLeast(0L) else 0L,
        )
    }

    override fun diagnostics(): VoiceDiagnosticsSnapshot = synchronized(lock) {
        VoiceDiagnosticsSnapshot(
            session = diagnosticsSession,
            // Silence until the first frame, so a held meter always reads as held.
            level = levelMeter?.let { meter ->
                meter.reading() ?: VoiceLevel(VoiceLevelMeter.SILENCE_DBFS, VoiceLevelMeter.SILENCE_DBFS, VoiceLevelMeter.SILENCE_DBFS, 0)
            },
            wakeTest = wakeTest?.reading("running", System.nanoTime()) ?: lastWakeTest,
            lastCommand = lastCommand,
            lastCommandAudio = lastAudio != null,
        )
    }

    override fun commandAudio(): CommandAudio? = synchronized(lock) { lastAudio }

    override fun diagnosticsAction(action: String, sessionId: String): String? {
        if (closed.get()) return "voice assistant is shut down"
        if (sessionId.isBlank()) return "a session is required"
        val current = settings()
        synchronized(lock) {
            val owner = diagnosticsSession
            val owned = owner == sessionId
            if (owner != null && !owned && (levelLease != null || wakeTest != null)) {
                return OTHER_SESSION_REASON
            }
            when (action) {
                VoiceDiagnosticsControl.ACTION_STOP -> {
                    if (owned) endDiagnosticsLocked()
                    return null
                }
                VoiceDiagnosticsControl.ACTION_HEARTBEAT -> {
                    if (!owned || (levelLease == null && wakeTest == null)) return "this tuning session has ended"
                    if (levelLease != null) levelDeadlineNs = System.nanoTime() + levelLeaseMs * 1_000_000L
                    return null
                }
            }
            if (!armed || !current.enabled) return "voice assistant is disabled"
            val status = microphoneStatus()
            if (status.muted) return MUTED_REASON
            if (!status.usable) return "the microphone is not ready"
            if (pageHeld) return PAGE_REASON
            return when (action) {
                VoiceDiagnosticsControl.ACTION_LEVEL -> startLevelLocked(sessionId)
                VoiceDiagnosticsControl.ACTION_WAKE_TEST -> startWakeTestLocked(sessionId)
                else -> "unsupported action"
            }
        }
    }

    /** Meter the microphone for [sessionId] on its own calibration lease, alongside the wake word, until heartbeats stop. */
    private fun startLevelLocked(sessionId: String): String? {
        diagnosticsSession = sessionId
        levelDeadlineNs = System.nanoTime() + levelLeaseMs * 1_000_000L
        if (levelLease != null) return null
        val mic = obtainSource() ?: return "the microphone is not ready"
        if (!claimForegroundLocked()) return "the panel could not claim the microphone; bring the dashboard forward and try again"
        val meter = VoiceLevelMeter(LEVEL_WINDOW_FRAMES)
        levelMeter = meter
        levelLease = mic.lease(MicPurpose.CALIBRATION, consumer = meter)
        levelJob = scope.launch {
            while (true) {
                val left = synchronized(lock) { levelDeadlineNs - System.nanoTime() }
                if (left <= 0) break
                delay((left / 1_000_000L).coerceAtLeast(1L))
            }
            synchronized(lock) {
                levelJob = null
                endLevelLocked()
                if (wakeTest == null) diagnosticsSession = null
            }
        }
        return null
    }

    private fun endLevelLocked() {
        levelJob?.cancel()
        levelJob = null
        levelLease?.close()
        levelLease = null
        levelMeter = null
        if (runJob == null && checkJob == null && wakeLease == null) releaseForegroundLocked()
    }

    /** Tap the armed listener's own scores for [wakeTestMs]; a wake word said meanwhile starts no run. */
    private fun startWakeTestLocked(sessionId: String): String? {
        val listener = engine ?: return NOT_LISTENING_REASON
        if (runJob != null) return "a voice run is already in progress"
        endWakeTestLocked()
        diagnosticsSession = sessionId
        val test = WakeTest(System.nanoTime() + wakeTestMs * 1_000_000L)
        wakeTest = test
        listener.listenToScores(test)
        wakeTestJob = scope.launch {
            delay(wakeTestMs)
            synchronized(lock) {
                if (wakeTest !== test) return@launch
                wakeTestJob = null
                endWakeTestLocked()
                if (levelLease == null) diagnosticsSession = null
            }
        }
        return null
    }

    private fun endWakeTestLocked() {
        val test = wakeTest ?: return
        wakeTestJob?.cancel()
        wakeTestJob = null
        wakeTest = null
        engine?.listenToScores(null)
        lastWakeTest = test.reading("done", System.nanoTime())
    }

    private fun endDiagnosticsLocked() {
        endWakeTestLocked()
        endLevelLocked()
        diagnosticsSession = null
    }

    private fun armEngineLocked(current: VoiceSettings) {
        if (pageHeld) {
            // The page's release calls start() again, which arms from the settings then current.
            state.set(VoiceState.IDLE)
            return
        }
        if (ownerMuted()) {
            // Nothing opens the microphone while the owner has muted it; unmuting arms from the settings then current.
            ownerMuteHeld = true
            state.set(VoiceState.IDLE)
            return
        }
        val mic = obtainSource()
        if (mic != null && microphone() == MicrophonePresence.UNPROVEN &&
            !(checkedSource === mic && check == MicrophoneCheck.PASSED)
        ) {
            when {
                // A muted microphone would only record the mute; it is checked once unmuted.
                muted() -> state.set(VoiceState.IDLE)
                checkedSource === mic && check.failed -> state.set(VoiceState.ERROR)
                else -> checkLocked(mic)
            }
            return
        }
        val generation = ++engineGeneration
        val built = if (mic != null && current.wakeWords.isNotEmpty()) {
            engineFactory.create(current.wakeWords) { activation -> onActivation(generation, activation) }
        } else {
            null
        }
        if (mic == null || built == null) {
            // Tap-to-talk only: nothing holds the microphone until a run is requested.
            state.set(VoiceState.IDLE)
            return
        }
        if (!claimForegroundLocked()) {
            built.close()
            state.set(VoiceState.ERROR)
            scheduleRetryLocked()
            return
        }
        engine = built
        // A test running while the owner tries another setting follows the listener that replaced it.
        wakeTest?.let { built.listenToScores(it) }
        val tap = wakeClips?.tap(built)
        clipTap = tap
        val watch = ResumeWatch(tap ?: built, tap)
        resumeWatch = watch
        val lease = mic.lease(MicPurpose.WAKE_WORD, consumer = watch)
        wakeLease = lease
        state.set(VoiceState.IDLE)
    }

    private fun disarmLocked(keepForeground: Boolean = false) {
        // Retiring the listener invalidates its callbacks: a hit already in flight names a generation
        // that no longer matches and is refused rather than starting a run for a closed engine.
        engineGeneration += 1
        wakeLease?.close()
        wakeLease = null
        clipTap = null
        resumeWatch = null
        engine?.close()
        engine = null
        if (!keepForeground && runJob == null && checkJob == null && levelLease == null) releaseForegroundLocked()
    }

    /** Lease [mic] for a [MicrophoneSelfCheck]; the wake word arms from its result if it passes. */
    private fun checkLocked(mic: MicrophoneSource) {
        if (checkJob != null && checkedSource === mic) return
        // A check of another source is superseded first, so its cleanup cannot drop the claim taken below.
        checkJob?.cancel()
        if (!claimForegroundLocked()) {
            state.set(VoiceState.ERROR)
            scheduleRetryLocked()
            return
        }
        checkedSource = mic
        setCheckLocked(MicrophoneCheck.RUNNING, null)
        state.set(VoiceState.IDLE)
        val probe = MicrophoneSelfCheck()
        val lease = mic.lease(MicPurpose.CALIBRATION, consumer = probe)
        val job = scope.launch { withTimeoutOrNull(checkTimeoutMs) { while (!probe.complete) delay(CHECK_POLL_MS) } }
        checkJob = job
        // Cleanup belongs to completion, not to the body: a check cancelled before its coroutine ever
        // runs (voice turned off, or shut down, straight after arming) must still release its lease and
        // the foreground claim. The handler runs on whichever thread completes or cancels the job.
        job.invokeOnCompletion { cause ->
            val detail = (mic.state.value as? MicState.Error)?.reason
            lease.close()
            synchronized(lock) {
                if (checkJob === job) checkJob = null
                if (cause == null && armed && checkedSource === mic && muted()) {
                    // Muted while it listened: the verdict measured the mute, so it is not kept.
                    abandonCheckLocked()
                } else if (cause == null && armed && checkedSource === mic) {
                    val verdict = probe.verdict()
                    setCheckLocked(verdict, detail.takeIf { verdict == MicrophoneCheck.NO_AUDIO })
                    if (verdict == MicrophoneCheck.PASSED && runJob == null) {
                        armEngineLocked(settings())
                    } else if (verdict == MicrophoneCheck.PASSED) {
                        // A run holds the shared state (an announcement playing): arm as it drains, as start() does.
                        pendingReconfigure = true
                    } else if (verdict.failed) {
                        state.set(VoiceState.ERROR)
                    }
                }
                if (checkJob == null && runJob == null && wakeLease == null && levelLease == null) releaseForegroundLocked()
            }
        }
    }

    /** Forget the check and its verdict, cancelling one in progress, so the next arming checks afresh. */
    private fun abandonCheckLocked() {
        checkJob?.cancel()
        checkJob = null
        checkedSource = null
        setCheckLocked(MicrophoneCheck.NOT_RUN, null)
    }

    private fun setCheckLocked(next: MicrophoneCheck, detail: String?) {
        if (check == next && checkDetail == detail) return
        check = next
        checkDetail = detail
        onMicrophoneStatus()
    }

    private fun claimForegroundLocked(): Boolean {
        if (foregroundClaimed) return true
        foregroundClaimed = foregroundMicrophone(true)
        return foregroundClaimed
    }

    private fun releaseForegroundLocked() {
        if (!foregroundClaimed) return
        foregroundMicrophone(false)
        foregroundClaimed = false
    }

    private fun scheduleRetryLocked() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            delay(foregroundRetryMs)
            synchronized(lock) { retryJob = null }
            retryStart()
        }
    }

    companion object {
        const val DEFAULT_FOREGROUND_RETRY_MS = 5 * 60_000L
        const val DEFAULT_CLOSE_TIMEOUT_MS = 2_000L
        const val DEFAULT_MAX_CONVERSATION_TURNS = 5
        const val DEFAULT_LEVEL_LEASE_MS = 15_000L
        const val DEFAULT_WAKE_TEST_MS = 30_000L
        /** Half a second of 10 ms frames: the level the Voice card shows at each 500 ms read. */
        private const val LEVEL_WINDOW_FRAMES = 50
        private const val ANNOUNCE_ADMISSION_ATTEMPTS = 3
        private const val CHECK_POLL_MS = 50L
        const val SILENT_REASON = "the microphone recorded only silence when the panel checked it"
        const val NO_AUDIO_REASON = "the microphone delivered no audio when the panel checked it"
        const val MUTED_REASON = "the microphone is muted"
        const val BUSY_REASON = "a voice run is already in progress"
        const val PAGE_REASON = "a dashboard page is using the microphone"
        const val OTHER_SESSION_REASON = "another browser is tuning this panel's microphone"
        const val NOT_LISTENING_REASON = "the wake word is not listening"

        /** The code Configure words a refused tuning action by; null leaves the panel's own reason to show. */
        fun diagnosticsRefusalCode(reason: String): String? = when (reason) {
            MUTED_REASON -> "muted"
            PAGE_REASON -> "page_recording"
            OTHER_SESSION_REASON -> "other_session"
            NOT_LISTENING_REASON -> "not_listening"
            else -> null
        }
    }
}
