package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.ExternalBusProtocol
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.R
import io.panelassistant.android.assist.DashboardAssist
import io.panelassistant.android.assist.SatelliteTurnRunner
import io.panelassistant.android.assist.VoiceAssistantCoordinator
import io.panelassistant.android.assist.VoiceAttention
import io.panelassistant.android.assist.VoiceSettings
import io.panelassistant.android.assist.VoiceState
import io.panelassistant.android.assist.VoiceStateAuthority
import io.panelassistant.android.assist.VoiceTestTrigger
import io.panelassistant.android.assist.VoiceTimers
import io.panelassistant.android.assist.WakeClips
import io.panelassistant.android.assist.WakeSoundRig
import io.panelassistant.android.assist.WakeWordActivation
import io.panelassistant.android.assist.WakeWordEngine
import io.panelassistant.android.assist.WakeWordEngineFactory
import io.panelassistant.android.assist.voiceAssistantCoordinator
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicrophoneCheck
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The panel's side of its Assist satellite, driven through the real transport owner against a scripted
 * Home Assistant: what the panel says after hello, how a turn's audio goes out, and what it does with
 * what Home Assistant sends back.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantVoiceTest {

    @Test fun `a dashboard press names its assistant on a session that understands it`() = runTest {
        val rig = rig(voiceRunPipeline = true)
        for (pipeline in listOf("preferred", "01Kitchen", null, "last_used", "")) {
            assertEquals(VoiceTestTrigger.Result.Accepted, pressDashboard(rig, pipeline))
            val command = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
            assertEquals(pipeline?.takeIf { it.isNotEmpty() && it != "last_used" }, command.opt("pipeline_id"))
            assertTrue(command.isNull("wake_word_id"))
            assertFalse(command.getBoolean("continued"))
        }
        assertEquals(5, rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).size)
    }

    @Test fun `a legacy session keeps the existing visible refusal for a named assistant`() = runTest {
        for (advertisement in listOf(null, false, "true")) {
            val rig = rig(voiceRunPipeline = advertisement)
            for (pipeline in listOf("preferred", "01Kitchen")) {
                assertEquals(
                    R.string.dashboard_assist_cannot_choose_assistant,
                    DashboardAssist.notice(pressDashboard(rig, pipeline)),
                )
            }
            assertTrue(rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).isEmpty())
            assertEquals(VoiceTestTrigger.Result.Accepted, pressDashboard(rig, "last_used"))
            assertFalse(rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single().has("pipeline_id"))
        }
    }

    @Test fun `a conversation keeps the requested dashboard pipeline on its next turn`() = runTest {
        val rig = rig(voiceRunPipeline = true)
        assertEquals(VoiceTestTrigger.Result.Accepted, pressDashboard(rig, "01Kitchen") {
            val first = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
            rig.connection.reply(first, JSONObject().put("handler_id", 3))
            rig.connection.event(first, JSONObject().put("kind", "play").put("url", "/reply.wav")
                .put("continue_conversation", true))
            rig.connection.event(first, JSONObject().put("kind", "end"))
            runCurrent()
            val (initial, continued) = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN)
            assertEquals("01Kitchen", initial.getString("pipeline_id"))
            assertTrue(continued.getBoolean("continued"))
            assertEquals("01Kitchen", continued.opt("pipeline_id"))
        })
    }

    @Test fun `a named dashboard press cannot run after reconnecting to a legacy session`() = runTest {
        val legacy = ScriptedHa(grantVoice = true, voiceRunPipeline = null)
        val rig = rig(voiceRunPipeline = true, reconnectTo = legacy)
        val result = pressDashboard(rig, "01Kitchen", beforeCapture = {
            // The press was admitted on the new PA. A legacy PA answers before the turn is enqueued.
            rig.owner.replaceDemand(PanelAssistantTransportDemand(OWNER, IDENTITY.copy(appVersionCode = 991)))
            runCurrent()
            assertEquals(1, legacy.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).size)
        }) { state -> assertEquals(VoiceState.ERROR, state) }
        assertEquals(VoiceTestTrigger.Result.Accepted, result)
        assertTrue(rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).isEmpty())
        assertTrue(legacy.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).isEmpty())
    }

    private fun TestScope.pressDashboard(
        rig: Rig,
        pipeline: String?,
        beforeCapture: () -> Unit = {},
        afterPress: (VoiceState) -> Unit = {},
    ): VoiceTestTrigger.Result {
        val mic = FakeMicrophoneSource()
        val state = VoiceStateAuthority()
        val coordinator = VoiceAssistantCoordinator(
            scope = backgroundScope,
            settings = { VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap()) },
            microphone = { MicrophonePresence.PROVEN },
            source = { mic },
            engineFactory = WakeWordEngineFactory.NONE,
            runnerFactory = { SatelliteTurnRunner(rig.voice) },
            playback = {},
            foregroundMicrophone = { claiming ->
                if (claiming) beforeCapture()
                true
            },
            state = state,
            supportsPipelineSelection = rig.voice::supportsPipelineSelection,
        )
        coordinator.start()
        DashboardAssist.serveWith({ true }, start = coordinator::triggerDashboardAssist)
        try {
            val payload = JSONObject().put("pipeline_id", pipeline).put("start_listening", false)
            val message = JSONObject().put("type", "assist/show").put("payload", payload)
            val show = ExternalBusProtocol.parse(message.toString()) as ExternalBusProtocol.Incoming.AssistShow
            return DashboardAssist.press(show.pipelineId).also {
                runCurrent()
                afterPress(state.current())
            }
        } finally {
            DashboardAssist.reset()
            // Do not wait in real time for jobs that only this virtual-time scheduler can advance.
            coordinator.shutdown(timeoutMs = 0)
            runCurrent()
        }
    }

    @Test fun `an accepted hello that grants voice is followed by the panel's wake words`() = runTest {
        val rig = rig()
        val hello = JSONObject(rig.connection.sent.first())
        assertTrue(hello.getJSONArray("capabilities").toList().contains("voice"))

        val configuration = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).single()
        assertEquals("opaque-session", configuration.getString("session"))
        assertTrue(configuration.getBoolean("enabled"))
        assertEquals(listOf("okay_nabu", "hey_jarvis"), configuration.getJSONArray("active").toList())
        // A blank pipeline means Home Assistant's preferred one, so it is not sent at all.
        assertEquals("pipe-b", configuration.getJSONObject("pipelines").getString("hey_jarvis"))
        assertFalse(configuration.getJSONObject("pipelines").has("okay_nabu"))
        val word = configuration.getJSONArray("wake_words").getJSONObject(1)
        assertEquals("Hey Jarvis", word.getString("wake_word"))
    }

    @Test fun `an imported wake word is reported with the SHA-256 of the model the panel holds`() = runTest {
        val dir = kotlin.io.path.createTempDirectory("wakeword").toFile()
        try {
            val manifest = { phrase: String, model: String ->
                """{"type":"micro","wake_word":"$phrase","model":"$model","micro":{"probability_cutoff":0.9,"feature_step_size":10,"sliding_window_size":5}}"""
            }
            val catalog = io.panelassistant.android.assist.wakeword.WakeWordCatalog(
                bundled = object : io.panelassistant.android.assist.wakeword.WakeWordCatalog.BundledModels {
                    override fun ids() = listOf("okay_nabu")
                    override fun manifest(id: String) = manifest("Okay Nabu", "okay_nabu.tflite")
                    override fun model(file: String) = byteArrayOf(1)
                },
                importDir = dir,
                accepts = { _, _ -> true },
            )
            val model = byteArrayOf(7, 7, 7)
            catalog.import("hey_pickle", manifest("Hey Pickle", "hey_pickle.tflite").toByteArray(), model)
            val settings = VoiceSettings(enabled = true, wakeWords = listOf("okay_nabu"), pipelines = emptyMap())
            val rig = rig(
                configuration = PanelAssistantVoiceConfiguration.of(
                    MicrophoneStatus(MicrophonePresence.PROVEN), settings, catalog.available(), catalog::importedSha256,
                ),
            )
            val words = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).single().getJSONArray("wake_words")
            assertFalse(words.getJSONObject(0).has("sha256"))
            assertEquals("hey_pickle", words.getJSONObject(1).getString("id"))
            assertEquals(
                java.security.MessageDigest.getInstance("SHA-256").digest(model).joinToString("") { "%02x".format(it) },
                words.getJSONObject(1).getString("sha256"),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `the voice report says whether its words are Panel Assistant's central ones and which are still installing`() = runTest {
        val own = rig(configuration = CONFIGURATION).connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).single()
        assertFalse(own.getBoolean("central"))
        assertEquals(0, own.getJSONArray("missing").length())
        val central = rig(configuration = CONFIGURATION.copy(central = true, missing = listOf("nocturna")))
            .connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).single()
        assertTrue(central.getBoolean("central"))
        assertEquals(listOf("nocturna"), central.getJSONArray("missing").toList())
    }

    @Test fun `a panel with nothing to configure offers no voice`() = runTest {
        val rig = rig(configuration = null)
        val hello = JSONObject(rig.connection.sent.first())
        assertFalse(hello.getJSONArray("capabilities").toList().contains("voice"))
        assertTrue(rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).isEmpty())
    }

    /** The hello and configuration a panel sends for [microphone], built the way the service builds them. */
    private fun TestScope.describe(microphone: MicrophoneStatus): Pair<Boolean, JSONObject?> {
        val settings = VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap())
        val rig = rig(configuration = PanelAssistantVoiceConfiguration.of(microphone, settings, emptyList()))
        val offered = JSONObject(rig.connection.sent.first()).getJSONArray("capabilities").toList().contains("voice")
        return offered to rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION).singleOrNull()
    }

    @Test fun `a panel whose unproven microphone passed its check offers voice and says so`() = runTest {
        val (offered, configuration) = describe(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.PASSED))
        assertTrue(offered)
        val microphone = configuration!!.getJSONObject("microphone")
        assertEquals("unproven", microphone.getString("presence"))
        assertEquals("passed", microphone.getString("check"))
        assertFalse(microphone.has("detail"))
    }

    @Test fun `a panel whose microphone failed its check still offers voice and tells Home Assistant why`() = runTest {
        val (offered, configuration) = describe(
            MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.NO_AUDIO, "AudioRecord could not be opened"),
        )
        assertTrue("the owner's switch stays reachable so the check can be retried", offered)
        assertTrue(configuration!!.getBoolean("enabled"))
        val microphone = configuration.getJSONObject("microphone")
        assertEquals("no_audio", microphone.getString("check"))
        assertEquals("AudioRecord could not be opened", microphone.getString("detail"))
        assertEquals("silent", describe(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.SILENT))
            .second!!.getJSONObject("microphone").getString("check"))
    }

    @Test fun `a panel with no microphone offers no voice at all`() = runTest {
        val (offered, configuration) = describe(MicrophoneStatus(MicrophonePresence.ABSENT))
        assertFalse(offered)
        assertEquals(null, configuration)
    }

    @Test fun `every microphone presence reaches the describe as itself`() = runTest {
        MicrophonePresence.entries.forEach { presence ->
            val (offered, configuration) = describe(MicrophoneStatus(presence))
            assertEquals(presence.toString(), presence != MicrophonePresence.ABSENT, offered)
            if (offered) assertEquals(presence.wireValue, configuration!!.getJSONObject("microphone").getString("presence"))
        }
    }

    @Test fun `audio heard before Home Assistant names the handler goes out first, in order, then the end`() = runTest {
        val rig = rig()
        val turn = rig.voice.begin("hey_jarvis", continued = false)!!
        // Said straight after the wake word, before the turn has even been requested.
        turn.onFrame(frame(1, -2))
        turn.onFrame(frame(3, 4))
        runCurrent()
        val run = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
        assertEquals("hey_jarvis", run.getString("wake_word_id"))
        assertFalse(run.getBoolean("continued"))
        assertTrue(rig.connection.binary.isEmpty())

        rig.connection.reply(run, JSONObject().put("handler_id", 7))
        runCurrent()
        turn.onFrame(frame(5, 6))
        turn.endAudio()
        runCurrent()

        assertEquals(4, rig.connection.binary.size)
        assertArrayEquals(byteArrayOf(7, 1, 0, -2, -1), rig.connection.binary[0])
        assertArrayEquals(byteArrayOf(7, 3, 0, 4, 0), rig.connection.binary[1])
        assertArrayEquals(byteArrayOf(7, 5, 0, 6, 0), rig.connection.binary[2])
        assertArrayEquals(byteArrayOf(7), rig.connection.binary[3])
    }

    @Test fun `a turn's end says how Home Assistant ended it, and drops what is not a code`() = runTest {
        val rig = rig()
        val turn = rig.voice.begin("okay_nabu", continued = false)!!
        runCurrent()
        val run = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
        rig.connection.reply(run, JSONObject().put("handler_id", 3))
        rig.connection.event(run, JSONObject().put("kind", "end").put("outcome", "error").put("code", "no_intent_match"))
        runCurrent()
        assertEquals(VoiceTurnEvent.End("error", "no_intent_match"), turn.events.receive())

        val second = rig.voice.begin("okay_nabu", continued = false)!!
        runCurrent()
        val next = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
        rig.connection.reply(next, JSONObject().put("handler_id", 4))
        rig.connection.event(next, JSONObject().put("kind", "end").put("outcome", "a sentence, not a code").put("code", 7))
        runCurrent()
        assertEquals(VoiceTurnEvent.End(), second.events.receive())
    }

    @Test fun `a turn hears when to stop, what to play from its own server, and that it is over`() = runTest {
        val rig = rig()
        val turn = rig.voice.begin(null, continued = true)!!
        runCurrent()
        val run = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
        assertTrue(run.isNull("wake_word_id"))
        assertTrue(run.getBoolean("continued"))
        rig.connection.reply(run, JSONObject().put("handler_id", 3))
        rig.connection.event(run, JSONObject().put("kind", "listen_end"))
        rig.connection.event(
            run,
            JSONObject().put("kind", "play").put("url", "/api/tts_proxy/a.mp3").put("continue_conversation", true),
        )
        rig.connection.event(run, JSONObject().put("kind", "end"))
        runCurrent()

        assertEquals(VoiceTurnEvent.ListenEnd, turn.events.receive())
        assertEquals(VoiceTurnEvent.Play("https://ha.example/api/tts_proxy/a.mp3", true), turn.events.receive())
        assertEquals(VoiceTurnEvent.End(), turn.events.receive())

        rig.voice.played(null)
        runCurrent()
        val played = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_PLAYED).single()
        assertFalse(played.has("announce_id"))
    }

    @Test fun `an announcement is handed over resolved, and its end is reported by id`() = runTest {
        val rig = rig()
        rig.connection.inbound.trySend(
            JSONObject().put("id", 1).put("type", "event").put(
                "event",
                JSONObject().put("kind", "voice_announce").put("announce_id", "abc_1")
                    .put("url", "/api/tts_proxy/b.mp3").put("preannounce_url", JSONObject.NULL)
                    .put("listen_after", true).put("message", "Stop what you are doing."),
            ).toString(),
        )
        runCurrent()
        assertEquals(
            listOf(PanelAssistantAnnouncement("abc_1", "https://ha.example/api/tts_proxy/b.mp3", null, true, message = "Stop what you are doing.")),
            rig.announcements,
        )
        rig.voice.played("abc_1")
        rig.voice.played("abc_1", stopped = true)
        runCurrent()
        val played = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_PLAYED)
        assertEquals(listOf("abc_1", "abc_1"), played.map { it.getString("announce_id") })
        assertEquals("only a stop says how it ended", listOf(null, "stopped"), played.map { it.optString("outcome").ifEmpty { null } })
    }

    @Test fun `a streamed announcement and a streamed reply carry the stream they name, and the URL path carries none`() = runTest {
        val rig = rig()
        fun announce(id: String, stream: Any?, streamId: Any? = null) = rig.connection.inbound.trySend(
            JSONObject().put("id", 1).put("type", "event").put(
                "event",
                JSONObject().put("kind", "voice_announce").put("announce_id", id).put("url", "/api/tts_proxy/b.mp3")
                    .put("listen_after", false).apply {
                        if (stream != null) put("stream", stream)
                        if (streamId != null) put("stream_id", streamId)
                    },
            ).toString(),
        )
        announce("streamed", true, "s1")
        announce("plain", null)
        announce("not_boolean", "yes", "s1")
        announce("no_id", true)
        announce("id_not_text", true, 7)
        announce("id_malformed", true, "a b")
        runCurrent()
        assertEquals(listOf("s1", null, null, null, null, null), rig.announcements.map { it.stream })

        val turn = rig.voice.begin(null, continued = false)!!
        runCurrent()
        val run = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
        rig.connection.reply(run, JSONObject().put("handler_id", 3))
        rig.connection.event(run, JSONObject().put("kind", "play").put("url", "/r.mp3").put("stream", true).put("stream_id", "s2"))
        rig.connection.event(run, JSONObject().put("kind", "play").put("url", "/s.mp3"))
        runCurrent()
        assertEquals(VoiceTurnEvent.Play("https://ha.example/r.mp3", false, "s2"), turn.events.receive())
        assertEquals(VoiceTurnEvent.Play("https://ha.example/s.mp3", false, null), turn.events.receive())
    }

    @Test fun `Home Assistant's pipeline colours reach the panel, and a malformed one is dropped`() = runTest {
        val rig = rig()
        rig.connection.inbound.trySend(
            JSONObject().put("id", 1).put("type", "event").put(
                "event",
                JSONObject().put("kind", "voice_colors").put(
                    "colors",
                    JSONObject().put("okay_nabu", "#3D8BFF").put("hey_jarvis", "#00ff88")
                        .put("alexa", "blue").put("hey_mycroft", 7),
                ),
            ).toString(),
        )
        runCurrent()
        assertEquals(
            listOf(mapOf("okay_nabu" to 0xFF3D8BFF.toInt(), "hey_jarvis" to 0xFF00FF88.toInt())),
            rig.colors,
        )
        assertTrue("colours are not an announcement", rig.announcements.isEmpty())
    }

    @Test fun `the wake words shared with another panel are forgotten with the session that named them`() = runTest {
        val rig = rig()
        val event = JSONObject().put("kind", "voice_shared_wake_words").put("wake_words", org.json.JSONArray(listOf("okay_nabu")))
        rig.connection.inbound.trySend(JSONObject().put("id", 1).put("type", "event").put("event", event).toString())
        runCurrent()
        assertEquals(setOf("okay_nabu"), rig.voice.sharedWakeWords)
        rig.voice.close()
        assertTrue("a panel with no session answers by itself", rig.voice.sharedWakeWords.isEmpty())
    }

    @Test fun `the timers Home Assistant sends count down until it says otherwise or the session ends`() = runTest {
        val rig = rig()
        fun send(vararg timers: JSONObject) {
            val event = JSONObject().put("kind", "voice_timers").put("timers", org.json.JSONArray(timers.toList()))
            rig.connection.inbound.trySend(JSONObject().put("id", 1).put("type", "event").put("event", event).toString())
            runCurrent()
        }
        val eggs = JSONObject().put("name", "eggs").put("seconds_left", 240)
        send(eggs, JSONObject().put("name", JSONObject.NULL).put("seconds_left", 90), JSONObject().put("name", "broken"))
        assertEquals("1:30", rig.timers.shown()?.time)
        assertEquals(1, rig.timers.shown()?.more)
        testScheduler.advanceTimeBy(31_000)
        assertEquals("0:59", rig.timers.shown()?.time)

        send(eggs)
        assertEquals("4:00", rig.timers.shown()?.time)
        assertEquals("eggs", rig.timers.shown()?.name)

        rig.voice.close()
        assertEquals("a timer whose changes can no longer be heard is not shown", null, rig.timers.shown())
    }

    @Test fun `leaving a turn Home Assistant has not ended cancels it there`() = runTest {
        val rig = rig()
        val turn = rig.voice.begin("okay_nabu", continued = false)!!
        runCurrent()
        val run = rig.connection.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
        rig.connection.reply(run, JSONObject().put("handler_id", 9))
        runCurrent()
        turn.close()
        runCurrent()
        val cancel = rig.connection.sentOfType("unsubscribe_events").single()
        assertEquals(run.getLong("id"), cancel.getLong("subscription"))
    }

    @Test fun `a session that ends takes its turns with it`() = runTest {
        val rig = rig()
        val turn = rig.voice.begin("okay_nabu", continued = false)!!
        runCurrent()
        rig.connection.inbound.trySend(
            JSONObject().put("id", 1).put("type", "event")
                .put("event", JSONObject().put("kind", "session_closed").put("reason", "entry_unloaded")).toString(),
        )
        runCurrent()
        assertEquals(VoiceTurnEvent.Failed(PanelAssistantVoice.CODE_SESSION_CLOSED), turn.events.receive())
        assertEquals(VoiceTurnEvent.End(), turn.events.receive())
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test fun `Wake sound off silences the chime of every listen and keeps the ripple and the card`() = runTest {
        val rig = rig()
        val ha = rig.connection
        val mic = FakeMicrophoneSource()
        val config = Config(fakePreferences(mapOf("voice_enabled" to true)).instance)
        var ripples = 0
        val oldRipple = VoiceAttention.ripple
        VoiceAttention.ripple = { ripples++ }
        val sound = WakeSoundRig()
        val audio = AudioPlaybackCoordinator(
            AudioPlaybackRunFactory {
                object : AudioPlaybackRun {
                    override suspend fun execute() = Unit
                    override fun cancel() = Unit
                }
            },
            StandardTestDispatcher(testScheduler),
        )
        var fire = false
        val coordinator = voiceAssistantCoordinator(
            context = ContextWrapper(null),
            config = config,
            scope = backgroundScope,
            audio = audio,
            microphone = { MicrophonePresence.PROVEN },
            onMicrophoneStatus = {},
            muted = { false },
            foregroundMicrophone = { true },
            state = VoiceStateAuthority(),
            engineFactory = WakeWordEngineFactory { _, hit ->
                object : WakeWordEngine {
                    override fun onFrame(frame: PcmFrame) {
                        if (fire) hit(WakeWordActivation("okay_nabu", "Okay Nabu", frame.timestampNs))
                    }
                    override fun close() = Unit
                }
            },
            voice = rig.voice,
            log = {},
            source = { mic },
            wakeClips = WakeClips(temporary.newFolder(), until = { 0L }, versionCode = 1),
        )
        sound.audible(true)
        var frames = 0
        fun feed(wake: Boolean = false) {
            fire = wake
            mic.pushFrame(ShortArray(160), frames++ * 10_000_000L)
            runCurrent()
        }
        fun chimed(): Boolean = !sound.takeChime().isEmpty()

        coordinator.start()
        try {
            // One listener throughout: the switch is read as each listen starts.
            for (on in listOf(true, false, true)) for (verified in listOf(false, true)) {
                val case = "switch on=$on, Home Assistant checks the wake word=$verified"
                config.setRaw(requireNotNull(SettingsRegistry.spec("voice_wake_chime")), on.toString())
                val words = JSONObject().apply { if (verified) put("okay_nabu", "Okay Nabu") }
                ha.event(JSONObject(ha.sent.first()), JSONObject().put("kind", "voice_verification").put("wake_words", words))
                runCurrent()
                ripples = 0
                repeat(3) { feed() }
                feed(wake = true)
                val first = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
                assertEquals(case, verified, first.has("wake_word_audio_ms"))
                assertEquals(case, on && !verified, chimed())
                ha.reply(first, JSONObject().put("handler_id", 7))
                ha.event(first, JSONObject().put("kind", "play").put("url", "/reply.wav").put("continue_conversation", true))
                ha.event(first, JSONObject().put("kind", "end"))
                runCurrent()
                val followUp = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
                assertTrue(case, followUp.getBoolean("continued"))
                assertEquals("$case, before a follow-up question", on, chimed())
                assertEquals(case, 2, ripples)
                assertTrue(case, VoiceAttention.conversation.card != null)
                ha.reply(followUp, JSONObject().put("handler_id", 8))
                ha.event(followUp, JSONObject().put("kind", "end"))
                runCurrent()
            }
        } finally {
            coordinator.shutdown(timeoutMs = 0)
            runCurrent()
            sound.close()
            VoiceAttention.ripple = oldRipple
        }
    }

    @Test fun `verified wake streams the ring and queued speech once then rearms quietly on rejection`() = runTest {
        val rig = rig()
        val ha = rig.connection
        val mic = FakeMicrophoneSource()
        val state = VoiceStateAuthority()
        val phases = mutableListOf<VoiceState>()
        state.setChangeListener { phases += state.current() }
        val chimes = mutableListOf<Boolean>()
        val played = mutableListOf<String>()
        val clips = WakeClips(temporary.newFolder(), until = { 0L }, versionCode = 1)
        var fire = false
        val coordinator = VoiceAssistantCoordinator(
            scope = backgroundScope,
            settings = { VoiceSettings(true, listOf("okay_nabu"), emptyMap()) },
            microphone = { MicrophonePresence.PROVEN },
            source = { mic },
            engineFactory = WakeWordEngineFactory { _, hit ->
                object : WakeWordEngine {
                    override fun onFrame(frame: PcmFrame) {
                        if (fire) hit(WakeWordActivation("okay_nabu", "Okay Nabu", frame.timestampNs))
                    }
                    override fun close() = Unit
                }
            },
            runnerFactory = { SatelliteTurnRunner(rig.voice) },
            playback = { played += it },
            foregroundMicrophone = { true },
            state = state,
            attention = { _, chime -> chimes += chime },
            wakeClips = clips,
            voice = rig.voice,
        )
        fun verify(words: JSONObject) {
            ha.event(JSONObject(ha.sent.first()), JSONObject().put("kind", "voice_verification").put("wake_words", words))
            runCurrent()
        }
        val start = 0L
        fun feed(n: Int, wake: Boolean = false) {
            fire = wake
            mic.pushFrame(ShortArray(160) { (n * 160 + it).toShort() }, start + n * 10_000_000L)
        }
        coordinator.start()
        try {
            verify(JSONObject().put("okay_nabu", "Okay Nabu"))
            repeat(304) { feed(it) }
            feed(304, wake = true)
            feed(305) // Already queued behind the hit, before the runner even gets CPU.
            runCurrent()
            val run = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).single()
            assertEquals(3000, run.getInt("wake_word_audio_ms"))
            assertEquals("okay_nabu", run.getString("wake_word_id"))
            assertTrue(ha.binary.isEmpty())
            feed(306)
            ha.reply(run, JSONObject().put("handler_id", 7))
            runCurrent()
            feed(307)
            runCurrent()
            val samples = ByteBuffer.allocate(303 * 320).order(ByteOrder.LITTLE_ENDIAN)
            for (bytes in ha.binary) {
                assertEquals(7, bytes.first().toInt())
                samples.put(bytes, 1, bytes.size - 1)
            }
            assertEquals(samples.capacity(), samples.position())
            samples.flip()
            assertArrayEquals(ShortArray(303 * 160) { (5 * 160 + it).toShort() },
                ShortArray(303 * 160) { samples.short })
            ha.event(run, JSONObject().put("kind", "end").put("outcome", "wake_word_rejected"))
            runCurrent()
            assertEquals(VoiceState.IDLE, state.current())
            assertFalse(phases.contains(VoiceState.ERROR))
            assertEquals(listOf(false), chimes)
            assertTrue(played.isEmpty())
            assertEquals(null, coordinator.diagnostics().lastCommand)
            assertEquals(0, clips.size())

            // A replacement request discards both the old ring and the frame in flight.
            feed(306)
            verify(JSONObject().put("okay_nabu", "Okay Nabu"))
            feed(307)
            // Only the first turn of the conversation carries the new ring.
            feed(308)
            feed(309, wake = true)
            runCurrent()
            val accepted = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
            assertEquals(20, accepted.getInt("wake_word_audio_ms"))
            ha.reply(accepted, JSONObject().put("handler_id", 8))
            ha.event(accepted, JSONObject().put("kind", "play").put("url", "/reply.wav")
                .put("continue_conversation", true))
            ha.event(accepted, JSONObject().put("kind", "end"))
            runCurrent()
            val continued = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
            assertTrue(continued.getBoolean("continued"))
            assertEquals(listOf("https://ha.example/reply.wav"), played)
            assertFalse(continued.has("wake_word_audio_ms"))
            ha.reply(continued, JSONObject().put("handler_id", 9))
            ha.event(continued, JSONObject().put("kind", "end"))
            runCurrent()

            // Another panel in the room hears it too: the wake audio stays here, unsounded, unless this one is picked.
            fun share(vararg words: String) {
                val shared = JSONObject().put("kind", "voice_shared_wake_words").put("wake_words", JSONArray(words.toList()))
                ha.event(JSONObject(ha.sent.first()), shared)
                runCurrent()
            }
            share("okay_nabu")
            val streamed = ha.binary.size
            feed(309)
            feed(309, wake = true)
            runCurrent()
            val claimed = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
            assertTrue(claimed.has("wake_word_audio_ms"))
            assertTrue(claimed.has("wake_claim"))
            ha.inbound.trySend(
                JSONObject().put("id", claimed.getLong("id")).put("type", "result").put("success", false)
                    .put("error", JSONObject().put("code", "duplicate_wake_up_detected")).toString(),
            )
            runCurrent()
            assertEquals(streamed, ha.binary.size)
            assertEquals(listOf(false, false, true), chimes)
            assertEquals(VoiceState.IDLE, state.current())
            share()

            verify(JSONObject())
            feed(310, wake = true)
            runCurrent()
            val legacy = ha.sentOfType(PanelAssistantVoice.COMMAND_VOICE_RUN).last()
            assertFalse(legacy.has("wake_word_audio_ms"))
            assertEquals(listOf(false, false, true, true), chimes)
        } finally {
            coordinator.shutdown(timeoutMs = 0)
            runCurrent()
        }
    }

    private class Rig(
        val voice: PanelAssistantVoice,
        val connection: ScriptedHa,
        val announcements: MutableList<PanelAssistantAnnouncement>,
        val colors: MutableList<Map<String, Int>>,
        val timers: VoiceTimers,
        val owner: PanelAssistantTransportOwner,
    )

    private fun TestScope.rig(
        configuration: PanelAssistantVoiceConfiguration? = CONFIGURATION,
        voiceRunPipeline: Any? = null,
        reconnectTo: ScriptedHa? = null,
    ): Rig {
        val connection = ScriptedHa(grantVoice = configuration != null, voiceRunPipeline)
        val sockets = ArrayDeque(listOfNotNull(connection, reconnectTo))
        val announcements = mutableListOf<PanelAssistantAnnouncement>()
        val colors = mutableListOf<Map<String, Int>>()
        val timers = VoiceTimers { testScheduler.currentTime }
        val voice = PanelAssistantVoice(
            backgroundScope, { configuration }, { announcements += it }, onColors = { colors += it }, onTimers = timers::set,
        )
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            connector = { _, _ -> sockets.removeFirstOrNull() ?: error("unexpected reconnect") },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime },
            jitter = { bound -> bound },
            observeForHello = { true },
            voice = voice,
        )
        owner.replaceDemand(PanelAssistantTransportDemand(OWNER, IDENTITY))
        runCurrent()
        return Rig(voice, connection, announcements, colors, timers, owner)
    }

    /** Home Assistant's side of one socket: accepts hello and voice configuration, records the rest. */
    private class ScriptedHa(
        private val grantVoice: Boolean,
        private val voiceRunPipeline: Any?,
    ) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        val binary = mutableListOf<ByteArray>()

        fun sentOfType(type: String): List<JSONObject> =
            sent.map(::JSONObject).filter { it.optString("type") == type }

        fun reply(request: JSONObject, result: JSONObject) {
            inbound.trySend(
                JSONObject().put("id", request.getLong("id")).put("type", "result").put("success", true)
                    .put("result", result).toString(),
            )
        }

        fun event(request: JSONObject, event: JSONObject) {
            inbound.trySend(
                JSONObject().put("id", request.getLong("id")).put("type", "event").put("event", event).toString(),
            )
        }

        override suspend fun send(text: String) {
            sent += text
            val frame = JSONObject(text)
            when (frame.getString("type")) {
                "panel_assistant/hello" -> reply(
                    frame,
                    JSONObject().put("protocol", 5).put("session", "opaque-session")
                        .put("capabilities", JSONArray(if (grantVoice) listOf("voice") else emptyList<String>()))
                        .put("voice_run_pipeline", voiceRunPipeline)
                        .put("integration", JSONObject().put("version", "0.7.0")),
                )
                PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION -> reply(frame, JSONObject())
                "ping" -> inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
            }
        }

        override suspend fun sendBinary(bytes: ByteArray) {
            binary += bytes
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() {
            inbound.close()
        }
    }

    private companion object {
        val OWNER = HaAuthOwner(url = "https://ha.example", refreshToken = "refresh", clientId = "", staticAccessToken = "")
        val IDENTITY = PanelAssistantHelloIdentity(did = "0".repeat(64), appVersion = "0.9.9-rc1", appVersionCode = 990)
        val CONFIGURATION = PanelAssistantVoiceConfiguration(
            enabled = true,
            wakeWords = listOf(
                PanelAssistantWakeWord("okay_nabu", "Okay Nabu", listOf("en")),
                PanelAssistantWakeWord("hey_jarvis", "Hey Jarvis", listOf("en")),
            ),
            active = listOf("okay_nabu", "hey_jarvis"),
            pipelines = mapOf("okay_nabu" to "", "hey_jarvis" to "pipe-b"),
        )

        fun frame(vararg samples: Int) = PcmFrame(ShortArray(samples.size) { samples[it].toShort() }, timestampNs = 0L)

        fun JSONArray.toList(): List<Any> = List(length()) { get(it) }
    }
}
