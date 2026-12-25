package io.panelassistant.android.assist

import android.content.Context
import io.panelassistant.android.Config
import io.panelassistant.android.audio.CaptureRoute
import io.panelassistant.android.audio.CaptureRouteReport
import io.panelassistant.android.audio.CaptureRouteReporting
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneCaptureDeclaration
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.MicrophoneSourceLifecycle
import io.panelassistant.android.builtInRendererReady
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Home Assistant pipeline catalogue as Panel Assistant last stated it; the panel reads none itself. */
internal class HaAssistPipelineDirectory(private val config: Config) : AssistPipelineDirectory {
    override suspend fun list(): AssistPipelineDirectory.Result {
        if (!config.builtInRendererReady()) {
            return AssistPipelineDirectory.Result.NotConfigured("Home Assistant is not configured")
        }
        val catalog = PanelAssistantHaFactsStore.read(config)?.pipelines
            ?: return AssistPipelineDirectory.Result.Unavailable("Panel Assistant has not sent Home Assistant's pipelines")
        return AssistPipelineDirectory.Result.Available(
            pipelines = catalog.pipelines.map { AssistPipelineDirectory.Pipeline(it.id, it.name) },
            preferred = catalog.preferredId.orEmpty(),
        )
    }
}

/**
 * Plays a reply through the panel's single announcement coordinator and returns only once that
 * playback has actually finished.
 *
 * The coordinator keeps only the newest announcement, so a reply can be replaced before it is heard.
 * That is an ordinary outcome on a panel that also speaks for other reasons, and it is reported as
 * one: this waits for the exact generation it submitted and raises the typed playback fault when
 * that generation ends any way other than completing. Returning normally is the run's proof that the
 * panel actually spoke, so it must never be the answer to "the queue accepted it".
 */
internal class AnnouncementLanePlayback(
    private val audio: AudioPlaybackCoordinator,
    /** Called once the reply has been accepted for playback, so the panel can report that it is speaking. */
    private val onStarted: () -> Unit = {},
    /** Reports the exact accepted generation to callers that may later cancel only their own audio. */
    private val onGeneration: (Long) -> Unit = {},
) : AssistPlayback {
    override suspend fun play(url: String) {
        await(audio.submitTrackedSpeech(url))
    }

    override suspend fun playChime(url: String) {
        await(audio.submitTrackedSpeech(url, adaptive = false))
    }

    override suspend fun playStream(streamId: String): Boolean {
        await(audio.submitTrackedSpeech("", streamId))
        return audio.streamEnded(streamId)?.listenAfter == true
    }

    override suspend fun playStreamChime(streamId: String): Boolean {
        await(audio.submitTrackedSpeech("", streamId, adaptive = false))
        return audio.streamEnded(streamId)?.listenAfter == true
    }

    override fun retireStream(streamId: String) = audio.retireStream(streamId)

    // The coordinator refuses to cancel any generation but the current one, so a later sound is safe.
    // Set before [await] checks for cancellation, which [silence]'s caller sets before reading it.
    @Volatile private var last: Long? = null

    override fun silence() {
        last?.let(audio::cancelGeneration)
    }

    private suspend fun await(submitted: AudioPlaybackCoordinator.Playback?) {
        val playback = submitted
            ?: throw AssistPlaybackException(
                AssistPipelineClient.CODE_PLAYBACK_FAILED,
                "The announcement coordinator is no longer accepting playback",
            )
        val generation = playback.generation
        last = generation
        val completion = try {
            currentCoroutineContext().ensureActive()
            onGeneration(generation)
            onStarted()
            playback.completion.await()
        } catch (cancelled: CancellationException) {
            // The voice run owns the receipt even when Stop or replacement cancels it.
            audio.cancelGeneration(generation)
            withContext(NonCancellable) { playback.completion.await() }
            throw cancelled
        }
        when (completion.outcome) {
            AudioPlaybackCoordinator.Outcome.PLAYED -> Unit
            AudioPlaybackCoordinator.Outcome.STOPPED -> throw AssistPlaybackException(
                message = "The reply was stopped",
                stopped = true,
            )
            AudioPlaybackCoordinator.Outcome.SUPERSEDED -> throw AssistPlaybackException(
                AssistPipelineClient.CODE_PLAYBACK_SUPERSEDED,
                "A later announcement replaced the reply before it finished",
            )
            AudioPlaybackCoordinator.Outcome.FAILED -> throw AssistPlaybackException(
                message = completion.error ?: "The reply failed to play",
            )
        }
    }
}

/**
 * Builds the panel's one microphone source on first use and rebuilds it only when the configured
 * capture route changes while nothing holds a lease, so a setting change never takes capture away
 * from a live consumer.
 */
internal class ConfiguredMicrophoneSource(
    private val route: () -> CaptureRoute,
    private val buildRoute: (CaptureRoute) -> MicrophoneSource,
    private val scope: CoroutineScope,
    /** Re-applies the setting; called once a stale source is no longer held by the camera stream. */
    private val onFree: () -> Unit,
) : CaptureRouteReporting {
    private var current: MicrophoneSource? = null
    private var currentRoute: CaptureRoute? = null
    private var closed = false
    private var waiting: Job? = null

    @Synchronized
    fun get(): MicrophoneSource {
        check(!closed) { "microphone source is shut down" }
        val wanted = route()
        val existing = current
        if (existing != null && (currentRoute == wanted || existing.state.value !is MicState.Closed)) {
            // A stale source kept for a holder the coordinator's start() does not release (the camera
            // stream, the owner's level meter, a capture check): re-apply the setting once it lets go.
            // The wake word and an Assist run re-apply through start() itself, so they never wait.
            if (currentRoute != wanted && waiting?.isActive != true && existing.state.value.heldBeyondStart()) {
                waiting = scope.launch {
                    existing.state.first { !it.heldBeyondStart() }
                    onFree()
                }
            }
            return existing
        }
        (existing as? MicrophoneSourceLifecycle)?.close()
        val built = buildRoute(wanted)
        current = built
        currentRoute = wanted
        return built
    }

    /** The owner's microphone mute changed: the source built now applies it; one built later reads it as it is built. */
    fun holdChanged() {
        synchronized(this) { current }?.holdChanged()
    }

    /** The current source's route report, or null before the first source is built. */
    @Synchronized
    override fun captureRoute(): CaptureRouteReport? = (current as? CaptureRouteReporting)?.captureRoute()

    @Synchronized
    fun shutdown(timeoutMs: Long): Boolean {
        closed = true
        waiting?.cancel()
        return (current as? MicrophoneSourceLifecycle)?.shutdown(timeoutMs) ?: true
    }

    /**
     * Held by anything other than the wake word, an Assist run or room noise, which the voice restart
     * releases and re-takes.
     */
    private fun MicState.heldBeyondStart(): Boolean = when (this) {
        is MicState.Open -> holders.any { it.purpose !in RESTARTED_HOLDERS }
        is MicState.Error -> holders.any { it.purpose !in RESTARTED_HOLDERS }
        MicState.Closed -> false
    }

    companion object {
        private val RESTARTED_HOLDERS = setOf(MicPurpose.WAKE_WORD, MicPurpose.ASSIST, MicPurpose.NOISE)

        fun audioSourceFor(setting: String?): Int = CaptureRoute.audioSourceFor(setting)

        /** A source keyed on the audio source setting alone, every other part of the route at its default. */
        operator fun invoke(
            audioSource: () -> String?,
            build: (Int) -> MicrophoneSource,
            scope: CoroutineScope,
            onFree: () -> Unit,
        ): ConfiguredMicrophoneSource = ConfiguredMicrophoneSource(
            route = { CaptureRoute(source = audioSourceFor(audioSource())) },
            buildRoute = { build(it.source) },
            scope = scope,
            onFree = onFree,
        )

        /** The route the owner's settings and the profile's declaration choose. */
        fun routeFor(config: Config, declared: MicrophoneCaptureDeclaration?): CaptureRoute = CaptureRoute.resolve(
            sourceSetting = config.voiceAudioSource,
            rateSetting = config.voiceCaptureRate,
            channelsSetting = config.voiceCaptureChannels,
            downmixSetting = config.voiceCaptureDownmix,
            declared = declared,
        )
    }
}

/**
 * What the service does with each microphone mute reading: show it on the dashboard (announcing a change,
 * quietly correcting a first reading) and let [voice] re-check or stand its microphone check down.
 */
internal fun publishMicrophoneMute(voice: () -> VoiceAssistantCoordinator): (Boolean, Boolean) -> Unit = { muted, initial ->
    VoiceAttention.microphoneMuted(muted, announce = !initial)
    voice().microphoneMuteChanged()
}

/**
 * The panel's turn runner: the chime is muted from what the turn hears, and every event of the turn reaches
 * [conversation], the card on screen.
 */
internal fun satelliteTurnRunner(
    voice: PanelAssistantVoice,
    log: (String) -> Unit,
    conversation: VoiceConversation = VoiceAttention.conversation,
): SatelliteTurnRunner = SatelliteTurnRunner(voice, log, chime = { VoiceAttention.chime }, onEvent = conversation::event)

/** Assemble the coordinator for the running service. */
internal fun voiceAssistantCoordinator(
    context: Context,
    config: Config,
    scope: CoroutineScope,
    audio: AudioPlaybackCoordinator,
    microphone: () -> io.panelassistant.android.audio.MicrophonePresence,
    onMicrophoneStatus: () -> Unit,
    /** The owner's mute or Android's. */
    muted: () -> Boolean,
    foregroundMicrophone: (Boolean) -> Boolean,
    state: VoiceStateAuthority,
    engineFactory: WakeWordEngineFactory,
    voice: PanelAssistantVoice,
    log: (String) -> Unit,
    source: () -> MicrophoneSource,
    wakeClips: WakeClips? = null,
    /** The owner's mute alone, which closes the panel's capture. */
    ownerMuted: () -> Boolean = { false },
    platformAecArmed: () -> Boolean = { false },
    playbackActive: () -> Boolean = { false },
): VoiceAssistantCoordinator {
    val runner = satelliteTurnRunner(voice, log)
    return VoiceAssistantCoordinator(
        scope = scope,
        settings = {
            // Panel Assistant's central wake words, pipelines and stop word while it sets them.
            val effective = EffectiveVoice.of(config)
            VoiceSettings.parse(
                config.voiceEnabled,
                effective.wakeWords,
                effective.pipelines,
                config.voiceMicGainDb,
                effective.stopWord,
            )
        },
        microphone = microphone,
        source = source,
        engineFactory = engineFactory,
        runnerFactory = { runner },
        playback = AnnouncementLanePlayback(audio, onStarted = { state.set(VoiceState.RESPONDING) }),
        foregroundMicrophone = foregroundMicrophone,
        state = state,
        attention = { id, chime -> VoiceAttention.cue(id, chime && config.voiceWakeChime) },
        onMicrophoneStatus = onMicrophoneStatus,
        muted = muted,
        ownerMuted = ownerMuted,
        stopWordModel = { StopWordModel.load(context) },
        log = log,
        supportsPipelineSelection = voice::supportsPipelineSelection,
        wakeClips = wakeClips,
        voice = voice,
        platformAecArmed = platformAecArmed,
        playbackActive = playbackActive,
    ).also { VoiceAttention.prepare(context) }
}
