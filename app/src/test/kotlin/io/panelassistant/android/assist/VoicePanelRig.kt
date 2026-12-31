package io.panelassistant.android.assist

import io.panelassistant.android.assist.wakeword.LoadedWakeWordModel
import io.panelassistant.android.assist.wakeword.MicroWakeWordModelConfig
import io.panelassistant.android.assist.wakeword.WakeWordScorer
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicrophoneForegroundClaims
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PlaybackActivity
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
import io.panelassistant.android.media.NotificationAudioRoute
import io.panelassistant.android.media.StreamedSpeechRun
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.PanelAssistantVoiceConfiguration
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStream
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamPeer
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject

/**
 * The panel's voice as the service wires it, on a clock of the test's own. The microphone hardware, the wake-word
 * models, the speaker and Home Assistant are played; a subclass says how.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class VoicePanelRig {
    protected val clock = TestCoroutineScheduler()
    protected val dispatcher = StandardTestDispatcher(clock)
    protected val job = SupervisorJob()
    protected var failure: Throwable? = null
    protected val scope = CoroutineScope(job + dispatcher + CoroutineExceptionHandler { _, error -> failure = error })

    /** What the microphone's frames and the panel's own sounds are timed by. */
    protected abstract fun nowNs(): Long

    /** What the panel's speaker does with [url]; null is a notification's own chime. */
    protected abstract fun sound(url: String?): AudioPlaybackRun

    /** A frame of sound the panel sends, its first byte the handler Home Assistant named. */
    protected open fun sent(frame: ByteArray) = Unit

    /** What a streamed sound's player is given and gives. */
    protected abstract val player: PanelAssistantVoiceStreamPeer
    protected open val clips: WakeClips? = null

    // --- What the owner sets, and the microphone.
    protected var enabled = true
    protected var word = "okay_nabu"
    protected var ownerMute = false
    protected var presence = MicrophonePresence.PROVEN
    protected var foregroundAllowed = true
    protected var foregroundHeld = false
    protected val mic = FakeMicrophoneSource()
    /** The word being said, which only its own model hears. */
    protected var saying: String? = null
    protected var openModels = 0

    private fun model(id: String): LoadedWakeWordModel {
        openModels++
        return LoadedWakeWordModel(
            MicroWakeWordModelConfig(
                id = id, wakeWord = id, author = "test", website = null, modelFile = "$id.tflite",
                trainedLanguages = listOf("en"), version = 2, probabilityCutoff = 0.9f,
                featureStepSizeMs = 10, slidingWindowSize = 5, tensorArenaSize = 0,
            ),
            object : WakeWordScorer {
                private var closed = false
                override fun score(samples: ShortArray, count: Int) = if (saying == id) 255 else 0
                override fun reset() = Unit
                override fun close() {
                    if (!closed) openModels--
                    closed = true
                }
            },
        )
    }

    // --- The session with Panel Assistant.
    private val connection = object : PanelAssistantTransportConnection {
        override suspend fun send(text: String) = Unit
        override suspend fun receive(timeoutMs: Long): String? = null
        override suspend fun close() = Unit
        override suspend fun sendBinary(bytes: ByteArray) = sent(bytes)
    }
    protected open val stream by lazy { PanelAssistantVoiceStream(player, requireAcceptance = true) }
    protected lateinit var coordinator: VoiceAssistantCoordinator
        private set
    protected val voice: PanelAssistantVoice = PanelAssistantVoice(
        scope,
        configuration = {
            PanelAssistantVoiceConfiguration(true, emptyList(), listOf(word), emptyMap(), coordinator.microphoneStatus())
        },
        onAnnouncement = { said ->
            coordinator.announce(
                VoiceAnnouncement(said.url, said.preannounceUrl, said.listenAfter, said.stream, said.message) { stopped ->
                    answered(said.announceId, stopped)
                },
            )
        },
        acceptVoiceStream = { stream.accept(it) },
    )

    private fun answered(announceId: String, stopped: Boolean) = voice.played(announceId, stopped)

    protected fun openSession(broadcastRoom: String? = null) {
        voice.open(connection, "session", "https://ha.example", broadcastRoom = broadcastRoom)
        stream.open("session", PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32)))
    }

    protected fun closeSession() {
        voice.close()
        stream.close()
    }

    /** One message from Home Assistant, which somebody on the panel must take. */
    protected fun receive(frame: JSONObject) =
        check(voice.onFrame(frame, HELLO) || stream.onFrame(frame, HELLO)) { "nobody took $frame" }

    protected fun event(id: Long, kind: String, vararg fields: Pair<String, Any>): JSONObject {
        val event = JSONObject().put("kind", kind)
        fields.forEach { (name, value) -> event.put(name, value) }
        return JSONObject().put("id", id).put("type", "event").put("event", event)
    }

    // --- The panel's speaker.
    protected val playing = PlaybackActivity(now = ::nowNs)
    protected val audio = AudioPlaybackCoordinator(
        object : AudioPlaybackRunFactory {
            override fun create(url: String) = sound(url)
            override fun createNotification(url: String?, route: NotificationAudioRoute, canStart: () -> Boolean) = sound(null)
            override fun createStream(streamId: String): AudioPlaybackRun = StreamedSpeechRun(stream, streamId)
            override fun streamEnded(streamId: String) = stream.ended(streamId)
            override fun retireStream(streamId: String) = stream.retire(streamId)
            override suspend fun awaitRetiredOutput() = stream.awaitRetiredOutput()
        },
        dispatcher,
        onBusyChanged = { playing.set("announcement", it) },
        notificationRoute = { NotificationAudioRoute.MEDIA },
    )

    // --- The thinking sound: what it did, whether it sounds, and whether the panel wants and can play it.
    val thinkingLog = mutableListOf<String>()
    protected var thinking = false
    protected var thinkingWanted = true
    protected var thinkingPlays = true

    protected val conversation = VoiceConversation { nowNs() / 1_000_000L }
    protected val state = VoiceStateAuthority()
    protected val claims = MicrophoneForegroundClaims { active ->
        (foregroundAllowed || !active).also { if (it) foregroundHeld = active }
    }

    /** Builds what is wired above; a subclass calls it once its own fields are there. */
    protected fun build() {
        conversation.waitingChanged = ThinkingSound(
            wanted = { thinkingWanted },
            play = { thinkingPlays.also { if (it) thinkingLog += "on" } },
            stop = { thinkingLog += "off" },
            onSounding = { playing.set("thinking", it); thinking = it },
        )::waiting
        state.setChangeListener { conversation.state(state.current()) }
        val runner = SatelliteTurnRunner(voice, nanoTime = { clock.currentTime * 1_000_000L }, onEvent = conversation::event)
        coordinator = VoiceAssistantCoordinator(
            scope = scope,
            settings = { VoiceSettings(enabled, listOf(word), emptyMap(), stopWord = true) },
            microphone = { presence },
            source = { mic },
            engineFactory = MicroWakeWordEngineFactory(::model, speechModel = { model("vad") }, speechHolds = { emptySet() }),
            runnerFactory = { runner },
            playback = AnnouncementLanePlayback(audio, onStarted = { state.set(VoiceState.RESPONDING) }),
            foregroundMicrophone = { claims.set("voice", it) },
            state = state,
            attention = { _, _ -> conversation.begin() },
            onMicrophoneStatus = { voice.configurationChanged() },
            muted = { ownerMute },
            ownerMuted = { ownerMute },
            stopWordModel = { model("stop") },
            // The meter's own end is on the real clock, so here it ends as soon as it is looked at.
            levelLeaseMs = 0L,
            wakeClips = clips,
            voice = voice,
            playbackActive = playing::gatesWake,
        )
    }

    protected companion object {
        const val HELLO = 1L
        val AUDIBLE = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { it.toShort() }
    }
}
