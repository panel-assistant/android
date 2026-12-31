package io.panelassistant.android.panelassistant

import io.panelassistant.android.AudioPlayer
import io.panelassistant.android.assist.AnnouncementLanePlayback
import io.panelassistant.android.assist.VoiceAssistantCoordinator
import io.panelassistant.android.assist.VoiceAttention
import io.panelassistant.android.assist.VoiceSettings
import io.panelassistant.android.assist.VoiceState
import io.panelassistant.android.assist.VoiceStateAuthority
import io.panelassistant.android.assist.WakeWordEngineFactory
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.SpeechGain
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.PanelMediaPlayer
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.sensors.HaApiSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A person's broadcast from the command Panel Assistant sends to the name the dashboard shows and the result the
 * panel sends back. Only the socket and the native player are replaced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BroadcastPlaybackTest : PanelAssistantTransportOwnerFixtures() {
    @get:Rule val temporary = TemporaryFolder()

    /** Every name the dashboard was told to show, null for clearing it. */
    private val shown = mutableListOf<String?>()

    @Before fun openDashboard() {
        VoiceAttention.broadcast(false, null)
        VoiceAttention.broadcastShown = { shown += VoiceAttention.broadcastFrom }
    }

    @After fun closeDashboard() {
        VoiceAttention.haloChanged = null
        VoiceAttention.colors = emptyMap()
        VoiceAttention.cue(null, chimeEnabled = false)
        VoiceAttention.phase(VoiceState.OFF)
        VoiceAttention.broadcastShown = null
        VoiceAttention.broadcast(false, null)
        SpeechGain.current = { 1f }
        SpeechGain.streamAdaptive = true
    }

    private class Player : PanelAssistantVoiceStreamPeer {
        /** The gain each stream's output starts at, read as it is let at the speaker. */
        val gains = mutableListOf<Float>()
        override fun permitOutput(streamId: String, broadcast: Boolean): () -> Unit {
            gains += SpeechGain.forStream()
            return {}
        }
        var silent = false
        var declined = false
        var speakerReleased = CompletableDeferred(Unit)
        override fun clientId() = "C".repeat(43)
        override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) = Unit
        override fun receive(frame: ByteArray, text: Boolean) = Unit
        override fun outputDeclined(streamId: String) = declined
        override fun outputSilent(streamId: String) = silent
        override fun captureDrain(streamId: String): suspend () -> Unit = { speakerReleased.await() }
        override fun mute() = Unit
        override fun unmute() = Unit
        override fun close() = Unit
    }

    /** One connected panel; [assistant]: with the voice assistant built, which plays announcements its own way. */
    private inner class Panel(private val scope: TestScope, receipt: Boolean, assistant: Boolean) {
        val player = Player()
        private val stream = PanelAssistantVoiceStream(player, requireAcceptance = true, onBroadcast = VoiceAttention::broadcast)
        private val lane = AudioPlaybackCoordinator(
            AudioPlayer.factory(temporary.newFolder(), stream), StandardTestDispatcher(scope.testScheduler),
        )
        private val state = VoiceStateAuthority().also { state ->
            state.setChangeListener { id -> VoiceAttention.phase(state.current(), id != null && stream.isBroadcast(id)) }
        }
        private val assist = if (!assistant) null else VoiceAssistantCoordinator(
            scope = scope.backgroundScope,
            settings = { VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap()) },
            microphone = { MicrophonePresence.PROVEN },
            source = { FakeMicrophoneSource() },
            engineFactory = WakeWordEngineFactory.NONE,
            runnerFactory = { error("a broadcast opens no turn") },
            playback = AnnouncementLanePlayback(lane, onStarted = { state.set(VoiceState.RESPONDING) }),
            foregroundMicrophone = { true },
            state = state,
        ).also { it.start() }
        private val media = PanelMediaPlayer(
            streams = { _, _, _ -> error("a broadcast opens no media") },
            post = { it() },
            announce = { url, id -> assist?.announceStreamedMedia(url, id!!) ?: (lane.submitStreamForGeneration(id!!) != null) },
            cancelAnnouncement = lane::stopAnnouncements,
            ownerStopped = { assist?.ownerStopped() },
            muted = { false },
            setMuted = {},
        )
        private val grant = JSONObject().put("server_id", "S".repeat(43)).put("psk", "A".repeat(43)).put("speaker_ready", true)
            .apply { if (receipt) put("playback_receipt", true) }
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state", "commands", "voice_stream_session"), voiceStream = grant))
        private val commands = object : PanelAssistantCommandSink {
            override fun submit(command: PanelAssistantCommand, done: (PanelAssistantCommandResult) -> Unit) {
                assertTrue(media.command((command.value as CommandValue.Media).command))
                done(PanelAssistantCommandResult.Applied)
            }
            override fun approvalState(approvalId: String) = ApprovalBroker.State.ABSENT
            override fun withdrawApproval(approvalId: String) = Unit
        }
        val harness = with(scope) {
            harness(connection, shadow = Shadow(listOf("media")).reporter, commands = commands, voiceStream = stream)
        }
        val owner = harness.owner
        private var command = 0

        fun settle() {
            scope.runCurrent()
            scope.advanceTimeBy(20)
            scope.runCurrent()
        }

        fun broadcast(streamId: String, sender: Any? = null) = announce(streamId, "/panel_assistant/broadcast", sender)

        fun announce(streamId: String, url: String, sender: Any? = null) = send(
            JSONObject().put("action", "play").put("url", url).put("announce", true)
                .put("stream", true).put("stream_id", streamId).putOpt("sender", sender),
        )

        fun stop() = send(JSONObject().put("action", "stop"))

        private fun send(value: JSONObject) {
            connection.inbound.trySend(Ha.command("c${++command}", "media", value))
            settle()
        }

        fun end(streamId: String, outcome: String = "played") = receive(
            JSONObject().put("id", 1).put("type", "event")
                .put("event", JSONObject().put("kind", "voice_stream_end").put("stream_id", streamId).put("outcome", outcome)).toString(),
        )

        fun receive(frame: String) {
            connection.inbound.trySend(frame)
            settle()
        }

        fun sent(command: String) = connection.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/$command" }

        /** `(stream, outcome)` of every result sent. */
        fun results() = sent("voice_stream_result").map { it.getString("stream_id") to it.getString("outcome") }

        suspend fun close() {
            player.speakerReleased.complete(Unit)
            assist?.close()
            lane.close(1_000)
            owner.close()
        }
    }

    private fun onPanel(receipt: Boolean = true, assistant: Boolean = false, homeAssistant: String? = null, block: Panel.() -> Unit) = runTest {
        shown.clear()
        val panel = Panel(this, receipt, assistant)
        homeAssistant?.let { url -> panel.harness.session = { HaApiSession(url, "token", owner = OWNER) } }
        try {
            panel.owner.replaceDemand(DEMAND)
            panel.settle()
            panel.block()
        } finally {
            panel.close()
            runCurrent()
        }
    }

    private val person = VoiceAttention.Halo(0xFFFF8A00.toInt(), breathing = false)

    @Test fun `a broadcast starts orange with or without a name even after another colour`() {
        for (assistant in listOf(false, true)) for (sender in listOf("Alex", null)) onPanel(assistant = assistant) {
            val edges = mutableListOf<VoiceAttention.Halo?>()
            VoiceAttention.haloChanged = { edges += VoiceAttention.halo }
            broadcast("s1", sender)
            assertEquals(listOf(person), edges)
            end("s1")
            assertEquals(listOf(person, null), edges)
            if (assistant) {
                val blue = VoiceAttention.Halo(0xFF0066FF.toInt(), breathing = true)
                VoiceAttention.colors = mapOf("blue" to blue.color)
                VoiceAttention.cue("blue", chimeEnabled = false)
                VoiceAttention.phase(VoiceState.LISTENING)
                assertEquals(blue, edges.last())
                VoiceAttention.phase(VoiceState.IDLE)
                edges.clear()
                broadcast("s2", sender)
                end("s2")
                assertEquals("no flash of the previous colour", listOf(person, null), edges)
                announce("s3", "/api/tts_proxy/dinner.mp3")
                assertEquals(blue, VoiceAttention.halo)
                end("s3")
                assertEquals(null, VoiceAttention.halo)
            }
        }
    }

    @Test fun `a broadcast shows its sender until the speaker has played it out, with and without the voice assistant`() {
        for (assistant in listOf(false, true)) onPanel(assistant = assistant) {
            player.speakerReleased = CompletableDeferred()
            broadcast("s1", "Alex")
            assertEquals(listOf<String?>("Alex"), shown)
            end("s1")
            assertEquals("the last words are still in the speaker", listOf<String?>("Alex"), shown)
            assertEquals(person, VoiceAttention.halo)
            player.speakerReleased.complete(Unit)
            settle()
            assertEquals(null, VoiceAttention.halo)
            assertEquals(listOf("Alex", null), shown)
        }
    }

    @Test fun `every other way a broadcast ends removes its sender`() {
        val endings = mapOf<String, Panel.() -> Unit>(
            "stopped, before the speaker lets go" to { player.speakerReleased = CompletableDeferred(); stop() },
            "replaced by a sound that names nobody" to {
                broadcast("s2")
                assertEquals(person, VoiceAttention.halo)
                end("s2")
            },
            "failed" to { end("s1", "failed") },
            "preempted" to { end("s1", "preempted") },
            "session closed" to { receive(Ha.sessionClosed("entry_unloaded")) },
            "connection lost" to { connection.inbound.close(); settle() },
        )
        for (assistant in listOf(false, true)) for ((name, ending) in endings) onPanel(assistant = assistant) {
            broadcast("s1", "Alex")
            assertEquals(name, listOf<String?>("Alex"), shown)
            ending()
            assertEquals("$name, voice assistant $assistant", listOf("Alex", null), shown)
            assertEquals(name, null, VoiceAttention.halo)
        }
    }

    @Test fun `a newer broadcast shows its own sender`() = onPanel {
        broadcast("s1", "Alex")
        broadcast("s2", "Ann")
        assertEquals(listOf("Alex", null, "Ann"), shown)
    }

    @Test fun `a dashboard that returns after the broadcast finds no sender`() = onPanel {
        broadcast("s1", "Alex")
        VoiceAttention.broadcastShown = null
        assertEquals("one that returns while it plays finds it", "Alex", VoiceAttention.broadcastFrom)
        end("s1")
        assertEquals(null, VoiceAttention.broadcastFrom)
    }

    @Test fun `a missing or unusable sender plays the sound without a name`() {
        for (sender in listOf(null, 7, true, "", " ", "x".repeat(65))) onPanel {
            broadcast("s1", sender)
            assertEquals("$sender", listOf("applied"), sent("command_result").map { it.getString("outcome") })
            assertEquals("$sender: the sound has the speaker", listOf("s1"), sent("voice_stream_ready").map { it.getString("stream_id") })
            end("s1")
            assertEquals("$sender", emptyList<String?>(), shown)
        }
    }

    @Test fun `a broadcast plays at the panel volume in a quiet room and an ordinary announcement at the quiet share`() {
        for (quiet in listOf(0.4f, 0f)) for (assistant in listOf(false, true)) onPanel(assistant = assistant) {
            SpeechGain.current = { quiet }
            announce("s1", "/api/tts_proxy/dinner.mp3")
            end("s1")
            broadcast("s2", "Alex")
            end("s2")
            broadcast("s3")
            end("s3")
            announce("s4", "/api/tts_proxy/dinner.mp3")
            assertEquals("voice assistant $assistant: announcement, named, nameless, announcement", listOf(quiet, 1f, 1f, quiet), player.gains)
        }
    }

    @Test fun `a broadcast is recognised when Home Assistant lives under a path`() =
        onPanel(homeAssistant = "https://ha.example/ha") {
            SpeechGain.current = { 0f }
            broadcast("s1")
            end("s1")
            announce("s2", "/api/tts_proxy/dinner.mp3")
            assertEquals(listOf(1f, 0f), player.gains)
        }

    @Test fun `each stream played to its end is answered once, after the speaker, with what became of it`() {
        val speakers = mapOf<String, Player.() -> Unit>("played" to {}, "silent" to { silent = true }, "failed" to { declined = true; silent = true })
        for (assistant in listOf(false, true)) for ((outcome, speaker) in speakers) onPanel(assistant = assistant) {
            player.speaker()
            player.speakerReleased = CompletableDeferred()
            broadcast("s1", "Alex")
            end("s1")
            assertEquals("nothing is known until the speaker is done", emptyList<Pair<String, String>>(), results())
            player.speakerReleased.complete(Unit)
            settle()
            assertEquals(listOf("s1" to outcome), results())
            assertEquals("opaque-session", sent("voice_stream_result").single().getString("session"))
            broadcast("s1", "Alex")
            assertEquals("a repeated command adds no second answer", listOf("s1" to outcome), results())
            assertEquals("and names nobody over silence", listOf("Alex", null), shown)
        }
    }

    @Test fun `an integration that did not take the offer is sent no result`() = onPanel(receipt = false) {
        broadcast("s1", "Alex")
        end("s1")
        assertEquals(listOf("Alex", null), shown)
        assertTrue(results().isEmpty())
    }

    @Test fun `a stream that did not play to its own end is not answered`() {
        val endings = mapOf<String, Panel.() -> Unit>(
            "stopped" to { stop() },
            "replaced" to { broadcast("s2") },
            "stopped while the speaker drains" to {
                player.speakerReleased = CompletableDeferred()
                end("s1")
                stop()
                player.speakerReleased.complete(Unit)
                settle()
            },
            "preempted" to { end("s1", "preempted") },
            "failed at the sender" to { end("s1", "failed") },
            "session closed" to { receive(Ha.sessionClosed("entry_unloaded")) },
        )
        for (assistant in listOf(false, true)) for ((name, ending) in endings) onPanel(assistant = assistant) {
            broadcast("s1", "Alex")
            ending()
            assertEquals("$name, voice assistant $assistant", emptyList<Pair<String, String>>(), results())
        }
    }
}
