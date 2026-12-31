package io.panelassistant.android.assist

import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
import io.panelassistant.android.media.PanelMediaCommand
import io.panelassistant.android.media.PanelMediaPlayer
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnnouncementLanePlaybackTest {
    @Test fun reportsTheExactAcceptedGenerationSeparatelyFromTheStartedSignal() = runTest {
        val coordinator = AudioPlaybackCoordinator(
            AudioPlaybackRunFactory {
                object : AudioPlaybackRun {
                    override suspend fun execute() = Unit
                    override fun cancel() = Unit
                }
            },
            StandardTestDispatcher(testScheduler),
        )
        val generations = mutableListOf<Long>()
        var starts = 0
        val playback = AnnouncementLanePlayback(
            coordinator,
            onStarted = { starts++ },
            onGeneration = generations::add,
        )
        val job = launch { playback.play("spoken-instruction") }
        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(listOf(1L), generations)
        assertEquals(1, starts)
        assertTrue(coordinator.close(1_000L))
    }

    /** A real session-side stream whose speaker can hold its release after the server ended speech. */
    private class StreamedLane(
        scope: TestScope,
        private val release: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        speakerReady: Boolean = false,
        private val playUrl: suspend (String) -> Unit = { error("a streamed reply fetches no URL") },
    ) {
        val player = mutableSetOf<String>()
        val draining = CompletableDeferred<String>()
        val busy = mutableListOf<Boolean>()
        val stream = io.panelassistant.android.panelassistant.PanelAssistantVoiceStream(
            object : io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamPeer {
                override fun clientId() = "C".repeat(43)
                override fun open(grant: io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) = Unit
                override fun receive(frame: ByteArray, text: Boolean) = Unit
                override fun retire(streamId: String) { player += streamId }
                override fun captureDrain(streamId: String): suspend () -> Unit = {
                    draining.complete(streamId)
                    release.await()
                }
                override suspend fun awaitRetiredOutput() { release.await() }
                override fun mute() = Unit
                override fun unmute() = Unit
                override fun close() = Unit
            },
        ).also { it.open("session", io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32), speakerReady = speakerReady)) }
        val coordinator = AudioPlaybackCoordinator(
            object : AudioPlaybackRunFactory {
                override fun create(url: String): AudioPlaybackRun = object : AudioPlaybackRun {
                    override suspend fun execute() = playUrl(url)
                    override fun cancel() = Unit
                }
                override fun createStream(streamId: String): AudioPlaybackRun = io.panelassistant.android.media.StreamedSpeechRun(stream, streamId)
                override fun streamEnded(streamId: String) = stream.ended(streamId)
                override fun retireStream(streamId: String) = stream.retire(streamId)
                override suspend fun awaitRetiredOutput() = stream.awaitRetiredOutput()
            },
            StandardTestDispatcher(scope.testScheduler),
            onBusyChanged = { busy += it },
        )

        fun end(streamId: String, listenAfter: Boolean) =
            told(JSONObject().put("kind", "voice_stream_end").put("stream_id", streamId).put("outcome", "played").put("listen_after", listenAfter))

        fun told(event: JSONObject) = stream.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", event), 1L)

        fun sent(): List<JSONObject> = generateSequence(2L) { it + 1 }.map { stream.next(it) }.takeWhile { it != null }.map { JSONObject(it!!) }.toList()
    }

    @Test fun aStreamedRunHoldsTheLaneAndSoTheMediaUntilItsEndThenReturnsItsListenAfter() = runTest {
        val lane = StreamedLane(this)
        val playback = AnnouncementLanePlayback(lane.coordinator)
        val reply = async { playback.playStream("s1") }
        runCurrent()
        advanceTimeBy(9_000L)
        runCurrent()
        assertFalse("before the idle watchdog, the run waits for Panel Assistant's end", reply.isCompleted)
        assertEquals("the lane, and so the panel's media, is held", listOf(true), lane.busy)
        lane.end("s1", listenAfter = true)
        runCurrent()
        advanceTimeBy(10L)
        assertTrue("the end's listen_after comes back", reply.await())
        assertEquals("released at the end", listOf(true, false), lane.busy)
        assertTrue("an ended run asks Panel Assistant for nothing", lane.sent().isEmpty())

        val quiet = async { playback.playStream("s2") }
        runCurrent()
        lane.end("s2", listenAfter = false)
        runCurrent()
        advanceTimeBy(10L)
        assertFalse(quiet.await())
        assertTrue(lane.coordinator.close(1_000L))
    }

    /** While a reply's agent uses a tool, Panel Assistant sends no sound for up to 15 s, but says every 5 s that the reply goes on. */
    @Test fun aReplyIsKeptThroughASilenceInWhichPanelAssistantSaysThatItGoesOn() = runTest {
        val lane = StreamedLane(this, speakerReady = true)
        assertTrue(lane.stream.accept("s1"))
        val reply = async { AnnouncementLanePlayback(lane.coordinator).playStream("s1") }
        runCurrent()
        assertEquals("panel_assistant/voice_stream_ready", lane.sent().single().getString("type"))
        for (wait in listOf(5_000L, 5_000L, 4_000L)) {
            lane.told(JSONObject().put("kind", "voice_stream_progress").put("stream_id", "s1"))
            advanceTimeBy(wait)
            runCurrent()
        }
        assertFalse(reply.isCompleted)
        assertTrue("it is not given up", lane.sent().isEmpty())
        lane.end("s1", listenAfter = true)
        runCurrent()
        advanceTimeBy(10L)
        assertTrue("its question is listened to", reply.await())
        assertTrue(lane.coordinator.close(1_000L))
    }

    @Test fun cancellingAStreamedRunSilencesAndAsksPanelAssistantToStopThatStream() = runTest {
        val lane = StreamedLane(this)
        val generation = requireNotNull(lane.coordinator.submitStreamForGeneration("s7"))
        runCurrent()
        assertTrue(lane.coordinator.cancelGeneration(generation))
        runCurrent()
        assertEquals(setOf("s7"), lane.player)
        val stop = lane.sent().single()
        assertEquals("panel_assistant/voice_stream_stop", stop.getString("type"))
        assertEquals("s7", stop.getString("stream_id"))
        assertEquals("session", stop.getString("session"))
        assertTrue(lane.coordinator.close(1_000L))
    }

    @Test fun nativeStopDuringStreamDrainEndsAssistWithoutOpeningTheFollowUpMicrophone() = runTest {
        val releaseSpeaker = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<String>()
        val finishReplacement = CompletableDeferred<Unit>()
        val lane = StreamedLane(this, releaseSpeaker) { url ->
            replacementStarted.complete(url)
            finishReplacement.await()
        }
        val mic = FakeMicrophoneSource()
        val state = VoiceStateAuthority()
        val voice = PanelAssistantVoice(backgroundScope, { null }, {}).also {
            it.open(
                object : PanelAssistantTransportConnection {
                    override suspend fun send(text: String) = Unit
                    override suspend fun receive(timeoutMs: Long): String? = null
                    override suspend fun close() = Unit
                    override suspend fun sendBinary(bytes: ByteArray) = Unit
                },
                "session",
                "https://ha.example",
            )
        }
        val assist = VoiceAssistantCoordinator(
            scope = backgroundScope,
            settings = { VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap()) },
            microphone = { MicrophonePresence.PROVEN },
            source = { mic },
            engineFactory = WakeWordEngineFactory.NONE,
            runnerFactory = { SatelliteTurnRunner(voice) },
            playback = AnnouncementLanePlayback(lane.coordinator, onStarted = { state.set(VoiceState.RESPONDING) }),
            foregroundMicrophone = { true },
            state = state,
        )
        val media = PanelMediaPlayer(
            streams = { _, _, _ -> error("Stop does not open music") },
            post = { it() },
            announce = { url, stream ->
                check(stream == null)
                lane.coordinator.submitForGeneration(url, speech = true) != null
            },
            cancelAnnouncement = lane.coordinator::stopAnnouncements,
            ownerStopped = assist::ownerStopped,
            muted = { false },
            setMuted = {},
        )
        var nextId = 2L
        val played = mutableListOf<JSONObject>()
        fun requestedTurns(): List<JSONObject> = buildList {
            while (true) {
                val command = voice.next(nextId) ?: break
                nextId++
                val json = JSONObject(command)
                when (json.optString("type")) {
                    PanelAssistantVoice.COMMAND_VOICE_RUN -> add(json)
                    PanelAssistantVoice.COMMAND_VOICE_PLAYED -> played += json
                }
            }
        }
        fun event(runId: Long, event: JSONObject) {
            voice.onFrame(JSONObject().put("id", runId).put("type", "event").put("event", event), 1L)
        }

        try {
            // The test advertises no configuration, so consume the initial configuration slot.
            voice.next(1L)
            assist.start()
            assertEquals(VoiceTestTrigger.Result.Accepted, assist.trigger())
            runCurrent()
            val runId = requestedTurns().single().getLong("id")
            assertEquals("the initial turn opens the microphone", listOf(MicPurpose.ASSIST), mic.activeLeases.map { it.purpose })
            voice.onFrame(
                JSONObject().put("id", runId).put("type", "result").put("success", true)
                    .put("result", JSONObject().put("handler_id", 5)),
                1L,
            )
            event(runId, JSONObject().put("kind", "play").put("url", "/reply.wav")
                .put("stream", true).put("stream_id", "reply").put("continue_conversation", true))
            event(runId, JSONObject().put("kind", "end").put("outcome", "replied"))
            runCurrent()

            lane.end("reply", listenAfter = true)
            runCurrent()
            assertTrue("the wire ended while the reply still owns the speaker", lane.draining.isCompleted)
            assertEquals("reply", lane.draining.getCompleted())
            assertEquals(VoiceState.RESPONDING, state.current())
            assertTrue("the first turn already closed its microphone", mic.activeLeases.isEmpty())

            assertTrue(media.command(PanelMediaCommand.Stop))
            val replacement = "https://ha.example/next-announcement.wav"
            assertTrue(media.command(PanelMediaCommand.Play(replacement, announce = true)))
            advanceTimeBy(10L)
            runCurrent()
            assertTrue("Stop retires the reply even after its wire end", "reply" in lane.player)
            assertTrue("no continued turn is requested during speaker release", requestedTurns().isEmpty())
            assertTrue("no playback acknowledgment is sent before the stopped speaker releases", played.isEmpty())
            assertFalse("the replacement cannot play while the stopped reply owns the speaker", replacementStarted.isCompleted)
            assertEquals("no follow-up microphone lease during speaker release", 1, mic.leases.count { it.purpose == MicPurpose.ASSIST })

            releaseSpeaker.complete(Unit)
            advanceTimeBy(10L)
            runCurrent()
            assertTrue("no continued turn is requested after speaker release", requestedTurns().isEmpty())
            assertEquals("no follow-up microphone lease after speaker release", 1, mic.leases.count { it.purpose == MicPurpose.ASSIST })
            val acknowledgment = played.single()
            assertEquals("stopped", acknowledgment.optString("outcome"))
            assertFalse("the acknowledgment belongs to a regular Assist reply", acknowledgment.has("announce_id"))
            assertTrue("the newly admitted URL can play after the stopped speaker releases", replacementStarted.isCompleted)
            assertEquals(replacement, replacementStarted.getCompleted())
            assertEquals(VoiceTurnRecord.ERROR, assist.diagnostics().lastCommand?.outcome)
            assertFalse(assist.running)
        } finally {
            releaseSpeaker.complete(Unit)
            finishReplacement.complete(Unit)
            assist.close()
            runCurrent()
            assertTrue(lane.coordinator.close(1_000L))
        }
    }

    @Test fun nativeStopAcknowledgesNamedAnnouncementAfterItsSpeakerReleases() = runTest {
        val releaseSpeaker = CompletableDeferred<Unit>()
        val lane = StreamedLane(this, releaseSpeaker)
        val mic = FakeMicrophoneSource()
        val assist = VoiceAssistantCoordinator(
            scope = backgroundScope,
            settings = { VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap()) },
            microphone = { MicrophonePresence.PROVEN },
            source = { mic },
            engineFactory = WakeWordEngineFactory.NONE,
            runnerFactory = { error("a stopped announcement must not open a follow-up turn") },
            playback = AnnouncementLanePlayback(lane.coordinator),
            foregroundMicrophone = { true },
            state = VoiceStateAuthority(),
        )
        val media = PanelMediaPlayer(
            streams = { _, _, _ -> error("Stop does not open music") },
            post = { it() },
            announce = { _, _ -> error("this command only stops the named announcement") },
            cancelAnnouncement = lane.coordinator::stopAnnouncements,
            ownerStopped = assist::ownerStopped,
            muted = { false },
            setMuted = {},
        )
        val outcomes = mutableListOf<Boolean>()
        try {
            assist.start()
            assist.announce(VoiceAnnouncement("unused", null, listenAfter = true, done = outcomes::add, stream = "named"))
            runCurrent()
            lane.end("named", listenAfter = true)
            runCurrent()
            assertTrue(lane.draining.isCompleted)

            assertTrue(media.command(PanelMediaCommand.Stop))
            runCurrent()
            assertTrue("Stop waits for the named announcement's speaker", outcomes.isEmpty())
            releaseSpeaker.complete(Unit)
            runCurrent()

            assertEquals(listOf(true), outcomes)
            assertTrue(mic.activeLeases.isEmpty())
        } finally {
            releaseSpeaker.complete(Unit)
            runCurrent()
            assist.close()
            assertTrue(lane.coordinator.close(1_000L))
        }
    }

}
