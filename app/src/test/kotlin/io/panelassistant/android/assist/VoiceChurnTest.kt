package io.panelassistant.android.assist

import android.media.MediaRecorder
import io.panelassistant.android.AudioClip
import io.panelassistant.android.AudioPlaybackPreparation
import io.panelassistant.android.AudioTransfer
import io.panelassistant.android.Churn
import io.panelassistant.android.DownloadedAudioRun
import io.panelassistant.android.assist.wakeword.LoadedWakeWordModel
import io.panelassistant.android.assist.wakeword.MicroWakeWordModelConfig
import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.assist.wakeword.WakeWordScorer
import io.panelassistant.android.audio.AudioRecordCaptureDevice
import io.panelassistant.android.audio.CaptureRoute
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.FakeRecorder
import io.panelassistant.android.audio.MIC_READ_DEAD_OBJECT
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneFanOut
import io.panelassistant.android.audio.MicrophoneForegroundClaims
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.audio.PlaybackActivity
import io.panelassistant.android.audio.RoomNoiseMonitor
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Months of voice use in one run: whatever a turn, a drop or a setting change leaves behind shows as a climb. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceChurnTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `turns, announcements and settings leave nothing behind in a session that never drops`() {
        val panel = Panel(temporary.root)
        churn(panel, panel.steady)
    }

    @Test fun `a session dropped at every stage of a turn leaves nothing behind`() {
        val panel = Panel(temporary.root)
        churn(panel, panel.dropped)
    }

    @Test fun `the thinking sound fills only the wait between a command and its answer`() {
        val panel = Panel(temporary.root)
        for ((name, heard, day) in panel.waits) {
            panel.thinkingLog.clear()
            panel.cycle(name, day)
            assertEquals(name, heard, panel.thinkingLog.toList())
        }
    }

    @Test fun `the last command's recording is gone once the next is being captured, even if that one is muted before it begins`() {
        Panel(temporary.root).mutedAsTheNextCommandStarts()
    }

    private fun churn(panel: Panel, days: List<Pair<String, () -> Unit>>) {
        // Every gauge is read after the same kind of cycle, so a level that only differs by kind stays flat.
        check(40 % days.size == 0)
        Churn.assertFlat(1_000, *panel.gauges()) { index -> days[index % days.size].let { (name, day) -> panel.cycle(name, day) } }
        assertTrue("wakes were kept as clips", panel.clipsHandedOver > 0)
    }

    /** The panel's voice as the service wires it, with the microphone, the models and Home Assistant played by the test. */
    private class Panel(root: File) {
        private val clock = TestCoroutineScheduler()
        private val dispatcher = StandardTestDispatcher(clock)
        private val job = SupervisorJob()
        private var failure: Throwable? = null
        private val scope = CoroutineScope(job + dispatcher + CoroutineExceptionHandler { _, error -> failure = error })
        private val sounds = File(root, "sounds").apply { mkdirs() }
        private val clipFolder = File(root, "clips")

        // --- What the owner sets, and the microphone.
        private var enabled = true
        private var word = "okay_nabu"
        private var ownerMute = false
        private var presence = MicrophonePresence.PROVEN
        private var foregroundAllowed = true
        private var foregroundHeld = false
        var clipsHandedOver = 0
            private set
        private val mic = FakeMicrophoneSource()
        private var nowNs = 0L
        private var saying: String? = null
        private var openModels = 0
        private val audible = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { it.toShort() }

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

        private fun hear(frames: Int, says: String? = null) {
            saying = says
            repeat(frames) {
                mic.pushFrame(audible, timestampNs = nowNs)
                nowNs += 10_000_000L
            }
            saying = null
        }

        // --- Home Assistant's side of the session.
        private var connected = false
        private var nextId = 2L
        private var runId = 0L
        private var ids = 0L
        /** How Home Assistant answers the next turns: true starts them, false refuses, null does not answer yet. */
        private var starts: Boolean? = true
        private var playerClosed: () -> Unit = {}
        private var playerSends: (ByteArray, Boolean) -> Unit = { _, _ -> }
        private val connection = object : PanelAssistantTransportConnection {
            override suspend fun send(text: String) = Unit
            override suspend fun receive(timeoutMs: Long): String? = null
            override suspend fun close() = Unit
            override suspend fun sendBinary(bytes: ByteArray) = Unit
        }
        private val stream = PanelAssistantVoiceStream(
            object : PanelAssistantVoiceStreamPeer {
                override fun clientId() = "C".repeat(43)
                override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) {
                    playerClosed = closed
                    playerSends = send
                }
                override fun receive(frame: ByteArray, text: Boolean) = Unit
                override fun mute() = Unit
                override fun unmute() = Unit
                override fun close() = Unit
            },
            requireAcceptance = true,
        )
        private lateinit var coordinator: VoiceAssistantCoordinator
        private val voice: PanelAssistantVoice = PanelAssistantVoice(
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

        // --- The panel's speaker: a sound plays to its end unless its address says "hold" or "broken".
        private val playing = PlaybackActivity(now = { nowNs })
        private var asFileIsMade: () -> Unit = {}
        private val audio = AudioPlaybackCoordinator(
            object : AudioPlaybackRunFactory {
                override fun create(url: String): AudioPlaybackRun = DownloadedAudioRun(
                    url,
                    createTemp = { File.createTempFile("sound", ".media", sounds).also { asFileIsMade() } },
                    transfer = object : AudioTransfer {
                        override fun download(url: String, destination: File) = destination.writeBytes(byteArrayOf(1))
                        override fun cancel() = Unit
                        override fun close() = Unit
                    },
                    clip = object : AudioClip {
                        override suspend fun play(file: File) {
                            if ("hold" in url) awaitCancellation()
                            if ("broken" in url) throw IOException("cannot play")
                        }
                        override fun cancel() = Unit
                        override suspend fun close() = Unit
                    },
                    dispatcher = dispatcher,
                    preparation = object : AudioPlaybackPreparation {
                        override suspend fun prepare(source: File, destination: File) = destination.writeBytes(source.readBytes())
                        override fun cancel() = Unit
                    },
                )
                override fun createStream(streamId: String): AudioPlaybackRun = StreamedSpeechRun(stream, streamId)
                override fun streamEnded(streamId: String) = stream.ended(streamId)
                override fun retireStream(streamId: String) = stream.retire(streamId)
                override suspend fun awaitRetiredOutput() = stream.awaitRetiredOutput()
            },
            dispatcher,
            onBusyChanged = { playing.set("announcement", it) },
        )

        private val clips = WakeClips(
            clipFolder, until = { Long.MAX_VALUE }, versionCode = 1, clock = { nowNs / 1_000_000L }, sync = {},
            configuredOwner = { "home" }, nanoTime = { nowNs },
        ).apply { consentChanged() }

        // --- The thinking sound: what it did, whether it sounds, and whether the panel wants and can play it.
        val thinkingLog = mutableListOf<String>()
        private var thinking = false
        private var thinkingWanted = true
        private var thinkingPlays = true

        private val conversation = VoiceConversation { nowNs / 1_000_000L }
        private val state = VoiceStateAuthority()
        private val claims = MicrophoneForegroundClaims { active ->
            (foregroundAllowed || !active).also { if (it) foregroundHeld = active }
        }

        init {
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
            connect()
            coordinator.start()
            settle()
        }

        private fun connect() {
            connected = true
            nextId = 2L
            clips.grant(true, "home")
            voice.open(connection, "session", "https://ha.example")
            stream.open("session", PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32)))
            settle()
        }

        private fun drop() {
            connected = false
            clips.disconnect()
            voice.close()
            stream.close()
            settle()
        }

        /** Runs everything that is due, with Home Assistant answering each request the panel sends. */
        private fun settle() {
            do clock.runCurrent() while (connected && answerOne())
        }

        private fun answerOne(): Boolean {
            val id = nextId
            val request = JSONObject(voice.next(id) ?: stream.next(id) ?: return false)
            nextId++
            val answer = JSONObject().put("id", id).put("type", "result")
            if (request.getString("type") == PanelAssistantVoice.COMMAND_VOICE_RUN) {
                runId = id
                val start = starts ?: return true
                answer.put("success", start)
                if (start) answer.put("result", JSONObject().put("handler_id", 5))
            } else {
                answer.put("success", true)
            }
            check(voice.onFrame(answer, HELLO) || stream.onFrame(answer, HELLO)) { "nobody took the answer to $request" }
            return true
        }

        private fun advance(ms: Long) {
            clock.advanceTimeBy(ms)
            settle()
        }

        private fun say(id: Long, kind: String, vararg fields: Pair<String, Any>) {
            val event = JSONObject().put("kind", kind)
            fields.forEach { (name, value) -> event.put(name, value) }
            val frame = JSONObject().put("id", id).put("type", "event").put("event", event)
            check(voice.onFrame(frame, HELLO) || stream.onFrame(frame, HELLO)) { "nobody took $frame" }
            settle()
        }

        private fun announce(url: String, listen: Boolean = false, stream: String? = null) {
            val fields = mutableListOf<Pair<String, Any>>("announce_id" to "a${ids++}", "url" to url, "listen_after" to listen)
            if (stream != null) fields += listOf("stream" to true, "stream_id" to stream)
            say(HELLO, "voice_announce", *fields.toTypedArray())
        }

        /** Said in the room: a warm-up for a listener just armed, then the wake word. */
        private fun wake() {
            hear(110)
            hear(5, word)
            check(coordinator.running) { "the wake word started no turn" }
            settle()
        }

        private fun reply(url: String, vararg fields: Pair<String, Any>) {
            say(runId, "listen_end")
            say(runId, "transcript", "text" to "turn on the light")
            say(runId, "reply", "text" to "Done", "final" to true)
            say(runId, "play", "url" to url, *fields)
        }

        private fun end(outcome: String = "action_done") = say(runId, "end", "outcome" to outcome)

        private fun nothingHeard() {
            say(runId, "error", "code" to "stt-no-text-recognized")
            end("error")
        }

        private fun mute(on: Boolean) {
            ownerMute = on
            coordinator.microphoneMuteChanged()
            settle()
        }

        private fun handOverClips() {
            while (true) {
                val request = JSONObject(clips.next(nextId, nowNs / 1_000_000L, "session", "report") ?: return)
                val id = nextId++
                val answer = JSONObject().put("clip", request.getString("clip"))
                if (request.has("upload")) answer.put("stored", true) else answer.put("upload", UPLOAD)
                clips.result(id, nowNs / 1_000_000L, true, answer, null)
                clips.takeUpload()?.let {
                    clips.uploaded(it, true, nowNs / 1_000_000L)
                    clipsHandedOver++
                }
            }
        }

        val steady: List<Pair<String, () -> Unit>> = listOf(
            "a full turn" to { wake(); reply("/reply"); end() },
            "a question and an answer" to {
                wake(); reply("/reply", "continue_conversation" to true); end()
                check(coordinator.running)
                nothingHeard()
            },
            "no speech" to { wake(); nothingHeard() },
            "a reply that cannot be played" to { wake(); reply("/broken"); end() },
            "a turn Home Assistant refuses" to { starts = false; wake() },
            "a turn Home Assistant starts too late" to {
                starts = null; wake(); advance(5_000)
                val late = JSONObject().put("handler_id", 5)
                check(voice.onFrame(JSONObject().put("id", runId).put("type", "result").put("success", true).put("result", late), HELLO))
            },
            "a turn that never ends" to { wake(); advance(20_000); advance(121_000) },
            "voice turned off in a turn, then on" to {
                wake(); enabled = false; coordinator.start(); settle()
                enabled = true; coordinator.start()
            },
            "the stop word" to {
                wake(); reply("/hold")
                hear(1); nowNs += 2_000_000_000L; hear(6, "stop"); settle()
            },
            "an announcement over a turn" to { wake(); announce("/one") },
            "an announcement that listens afterwards" to {
                announce("/one", listen = true)
                check(coordinator.running)
                nothingHeard()
            },
            "announcements that replace each other, then the owner's stop" to {
                announce("/hold"); announce("/hold"); announce("/unused", stream = "s${ids++}")
                coordinator.ownerStopped()
            },
            "an announcement stopped as its file is made" to {
                asFileIsMade = { audio.stopAnnouncements() }
                announce("/one")
                asFileIsMade = {}
            },
            "a streamed reply" to {
                val id = "s${ids++}"
                wake(); playerSends(byteArrayOf(1), false)
                reply("/unused", "stream" to true, "stream_id" to id)
                say(HELLO, "voice_stream_end", "stream_id" to id, "outcome" to "played"); end()
            },
            "a streamed announcement that never ends, then the player lost" to {
                announce("/unused", stream = "s${ids++}"); advance(15_000)
                playerClosed()
            },
            "muted while listening" to { wake(); mute(true); mute(false) },
            "another wake word chosen in a turn, and the owner's diagnostics" to {
                wake()
                word = if (word == "okay_nabu") "hey_jarvis" else "okay_nabu"
                coordinator.start(); voice.configurationChanged(); nothingHeard()
                check(coordinator.diagnosticsAction("level", "tab") == null)
                check(coordinator.diagnosticsAction("wake_test", "tab") == null)
                hear(110); hear(5, word); advance(31_000)
                check(coordinator.diagnosticsAction("wake_test", "tab") == null)
                check(coordinator.diagnosticsAction("level", "tab") == null)
                coordinator.diagnosticsAction("stop", "tab"); settle()
            },
            "a wake Home Assistant checks and turns down" to {
                say(HELLO, "voice_verification", "wake_words" to JSONObject().put(word, word))
                wake(); end("wake_word_rejected")
                say(HELLO, "voice_verification", "wake_words" to JSONObject())
            },
            "the microphone refused in the background, then lent to a page" to {
                coordinator.stop(); foregroundAllowed = false
                coordinator.start(); advance(301_000)
                foregroundAllowed = true; coordinator.retryStart(); advance(301_000)
                check(coordinator.yieldToPage()); coordinator.resumeAfterPage()
            },
            "a microphone that has to prove itself" to {
                coordinator.stop(); presence = MicrophonePresence.UNPROVEN
                coordinator.start(); coordinator.stop(); settle()
                coordinator.start(); hear(410); advance(100)
                presence = MicrophonePresence.PROVEN
            },
        )

        /** Each way through a turn, what the thinking sound does in it, and the turn itself. */
        val waits: List<Triple<String, List<String>, () -> Unit>> = listOf(
            Triple("an answered command", listOf("on", "off")) {
                wake()
                check(!thinking) { "silent while listening" }
                say(runId, "listen_end")
                check(thinking) { "sounds once the command ended" }
                say(runId, "transcript", "text" to "turn on the light")
                say(runId, "reply", "text" to "Done", "final" to true)
                check(thinking) { "sounds until the reply is played" }
                say(runId, "play", "url" to "/hold")
                check(!thinking) { "silent under the reply" }
                audio.stopAnnouncements(); settle(); end()
            },
            Triple("a command with nothing to say back", listOf("on", "off")) { wake(); say(runId, "listen_end"); end() },
            Triple("a command that fails", listOf("on", "off")) { wake(); say(runId, "listen_end"); nothingHeard() },
            Triple("a command the panel stopped listening to before Home Assistant said it ended", listOf("on", "off")) {
                wake(); advance(15_100)
                check(state.current() == VoiceState.PROCESSING) { "the panel gave up listening" }
                check(!thinking) { "silent until Home Assistant says the command ended" }
                say(runId, "listen_end")
                check(thinking) { "sounds while Home Assistant works out what was said" }
                say(runId, "transcript", "text" to "turn on the light"); end()
            },
            Triple("a failure whose turn ends late", listOf("on", "off")) {
                wake(); say(runId, "listen_end"); say(runId, "error", "code" to "intent-failed")
                check(!thinking) { "silent once the turn failed" }
                advance(30_000); end("error")
            },
            Triple("a turn that never ends", listOf("on", "off")) { wake(); say(runId, "listen_end"); advance(121_000) },
            Triple("the session dropped", listOf("on", "off")) { wake(); say(runId, "listen_end"); drop(); connect() },
            Triple("the stop word", listOf("on", "off")) {
                wake(); say(runId, "listen_end")
                hear(1); nowNs += 2_000_000_000L; hear(6, "stop"); settle()
            },
            Triple("a tap on the card", listOf("on", "off")) {
                wake(); say(runId, "listen_end"); check(conversation.close()); coordinator.endTurn()(); settle()
            },
            Triple("voice turned off", listOf("on", "off")) {
                wake(); say(runId, "listen_end"); enabled = false; coordinator.start(); settle()
                enabled = true; coordinator.start()
            },
            Triple("no speech", emptyList()) { wake(); nothingHeard() },
            Triple("a turn Home Assistant refuses", emptyList()) { starts = false; wake() },
            Triple("a turn Home Assistant never starts", emptyList()) { starts = null; wake(); advance(5_000) },
            Triple("a wake Home Assistant turns down", emptyList()) {
                say(HELLO, "voice_verification", "wake_words" to JSONObject().put(word, word))
                wake(); end("wake_word_rejected")
                say(HELLO, "voice_verification", "wake_words" to JSONObject())
            },
            Triple("turned off, or the panel muted", emptyList()) {
                thinkingWanted = false; wake(); reply("/reply"); end(); thinkingWanted = true
            },
            Triple("a panel that cannot play it", emptyList()) {
                thinkingPlays = false; wake(); reply("/reply"); end(); thinkingPlays = true
            },
        )

        fun mutedAsTheNextCommandStarts() {
            wake(); hear(3); say(runId, "listen_end"); end()
            assertTrue(requireNotNull(coordinator.commandAudio()).pcm.isNotEmpty())
            say(HELLO, "voice_verification", "wake_words" to JSONObject().put(word, word))
            nowNs += 5_000_000_000L
            // The wake word takes the microphone at once; its run has not had a turn yet.
            hear(110); hear(5, word)
            assertTrue("the wake word started no turn", coordinator.running)
            mute(true)
            assertNull(coordinator.commandAudio())
        }

        val dropped: List<Pair<String, () -> Unit>> = listOf(
            "listening" to { wake(); drop(); connect() },
            "before the turn started" to { starts = null; wake(); drop(); connect() },
            "speaking the reply" to { wake(); reply("/hold"); drop(); audio.stopAnnouncements(); settle(); connect() },
            "speaking a streamed announcement" to { announce("/unused", stream = "s${ids++}"); drop(); connect() },
            "between turns, with a wake while away" to { drop(); hear(110); hear(5, word); settle(); connect(); announce("/one") },
        )

        fun cycle(name: String, day: () -> Unit) {
            nowNs += 5_000_000_000L
            day()
            starts = true
            settle()
            handOverClips()
            check(!coordinator.running && coordinator.listening) { "after $name: running ${coordinator.running}, ${state.current()}" }
            failure?.let { throw AssertionError("after $name", it) }
            check(!thinking) { "the thinking sound outlasted $name" }
            // The scripted microphone remembers every lease; the panel must have closed all but the wake word's.
            check(mic.leases.count { !it.closed } == 1) { "leases after $name" }
            mic.leases.removeIf { it.closed }
        }

        fun gauges() = arrayOf(
            Churn.Gauge("jobs") { job.children.count().toLong() },
            Churn.Gauge("announcement jobs") { (field(audio, "owner") as Job).children.count().toLong() },
            Churn.Gauge("loaded models") { openModels.toLong() },
            Churn.Gauge("foreground claim") { if (foregroundHeld) 1L else 0L },
            Churn.Gauge("sound files") { sounds.list()!!.size.toLong() },
            Churn.Gauge("clip files") { clipFolder.list().orEmpty().size.toLong() },
            Churn.Gauge("session requests") { kept(voice, "outbound", "requests", "turns") },
            Churn.Gauge("streams") { kept(stream, "ends", "accepted", "playing", "requests", "outbound") },
            Churn.threads(),
            Churn.openFiles(),
        )
    }

    /** The shared microphone on its real threads: taken by another app, failing, muted, rerouted and shared. */
    @Test fun `the shared microphone leaves no thread or recorder behind`() {
        val clock = TestCoroutineScheduler()
        val job = SupervisorJob()
        val recorders = CopyOnWriteArrayList<FakeRecorder>()
        val taken = AtomicBoolean()
        val muted = AtomicBoolean()
        val now = AtomicLong()
        val heard = AtomicInteger()
        var route = CaptureRoute()
        val shared = ConfiguredMicrophoneSource(
            route = { route },
            buildRoute = {
                MicrophoneFanOut(
                    deviceFactory = {
                        AudioRecordCaptureDevice({
                            FakeRecorder(blockWhenIdle = true).also { it.startSucceeds = !taken.get(); recorders += it }
                        })
                    },
                    backoffClockMs = now::get,
                    held = muted::get,
                )
            },
            scope = CoroutineScope(job + StandardTestDispatcher(clock)),
            onFree = {},
        )
        val noise = RoomNoiseMonitor({ true }, { !muted.get() }, { shared.get() }, { true }, {})
        val listener = object : PcmConsumer { override fun onFrame(frame: PcmFrame) { heard.incrementAndGet() } }
        val thrower = object : PcmConsumer { override fun onFrame(frame: PcmFrame) = error("a listener that fails") }

        fun hears(what: String) {
            val before = heard.get()
            await(what) {
                recorders.lastOrNull()?.offer(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME))
                heard.get() > before
            }
        }

        Churn.assertFlat(
            400, Churn.threads(),
            Churn.Gauge("open recorders") { recorders.count { it.released.get() == 0 }.toLong() },
            Churn.Gauge("jobs") { job.children.count().toLong() },
        ) { index ->
            route = CaptureRoute(source = if (index % 16 < 8) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_RECOGNITION)
            val source = shared.get()
            taken.set(index % 8 in 1..2)
            val wake = source.lease(MicPurpose.WAKE_WORD, consumer = listener)
            fun retried() {
                now.addAndGet(10_000)
                wake.pause()
                wake.resume()
                hears("the wake word hears again")
            }
            when (index % 8) {
                0 -> {
                    hears("the wake word")
                    wake.pause()
                    source.lease(MicPurpose.ASSIST, consumer = listener).use { hears("the turn") }
                    wake.resume()
                    hears("the wake word after the turn")
                }
                1 -> {
                    await("another app has the microphone") { source.state.value is MicState.Error }
                    taken.set(false)
                    retried()
                }
                // Let go while the retry timer is still waiting.
                2 -> await("another app has the microphone") { source.state.value is MicState.Error }
                3 -> {
                    hears("the wake word")
                    recorders.last().offerCode(MIC_READ_DEAD_OBJECT)
                    await("the recorder died") { source.state.value is MicState.Error }
                    retried()
                }
                4 -> {
                    hears("the wake word")
                    muted.set(true)
                    shared.holdChanged()
                    muted.set(false)
                    shared.holdChanged()
                    hears("the wake word once unmuted")
                }
                5 -> {
                    val camera = source.lease(MicPurpose.STREAM, consumer = thrower)
                    route = CaptureRoute(source = MediaRecorder.AudioSource.CAMCORDER)
                    shared.get()
                    clock.runCurrent()
                    hears("the wake word beside a failing listener")
                    camera.close()
                    clock.runCurrent()
                }
                6 -> {
                    noise.refresh()
                    noise.yieldToPage()
                    noise.resumeAfterPage()
                    noise.release()
                }
                // 7: let go as capture starts.
            }
            wake.close()
            recorders.removeIf { it.released.get() > 0 }
        }
        assertTrue(shared.shutdown(2_000))
    }

    /** The clip queue over years of days: outages, restarts, failed saves and uploads, and another home. */
    @Test fun `wake clips and their files stay bounded over many days`() {
        val folder = File(temporary.root, "clips")
        val sevenHours = 7 * 3_600_000L
        var now = 1_700_000_000_000L
        var until = 0L
        var home = "home-a"
        var pressure = false
        var failing = false
        var id = 0L
        fun load() = WakeClips(
            folder, until = { until }, versionCode = 1, storagePressure = { pressure }, clock = { now },
            sync = { if (failing) throw IOException("disk full") },
            configuredOwner = { home }, endConsent = { until = 0L }, nanoTime = { 0L },
        )
        var clips = load()
        val hit = WakeWordActivation("okay_nabu", "Okay Nabu", probability = 0.95f, cutoff = 0.9f)
        fun take(): WakeClipTake? {
            val tap = clips.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) = Unit })
            repeat(3) { tap.onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME), timestampNs = it * 10_000_000L)) }
            return tap.take(hit)
        }
        fun save() = clips.finished(checkNotNull(take()) { "no clip to save" }, true)
        fun next(): JSONObject? {
            now += 61_000
            return clips.next(++id, now, "session", "report")?.let(::JSONObject)
        }
        fun answer(result: JSONObject?, code: String? = null) = clips.result(id, now, result != null, result, code)
        fun handOver() {
            while (true) {
                val request = next() ?: return
                val result = JSONObject().put("clip", request.getString("clip"))
                answer(if (request.has("upload")) result.put("stored", true) else result.put("upload", UPLOAD))
                clips.takeUpload()?.let { clips.uploaded(it, true, now) }
            }
        }
        Churn.assertFlat(
            1_000,
            Churn.Gauge("files") { temporary.root.walkTopDown().count { it.isFile }.toLong() },
            Churn.Gauge("clips") { clips.size().toLong() },
            Churn.openFiles(),
        ) { index ->
            now += sevenHours
            if (until <= now + sevenHours) {
                until = now + WakeClips.MAX_WINDOW_MS
                clips.consentChanged()
            }
            when (val day = index % 20) {
                // Home Assistant is away for days: the queue fills and stays full.
                in 0..9 -> {
                    if (day == 0) clips.disconnect()
                    repeat(3) { take()?.let { clips.finished(it, false) } }
                    check(clips.size() <= WakeClips.MAX_CLIPS)
                }
                10 -> { clips.grant(true, home); handOver() }
                11 -> { val held = take()!!; pressure = true; clips.finished(held, true); pressure = false }
                12 -> { failing = true; save(); failing = false }
                13 -> { save(); next()!!; now += WakeClips.ACK_TIMEOUT_MS; clips.expire(now) }
                14 -> {
                    val request = next()!!
                    answer(JSONObject().put("clip", request.getString("clip")).put("upload", UPLOAD))
                    clips.disconnect()
                    clips.grant(true, home)
                }
                15 -> { next()!!; answer(null, WakeClips.CODE_INVALID) }
                16 -> {
                    save()
                    // Power lost mid-save, twice over, then a restart.
                    File(folder, "x$index.wav.tmp").writeBytes(byteArrayOf(1))
                    File(folder, "y$index.wav").writeBytes(byteArrayOf(1))
                    File(folder, "z$index.json").writeText("{")
                    clips = load()
                    clips.grant(true, home)
                }
                17 -> {
                    val request = next()!!
                    answer(JSONObject().put("clip", request.getString("clip")).put("upload", UPLOAD))
                    clips.uploaded(clips.takeUpload()!!, false, now)
                }
                18 -> { next()!!; answer(null, WakeClips.CODE_NOT_GRANTED); clips.grant(true, home); save() }
                else -> {
                    home = if (home == "home-a") "home-b" else "home-a"
                    clips.grant(true, home)
                    assertEquals("another home's clips are gone", 0, clips.size())
                    until = 0L
                }
            }
            // Checked every day: the restart above would tidy away what the days before it left.
            assertEquals("a sound and a description for each clip", 2 * clips.size(), folder.list().orEmpty().size)
        }
    }

    /** Wake words sent, replaced, refused and removed under names never used before. */
    @Test fun `wake words that come and go leave no files`() {
        val folder = File(temporary.root, "wakeword")
        fun manifest(phrase: String) = """
            {"type":"micro","wake_word":"$phrase","author":"me","model":"word.tflite","trained_languages":["en"],"version":2,
             "micro":{"probability_cutoff":0.97,"feature_step_size":10,"sliding_window_size":5,"tensor_arena_size":26080}}
        """.trimIndent()
        var accepted = true
        val catalog = WakeWordCatalog(
            bundled = object : WakeWordCatalog.BundledModels {
                override fun ids() = listOf("okay_nabu")
                override fun manifest(id: String) = manifest("Okay Nabu")
                override fun model(file: String) = byteArrayOf(1)
            },
            importDir = folder,
            accepts = { _, _ -> accepted },
        )
        Churn.assertFlat(
            200,
            Churn.Gauge("files") { folder.walkTopDown().count().toLong() },
            Churn.openFiles(),
        ) { index ->
            val name = "word_$index"
            fun send(vararg bytes: Byte) = catalog.importShared(name, manifest("Word $index").toByteArray(), bytes, setOf(WakeWordCatalog.sha256(byteArrayOf(1))))
            assertTrue(send(1) is WakeWordCatalog.ImportResult.Imported)
            assertTrue("a newer copy", send(2) is WakeWordCatalog.ImportResult.Imported)
            accepted = false
            assertTrue(catalog.import("other_$index", manifest("Other").toByteArray(), byteArrayOf(3)) is WakeWordCatalog.ImportResult.Refused)
            accepted = true
            // What a crash in the middle of an import or a download leaves.
            File(folder, ".staging-x$index").mkdirs()
            File(folder, ".download-x$index.tflite").writeBytes(byteArrayOf(1))
            assertEquals(listOf("okay_nabu", name), catalog.available().map { it.id })
            assertEquals(WakeWordCatalog.Removal.REMOVED, catalog.removeShared(name))
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val giveUp = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < giveUp) { "gave up waiting: $what" }
            Thread.sleep(1)
        }
    }

    private companion object {
        const val HELLO = 1L
        const val UPLOAD = "/api/panel_assistant/blob/u4lbZp1y6wVKw3ZQx7_3iA"

        fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

        /** How many things [owner] keeps in the collections [names]; nothing public tells their size. */
        fun kept(owner: Any, vararg names: String): Long = names.sumOf { name ->
            when (val held = field(owner, name)) {
                is Collection<*> -> held.size.toLong()
                is Map<*, *> -> held.size.toLong()
                else -> error("$name is not a collection")
            }
        }
    }
}
