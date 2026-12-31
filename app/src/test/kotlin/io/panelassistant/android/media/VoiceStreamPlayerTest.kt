package io.panelassistant.android.media

import io.panelassistant.android.AudioClip
import io.panelassistant.android.AudioPlayer
import io.panelassistant.android.AudioTransfer
import io.panelassistant.android.Churn
import io.panelassistant.android.DownloadedAudioRun
import io.panelassistant.android.assist.AnnouncementLanePlayback
import io.panelassistant.android.assist.AssistPlaybackException
import io.panelassistant.android.panelassistant.PanelAssistantHelloOutcome
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStream
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamPeer
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * The voice player as a session runs it, with the native library and the speaker replaced: the test plays
 * the library (its outbound requests, stream start and end events, the PCM it hands over) and records what
 * reaches the library, the session and the speaker.
 */
class VoiceStreamPlayerTest {
    @get:Rule val temp = TemporaryFolder()

    private val serverId = "s".repeat(43)

    @Test fun aStopAtWriterStartSilencesItsPcmAndTheNextStreamStillPlays() {
        val library = Library()
        val speakers = Speakers()
        val player = scheduledPlayer(library, speakers)
        var boundaryCalls = 0
        var muteReturned = false
        VoiceWriterStartSchedule.action = {
            boundaryCalls++
            if (boundaryCalls == 1) {
                val stop = kotlin.concurrent.thread { player.mute(); muteReturned = true }
                stop.join(5_000)
                check(!stop.isAlive) { "Stop must finish before writer.start" }
            }
        }
        try {
            player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { _, _ -> }
            library.stream(listOf(chunk(1)))
            assertEquals(1, boundaryCalls)
            assertTrue("Stop returned before the writer started", muteReturned)
            assertTrue("Stopped stream emits no nonzero PCM", speakers.opened.all { s -> s.written().all { it == 0.toByte() } })
            player.unmute()
            library.stream(listOf(chunk(2)))
            speakers.awaitReleased(1)
            speakers.only().heardExactly(chunk(2))
        } finally {
            VoiceWriterStartSchedule.action = null
            player.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    /** Each start of the service in one process builds a new player; the ones before it must leave nothing. */
    @Test fun playersLeftByEarlierServicesKeepNoThread() {
        val dir = temp.newFolder()
        Churn.assertFlat(200, Churn.threads()) { index ->
            val library = Library(expectedClients = 2)
            val player = VoiceStreamPlayer(dir, { "Panel" }, "test", library, Speakers().factory)
            assertEquals("c".repeat(43), player.clientId())
            player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { _, _ -> }
            // Every other session is closed as it starts, before its native client need exist.
            if (index % 2 == 0) await("the session runs") { library.loops.get() > 0 }
            player.close()
            if (index % 2 == 0) assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun aRetiredStartQueuedBehindTheSuccessorsArrivalNeverStartsTheSpeaker() = runBlocking {
        // Both frames arrive in the same clock tick. Native reports the exact receive stamp of START
        // only after E2 has arrived, so neither the raw clock tick nor the latest id can identify E1.
        val library = Library(now = { 100L })
        val speakers = Speakers()
        val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, speakers.factory)
        val speech = PanelAssistantVoiceStream(player)
        speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        try {
            library.request(SendspinNative.OPEN, 5)
            await("the native transport opened") { library.delivered.isNotEmpty() }
            player.retire("E1")
            player.receive("first-start".toByteArray(), true, "E1")
            player.receive("second-start".toByteArray(), true, "E2")
            await("both START frames reached native") { library.delivered.size == 3 }

            val announcement = async(start = CoroutineStart.UNDISPATCHED) { speech.play("E2") }
            library.stream(listOf(chunk(1)), library.receivedAt.getValue("first-start"))
            library.stream(listOf(chunk(2)), library.receivedAt.getValue("second-start"))

            speakers.awaitReleased(1)
            speakers.only().heardExactly(chunk(2))
            val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "E2").put("outcome", "played")
            assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
            assertEquals(VoiceStreamEnd("played", false), withTimeout(2_000) { announcement.await() })
        } finally {
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun theAnnouncementHoldsThroughALateNativeStartAndSpeakerDrain() = runBlocking {
        val library = Library()
        val output = Speaker().also { it.drained = false }
        val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, { _, _ -> output })
        val speech = PanelAssistantVoiceStream(player)
        speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        try {
            library.request(SendspinNative.OPEN, 5)
            await("native transport open") { library.delivered.isNotEmpty() }
            player.receive("queued-start".toByteArray(), true, "speech")
            await("start frame received") { "queued-start" in library.receivedAt.keys }

            val event = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech").put("outcome", "played")
            assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", event), 1))
            val announcement = async(start = CoroutineStart.UNDISPATCHED) { speech.play("speech") }
            assertFalse("a wire completion cannot release a START still queued at native", announcement.isCompleted)

            library.pcm += chunk(1)
            library.start(library.receivedAt.getValue("queued-start"))
            await("speech reached the speaker") { library.playedFrames.get() > 0 }
            library.end()
            assertTrue(library.endProcessed.await(2, TimeUnit.SECONDS))
            assertTrue("the writer is waiting for the speaker head", output.drainPoll.await(2, TimeUnit.SECONDS))
            assertFalse("a native end cannot release the speaker while it drains", announcement.isCompleted)
            assertEquals("speaker is draining", 1L, output.released.count)

            output.drained = true
            assertEquals(VoiceStreamEnd("played", false), withTimeout(2_000) { announcement.await() })
            assertFalse("stopping before drain resets Android's playback head", output.stoppedBeforeDrain)
            assertEquals("speaker is released before the owner returns", 0L, output.released.count)
            output.heardExactly(chunk(1))
        } finally {
            output.drained = true
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun aStreamIsReportedSilentByWhatTheSpeakerWasWhenItsSoundStarted() = runBlocking {
        for (heard in listOf(true, false)) {
            val library = Library()
            val audible = AtomicBoolean(!heard)
            val output = Speaker()
            val speech = PanelAssistantVoiceStream(
                VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, { _, _ -> output }, audible = audible::get),
            )
            speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32), playbackReceipt = true))
            try {
                val announcement = async(start = CoroutineStart.UNDISPATCHED) { speech.play("speech") }
                // The owner's change lands between the announcement's turn and its first sound.
                audible.set(heard)
                startSpeech(library, speech)
                audible.set(!heard)
                library.end()
                val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech").put("outcome", "played")
                assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
                assertEquals("silence changes nothing on the panel", VoiceStreamEnd("played", false), withTimeout(2_000) { announcement.await() })
                val sent = generateSequence { speech.next(2) }.map(::JSONObject)
                    .filter { it.getString("type") == "panel_assistant/voice_stream_result" }.toList()
                assertEquals(listOf(if (heard) "played" else "silent"), sent.map { it.getString("outcome") })
            } finally {
                speech.close()
                assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun wirePlayedDoesNotAuthorizeFollowUpWhenNativeEndDiscardedAllPcm() =
        assertDiscardedPcmCannotAuthorizeFollowUp(playBeforeStart = false)

    @Test fun admittedPlaybackCannotAuthorizeFollowUpWhenNativeEndDiscardedAllPcm() =
        assertDiscardedPcmCannotAuthorizeFollowUp(playBeforeStart = true)

    private fun assertDiscardedPcmCannotAuthorizeFollowUp(playBeforeStart: Boolean) = runBlocking {
        val readGate = CountDownLatch(1)
        val library = Library().also { it.readGate = readGate }
        val speakers = Speakers()
        val speech = PanelAssistantVoiceStream(
            VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, speakers.factory),
        )
        speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        try {
            library.request(SendspinNative.OPEN, 5)
            await("native transport open") { library.delivered.any { it.first == 5 && it.second == SendspinNative.OPEN } }
            val announcement = if (playBeforeStart) {
                await("the loop waits for work") { library.loopParked }
                val before = library.loops.get()
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { speech.play("speech") }
                awaitPromptly("the native loop observed playback admission") { library.loops.get() > before }
                waiting
            } else {
                null
            }
            sendSpeechStart(library, speech, "speech", "undrained-start", chunk(1))
            assertTrue("the first native read has stalled before taking PCM", library.readBlocked.await(2, TimeUnit.SECONDS))
            assertFalse("the native queue still contains the speech", library.pcm.isEmpty())

            val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech")
                .put("outcome", "played").put("listen_after", true)
            assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
            library.end()
            assertTrue("native processed END and flushed unread PCM", library.endProcessed.await(2, TimeUnit.SECONDS))
            assertTrue(library.pcm.isEmpty())
            readGate.countDown()

            val result = withTimeout(2_000) { announcement?.await() ?: speech.play("speech") }
            assertTrue("without PCM, the track never opened", speakers.opened.isEmpty())
            val failed = VoiceStreamEnd("failed", listenAfter = false)
            assertEquals("wire played cannot stand in for audio at the speaker", failed, result)
            assertEquals("the recorded stream outcome cannot authorize follow-up", failed, speech.ended("speech"))
        } finally {
            readGate.countDown()
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun aNegativeWriteAfterSpeechCannotAuthorizeFollowUp() =
        assertLaterWriteFailureCannotAuthorizeFollowUp { -6 }

    @Test fun anOutputExceptionAfterSpeechCannotAuthorizeFollowUp() =
        assertLaterWriteFailureCannotAuthorizeFollowUp { throw IllegalStateException("speaker write failed") }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertLaterWriteFailureCannotAuthorizeFollowUp(failWrite: () -> Int) = runTest {
        val library = Library()
        val releaseGate = CountDownLatch(1)
        val speaker = Speaker(releaseGate)
        val failedWrite = CountDownLatch(1)
        val output = object : VoiceOutput by speaker {
            private var audioWrites = 0

            override fun write(data: ByteArray, offset: Int, length: Int): Int {
                val isSpeech = (offset until offset + length).any { data[it] != 0.toByte() }
                if (isSpeech && ++audioWrites == 2) {
                    try {
                        return failWrite()
                    } finally {
                        failedWrite.countDown()
                    }
                }
                return speaker.write(data, offset, length)
            }
        }
        val speech = openSpeech(library, output)
        val lane = AudioPlaybackCoordinator(AudioPlayer.factory(temp.newFolder(), speech), StandardTestDispatcher(testScheduler))
        val playback = AnnouncementLanePlayback(lane)
        try {
            val announcement = async { runCatching { playback.playStream("speech") } }
            runCurrent()
            startSpeech(library, speech)
            speaker.heardExactly(chunk(1))

            library.pcm += chunk(2)
            assertTrue("the speaker failed on the second PCM buffer", failedWrite.await(2, TimeUnit.SECONDS))
            library.end()
            assertTrue("native processed END after the write failure", library.endProcessed.await(2, TimeUnit.SECONDS))
            val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech")
                .put("outcome", "played").put("listen_after", true)
            assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
            assertTrue("the failed speaker entered release", speaker.releaseEntered.await(2, TimeUnit.SECONDS))
            advanceTimeBy(100)
            runCurrent()
            assertEquals("the announcement holds the lane through release", AudioPlaybackCoordinator.State.ACTIVE, lane.snapshot().state)
            assertEquals("the speaker is still releasing", 1L, speaker.released.count)
            assertFalse("Assist is still waiting for playback", announcement.isCompleted)

            releaseGate.countDown()
            await("Assist settled after speaker release") {
                advanceTimeBy(10)
                runCurrent()
                announcement.isCompleted
            }
            speaker.heardExactly(chunk(1))
            assertTrue("Assist receives a playback failure instead of follow-up permission",
                announcement.await().exceptionOrNull() is AssistPlaybackException)
            assertEquals(AudioPlaybackCoordinator.State.FAILED, lane.snapshot().state)
            assertEquals(VoiceStreamEnd("failed", listenAfter = false), lane.streamEnded("speech"))
        } finally {
            releaseGate.countDown()
            lane.close(2_000)
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun reopeningSendspinBeforePlaybackWaitsStillHoldsTheOriginalSpeaker() = runTest {
        val library = Library(expectedClients = 2)
        val releaseGate = CountDownLatch(1)
        val output = Speaker(releaseGate)
        val player = VoiceStreamPlayer(
            temp.newFolder(), { "Panel" }, "test", library, { _, _ -> output }, writerJoinMs = 50L,
        )
        val speech = PanelAssistantVoiceStream(player)
        val helloId = 1L
        val resetId = 2L
        val streamId = "speech"

        fun event(kind: String) = JSONObject().put("kind", kind).put("stream_id", streamId)
        fun deliver(event: JSONObject) = speech.onFrame(
            JSONObject().put("id", helloId).put("type", "event").put("event", event), helloId,
        )

        speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        try {
            library.request(SendspinNative.OPEN, 5)
            await("original transport open") { library.delivered.any { it.first == 5 && it.second == SendspinNative.OPEN } }
            val originalAnnouncement = async(start = CoroutineStart.UNDISPATCHED) { speech.play(streamId) }
            assertTrue(deliver(event("sendspin")
                .put("text", true)
                .put("frame", Base64.getEncoder().encodeToString("start".toByteArray()))))
            await("original START delivered") { "start" in library.receivedAt.keys }
            library.pcm += chunk(1)
            library.start(library.receivedAt.getValue("start"))
            await("original speech reached the speaker") { library.playedFrames.get() > 0 }
            assertTrue(deliver(event("voice_stream_end").put("outcome", "played").put("listen_after", true)))

            library.request(SendspinNative.CLOSE, 5)
            var reset: String? = null
            await("native close requested a reset") {
                reset = speech.next(resetId)
                reset != null
            }
            assertEquals("panel_assistant/voice_stream_reset", JSONObject(checkNotNull(reset)).getString("type"))
            assertTrue("the old speaker is inside release", output.releaseEntered.await(2, TimeUnit.SECONDS))
            assertTrue(speech.onFrame(JSONObject().put("id", resetId).put("type", "result").put("success", true), helloId))
            library.request(SendspinNative.OPEN, 6)
            await("replacement transport open") { library.delivered.any { it.first == 6 && it.second == SendspinNative.OPEN } }

            val announcement = async(start = CoroutineStart.UNDISPATCHED) { speech.play(streamId) }
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals("the original speaker remains in release", 1L, output.released.count)
            assertFalse("a replacement transport cannot release the announcement owner", announcement.isCompleted)
            assertFalse("the original owner also waits for release", originalAnnouncement.isCompleted)

            releaseGate.countDown()
            val result = withContext(Dispatchers.Default) { withTimeout(2_000) { announcement.await() } }
            assertEquals("the old session cannot authorize follow-up", VoiceStreamEnd("failed", listenAfter = false), result)
            assertEquals(result, originalAnnouncement.await())
            assertEquals("release precedes completion", 0L, output.released.count)
        } finally {
            releaseGate.countDown()
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun readyReplacementWaitsForTheDisplacedSendspinSpeaker() = runTest {
        val library = Library()
        val writeGate = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val output = Speaker(releaseGate)
        val speech = openSpeech(library, output)
        val factory = AudioPlayer.factory(temp.newFolder(), speech)
        var replacementStarted = false
        val lane = AudioPlaybackCoordinator(
            object : AudioPlaybackRunFactory by factory {
                override fun create(url: String) = object : AudioPlaybackRun {
                    override suspend fun execute() {
                        replacementStarted = true
                    }
                    override fun cancel() = Unit
                }
            },
            StandardTestDispatcher(testScheduler),
        )
        try {
            checkNotNull(lane.submitStreamForGeneration("speech"))
            runCurrent()
            startSpeech(library, speech)
            blockAnAudioWrite(library, output, writeGate)

            assertTrue(lane.submit("https://example.test/replacement"))
            runCurrent()
            assertFalse("replacement cannot start while the displaced speaker is still writing", replacementStarted)

            library.end()
            writeGate.countDown()
            assertTrue("the displaced speaker entered release", output.releaseEntered.await(2, TimeUnit.SECONDS))
            advanceTimeBy(100)
            runCurrent()
            assertFalse("replacement cannot start during speaker release", replacementStarted)

            releaseGate.countDown()
            await("replacement started after the original speaker released") {
                advanceTimeBy(10)
                runCurrent()
                replacementStarted
            }
            assertEquals("the original speaker has released", 0L, output.released.count)
        } finally {
            writeGate.countDown()
            releaseGate.countDown()
            lane.close(2_000)
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun sendspinReplacementWaitsForTheDisplacedSendspinSpeaker() = runTest {
        val library = Library()
        val releaseGate = CountDownLatch(1)
        val original = Speaker(releaseGate)
        val successor = Speaker()
        val successorOpened = CountDownLatch(1)
        val originalReleasedAtSuccessorOpen = AtomicBoolean()
        val outputCount = AtomicInteger()
        val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, { _, _ ->
            if (outputCount.getAndIncrement() == 0) original else successor.also {
                originalReleasedAtSuccessorOpen.set(original.released.count == 0L)
                successorOpened.countDown()
            }
        })
        val speech = PanelAssistantVoiceStream(player)
        speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        val lane = AudioPlaybackCoordinator(
            AudioPlayer.factory(temp.newFolder(), speech),
            StandardTestDispatcher(testScheduler),
        )
        try {
            checkNotNull(lane.submitStreamForGeneration("speech"))
            runCurrent()
            startSpeech(library, speech)

            checkNotNull(lane.submitStreamForGeneration("successor"))
            runCurrent()
            assertTrue("the displaced speaker entered release", original.releaseEntered.await(2, TimeUnit.SECONDS))

            val successorPcm = chunk(2)
            val originalFrames = library.playedFrames.get()
            sendSpeechStart(library, speech, "successor", "successor-start", successorPcm)
            await("the successor read its first PCM") { library.pcm.isEmpty() }
            assertFalse("the successor must wait to open its track", successorOpened.await(2, TimeUnit.SECONDS))
            assertEquals("the original speaker is still inside release", 1L, original.released.count)

            releaseGate.countDown()
            await("the successor started after the original released") {
                advanceTimeBy(10)
                runCurrent()
                successor.started.count == 0L
            }
            assertTrue("the original release returned before the successor opened", originalReleasedAtSuccessorOpen.get())
            await("the successor played its staged PCM") { library.playedFrames.get() > originalFrames }
            library.end()
            assertTrue("the successor releases after draining", successor.released.await(2, TimeUnit.SECONDS))
            assertEquals(2, outputCount.get())
            successor.heardExactly(successorPcm)
        } finally {
            releaseGate.countDown()
            lane.close(2_000)
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun streamedMediaAnnouncementWaitsForTheDisplacedUrlSpeaker() =
        assertStreamedMediaAnnouncement(StreamDelivery.DURING_RELEASE)

    @Test fun streamedMediaAnnouncementFailsWhenNativeEndsDuringUrlSpeakerRelease() =
        assertStreamedMediaAnnouncement(StreamDelivery.ENDS_DURING_RELEASE)

    @Test fun shortStreamPlaysWhenTheServerWaitsForSpeakerReady() =
        assertStreamedMediaAnnouncement(StreamDelivery.AFTER_READY)

    @Test fun stoppingAnAnnouncementWithdrawsItsUnsentReadyAndRetainsItsStop() =
        assertStreamedMediaAnnouncement(StreamDelivery.STOP_BEFORE_READY_DEQUEUE)

    @Test fun queuedAnnouncementCannotClaimSpeakerReadinessOnAReplacementCarrier() =
        assertStreamedMediaAnnouncement(StreamDelivery.RECONNECT_DURING_RELEASE)

    private enum class StreamDelivery {
        DURING_RELEASE, ENDS_DURING_RELEASE, AFTER_READY, STOP_BEFORE_READY_DEQUEUE, RECONNECT_DURING_RELEASE
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertStreamedMediaAnnouncement(delivery: StreamDelivery) = runTest {
        val reconnect = delivery == StreamDelivery.RECONNECT_DURING_RELEASE
        val stop = delivery == StreamDelivery.STOP_BEFORE_READY_DEQUEUE
        val waitForReady = delivery == StreamDelivery.AFTER_READY || reconnect || stop
        val library = Library(expectedClients = if (reconnect) 2 else 1)
        val output = Speaker()
        val urlStarted = CompletableDeferred<Unit>()
        val urlClosing = CompletableDeferred<Unit>()
        val releaseUrl = CompletableDeferred<Unit>()
        val urlReleased = AtomicBoolean()
        val streamOpened = CountDownLatch(1)
        val urlReleasedAtStreamOpen = AtomicBoolean()
        val speech = PanelAssistantVoiceStream(
            VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, { _, _ ->
                urlReleasedAtStreamOpen.set(urlReleased.get())
                streamOpened.countDown()
                output
            }),
        )
        if (waitForReady) {
            val session = speakerReadySession()
            speech.open(session.token, checkNotNull(session.voiceStream))
        } else {
            speech.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = AudioPlayer.factory(temp.newFolder(), speech)
        var announcementHoldsSpeaker = false
        val lane = AudioPlaybackCoordinator(
            object : AudioPlaybackRunFactory by factory {
                override fun createSpeech(url: String) = DownloadedAudioRun(
                    url,
                    createTemp = { temp.newFile() },
                    transfer = object : AudioTransfer {
                        override fun download(url: String, destination: File) = Unit
                        override fun cancel() = Unit
                        override fun close() = Unit
                    },
                    clip = object : AudioClip {
                        override suspend fun play(file: File) {
                            urlStarted.complete(Unit)
                            awaitCancellation()
                        }
                        override fun cancel() = Unit
                        override suspend fun close() {
                            urlClosing.complete(Unit)
                            releaseUrl.await()
                            urlReleased.set(true)
                        }
                    },
                    dispatcher = dispatcher,
                )
            },
            dispatcher,
            onBusyChanged = { announcementHoldsSpeaker = it },
        )
        val media = PanelMediaPlayer(
            streams = { _, _, _ -> error("an announcement uses the shared playback lane") },
            post = { it() },
            announce = { url, stream ->
                if (stream != null) {
                    speech.accept(stream) && lane.submitStreamForGeneration(stream) != null
                } else {
                    lane.submitForGeneration(url, speech = true) != null
                }
            },
            cancelAnnouncement = { lane.stopAnnouncements() },
            muted = { false },
            setMuted = {},
        )
        try {
            library.request(SendspinNative.OPEN, 5)
            await("native transport open") { library.delivered.any { it.first == 5 && it.second == SendspinNative.OPEN } }
            assertTrue(media.command(PanelMediaCommand.Play("https://example.test/reply", announce = true)))
            runCurrent()
            assertTrue("the URL speaker started", urlStarted.isCompleted)

            assertTrue(media.command(PanelMediaCommand.Play("https://example.test/speech", announce = true, stream = "speech")))
            runCurrent()
            assertTrue("the displaced URL speaker entered release", urlClosing.isCompleted)

            if (waitForReady) {
                advanceTimeBy(1_000)
                runCurrent()
                assertFalse("the URL speaker is still releasing", urlReleased.get())
                assertNull("the server cannot start until the old speaker releases", speech.next(2))
                assertEquals("the streamed successor has no track yet", 1L, streamOpened.count)

                if (reconnect) {
                    speech.close()
                    await("the original carrier player closed") { library.destroyedLatch.count == 1L }
                    val session = speakerReadySession("replacement")
                    speech.open(session.token, checkNotNull(session.voiceStream))
                    library.request(SendspinNative.OPEN, 6)
                    await("the replacement carrier is connected") {
                        library.delivered.any { it.first == 6 && it.second == SendspinNative.OPEN }
                    }
                }
                releaseUrl.complete(Unit)
                runCurrent()
                if (reconnect) {
                    assertNull("the new carrier must not receive readiness for the old announcement", speech.next(2))
                    assertFalse("the old announcement released its local speaker hold", announcementHoldsSpeaker)
                    assertEquals("the old announcement never opened a track", 1L, streamOpened.count)

                    assertTrue(media.command(PanelMediaCommand.Play("https://example.test/new", announce = true, stream = "new")))
                    runCurrent()
                    val current = JSONObject(checkNotNull(speech.next(2)) { "the new carrier accepts a current announcement" })
                    assertEquals("panel_assistant/voice_stream_ready", current.getString("type"))
                    assertEquals("new", current.getString("stream_id"))
                    assertEquals("replacement", current.getString("session"))
                    return@runTest
                }
                if (stop) {
                    assertTrue("the waiting transport was signalled without dequeuing readiness", speech.wake.tryReceive().isSuccess)
                    assertTrue(media.command(PanelMediaCommand.Stop))
                    runCurrent()
                    val command = JSONObject(checkNotNull(speech.next(2)) { "the cancelled announcement still requires a remote Stop" })
                    assertEquals("panel_assistant/voice_stream_stop", command.getString("type"))
                    assertEquals("speech", command.getString("stream_id"))
                    assertEquals("session", command.getString("session"))
                    assertNull("the retired announcement cannot send readiness", speech.next(3))
                    assertFalse("Stop releases the local speaker hold", announcementHoldsSpeaker)
                    return@runTest
                }
                val ready = JSONObject(checkNotNull(speech.next(2)) { "the successor must signal speaker readiness" })
                assertEquals("panel_assistant/voice_stream_ready", ready.getString("type"))
                assertEquals("speech", ready.getString("stream_id"))
                assertEquals("session", ready.getString("session"))
                assertEquals(2L, ready.getLong("id"))
                assertTrue("the old speaker released before the remote sender starts", urlReleased.get())
                assertTrue(speech.onFrame(JSONObject().put("id", 2).put("type", "result").put("success", true), 1))
            }

            val pcm = chunk(2)
            sendSpeechStart(library, speech, "speech", "stream-start", pcm)
            if (!waitForReady) {
                await("the stream read its first PCM") { library.pcm.isEmpty() }
                assertFalse("Sendspin must wait to open its track", streamOpened.await(2, TimeUnit.SECONDS))
                assertFalse("the URL speaker is still releasing", urlReleased.get())
            }
            if (delivery == StreamDelivery.ENDS_DURING_RELEASE) {
                library.pcm += chunk(3)
                library.end()
                assertTrue("native END discarded the unread suffix", library.endProcessed.await(2, TimeUnit.SECONDS))
                assertTrue(library.pcm.isEmpty())
                val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech")
                    .put("outcome", "played").put("listen_after", true)
                assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
                assertFalse("the URL release still gates the successor", urlReleased.get())

                releaseUrl.complete(Unit)
                await("the expired successor settled after URL release") {
                    advanceTimeBy(10)
                    runCurrent()
                    lane.snapshot().state == AudioPlaybackCoordinator.State.FAILED
                }
                assertTrue("the URL speaker released", urlReleased.get())
                assertEquals("the expired successor never opened a track", 1L, streamOpened.count)
                assertEquals(VoiceStreamEnd("failed", listenAfter = false), lane.streamEnded("speech"))
                return@runTest
            }

            if (!waitForReady) {
                releaseUrl.complete(Unit)
                runCurrent()
            }
            assertTrue("Sendspin starts after URL speaker release", output.started.await(2, TimeUnit.SECONDS))
            assertTrue("URL release preceded opening the native speaker", urlReleasedAtStreamOpen.get())
            await("Sendspin played the first PCM") { library.playedFrames.get() > 0 }
            library.end()
            assertTrue("Sendspin releases after draining", output.released.await(2, TimeUnit.SECONDS))
            output.heardExactly(pcm)
            if (waitForReady) {
                val end = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech").put("outcome", "played")
                assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", end), 1))
                await("the short announcement completed") {
                    advanceTimeBy(10)
                    runCurrent()
                    lane.snapshot().state == AudioPlaybackCoordinator.State.IDLE
                }
                assertEquals(VoiceStreamEnd("played", listenAfter = false), lane.streamEnded("speech"))
            }
        } finally {
            releaseUrl.complete(Unit)
            lane.close(2_000)
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    private fun speakerReadySession(token: String = "session"): PanelAssistantSession {
        val grant = JSONObject()
            .put("server_id", serverId)
            .put("psk", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32)))
            .put("speaker_ready", true)
        val result = JSONObject()
            .put("protocol", 5)
            .put("session", token)
            .put("capabilities", JSONArray(listOf("voice_stream_session")))
            .put("integration", JSONObject().put("version", "1.1.0"))
            .put("voice_stream_session", grant)
        val hello = JSONObject().put("id", 1).put("type", "result").put("success", true).put("result", result)
        return (PanelAssistantTransportProtocol.helloOutcome(hello, 1) as PanelAssistantHelloOutcome.Accepted).session
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun nativeStopKeepsNewMediaOffTheSpeakerUntilSendspinReleasesIt() = runTest {
        val library = Library()
        val writeGate = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val output = Speaker(releaseGate)
        val speech = openSpeech(library, output)
        var mediaStarted = false
        lateinit var prepared: () -> Unit
        lateinit var lane: AudioPlaybackCoordinator
        val media = PanelMediaPlayer(
            streams = { _, onPrepared, _ ->
                prepared = onPrepared
                object : MediaStream {
                    override fun start() { mediaStarted = true }
                    override fun pause() = Unit
                    override fun release() = Unit
                    override val durationMs = 1_000
                }
            },
            post = { it() },
            announce = { _, stream -> lane.submitStreamForGeneration(checkNotNull(stream)) != null },
            cancelAnnouncement = { lane.stopAnnouncements() },
            muted = { false },
            setMuted = {},
        )
        lane = AudioPlaybackCoordinator(
            AudioPlayer.factory(temp.newFolder(), speech),
            StandardTestDispatcher(testScheduler),
            onBusyChanged = { media.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, it) },
        )
        try {
            assertTrue(media.command(PanelMediaCommand.Play("https://example.test/speech", announce = true, stream = "speech")))
            runCurrent()
            startSpeech(library, speech)
            blockAnAudioWrite(library, output, writeGate)

            assertTrue(media.command(PanelMediaCommand.Stop))
            assertTrue(media.command(PanelMediaCommand.Play("https://example.test/music", announce = false)))
            prepared()
            runCurrent()
            assertFalse("prepared media cannot play while the stopped speaker is still writing", mediaStarted)

            library.end()
            writeGate.countDown()
            assertTrue("the stopped speaker entered release", output.releaseEntered.await(2, TimeUnit.SECONDS))
            advanceTimeBy(100)
            runCurrent()
            assertFalse("prepared media cannot play during speaker release", mediaStarted)

            releaseGate.countDown()
            await("prepared media played after the stopped speaker released") {
                advanceTimeBy(10)
                runCurrent()
                mediaStarted
            }
            assertEquals("the stopped speaker has released", 0L, output.released.count)
        } finally {
            writeGate.countDown()
            releaseGate.countDown()
            lane.close(2_000)
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun wirePlayedWithoutNativeEndReleasesTheSpeakerAndMediaHold() = runTest {
        val library = Library()
        val output = Speaker()
        val speech = openSpeech(library, output)
        var mediaHeld = false
        val lane = AudioPlaybackCoordinator(
            AudioPlayer.factory(temp.newFolder(), speech),
            StandardTestDispatcher(testScheduler),
            onBusyChanged = { mediaHeld = it },
        )
        try {
            checkNotNull(lane.submitStreamForGeneration("speech"))
            runCurrent()
            startSpeech(library, speech)
            assertTrue(mediaHeld)

            val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech").put("outcome", "played")
            assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
            runCurrent()
            assertTrue("wire played alone does not release an active speaker", mediaHeld)
            assertEquals("native END is missing", 1L, library.endProcessed.count)

            advanceTimeBy(10_000)
            runCurrent()
            assertTrue("the speaker releases after the native END deadline", output.released.await(2, TimeUnit.SECONDS))
            await("the owner's media hold released") {
                advanceTimeBy(10)
                runCurrent()
                !mediaHeld
            }
            assertEquals("recovery did not need native END", 1L, library.endProcessed.count)
        } finally {
            lane.close(2_000)
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    private fun openSpeech(library: Library, output: VoiceOutput): PanelAssistantVoiceStream {
        val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, { _, _ -> output })
        return PanelAssistantVoiceStream(player).also {
            it.open("session", PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)))
        }
    }

    private fun startSpeech(library: Library, speech: PanelAssistantVoiceStream) {
        library.request(SendspinNative.OPEN, 5)
        await("native transport open") { library.delivered.any { it.first == 5 && it.second == SendspinNative.OPEN } }
        sendSpeechStart(library, speech, "speech", "start", chunk(1))
        await("speech reached the speaker") { library.playedFrames.get() > 0 }
    }

    private fun sendSpeechStart(
        library: Library,
        speech: PanelAssistantVoiceStream,
        streamId: String,
        frame: String,
        pcm: ByteArray,
    ) {
        val start = JSONObject().put("kind", "sendspin").put("stream_id", streamId).put("text", true)
            .put("frame", Base64.getEncoder().encodeToString(frame.toByteArray()))
        assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", start), 1))
        await("Sendspin START delivered") { frame in library.receivedAt.keys }
        library.pcm += pcm
        library.start(library.receivedAt.getValue(frame))
    }

    private fun blockAnAudioWrite(library: Library, output: Speaker, gate: CountDownLatch) {
        output.writeGate = gate
        library.pcm += chunk(2)
        assertTrue("the speaker has a pending audio write", output.writeBlocked.await(2, TimeUnit.SECONDS))
    }

    @Test fun stopAfterEndSilencesTheFinalPendingPcmAndReleasesTheOutputPromptly() {
        val library = Library()
        val output = object : VoiceOutput {
            val fullWrite = CountDownLatch(1)
            val released = CountDownLatch(1)
            val nonzeroAccepted = AtomicInteger()
            @Volatile var full = true

            override fun play() {}
            override fun write(data: ByteArray, offset: Int, length: Int): Int {
                if (full) {
                    if ((offset until offset + length).any { data[it] != 0.toByte() }) fullWrite.countDown()
                    return 0
                }
                nonzeroAccepted.addAndGet((offset until offset + length).count { data[it] != 0.toByte() })
                return length
            }
            override fun pause() {}
            override fun flush() {}
            override fun stop() {}
            override fun release() = released.countDown()
            override fun playedFrames() = Long.MAX_VALUE
            override fun finishNs(written: Long, rate: Int) = System.nanoTime()
        }
        val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", library, { _, _ -> output })
        try {
            player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { _, _ -> }
            library.pcm += chunk(1)
            library.start()
            assertTrue("nonzero PCM is pending at the full output", output.fullWrite.await(5, TimeUnit.SECONDS))
            library.end()
            assertTrue("the event call following END acknowledges its processing", library.endProcessed.await(5, TimeUnit.SECONDS))
            player.mute()
            val acceptedAtMute = output.nonzeroAccepted.get()
            output.full = false
            assertTrue("the ended output is released within one second of Stop", output.released.await(1, TimeUnit.SECONDS))
            assertEquals("no nonzero PCM is accepted after mute returns", 0, output.nonzeroAccepted.get() - acceptedAtMute)
        } finally {
            output.full = false
            player.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    private fun scheduledPlayer(library: Library, speakers: Speakers): PanelAssistantVoiceStreamPeer {
        val root = VoiceStreamPlayer::class.java.name
        val parent = javaClass.classLoader
        val loader = object : ClassLoader(parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name != root && !name.startsWith("$root$")) return super.loadClass(name, resolve)
                synchronized(this) {
                    val type = findLoadedClass(name) ?: run {
                        val bytes = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
                        val reader = ClassReader(bytes)
                        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
                        var anchors = 0
                        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
                            override fun visitMethod(access: Int, method: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                                val original = super.visitMethod(access, method, descriptor, signature, exceptions)
                                if (method != "runSession") return original
                                return object : MethodVisitor(Opcodes.ASM9, original) {
                                    override fun visitMethodInsn(opcode: Int, owner: String, methodName: String, desc: String, isInterface: Boolean) {
                                        if (owner.endsWith("VoiceStreamPlayer\$StreamWriter") && methodName == "start") {
                                            anchors++
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "io/panelassistant/android/media/VoiceWriterStartSchedule", "atStart", "()V", false)
                                        }
                                        super.visitMethodInsn(opcode, owner, methodName, desc, isInterface)
                                    }
                                }
                            }
                        }, 0)
                        // Scheduling only: execute the compiled production caller and writers, changing
                        // no product instruction or assertion. Existing API fakes cannot pause here.
                        if (name == root) check(anchors == 1) { "writer.start schedule anchor changed" }
                        val code = writer.toByteArray()
                        defineClass(name, code, 0, code.size)
                    }
                    if (resolve) resolveClass(type)
                    return type
                }
            }
        }
        return loader.loadClass(root).getConstructor(
            java.io.File::class.java, kotlin.jvm.functions.Function0::class.java, String::class.java,
            SendspinApi::class.java, kotlin.jvm.functions.Function2::class.java, java.lang.Long.TYPE,
            kotlin.jvm.functions.Function0::class.java,
        ).newInstance(temp.newFolder(), { "Panel" }, "test", library, speakers.factory, 2_000L, { true }) as PanelAssistantVoiceStreamPeer
    }

    /** The library: events and PCM the test queues, and every call the player makes. */
    private class Library(
        private val now: () -> Long = { System.nanoTime() / 1_000L },
        expectedClients: Int = 1,
    ) : SendspinApi {
        private val events = ConcurrentLinkedQueue<Pair<Int, Long>>()
        val receivedAt = ConcurrentHashMap<String, Long>()

        /** Requests the library makes of its transport, as [SendspinApi.takeOutbound] returns them. */
        val outbound = java.util.concurrent.LinkedBlockingQueue<ByteArray>()

        /** Every delivery: (transport id, type, payload). */
        val delivered = ConcurrentLinkedQueue<Triple<Int, Int, String>>()
        val pcm = ConcurrentLinkedQueue<ByteArray>()
        val inFlight = AtomicInteger()
        val loops = AtomicInteger()
        val reads = AtomicInteger()
        val playedFrames = AtomicInteger()

        @Volatile var destroyedWhileInFlight = -1

        @Volatile var callsAfterDestroy = 0

        @Volatile var destroyed = false
        val destroyedLatch = CountDownLatch(expectedClients)

        /**
         * When set, the library primes as the real one does until it is first told a time: silence into
         * its ring at twice real time, up to a second, which [read] drains; [primed] counts it.
         */
        @Volatile var primeFromNs = 0L
        val primed = java.util.concurrent.atomic.AtomicLong()
        private val primeTaken = java.util.concurrent.atomic.AtomicLong()

        /** When set, the next read blocks inside the "native" call until this opens. */
        @Volatile var readGate: CountDownLatch? = null
        val readBlocked = CountDownLatch(1)

        private companion object {
            /** Queued by [wake]: ends a [takeOutbound] with no request. */
            val WAKE = ByteArray(0)
        }

        private fun native(): AutoCloseable {
            if (destroyed) callsAfterDestroy++
            inFlight.incrementAndGet()
            return AutoCloseable { inFlight.decrementAndGet() }
        }

        override val available = true
        val clients = AtomicInteger()
        override fun create(stateDir: String, name: String, softwareVersion: String, requiredLeadMs: Int): Long {
            destroyed = false
            clients.incrementAndGet()
            return 7L
        }
        override fun clientId(handle: Long) = "c".repeat(43)
        override fun connect(handle: Long, url: String) {}
        override fun loop(handle: Long) { loops.incrementAndGet() }

        /** As the library's inbox does: kept until a wait uses it, however often it was raised. */
        private val work = Semaphore(0)

        /** True while the loop waits for work. */
        @Volatile var loopParked = false
        override fun awaitWork(handle: Long, timeoutMs: Int) {
            loopParked = true
            work.tryAcquire(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            loopParked = false
            work.drainPermits()
        }
        override fun wake(handle: Long) = native().use {
            work.release()
            outbound += WAKE
        }
        val endProcessed = CountDownLatch(1)
        private var endReturned = false
        private var lastEventUs = 0L
        override fun nextEvent(handle: Long): Int {
            // The next call is made only after the production caller has handled END.
            if (endReturned) endProcessed.countDown()
            val (event, receivedUs) = events.poll() ?: return 0
            lastEventUs = receivedUs
            if (event == SendspinNative.EVENT_STREAM_END) {
                pcm.clear() // Native END discards its queue; a writer may already own a buffer.
                endReturned = true
            }
            return event
        }

        override fun lastEventReceivedUs(handle: Long) = lastEventUs

        /** A mono stream starts at [RATE]. */
        fun start(receivedUs: Long = 0L) {
            val event = SendspinNative.EVENT_STREAM_START or (1 shl 4) or (RATE shl 8)
            events += event to receivedUs
            work.release()
        }

        fun end() {
            events += SendspinNative.EVENT_STREAM_END to 0L
            work.release()
        }

        /** The library asks its transport for [type] on connection [id]. */
        fun request(type: Int, id: Int, payload: ByteArray = ByteArray(0)) {
            outbound += byteArrayOf(type.toByte(), (id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte()) + payload
        }
        @Volatile var reachedServer = "s".repeat(43)
        override fun serverId(handle: Long) = reachedServer
        override fun read(handle: Long, buffer: ByteBuffer, maxBytes: Int, waitMs: Int): Int = native().use {
            reads.incrementAndGet()
            readGate?.let { gate ->
                readBlocked.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            if (primeFromNs != 0L) {
                if (reports.isEmpty()) {
                    val produced = minOf((System.nanoTime() - primeFromNs) * 2 * RATE / 1_000_000_000L, RATE.toLong())
                    primed.set(maxOf(primed.get(), produced))
                }
                val waiting = primed.get() - primeTaken.get()
                if (waiting > 0) {
                    val frames = minOf(waiting, (maxBytes / FRAME_BYTES).toLong()).toInt()
                    primeTaken.addAndGet(frames.toLong())
                    buffer.put(0, ByteArray(frames * FRAME_BYTES))
                    return frames * FRAME_BYTES
                }
                if (reports.isEmpty()) {
                    Thread.sleep(waitMs.toLong())
                    return 0
                }
            }
            val next = pcm.poll()
            if (next == null) {
                Thread.sleep(waitMs.toLong())
                return 0
            }
            buffer.put(0, next) // as the library does: at the buffer's address, leaving its position
            next.size
        }
        /** Every played report: (frames, finish time in µs). */
        val reports = ConcurrentLinkedQueue<Pair<Int, Long>>()

        override fun played(handle: Long, frames: Int, finishUs: Long) = native().use {
            reports += frames to finishUs
            playedFrames.addAndGet(frames)
            Unit
        }
        override fun nowUs() = now()
        override fun destroy(handle: Long) {
            destroyedWhileInFlight = inFlight.get()
            destroyed = true
            destroyedLatch.countDown()
        }
        override fun writeRecord(stateDir: String, serverId: String, psk: ByteArray) = true
        val takes = AtomicInteger()
        override fun takeOutbound(handle: Long, timeoutMs: Int): ByteArray? = native().use {
            takes.incrementAndGet()
            outbound.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)?.takeIf { it !== WAKE }
        }
        override fun deliver(handle: Long, transportId: Int, type: Int, data: ByteArray?, receiveUs: Long) = native().use {
            val payload = data?.let { String(it, Charsets.ISO_8859_1) }.orEmpty()
            receivedAt[payload] = receiveUs
            delivered += Triple(transportId, type, payload)
            Unit
        }
    }

    /** The speaker: everything written to it, and how it was opened and closed. */
    private class Speaker(private val releaseGate: CountDownLatch? = null) : VoiceOutput {
        val bytes = ByteArrayOutputStream()
        val started = CountDownLatch(1)
        val releaseEntered = CountDownLatch(1)
        val released = CountDownLatch(1)

        /** When set, every write of audio (not silence) blocks until this opens, as a stalled device would. */
        @Volatile var writeGate: CountDownLatch? = null
        val writeBlocked = CountDownLatch(1)

        @Volatile var paused = false
        @Volatile var drained = true
        val drainPoll = CountDownLatch(1)
        @Volatile var stoppedBeforeDrain = false
        private var stopped = false
        override fun play() = started.countDown()
        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            writeGate?.takeIf { (offset until offset + length).any { data[it] != 0.toByte() } }?.let { gate ->
                writeBlocked.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            synchronized(bytes) { bytes.write(data, offset, length) }
            return length
        }
        override fun pause() { paused = true }
        override fun flush() {}
        override fun stop() {
            stoppedBeforeDrain = !drained
            stopped = true
        }
        override fun release() {
            releaseEntered.countDown()
            releaseGate?.await(10, TimeUnit.SECONDS)
            released.countDown()
        }
        override fun playedFrames(): Long {
            drainPoll.countDown()
            return if (drained && !stopped) Long.MAX_VALUE else 0L
        }
        override fun finishNs(written: Long, rate: Int) = System.nanoTime()

        fun written(): ByteArray = synchronized(bytes) { bytes.toByteArray() }
    }

    private class Speakers {
        val opened = ConcurrentLinkedQueue<Speaker>()
        val factory: (Int, Int) -> VoiceOutput = { _, _ -> Speaker().also { opened += it } }
        fun only(): Speaker = opened.single()
    }

    /**
     * A cold Android output as the panels showed it: no timestamp until its HAL starts, then Android's
     * placeholder (the current time against a position that has not moved) for a while, then real
     * timestamps. From the HAL's start it consumes frames at its rate, and presents frame n at
     * `presentStartNs + n / rate`, its latency later; it holds at most [BUFFER_MS] of audio it has not yet
     * consumed. Its times come from the production [PresentationClock], as [AudioTrackOutput]'s do.
     */
    private class ColdTrack(private val rate: Int) : VoiceOutput {
        private val clock = PresentationClock(rate)
        private val accepted = java.util.concurrent.atomic.AtomicLong()

        @Volatile private var startNs = 0L
        private val halStartNs get() = startNs + HAL_START_NS
        private val presentStartNs get() = halStartNs + LATENCY_NS

        private fun consumed(nowNs: Long) = ((nowNs - halStartNs) * rate / NANOS).coerceAtLeast(0)
        private fun presented(nowNs: Long) = ((nowNs - presentStartNs) * rate / NANOS).coerceAtLeast(0)

        private val audio = ByteArrayOutputStream()

        /** Every non-silent byte it accepted, in order. */
        fun heardAudio(): ByteArray = synchronized(audio) { audio.toByteArray() }.filter { it != 0.toByte() }.toByteArray()

        override fun play() { startNs = System.nanoTime() }
        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            val room = consumed(System.nanoTime()) + rate * BUFFER_MS / 1_000 - accepted.get()
            val frames = minOf(length / FRAME_BYTES.toLong(), room).coerceAtLeast(0)
            accepted.addAndGet(frames)
            synchronized(audio) { audio.write(data, offset, frames.toInt() * FRAME_BYTES) }
            return frames.toInt() * FRAME_BYTES
        }
        override fun pause() {}
        override fun flush() {}
        override fun stop() {}
        override fun release() {}
        override fun playedFrames() = Long.MAX_VALUE
        override fun finishNs(written: Long, rate: Int): Long? {
            val now = System.nanoTime()
            val position = presented(now) / 256 * 256
            val (frames, at) = when {
                now < halStartNs -> null to 0L
                now < halStartNs + PLACEHOLDER_NS -> PLACEHOLDER_FRAMES to now
                else -> position.takeIf { it > 0 } to presentStartNs + position * NANOS / rate
            }
            return clock.finishNs(written, frames, at, consumed(now).coerceAtMost(written), now)
        }

        /** When the last of [frames] written frames is really presented. */
        fun presentedAtNs(frames: Long) = presentStartNs + frames * NANOS / rate

        companion object {
            const val NANOS = 1_000_000_000L
            const val HAL_START_NS = 40_000_000L
            const val PLACEHOLDER_NS = 60_000_000L
            const val PLACEHOLDER_FRAMES = 480L
            const val LATENCY_NS = 130_000_000L
            const val BUFFER_MS = 100L
        }
    }

    /** Frames the player sent to the session: (is text, payload). */
    private val sent = ConcurrentLinkedQueue<Pair<Boolean, String>>()

    private fun player(library: Library, speakers: Speakers, joinMs: Long = 2_000L) =
        VoiceStreamPlayer(
            stateDir = temp.newFolder(),
            name = { "Panel" },
            softwareVersion = "test",
            native = library,
            openOutput = speakers.factory,
            writerJoinMs = joinMs,
        ).also { player ->
            player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { frame, text -> sent += text to String(frame, Charsets.ISO_8859_1) }
        }

    @Test fun aNativeCloseIsReportedToTheSessionThatCanRecoverIt() {
        val library = Library()
        val speakers = Speakers()
        val closed = CountDownLatch(1)
        val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", native = library, openOutput = speakers.factory)
        try {
            player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)), closed = { closed.countDown() }) { _, _ -> }
            library.request(SendspinNative.OPEN, 5)
            await("the library's transport opened") { library.delivered.any { it.first == 5 && it.second == SendspinNative.OPEN } }
            library.request(SendspinNative.CLOSE, 5)
            assertTrue("known native close reaches its recovery owner immediately", closed.await(2, TimeUnit.SECONDS))
        } finally {
            player.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun aStreamThatCouldNotStartDeclinesItsOutputAndTheNextOneIsUnaffected() {
        val library = Library()
        for (failure in listOf("record", "client")) {
            var failing = true
            val native = object : SendspinApi by library {
                override fun writeRecord(stateDir: String, serverId: String, psk: ByteArray) =
                    !(failing && failure == "record")
                override fun create(stateDir: String, name: String, softwareVersion: String, requiredLeadMs: Int) =
                    if (failing && failure == "client") 0L else library.create(stateDir, name, softwareVersion, requiredLeadMs)
            }
            val player = VoiceStreamPlayer(temp.newFolder(), { "Panel" }, "test", native = native, openOutput = Speakers().factory)
            try {
                player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)), closed = {}) { _, _ -> }
                awaitPromptly("$failure: no reply waits for this stream") { player.outputDeclined("reply") }
                failing = false
                player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32)), closed = {}) { _, _ -> }
                assertFalse("$failure: the next session takes output", player.outputDeclined("reply"))
            } finally {
                player.close()
            }
        }
    }

    /** 20 ms of non-silent mono PCM, distinct per [n]. */
    private fun chunk(n: Int) = ByteArray(RATE / 50 * FRAME_BYTES) { (n + 1).toByte() }

    /**
     * Plays one stream on the library carrying [chunks]: waits until the player has consumed them, ends the
     * stream, and waits until its writer has left.
     */
    private fun Library.stream(chunks: List<ByteArray>, receivedUs: Long = 0L) {
        val before = playedFrames.get()
        chunks.forEach { pcm += it }
        start(receivedUs)
        val frames = chunks.sumOf { it.size } / FRAME_BYTES
        await("the player consumed the stream") { playedFrames.get() - before >= frames }
        end()
        await("the stream's writer left") { Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "sendspin-audio" } }
    }

    /** [await] well inside the player's 10 s idle wait, so that wait running out cannot satisfy it. */
    private fun awaitPromptly(what: String, condition: () -> Boolean) = await(what, 1_000L, condition)

    private fun await(what: String, limitMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + limitMs * 1_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) {
                "timed out waiting: $what\n" + Thread.getAllStackTraces().filterKeys { it.name.startsWith("sendspin") }
                    .entries.joinToString("\n") { (t, st) -> t.name + "\n  " + st.take(12).joinToString("\n  ") }
            }
            Thread.sleep(2)
        }
    }

    /** The speaker heard exactly [pcm], in order, then only the silent tail. */
    private fun Speaker.heardExactly(pcm: ByteArray) {
        val audio = written()
        assertArrayEquals("exactly this announcement's audio, in order", pcm, audio.copyOf(pcm.size))
        assertTrue("then only the silent tail", audio.drop(pcm.size).all { it == 0.toByte() })
    }

    private fun Speakers.awaitReleased(count: Int) =
        await("$count speaker(s) released (opened ${opened.size}, released ${opened.count { it.released.count == 0L }})") {
            opened.size == count && opened.all { it.released.count == 0L }
        }

    @Test fun theSessionCarriesTheLibrarysConnectionBothWaysInOrder() {
        val library = Library()
        val player = player(library, Speakers())
        library.request(SendspinNative.OPEN, 5, "panel-assistant://session".toByteArray())
        await("the open was answered") { library.delivered.isNotEmpty() }
        assertEquals("the session is already up: the open is answered at once", Triple(5, SendspinNative.OPEN, ""), library.delivered.single())

        library.request(SendspinNative.TEXT, 5, "client/hello".toByteArray())
        library.request(SendspinNative.BINARY, 5, byteArrayOf(1, 2, 3))
        library.request(SendspinNative.TEXT, 4, "a replaced connection".toByteArray())
        library.request(SendspinNative.TEXT, 5, "client/time".toByteArray())
        await("three frames sent") { sent.size >= 3 }
        assertEquals(
            "the library's messages reach the session in order, only for its connection",
            listOf(true to "client/hello", false to "\u0001\u0002\u0003", true to "client/time"),
            sent.toList(),
        )

        val inbound = (1..50).map { n -> (n % 4 != 0) to "server-$n" }
        inbound.forEach { (text, frame) -> player.receive(frame.toByteArray(), text) }
        await("every frame delivered") { library.delivered.size >= 1 + inbound.size }
        assertEquals(
            "every frame from the session reaches the library once, in order, on its connection",
            inbound.map { (text, frame) -> Triple(5, if (text) SendspinNative.TEXT else SendspinNative.BINARY, frame) },
            library.delivered.drop(1),
        )
        player.close()
        assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
    }

    /** An open session with nothing to do: its server verified on the loop's first pass, and its loop waiting. */
    private fun withIdleSession(library: Library, speakers: Speakers = Speakers(), block: (VoiceStreamPlayer) -> Unit) {
        val player = player(library, speakers)
        try {
            library.request(SendspinNative.OPEN, 5)
            await("the open was answered") { library.delivered.isNotEmpty() }
            await("the session went idle") { library.loopParked }
            block(player)
        } finally {
            player.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun anIdleSessionDoesNotPoll() {
        val library = Library()
        withIdleSession(library) {
            val loops = library.loops.get()
            val takes = library.takes.get()
            Thread.sleep(1_000)
            assertTrue("main-loop passes in an idle second: ${library.loops.get() - loops}", library.loops.get() - loops <= 1)
            assertTrue("outbound waits in an idle second: ${library.takes.get() - takes}", library.takes.get() - takes <= 1)
        }
    }

    // The next three hold with polling too. They guard the signals that replaced it. The library's own
    // signal is the fake's here, so the first covers only that the player waits on it.
    @Test fun aStreamStartingWhileIdleReachesTheSpeakerInsideItsLead() {
        val library = Library()
        val speakers = Speakers()
        withIdleSession(library, speakers) {
            library.pcm += chunk(1)
            library.start()
            await("the speaker opened", limitMs = VoiceStreamPlayer.REQUIRED_LEAD_MS / 2L) { speakers.opened.isNotEmpty() }
        }
    }

    @Test fun closingAnIdleSessionDisconnectsPromptly() {
        val library = Library()
        withIdleSession(library) { player ->
            player.close()
            awaitPromptly("the client was destroyed") { library.destroyed }
        }
    }

    @Test fun aSessionReplacingAnIdleOneConnectsPromptly() {
        val library = Library(expectedClients = 2)
        withIdleSession(library) { player ->
            player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { _, _ -> }
            awaitPromptly("the replacement's client started") { library.clients.get() == 2 }
        }
    }

    @Test fun reachingAnotherServerDisconnectsAndLeavesNoThreadRunning() {
        val library = Library().also { it.reachedServer = "x".repeat(43) }
        val player = player(library, Speakers())
        try {
            awaitPromptly("the client was destroyed") { library.destroyed }
            awaitPromptly("the session's threads left") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name in setOf("sendspin-out", "sendspin-in") }
            }
        } finally {
            player.close()
        }
    }

    @Test fun whateverTheLibraryRendersPlaysAndTheSpeakerOpensOnlyWithAudio() {
        val library = Library()
        val speakers = Speakers()
        val player = player(library, speakers)
        library.start()
        Thread.sleep(100)
        assertTrue("a stream with no audio yet opens no speaker", speakers.opened.isEmpty())
        library.pcm += chunk(1)
        library.pcm += chunk(2)
        await("the player consumed the stream") { library.playedFrames.get() >= 2 * chunk(0).size / FRAME_BYTES }
        library.end()
        speakers.awaitReleased(1)
        speakers.only().heardExactly(chunk(1) + chunk(2))

        library.stream(listOf(chunk(3)))
        speakers.awaitReleased(2)
        speakers.opened.last().heardExactly(chunk(3))
        player.close()
        assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
    }

    @Test fun muteSilencesThePlayingStreamAndOneStartingWhileMutedAndUnmuteLetsTheNextPlay() {
        val library = Library()
        val speakers = Speakers()
        val player = player(library, speakers)
        try {
            library.start()
            library.pcm += chunk(1)
            await("the speaker opened") { speakers.opened.isNotEmpty() }
            await("the first audio was written") { speakers.only().written().any { it != 0.toByte() } }
            player.mute()
            await("the speaker paused") { speakers.only().paused }
            val heard = speakers.only().written().size
            library.pcm += chunk(2)
            library.pcm += chunk(3)
            await("the silenced audio was still consumed") { library.playedFrames.get() >= 3 * chunk(0).size / FRAME_BYTES }
            library.end()
            assertTrue("native has processed END before the next stream arrives", library.endProcessed.await(2, TimeUnit.SECONDS))
            speakers.awaitReleased(1)
            assertEquals("nothing is written once muted", heard, speakers.only().written().size)

            library.stream(listOf(chunk(4)))
            assertEquals("a stream starting while muted opens no speaker", 1, speakers.opened.size)

            player.unmute()
            library.stream(listOf(chunk(5)))
            speakers.awaitReleased(2)
            speakers.opened.last().heardExactly(chunk(5))
        } finally {
            player.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun onAColdOutputTheLibraryIsToldOnlyRealPresentationTimesFromTheFirstReport() {
        val library = Library()
        val tracks = ConcurrentLinkedQueue<ColdTrack>()
        val player = VoiceStreamPlayer(
            stateDir = temp.newFolder(),
            name = { "Panel" },
            softwareVersion = "test",
            native = library,
            openOutput = { rate, _ -> ColdTrack(rate).also { tracks += it } },
        )
        player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { _, _ -> }
        val chunks = (0 until 30).map(::chunk)
        library.stream(chunks)

        // The library cuts audio or inserts silence for any error of 5 ms or more, so each time it is told
        // must be when that audio really plays, from the first report on.
        val track = tracks.single()
        var frames = 0L
        library.reports.forEach { (count, finishUs) ->
            frames += count
            val offMs = (finishUs * 1_000L - track.presentedAtNs(frames)) / 1e6
            assertTrue("the report after $frames frames is %.1f ms off when they play".format(offMs), kotlin.math.abs(offMs) < 1.0)
        }
        assertEquals("every frame is reported once", chunks.sumOf { it.size } / FRAME_BYTES.toLong(), frames)
        player.close()
        assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
    }

    @Test fun primingSilenceSentWhileTheOutputWarmsUpDoesNotQueueAheadOfTheReply() {
        val library = Library()
        val tracks = ConcurrentLinkedQueue<ColdTrack>()
        val player = VoiceStreamPlayer(
            stateDir = temp.newFolder(),
            name = { "Panel" },
            softwareVersion = "test",
            native = library,
            openOutput = { rate, _ -> ColdTrack(rate).also { tracks += it } },
        )
        player.open(PanelAssistantVoiceStreamGrant(serverId, ByteArray(32))) { _, _ -> }
        val speech = (0 until 10).map(::chunk)
        speech.forEach { library.pcm += it }
        library.primeFromNs = System.nanoTime()
        library.start()
        val speechFrames = speech.sumOf { it.size } / FRAME_BYTES
        await("the reply was consumed") { library.pcm.isEmpty() && library.playedFrames.get() >= library.primed.get() + speechFrames }
        library.end()
        await("the stream's writer left") { Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "sendspin-audio" } }

        // The library holds everything it primed but has not been told about as still to play, so its
        // next audio would be placed that much later: at most what one read can leave behind.
        val (firstFrames, _) = library.reports.first()
        val queuedMs = (library.primed.get() - firstFrames) * 1_000.0 / RATE
        assertTrue("%.1f ms of priming silence still queued ahead of the reply".format(queuedMs), queuedMs < 20.0)
        val heard = tracks.single().heardAudio()
        assertArrayEquals("the reply itself is played whole and in order", speech.reduce(ByteArray::plus), heard)
        player.close()
        assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
    }

    @Test fun aClockTellsNothingUntilTwoTimestampsAgreeThenKeepsToThatTimeline() {
        val clock = PresentationClock(RATE)
        val ms = 1_000_000L
        assertNull("no timestamp yet", clock.finishNs(800, null, 0, 0, 0))
        assertNull("a placeholder: the position has not moved", clock.finishNs(800, 160, 10 * ms, 0, 10 * ms))
        assertNull("still the placeholder", clock.finishNs(800, 160, 20 * ms, 0, 20 * ms))
        assertNull("the first real timestamp disagrees with the placeholder", clock.finishNs(1_600, 320, 5 * ms, 0, 40 * ms))
        assertEquals("two agreeing timestamps: frame 480 plays at 25 ms", 25 * ms + 1_120 * ms / 8, clock.finishNs(1_600, 480, 25 * ms, 0, 60 * ms))
        assertEquals(
            "a reading 10 ms off the timeline is not followed",
            25 * ms + 1_520 * ms / 8,
            clock.finishNs(2_000, 800, 75 * ms, 0, 80 * ms),
        )
        assertEquals("one reading 30 ms behind is not followed yet", 25 * ms + 1_920 * ms / 8, clock.finishNs(2_400, 1_120, 135 * ms, 0, 120 * ms))
        assertEquals(
            "a second agreeing with it (the output really fell behind) moves the timeline",
            55 * ms + 1_920 * ms / 8,
            clock.finishNs(2_400, 1_440, 175 * ms, 0, 140 * ms),
        )
    }

    @Test fun aClockWithNoAgreeingTimestampsFallsBackToThePlaybackHeadWithinTheLeadSoTheOutputStillPlays() {
        val clock = PresentationClock(RATE)
        val ms = 1_000_000L
        assertNull(clock.finishNs(800, null, 0, 0, 0))
        assertNull(clock.finishNs(3_200, null, 0, 2_200, 399 * ms))
        assertEquals("400 ms on: the 1,000 frames not yet consumed play from now", 400 * ms + 125 * ms, clock.finishNs(3_200, null, 0, 2_200, 400 * ms))
    }

    @Test fun closingWhileAWriterIsInsideANativeCallDestroysTheClientOnlyAfterTheCallReturns() {
        val library = Library()
        val speakers = Speakers()
        val player = player(library, speakers, joinMs = 50L)
        val gate = CountDownLatch(1)
        library.readGate = gate
        library.start()
        assertTrue(library.readBlocked.await(10, TimeUnit.SECONDS))

        player.close()
        assertFalse("the client outlives the writer's call into it", library.destroyedLatch.await(500, TimeUnit.MILLISECONDS))

        library.readGate = null
        gate.countDown()
        assertTrue("teardown completes once the call returns", library.destroyedLatch.await(10, TimeUnit.SECONDS))
        assertEquals("no native call was in flight when the client was destroyed", 0, library.destroyedWhileInFlight)
        Thread.sleep(50)
        assertEquals("no native call follows the destroy", 0, library.callsAfterDestroy)
    }

    @Test fun closingWhileTheSpeakerIsStalledCompletesAndTheWritersLaterCallsNeverReachTheClient() {
        val library = Library()
        val speakers = Speakers()
        val player = player(library, speakers, joinMs = 50L)
        val stall = CountDownLatch(1)
        library.start()
        library.pcm += chunk(0)
        await("the speaker opened") { speakers.opened.isNotEmpty() }
        speakers.only().writeGate = stall
        library.pcm += chunk(1)
        assertTrue(speakers.only().writeBlocked.await(10, TimeUnit.SECONDS))

        player.close()
        assertTrue("teardown does not wait on a stalled speaker", library.destroyedLatch.await(10, TimeUnit.SECONDS))
        assertEquals(0, library.destroyedWhileInFlight)

        stall.countDown()
        assertTrue("the writer still leaves and releases its speaker", speakers.only().released.await(10, TimeUnit.SECONDS))
        assertEquals("its played report after the destroy never reaches the client", 0, library.callsAfterDestroy)
    }

    @Test fun aHandleRefusesCallsOnceDestroyed() {
        var freed = 0L
        val handle = SendspinHandle(9L) { freed = it }
        assertEquals(9L, handle.call(0L) { it })
        handle.destroy()
        assertEquals(9L, freed)
        assertNull(handle.call(null) { "reached" })
    }

    /** Panel Assistant's chime as every broadcast opens with it: two falling notes, then 50 ms of silence. */
    private val chime: ShortArray = note(880.0, 0.14) + note(659.25, 0.26) + ShortArray(RATE / 20)

    private fun note(hz: Double, seconds: Double) = (RATE * seconds).toInt().let { count ->
        ShortArray(count) { i ->
            val shape = minOf(1.0, i / (RATE * 0.005)) * (1 - i.toDouble() / count).pow(2)
            (9_000 * shape * sin(2 * PI * hz * i / RATE)).toInt().toShort()
        }
    }

    /** Someone talking for [seconds] at [db] dBFS: syllables with gaps between them, over room noise at [room] dBFS. */
    private fun talking(db: Double, seconds: Int = 4, room: Double = -60.0): ShortArray {
        val noise = Random(1)
        val syllable = RATE / 4
        val voice = DoubleArray(RATE * seconds) { i ->
            val at = (i % syllable).toDouble() / (syllable * 7 / 10)
            if (at >= 1) 0.0 else sin(PI * at) * (1..8).sumOf { sin(2 * PI * 150 * it * i / RATE) / it }
        }
        val scale = 32_768 * 10.0.pow(db / 20) / sqrt(voice.sumOf { it * it } / voice.size)
        val hiss = 32_768 * 10.0.pow(room / 20)
        return ShortArray(voice.size) { (voice[it] * scale + hiss * noise.nextGaussian()).toInt().toShort() }
    }

    private fun room(db: Double, seconds: Int = 1) = talking(-200.0, seconds, db)

    private fun level(pcm: ShortArray, from: Int = 0, to: Int = pcm.size) =
        10 * log10((from until to).sumOf { pcm[it].toDouble() * pcm[it] } / (to - from) / (32_768.0 * 32_768.0))

    private fun loudestSecond(pcm: ShortArray) = (0..pcm.size - RATE step RATE / 20).maxOf { level(pcm, it, it + RATE) }

    /** The samples the speaker was given and the frame counts the library was told had played. */
    private class Heard(val pcm: ShortArray, val reports: List<Int>)

    /** Announces [pcm], a person's [broadcast] or anything else, handed over [frames] at a time. */
    private fun announced(pcm: ShortArray, broadcast: Boolean, frames: Int = RATE / 50): Heard = runBlocking {
        val library = Library()
        val output = Speaker()
        val speech = openSpeech(library, output)
        try {
            assertTrue(speech.accept("speech", broadcast = broadcast))
            val announcement = async(start = CoroutineStart.UNDISPATCHED) { speech.play("speech") }
            library.request(SendspinNative.OPEN, 5)
            await("native transport open") { library.delivered.any { it.second == SendspinNative.OPEN } }
            val reads = pcm.toList().chunked(frames) { part ->
                ByteBuffer.allocate(part.size * FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply { part.forEach(::putShort) }.array()
            }
            library.pcm += reads.dropLast(1)
            sendSpeechStart(library, speech, "speech", "start", reads.last())
            await("the stream was consumed") { library.playedFrames.get() >= pcm.size }
            library.end()
            val played = JSONObject().put("kind", "voice_stream_end").put("stream_id", "speech").put("outcome", "played")
            assertTrue(speech.onFrame(JSONObject().put("id", 1).put("type", "event").put("event", played), 1))
            withTimeout(5_000) { announcement.await() }
            val heard = ShortArray(pcm.size)
            ByteBuffer.wrap(output.written()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(heard)
            Heard(heard, library.reports.map { it.first })
        } finally {
            speech.close()
            assertTrue(library.destroyedLatch.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun aQuietBroadcastReachesTheSpeakerNearTheLevelOfAReplyFromItsFirstWord() {
        val voice = talking(-26.0)
        val heard = announced(chime + voice, broadcast = true).pcm
        assertArrayEquals("the chime is not made louder", chime, heard.copyOf(chime.size))
        val lifted = heard.copyOfRange(chime.size, heard.size)
        assertEquals("the voice", -16.0, level(lifted), 1.5)
        val firstWord = RATE / 5
        assertTrue("the first word", level(lifted, 0, firstWord) - level(voice, 0, firstWord) > 8)
    }

    @Test fun aBroadcastIsNeverLiftedToMoreThanMinus13DbfsForASecond() {
        for (db in listOf(-15.0, -16.0, -18.0, -20.0, -23.0, -26.0)) {
            val heard = announced(chime + talking(db), broadcast = true).pcm
            val loudest = loudestSecond(heard.copyOfRange(chime.size, heard.size))
            assertTrue("a voice at $db dBFS reaches $loudest", loudest <= -13)
        }
    }

    @Test fun aReplyOrTimerIsPlayedSampleForSampleHoweverQuiet() {
        for (sound in listOf(talking(-16.0), chime + talking(-26.0))) {
            assertArrayEquals(sound, announced(sound, broadcast = false).pcm)
        }
    }

    @Test fun aBroadcastAlreadyAtTheLevelOfAReplyIsHardlyChanged() {
        val voice = talking(-16.0)
        val heard = announced(chime + voice, broadcast = true).pcm
        assertEquals(level(voice), level(heard, chime.size), 1.5)
    }

    @Test fun aLoudClickInAQuietBroadcastStaysUnderTheCeilingAndTheVoiceAfterItIsStillLifted() {
        val voice = talking(-26.0)
        val click = RATE + RATE / 20
        for (i in click until click + 16) voice[i] = if (i % 2 == 0) 26_000 else -26_000
        val heard = announced(chime + voice, broadcast = true).pcm
        val peak = heard.maxOf { abs(it.toInt()) }
        assertTrue("peak $peak is above -1.5 dBFS", peak <= 27_571)
        val after = click + RATE / 50
        val lifted = heard.copyOfRange(chime.size, heard.size)
        val raised = level(lifted, after, after + RATE / 10) - level(voice, after, after + RATE / 10)
        assertTrue("the rest of that word is raised by only $raised dB", raised > 7)
    }

    @Test fun aSuddenlyLoudWordIsTurnedDownRatherThanFlattened() {
        val voice = talking(-26.0, 2) + talking(-12.0, 1)
        val heard = announced(chime + voice, broadcast = true).pcm
        val flattened = voice.indices.count { abs(heard[chime.size + it].toInt()) >= 27_560 && abs(voice[it].toInt()) < 27_000 }
        assertTrue("$flattened samples flattened, more than 5 ms", flattened <= RATE / 200)
    }

    @Test fun theRoomIsNotMadeLouderInAPauseAndSilenceStaysSilent() {
        val silence = ShortArray(RATE)
        for (noise in listOf(-55.0, -45.0, -38.0)) {
            val pause = room(noise)
            val said = chime + talking(-26.0, 3, noise)
            val heard = announced(said + pause + silence, broadcast = true).pcm
            val settled = RATE * 2 / 5
            val raised = level(heard, said.size + settled, said.size + pause.size) - level(pause, settled)
            assertTrue("a room at $noise dBFS is raised by $raised dB", raised < 1)
            assertArrayEquals(silence, heard.copyOfRange(said.size + pause.size, heard.size))
        }
    }

    @Test fun liftingABroadcastChangesNeitherItsLengthNorWhatTheLibraryIsToldHasPlayed() {
        val sound = chime + talking(-26.0)
        val lifted = announced(sound, broadcast = true)
        assertEquals(announced(sound, broadcast = false).reports, lifted.reports)
        assertEquals(sound.size, lifted.reports.sum())
    }

    @Test fun aBroadcastIsLiftedAlikeHoweverTheLibraryHandsItOver() {
        val sound = chime + talking(-26.0)
        val whole = level(announced(sound, broadcast = true).pcm, chime.size)
        for (frames in listOf(8, 100)) {
            assertEquals("$frames frames at a time", whole, level(announced(sound, broadcast = true, frames).pcm, chime.size), 1.0)
        }
    }

    private companion object {
        const val RATE = 8_000
        const val FRAME_BYTES = 2
    }
}

/** Test-only scheduler called by the copied production bytecode, immediately before writer.start. */
object VoiceWriterStartSchedule {
    @Volatile var action: (() -> Unit)? = null
    @JvmStatic fun atStart() { action?.invoke() }
}
