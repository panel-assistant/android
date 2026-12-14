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
import io.panelassistant.android.audio.PcmConsumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
 * window mean that fired it against its cutoff, null where the engine reports none.
 */
data class WakeWordActivation(
    val modelId: String,
    val phrase: String,
    val heardAtNs: Long = 0L,
    val probability: Float? = null,
    val cutoff: Float? = null,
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
     * Whether the speech check holds a wake nobody was heard saying. Off, it only measures: each fire line
     * says what it heard and whether it would have held, so real and false wakes can be compared first.
     */
    private val speechHolds: Boolean = false,
) : WakeWordEngineFactory {
    override fun create(modelIds: List<String>, onActivation: (WakeWordActivation) -> Unit): WakeWordEngine? {
        val models = ArrayList<LoadedWakeWordModel>()
        var speech: SpeechGate? = null
        try {
            modelIds.mapNotNullTo(models, load)
            if (models.isEmpty()) return null
            speechModel?.let { loadSpeech ->
                speech = loadSpeech()?.let(::SpeechGate)
                log(
                    when {
                        speech == null -> "wake word speech check unavailable; wakes fire without it"
                        speechHolds -> "wake word speech check armed"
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
                    onActivation(WakeWordActivation(hit.modelId, hit.phrase, hit.timestampNs, hit.probability, hit.cutoff))
                },
                maxActive = models.size,
                nearMiss = { id, mean -> log("wake word $id heard at ${score(mean)}, short of its cutoff, ${level()}") },
                cutoffOffset = io.panelassistant.android.assist.wakeword.WakeWordDetector.cutoffOffset(sensitivity()),
                speech = speech,
                holdWithoutSpeech = speechHolds,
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
)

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
    private val attention: (wakeWordId: String?) -> Unit = {},
    /** Told whenever [microphoneStatus] changes, so Home Assistant and Configure can say why. */
    private val onMicrophoneStatus: () -> Unit = {},
    private val checkTimeoutMs: Long = MicrophoneSelfCheck.TIMEOUT_MS,
    /** Android reports the microphone muted; [microphoneMuteChanged] is called when it changes. */
    private val muted: () -> Boolean = { false },
    /** A fresh stop-word model for one run, or null where none can run. */
    private val stopWordModel: () -> LoadedWakeWordModel? = { null },
    private val log: (String) -> Unit = {},
    /** How long the owner's level meter holds the microphone after the browser's last heartbeat. */
    private val levelLeaseMs: Long = DEFAULT_LEVEL_LEASE_MS,
    /** How long one wake-word test listens. */
    private val wakeTestMs: Long = DEFAULT_WAKE_TEST_MS,
    /** Wall-clock milliseconds, for when the last command ended. */
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable, VoiceDiagnosticsControl {

    private val lock = Any()
    private var armed = false
    private var engine: WakeWordEngine? = null
    private var wakeLease: MicLease? = null

    /** Watches [wakeLease]'s consumer for the resume that follows a paused turn; one per armed listener. */
    private var resumeWatch: ResumeWatch? = null
    private var runJob: Job? = null
    // Set while the run plays an announcement: the owner stopping it marks it stopped.
    private var announcementStopped: AtomicBoolean? = null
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
     * The mute changed. Muting abandons an unproven microphone's check and any failed verdict, which
     * would only have measured the mute; unmuting checks it again, so voice listens once it passes.
     */
    fun microphoneMuteChanged() {
        if (closed.get()) return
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
                check != MicrophoneCheck.PASSED && runJob == null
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
            disarmLocked()
        }
        job?.cancel()
        state.set(VoiceState.OFF)
    }

    /**
     * The owner stopped the panel's sound some other way than the stop word (the media player's Stop): an
     * announcement playing now ends as the stop word ends it, reported stopped, with nothing played or
     * heard after it.
     */
    fun ownerStopped() {
        synchronized(lock) {
            val run = runJob ?: return
            stopHeard(run, announcementStopped ?: return)
        }
    }

    /** Press-to-talk: start one run with the preferred pipeline, as if a wake word had fired. */
    fun trigger(): VoiceTestTrigger.Result {
        if (closed.get()) return VoiceTestTrigger.Result.Unavailable("voice assistant is shut down")
        val current = settings()
        if (!current.enabled) return VoiceTestTrigger.Result.Refused("voice assistant is disabled")
        val status = microphoneStatus()
        if (!status.presence.offered) return VoiceTestTrigger.Result.Unavailable("this panel has no microphone")
        if (status.muted) return VoiceTestTrigger.Result.Unavailable(MUTED_REASON)
        when (status.check) {
            MicrophoneCheck.RUNNING -> return VoiceTestTrigger.Result.Refused("the panel is still checking its microphone")
            MicrophoneCheck.SILENT -> return VoiceTestTrigger.Result.Unavailable(SILENT_REASON)
            MicrophoneCheck.NO_AUDIO -> return VoiceTestTrigger.Result.Unavailable(NO_AUDIO_REASON)
            else -> Unit
        }
        return when (beginRun(activation = null, current)) {
            RunAdmission.STARTED -> VoiceTestTrigger.Result.Accepted
            RunAdmission.BUSY -> VoiceTestTrigger.Result.Refused("a voice run is already in progress")
            // The platform refused the microphone foreground service, which on recent Android happens
            // whenever the panel asks from the background. Saying "busy" would send the operator
            // looking for a run that does not exist. It says to try again rather than promising a
            // retry: nothing here retains the request, and no wake-word listener ships to rearm it.
            RunAdmission.FOREGROUND_REFUSED ->
                VoiceTestTrigger.Result.Unavailable("the panel could not claim the microphone; bring the dashboard forward and try again")
            RunAdmission.NOT_ELIGIBLE -> VoiceTestTrigger.Result.Refused("the voice assistant is not listening")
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
        val jobs = synchronized(lock) { listOfNotNull(runJob, checkJob) }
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
        val swallowed = synchronized(lock) {
            val test = wakeTest
            if (test != null && generation == engineGeneration) test.fired += 1
            test != null
        }
        if (!swallowed) beginRun(activation, settings(), generation)
    }

    private fun beginRun(activation: WakeWordActivation?, current: VoiceSettings): RunAdmission =
        beginRun(activation, current, null)

    /** A media player announcement Panel Assistant streams: played like a satellite announcement, wake word paused. */
    internal fun announceStreamedMedia(url: String, stream: String): Boolean {
        announce(VoiceAnnouncement(url, null, listenAfter = false, done = {}, stream = stream))
        return true
    }

    /**
     * Play what Home Assistant asked the panel to say, replacing whatever it was saying or hearing: Home
     * Assistant has already ended that pipeline. The wake-word listener is paused for the playback, so the
     * panel never wakes itself; with [VoiceAnnouncement.listenAfter] a turn follows, as after a wake word.
     */
    internal fun announce(announcement: VoiceAnnouncement) {
        if (closed.get()) return announcement.done(false)
        scope.launch {
            repeat(ANNOUNCE_ADMISSION_ATTEMPTS) {
                val previous = synchronized(lock) { runJob }
                previous?.cancelAndJoin()
                when (beginRun(activation = null, settings(), null, announcement)) {
                    RunAdmission.STARTED -> return@launch
                    RunAdmission.BUSY -> Unit
                    else -> return@launch announcement.done(false)
                }
            }
            announcement.done(false)
        }
    }

    /**
     * Returns false when the run was refused: one is already in flight, the coordinator has stood
     * down or shut down, the setting is off, or the caller belongs to a superseded listener. The
     * admission decision is taken inside the lock so a callback cannot pass a check that a concurrent
     * stop has already invalidated.
     */
    private fun beginRun(
        activation: WakeWordActivation?,
        current: VoiceSettings,
        generation: Long?,
        announcement: VoiceAnnouncement? = null,
    ): RunAdmission {
        // Playing an announcement needs no microphone; listening afterwards does, and an announcement
        // still plays where the microphone has not proven itself.
        val usable = microphoneStatus().usable
        if (announcement == null && !usable) return RunAdmission.NOT_ELIGIBLE
        var listens = announcement == null || (announcement.listenAfter && usable)
        val mic = obtainSource()
        if (listens && mic == null) return RunAdmission.NOT_ELIGIBLE
        synchronized(lock) {
            if (closed.get()) return RunAdmission.NOT_ELIGIBLE
            if (runJob != null) return RunAdmission.BUSY
            if (generation != null && (generation != engineGeneration || !armed)) return RunAdmission.NOT_ELIGIBLE
            // A hit scored from audio heard before the last turn, which the listener has not yet been told
            // ended, is a leftover of that turn rather than a new wake.
            if (generation != null && resumeWatch?.behind == true) {
                log("wake word hit from audio heard before the last turn ended; ignored")
                return RunAdmission.NOT_ELIGIBLE
            }
            if (listens && !current.enabled) return RunAdmission.NOT_ELIGIBLE
            if (listens && !claimForegroundLocked()) {
                state.set(VoiceState.ERROR)
                return RunAdmission.FOREGROUND_REFUSED
            }
            // The stop word needs the microphone while nothing else hears it; the wake word's lease is what
            // holds the panel's claim to it, so a panel not listening for its wake word has no stop word.
            val hearsStop = current.stopWord && wakeLease != null && mic != null
            wakeLease?.pause()
            // After the pause: a resume the listener hears late, from before this turn, cannot clear it.
            if (wakeLease != null) resumeWatch?.behind = true
            runJob = scope.launch {
                var failed = false
                var stop: StopWord? = null
                val stopped = AtomicBoolean(false)
                try {
                    stop = if (hearsStop && mic != null) stopWord(mic, coroutineContext.job, stopped) else null
                    val speaker = stop?.let { heardBy(it.listener) } ?: playback
                    if (announcement != null) {
                        synchronized(lock) { announcementStopped = stopped }
                        announcement.text?.let { stop?.listener?.reply(it) }
                        state.set(VoiceState.RESPONDING)
                        val played = runCatching {
                            val stream = announcement.stream
                            if (stream != null) {
                                // Panel Assistant's end decides whether to listen, within what the event allowed.
                                if (!speaker.playStream(stream)) listens = false
                            } else {
                                announcement.preannounceUrl?.let { speaker.play(it) }
                                speaker.play(announcement.url)
                            }
                        }
                        synchronized(lock) { announcementStopped = null }
                        announcement.done(stopped.get())
                        played.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    }
                    if (listens && mic != null) {
                        // An announcement stopped as it ended must not go on to listen.
                        coroutineContext.ensureActive()
                        failed = !converse(mic, activation, current, speaker, stop?.listener)
                    }
                } finally {
                    stop?.close()
                    synchronized(lock) {
                        // This run is the only one the coordinator has admitted, so its cleanup owns
                        // the shared state outright and releases the seat for the next request.
                        runJob = null
                        if (pendingReconfigure) {
                            pendingReconfigure = false
                            // Carry the microphone claim over to the listener. Release it below if unused.
                            disarmLocked(keepForeground = true)
                            if (armed) armEngineLocked(settings())
                        }
                        val lease = wakeLease
                        // A failure stays visible as `error` until the next run replaces it; the panel is
                        // still listening, which the resumed wake lease proves, but the operator sees why
                        // the last attempt produced nothing.
                        val rest = if (failed) VoiceState.ERROR else VoiceState.IDLE
                        if (lease != null) {
                            lease.resume()
                            state.set(rest)
                        } else {
                            if (levelLease == null && checkJob == null) releaseForegroundLocked()
                            state.set(if (armed) rest else VoiceState.OFF)
                        }
                    }
                }
            }
        }
        return RunAdmission.STARTED
    }

    /**
     * The wake listener as its lease delivers to it. [behind] is set once a turn has paused the lease and cleared once
     * the listener has heard the resume, so a frame the delivery thread took before the pause, and scores after
     * the turn has already ended, cannot start a run of its own.
     */
    private class ResumeWatch(private val listener: PcmConsumer) : PcmConsumer by listener {
        @Volatile var behind = false

        override fun onResumed() {
            try {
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

        override fun silence() = playback.silence()
    }

    /**
     * The owner said stop: end [run] as an announcement replacing it would, and silence its sound, which
     * the run's cancellation alone would leave playing. The run's own cleanup cancels the pipeline in Home
     * Assistant, tells it the reply is over, and gives back the microphone and the panel's media.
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
    ): Boolean {
        var request = VoiceTurnRequest(activation?.modelId, heardAtNs = activation?.heardAtNs ?: 0L)
        var turns = 0
        while (true) {
            // Cued first, so the listening tint that the state change raises already has this pipeline's colour.
            attention(request.wakeWordId ?: current.wakeWords.firstOrNull())
            state.set(VoiceState.LISTENING)
            val outcome = runnerFactory().run(
                request,
                // Closing the attachment is the panel's own signal that it has stopped listening and is
                // waiting on Home Assistant, which is the only phase boundary observable from here.
                attachAudio = { consumer ->
                    val lease = mic.lease(
                        MicPurpose.ASSIST,
                        consumer = GainStage(consumer, current.micGainDb),
                    )
                    AutoCloseable {
                        lease.close()
                        state.set(VoiceState.PROCESSING)
                    }
                },
                playback = speaker,
                onReply = { text -> stop?.reply(text) },
            )
            outcome.turn?.let { record(request, activation, it) }
            val error = outcome.error
            if (error != null) return error.silent
            turns += 1
            if (!outcome.continueConversation || turns >= maxConversationTurns) return true
            request = request.copy(continued = true, heardAtNs = 0L)
        }
    }

    private fun obtainSource(): MicrophoneSource? = source()

    /** Keep [turn] as the last command, while voice is still on; the wake score belongs to the turn it woke. */
    private fun record(request: VoiceTurnRequest, activation: WakeWordActivation?, turn: VoiceTurnRecord) {
        val woke = activation?.takeIf { !request.continued }
        synchronized(lock) {
            if (!armed) return
            lastCommand = LastCommand(
                at = clock(),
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
        )
    }

    override fun diagnosticsAction(action: String, sessionId: String): String? {
        if (closed.get()) return "voice assistant is shut down"
        if (sessionId.isBlank()) return "a session is required"
        val current = settings()
        synchronized(lock) {
            val owner = diagnosticsSession
            val owned = owner == sessionId
            if (owner != null && !owned && (levelLease != null || wakeTest != null)) {
                return "another browser is tuning this panel's microphone"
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
        val listener = engine ?: return "the wake word is not listening"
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
        val watch = ResumeWatch(built)
        resumeWatch = watch
        wakeLease = mic.lease(MicPurpose.WAKE_WORD, consumer = watch)
        state.set(VoiceState.IDLE)
    }

    private fun disarmLocked(keepForeground: Boolean = false) {
        // Retiring the listener invalidates its callbacks: a hit already in flight names a generation
        // that no longer matches and is refused rather than starting a run for a closed engine.
        engineGeneration += 1
        wakeLease?.close()
        wakeLease = null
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
    }
}
