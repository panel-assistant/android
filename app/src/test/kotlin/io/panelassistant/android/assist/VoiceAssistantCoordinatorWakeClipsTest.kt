package io.panelassistant.android.assist

import io.panelassistant.android.assist.wakeword.LoadedWakeWordModel
import io.panelassistant.android.assist.wakeword.MicroWakeWordModelConfig
import io.panelassistant.android.assist.wakeword.WakeWordScorer
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Wake clips through the coordinator: the wake listener's own lease feeds the ring, a hit that starts a run is
 * snapshotted, and the clip is queued when that conversation ends. Hits that start nothing keep nothing.
 */
class VoiceAssistantCoordinatorWakeClipsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mic = FakeMicrophoneSource()
    private var stopWord = false

    private val activations = CopyOnWriteArrayList<(WakeWordActivation) -> Unit>()
    private val engineFactory = WakeWordEngineFactory { _, onActivation ->
        activations += onActivation
        object : WakeWordEngine {
            override fun onFrame(frame: PcmFrame) = Unit
            override fun close() = Unit
        }
    }

    /** Each run waits for the test to say what it heard. */
    private val turns = CopyOnWriteArrayList<CompletableDeferred<String?>>()
    private val runner = AssistRunner { _, attachAudio, _, _ ->
        val heard = CompletableDeferred<String?>().also(turns::add)
        val attachment = attachAudio(object : PcmConsumer { override fun onFrame(frame: PcmFrame) = Unit })
        try {
            val text = heard.await()
            AssistOutcome(turn = VoiceTurnRecord(text, null, VoiceTurnRecord.REPLIED, null, 0L))
        } finally {
            attachment.close()
        }
    }

    private lateinit var dir: File
    private lateinit var clips: WakeClips
    private lateinit var coordinator: VoiceAssistantCoordinator

    private fun start() {
        dir = temporary.newFolder("wake-clips")
        clips = WakeClips(dir, until = { Long.MAX_VALUE }, versionCode = 1, sync = {}, configuredOwner = { "owner" }, nanoTime = { 0L })
            .apply { consentChanged(); grant(true, "owner") }
        coordinator = VoiceAssistantCoordinator(
            scope = scope,
            settings = { VoiceSettings(enabled = true, wakeWords = listOf("okay_nabu"), pipelines = emptyMap(), stopWord = stopWord) },
            microphone = { MicrophonePresence.PROVEN },
            source = { mic },
            engineFactory = engineFactory,
            runnerFactory = { runner },
            playback = object : AssistPlayback { override suspend fun play(url: String) = Unit },
            foregroundMicrophone = { true },
            state = VoiceStateAuthority(),
            stopWordModel = ::silentStopModel,
            wakeClips = clips,
        ).also { it.start() }
    }

    @After fun tearDown() {
        if (::coordinator.isInitialized) coordinator.shutdown(2_000L)
        scope.cancel()
    }

    private var frameNo = 0
    private fun hear(frames: Int) = repeat(frames) {
        val n = frameNo++
        mic.pushFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { (n * 160 + it).toShort() }, timestampNs = n * 10_000_000L)
    }

    private fun wake() = activations.last()(WakeWordActivation("okay_nabu", "Okay Nabu", probability = 0.95f, cutoff = 0.9f))

    private fun answer(index: Int, heard: String?) = runBlocking {
        withTimeout(2_000) { while (turns.size <= index) delay(5) }
        turns[index].complete(heard)
        withTimeout(2_000) { while (coordinator.running) delay(5) }
    }

    private fun saved(): List<JSONObject> = (dir.listFiles() ?: emptyArray())
        .filter { it.name.endsWith(".json") }.map { JSONObject(it.readText()) }.sortedBy { it.getLong("recorded_at_ms") }

    private fun lastSample(clip: JSONObject): Short {
        val wav = File(dir, clip.getString("clip") + ".wav").readBytes()
        return ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getShort(wav.size - 2)
    }

    @Test fun `a wake that starts a conversation keeps one clip ending at the hit, queued when the turn ends`() {
        start()
        hear(50)
        wake()
        hear(20) // the run's own capture: never in the clip
        assertTrue("nothing is queued before the conversation ends", saved().isEmpty())
        answer(0, "turn on the light")
        val first = saved().single()
        assertTrue(first.getBoolean("command_followed"))
        assertEquals((50 * 160 - 1).toShort(), lastSample(first))
        assertEquals(4 + 2 * 50 * 160 + 40, File(dir, first.getString("clip") + ".wav").length().toInt())

        hear(10)
        wake()
        answer(1, null)
        val second = saved().last()
        assertEquals(2, saved().size)
        assertEquals("nothing heard after the wake", false, second.getBoolean("command_followed"))
    }

    @Test fun `a hit during the wake-word test keeps nothing`() {
        start()
        hear(50)
        assertNull(coordinator.diagnosticsAction(VoiceDiagnosticsControl.ACTION_WAKE_TEST, "tab-1"))
        wake()
        Thread.sleep(100)
        assertEquals("the test counts the hit and starts no run", false, coordinator.running)
        assertTrue(saved().isEmpty())
        assertEquals(0, clips.size())
    }

    @Test fun `a hit refused because a conversation is running keeps nothing`() {
        start()
        hear(50)
        wake()
        runBlocking { withTimeout(2_000) { while (turns.isEmpty()) delay(5) } }
        wake()
        answer(0, "hello")
        Thread.sleep(50)
        assertEquals(1, saved().size)
    }

    @Test fun `the stop word's own listening adds no clip`() {
        stopWord = true
        start()
        hear(50)
        wake()
        runBlocking { withTimeout(2_000) { while (turns.isEmpty()) delay(5) } }
        assertTrue("the stop word listens on a lease of its own",
            mic.leases.count { it.purpose == MicPurpose.WAKE_WORD && it.active } == 1)
        hear(30)
        answer(0, "stop")
        assertEquals(1, saved().size)
        assertEquals("the clip ends at the wake, not in what the stop word heard", (50 * 160 - 1).toShort(), lastSample(saved().single()))
    }

    private fun silentStopModel() = LoadedWakeWordModel(
        MicroWakeWordModelConfig(
            id = "stop", wakeWord = "Stop", author = "test", website = null, modelFile = "stop.tflite",
            trainedLanguages = listOf("en"), version = 2, probabilityCutoff = StopWordModel.CUTOFF,
            featureStepSizeMs = 10, slidingWindowSize = 5, tensorArenaSize = 0,
        ),
        object : WakeWordScorer {
            override fun score(samples: ShortArray, count: Int): Int = 0
            override fun reset() = Unit
            override fun close() = Unit
        },
    )
}
