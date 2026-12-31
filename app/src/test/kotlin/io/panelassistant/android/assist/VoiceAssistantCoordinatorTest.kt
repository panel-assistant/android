package io.panelassistant.android.assist

import io.panelassistant.android.panelassistant.VoiceTurnEvent
import io.panelassistant.android.assist.wakeword.LoadedWakeWordModel
import io.panelassistant.android.assist.wakeword.MicroWakeWordModelConfig
import io.panelassistant.android.assist.wakeword.WakeWordDetector
import io.panelassistant.android.assist.wakeword.WakeWordScorer
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneCheck
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSelfCheck
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.media.PanelMediaCommand
import io.panelassistant.android.media.PanelMediaPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class VoiceAssistantCoordinatorTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mic = FakeMicrophoneSource()
    private var sourceRequests = 0
    private val state = VoiceStateAuthority()
    private val foregroundCalls = CopyOnWriteArrayList<Boolean>()
    private var foregroundAccepts = true
    private var settings = VoiceSettings(enabled = true, wakeWords = listOf("okay_nabu"), pipelines = mapOf("hey_jarvis" to "pipe-2"))
    private var presence = MicrophonePresence.PROVEN
    /** Android's mute: the hardware key, or Portal's privacy switch. */
    private var muted = false
    private var muteReader: io.panelassistant.android.audio.MicrophoneMute? = null
    /** The owner's own microphone mute, the setting; the service reads it into [muted] as well. */
    private var ownerMute = false
    private var statusChanges = 0

    private class FakeEngine(val onActivation: (WakeWordActivation) -> Unit) : WakeWordEngine {
        var closed = false
        val heard = CopyOnWriteArrayList<List<Short>>()
        /** Who reads the live scores, as the owner's wake-word test does. */
        @Volatile var scores: io.panelassistant.android.assist.wakeword.WakeWordScoreListener? = null
        override fun onFrame(frame: PcmFrame) { heard += frame.samples.toList() }
        override fun listenToScores(listener: io.panelassistant.android.assist.wakeword.WakeWordScoreListener?) { scores = listener }
        override fun close() { closed = true }
    }

    private val engines = CopyOnWriteArrayList<FakeEngine>()

    /** A hit after a turn is scored from audio heard since the turn: the listener hears a frame, then fires. */
    private fun FakeEngine.fireAfterTurn(activation: WakeWordActivation) {
        mic.pushFrame()
        onActivation(activation)
    }
    private var engineAvailable = true
    private val engineFactory = WakeWordEngineFactory { _, onActivation ->
        if (!engineAvailable) null else FakeEngine(onActivation).also(engines::add)
    }

    /** Gates a run's unwinding, modelling a client whose teardown is NonCancellable. */
    private var teardownGate: CompletableDeferred<Unit>? = null

    private inner class ScriptedRunner : AssistRunner {
        val requests = CopyOnWriteArrayList<VoiceTurnRequest>()
        val heard = CopyOnWriteArrayList<List<Short>>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<AssistOutcome>()
        /** Completed once this run has fully unwound, including its capture attachment. */
        val finished = CompletableDeferred<Unit>()
        var attachedPurpose: MicPurpose? = null
        private var attachment: AutoCloseable? = null
        private var playbackHandle: AssistPlayback? = null

        /** Close the capture the way the real client does when the utterance ends. */
        fun finishCapture() {
            attachment?.close()
            attachment = null
        }

        /** Play a reply the way the real client does once Home Assistant returns one. */
        fun speak(url: String = "/api/tts_proxy/x.mp3") = runBlocking { playbackHandle?.play(url) }

        override suspend fun run(
            request: VoiceTurnRequest,
            attachAudio: (PcmConsumer) -> AutoCloseable,
            playback: AssistPlayback,
            onReply: (String) -> Unit,
        ): AssistOutcome {
            requests += request
            attachment = attachAudio(object : PcmConsumer {
                override fun onFrame(frame: PcmFrame) { heard += frame.samples.toList() }
            })
            playbackHandle = playback
            started.complete(Unit)
            return try {
                release.await()
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    teardownGate?.await()
                    attachment?.close()
                    attachment = null
                }
                finished.complete(Unit)
            }
        }
    }

    private val runners = CopyOnWriteArrayList<ScriptedRunner>()
    private val played = CopyOnWriteArrayList<String>()
    /** Sounds played as chimes, which never follow adaptive volume. */
    private val chimes = CopyOnWriteArrayList<String>()
    private val pausedWhilePlaying = CopyOnWriteArrayList<Boolean>()

    /** The `listen_after` of each streamed announcement's `voice_stream_end`. */
    @Volatile private var streamListenAfter = true

    /** When set, each sound plays until it completes, as the media player's Stop would end it. */
    @Volatile private var sounding: CompletableDeferred<Unit>? = null

    private class SpeakerRelease {
        val releasing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private var speakerRelease: SpeakerRelease? = null
    private val playback = object : AssistPlayback {
        override suspend fun play(url: String) {
            played += url
            mic.leases.firstOrNull()?.let { pausedWhilePlaying += it.paused }
            state.set(VoiceState.RESPONDING)
            val cleanup = speakerRelease
            try {
                sounding?.await()
            } finally {
                if (cleanup != null) withContext(NonCancellable) {
                    cleanup.releasing.complete(Unit)
                    cleanup.release.await()
                }
            }
        }

        override suspend fun playStream(streamId: String): Boolean {
            play("stream@$streamId")
            return streamListenAfter
        }

        override suspend fun playChime(url: String) {
            chimes += url
            play(url)
        }

        override suspend fun playStreamChime(streamId: String): Boolean {
            chimes += "stream@$streamId"
            return playStream(streamId)
        }
    }

    /** Each cue's wake word, with the phase the panel was in when it was cued. */
    private val cues = java.util.Collections.synchronizedList(mutableListOf<Pair<String?, VoiceState>>())

    /** The Voice Notice, cued as [VoiceAttention.cue] cues it; a test that watches it follows the phase too. */
    private val conversation = VoiceConversation { 0L }

    private var source: FakeMicrophoneSource = mic
    private var checkTimeoutMs = 2_000L

    private fun coordinator(
        retryMs: Long = 60_000,
        maxTurns: Int = 5,
        on: CoroutineScope = scope,
        runner: () -> AssistRunner = { ScriptedRunner().also(runners::add) },
        from: () -> MicrophoneSource = { sourceRequests += 1; source },
        levelLeaseMs: Long = VoiceAssistantCoordinator.DEFAULT_LEVEL_LEASE_MS,
        wakeTestMs: Long = VoiceAssistantCoordinator.DEFAULT_WAKE_TEST_MS,
        wakeEngineFactory: WakeWordEngineFactory = engineFactory,
        platformAecArmed: () -> Boolean = { false },
        playbackActive: () -> Boolean = { false },
        voice: PanelAssistantVoice? = null,
    ) = VoiceAssistantCoordinator(
        scope = on,
        settings = { settings },
        microphone = { presence },
        source = from,
        engineFactory = wakeEngineFactory,
        runnerFactory = runner,
        playback = playback,
        foregroundMicrophone = { active -> foregroundCalls += active; foregroundAccepts },
        state = state,
        foregroundRetryMs = retryMs,
        maxConversationTurns = maxTurns,
        attention = { wakeWordId, _ -> cues += wakeWordId to state.current(); conversation.begin() },
        onMicrophoneStatus = { statusChanges += 1 },
        checkTimeoutMs = checkTimeoutMs,
        muted = { ownerMute || (muteReader?.muted ?: muted) },
        ownerMuted = { ownerMute },
        levelLeaseMs = levelLeaseMs,
        wakeTestMs = wakeTestMs,
        clock = { 1_700_000_000_000L },
        platformAecArmed = platformAecArmed,
        playbackActive = playbackActive,
        voice = voice,
    )

    @Test
    fun `an audio source change made while the camera streams applies once the camera lets go`() {
        var setting = "voice_recognition"
        val built = CopyOnWriteArrayList<Pair<Int, FakeMicrophoneSource>>()
        lateinit var c: VoiceAssistantCoordinator
        val shared = ConfiguredMicrophoneSource(
            audioSource = { setting },
            build = { kind -> FakeMicrophoneSource().also { built += kind to it } },
            scope = scope,
            onFree = { c.start() },
        )
        c = coordinator(from = shared::get)
        c.start()
        val first = built.single().second
        assertEquals(listOf(MicPurpose.WAKE_WORD), first.activeLeases.map { it.purpose })

        // The camera streams room audio from the same shared microphone.
        val camera = shared.get().lease(MicPurpose.STREAM, consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) {}
        })
        // The owner picks another audio source; the voice_* listener re-arms the assistant.
        setting = "mic"
        c.start()
        // The camera is not interrupted by the change...
        assertTrue("the live stream keeps its capture", camera.active)

        // ...and once it stops, the panel listens through the source the owner chose.
        camera.close()
        settleUntil { built.size == 2 && built[1].second.activeLeases.isNotEmpty() }
        assertEquals("the chosen audio source is built", 2, built.size)
        assertEquals(ConfiguredMicrophoneSource.audioSourceFor("mic"), built[1].first)
        assertEquals(listOf(MicPurpose.WAKE_WORD), built[1].second.activeLeases.map { it.purpose })
        assertTrue("nothing still listens through the old source", first.activeLeases.isEmpty())
    }

    @Test
    fun `an audio source chosen while the level meter is on is applied once the meter ends`() {
        var setting = "voice_recognition"
        val built = CopyOnWriteArrayList<Pair<Int, FakeMicrophoneSource>>()
        lateinit var c: VoiceAssistantCoordinator
        val shared = ConfiguredMicrophoneSource(
            audioSource = { setting },
            build = { kind -> FakeMicrophoneSource().also { built += kind to it } },
            scope = scope,
            onFree = { c.start() },
        )
        c = coordinator(from = shared::get)
        c.start()
        assertNull(c.diagnosticsAction("level", "tab-1"))
        val first = built.single().second
        assertEquals(listOf(MicPurpose.WAKE_WORD, MicPurpose.CALIBRATION), first.activeLeases.map { it.purpose })

        // The owner tries another audio source on the same card; the voice_* listener re-arms the assistant.
        setting = "mic"
        c.start()
        assertEquals("the meter keeps its capture while it is on", 1, built.size)

        assertNull(c.diagnosticsAction("stop", "tab-1"))
        settleUntil { built.size == 2 && built[1].second.activeLeases.isNotEmpty() }
        assertEquals("the chosen audio source is built once the meter lets go", 2, built.size)
        assertEquals(ConfiguredMicrophoneSource.audioSourceFor("mic"), built[1].first)
        assertEquals(listOf(MicPurpose.WAKE_WORD), built[1].second.activeLeases.map { it.purpose })
        assertTrue("nothing still listens through the old source", first.activeLeases.isEmpty())
    }

    // ---- a dashboard page records: the wake word steps aside, and nothing re-arms underneath it -------
    // Invariant: from yieldToPage() answering true until resumeAfterPage(), the coordinator holds no
    // microphone lease, whatever else asks it to listen; and resumeAfterPage() arms from the settings then current.

    private fun heldLeases() = mic.leases.filter { !it.closed }.map { it.purpose }

    @Test
    fun `a page yield releases the wake word's microphone`() {
        val c = coordinator()
        c.start()
        assertEquals(listOf(MicPurpose.WAKE_WORD), heldLeases())
        assertTrue(c.yieldToPage())
        assertEquals("the page gets the hardware to itself", emptyList<MicPurpose>(), heldLeases())
        assertFalse(c.listening)
        assertEquals(VoiceState.IDLE, state.current())
    }

    @Test
    fun `nothing re-arms the wake word while a page holds the microphone`() {
        val c = coordinator()
        c.start()
        assertTrue(c.yieldToPage())
        val triggers = mapOf<String, () -> Unit>(
            "a settings change" to { c.start() },
            "a foreground retry" to { c.retryStart() },
            "a mute change" to { muted = true; c.microphoneMuteChanged(); muted = false; c.microphoneMuteChanged() },
            "the dashboard coming forward" to { c.retryStart() },
        )
        for ((name, trigger) in triggers) {
            trigger()
            assertEquals("$name must not re-arm under the page", emptyList<MicPurpose>(), heldLeases())
        }
        assertTrue("press-to-talk is refused while the page records", c.trigger() is VoiceTestTrigger.Result.Refused)
        assertEquals("the owner's level meter waits for the page", VoiceAssistantCoordinator.PAGE_REASON, c.diagnosticsAction("level", "tab-1"))
        assertEquals(emptyList<MicPurpose>(), heldLeases())
    }

    @Test
    fun `an announcement asking to listen plays but does not listen while a page records`() {
        val c = coordinator()
        c.start()
        assertTrue(c.yieldToPage())
        val done = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { done.complete(it) })
        assertFalse(runBlocking { withTimeout(2_000) { done.await() } })
        awaitRunFinished(c)
        assertEquals(listOf("question.mp3"), played)
        assertTrue("no turn opens the microphone under the page", runners.isEmpty())
        assertEquals(emptyList<MicPurpose>(), heldLeases())
    }

    @Test
    fun `the wake word listens again when the page is done`() {
        val c = coordinator()
        c.start()
        assertTrue(c.yieldToPage())
        c.resumeAfterPage()
        settleUntil { c.listening }
        assertEquals(listOf(MicPurpose.WAKE_WORD), heldLeases())
        assertTrue(c.listening)
        c.resumeAfterPage()
        staysQuiet { heldLeases().size > 1 }
        assertEquals("a second resume arms nothing more", listOf(MicPurpose.WAKE_WORD), heldLeases())
    }

    @Test
    fun `the wake word waits for every page holding the microphone`() {
        val c = coordinator()
        c.start()
        assertTrue(c.yieldToPage())
        assertTrue("a replaced dashboard's page and the new one", c.yieldToPage())
        c.resumeAfterPage()
        staysQuiet { c.listening }
        assertEquals("one page still records", emptyList<MicPurpose>(), heldLeases())
        c.resumeAfterPage()
        settleUntil { c.listening }
        assertEquals(listOf(MicPurpose.WAKE_WORD), heldLeases())
    }

    @Test
    fun `settings changed while a page recorded apply when it is done`() {
        val c = coordinator()
        c.start()
        assertTrue(c.yieldToPage())
        settings = settings.copy(enabled = false)
        c.start()
        c.resumeAfterPage()
        assertEquals("voice was turned off meanwhile, so nothing listens", emptyList<MicPurpose>(), heldLeases())
        assertEquals(VoiceState.OFF, state.current())
    }

    @Test
    fun `a page is refused while a voice turn holds the microphone, and the turn keeps it`() {
        val c = coordinator()
        c.start()
        assertTrue(c.trigger() is VoiceTestTrigger.Result.Accepted)
        awaitRunner(0)
        val before = heldLeases()
        assertFalse(c.yieldToPage())
        assertEquals("the turn is not cut off", before, heldLeases())
    }

    @Test
    fun `a page is refused while the owner's level meter runs`() {
        val c = coordinator()
        c.start()
        assertNull(c.diagnosticsAction("level", "tab-1"))
        assertFalse(c.yieldToPage())
        assertEquals(listOf(MicPurpose.WAKE_WORD, MicPurpose.CALIBRATION), heldLeases())
    }

    @Test
    fun `a page yield on a panel with voice off holds nothing and resumes nothing`() {
        settings = settings.copy(enabled = false)
        val c = coordinator()
        c.start()
        assertTrue(c.yieldToPage())
        c.resumeAfterPage()
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        assertEquals(VoiceState.OFF, state.current())
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun awaitRunner(index: Int): ScriptedRunner = runBlocking {
        withTimeout(2_000) {
            while (runners.size <= index) kotlinx.coroutines.delay(5)
            runners[index].also { it.started.await() }
        }
    }

    /** Waits for a condition but never fails on it, so the assertion that follows reports the defect. */
    private fun settleUntil(condition: () -> Boolean) = runBlocking {
        withTimeoutOrNull(2_000) { while (!condition()) kotlinx.coroutines.delay(5) }
    }

    /** As [settleUntil], for something that must not happen: long enough for it to show, not to be waited out. */
    private fun staysQuiet(unwanted: () -> Boolean) = runBlocking {
        withTimeoutOrNull(300) { while (!unwanted()) kotlinx.coroutines.delay(5) }
    }

    /** Waits for the in-flight run to unwind, so a phase can be asserted rather than waited for. */
    private fun awaitRunFinished(c: VoiceAssistantCoordinator) = runBlocking {
        withTimeout(2_000) { while (c.running) kotlinx.coroutines.delay(5) }
    }

    private fun awaitState(expected: VoiceState) = runBlocking {
        withTimeout(2_000) { while (state.current() != expected) kotlinx.coroutines.delay(5) }
    }

    @Test
    fun `start arms the engine on a wake-word lease and reports idle`() {
        val c = coordinator()
        c.start()
        assertEquals(1, engines.size)
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.activeLeases.map { it.purpose })
        assertEquals(VoiceState.IDLE, state.current())
        assertEquals(listOf(true), foregroundCalls)
    }

    /** Enough frames to settle and then judge: a room's floor that moves, or digital silence. */
    private fun FakeMicrophoneSource.speakForCheck(live: Boolean) {
        val total = MicrophoneSelfCheck.SETTLE_FRAMES + MicrophoneSelfCheck.MEASURE_FRAMES
        repeat(total) { n ->
            pushFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { i -> if (live) ((n * 7 + i * 13) % 400 - 200).toShort() else 0 })
        }
    }

    @Test
    fun `a proven microphone arms at once without a capture check`() {
        val c = coordinator()
        c.start()
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.leases.map { it.purpose })
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN, MicrophoneCheck.NOT_RUN), c.microphoneStatus())
    }

    /**
     * Invariant: once an unproven microphone's check passes while voice is armed with a wake word, the wake word
     * listens, whether or not a run was playing at the moment the verdict landed, and without giving up the
     * microphone foreground claim the check holds. Here the run is a playback-only Home Assistant announcement
     * (`listen_after` false): a `voice_announce` frame on the session, through the service's own announcement
     * channel (ServiceVoiceAudio's PanelAssistantVoice and its handover to this coordinator), so nothing else
     * rearms the listener when it ends. [refuseReclaim] makes Android refuse any foreground claim after the first.
     */
    private fun checkVerdictDuringAnnouncement(
        live: Boolean,
        refuseReclaim: Boolean = false,
        /** The announcement ends before the check has heard enough to pass. */
        endsFirst: Boolean = false,
    ): Pair<Boolean, Boolean> {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        assertEquals(MicrophoneCheck.RUNNING, c.microphoneStatus().check)
        if (refuseReclaim) foregroundAccepts = false
        sounding = CompletableDeferred()
        announceFromHomeAssistant(c, "https://ha.example/api/tts_proxy/doorbell.mp3")
        settleUntil { played.isNotEmpty() }
        assertEquals(listOf("https://ha.example/api/tts_proxy/doorbell.mp3"), played.toList())
        assertTrue("the announcement is playing", c.running)
        if (endsFirst) {
            sounding?.complete(Unit)
            awaitRunFinished(c)
            assertEquals("the check is still listening", MicrophoneCheck.RUNNING, c.microphoneStatus().check)
        }
        mic.speakForCheck(live)
        settleUntil { c.microphoneStatus().check != MicrophoneCheck.RUNNING }
        assertEquals(if (live) MicrophoneCheck.PASSED else MicrophoneCheck.SILENT, c.microphoneStatus().check)
        if (!endsFirst) {
            assertTrue("the verdict landed while the announcement still played", c.running)
            sounding?.complete(Unit)
            awaitRunFinished(c)
        }
        if (live) settleUntil { c.listening } else staysQuiet { c.listening }
        val listening = c.listening
        // With no other start event, the owner saying the wake word is what has to start a turn.
        engines.lastOrNull()?.fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
        if (live) settleUntil { runners.isNotEmpty() } else staysQuiet { runners.isNotEmpty() }
        return listening to runners.isNotEmpty()
    }

    /** A playback-only `voice_announce` from Home Assistant, as the session delivers it to the service's voice channel. */
    private fun announceFromHomeAssistant(c: VoiceAssistantCoordinator, url: String) {
        val service = io.panelassistant.android.ServiceVoiceAudio(
            service = android.content.ContextWrapper(null),
            scope = scope,
            teardownBoundary = io.panelassistant.android.ServiceTeardownBoundary(),
            notifications = io.panelassistant.android.DashboardRendererRig.allocate(io.panelassistant.android.ServiceNotifications::class.java),
            config = { io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance) },
            profile = { error("no profile is read for an announcement") },
            standingDown = { false },
            silentBootChime = { false },
            runtime = { error("no runtime is read for an announcement") },
            volume = { error("no volume is read for an announcement") },
            mainHandler = { error("no handler is read for an announcement") },
            reconfigure = {},
            ownSound = { error("no call is answered by an announcement") },
        )
        io.panelassistant.android.ServiceVoiceAudio::class.java.getDeclaredField("voice").apply { isAccessible = true }.set(service, c)
        service.buildAnnouncements()
        val frame = org.json.JSONObject().put("id", 1).put("type", "event").put(
            "event",
            org.json.JSONObject().put("kind", "voice_announce").put("announce_id", "doorbell_1").put("url", url)
                .put("preannounce_url", org.json.JSONObject.NULL).put("listen_after", false),
        )
        assertTrue("the voice channel takes the announcement", service.panelAssistantVoice.onFrame(frame, helloId = 1))
    }

    @Test
    fun `a microphone check that passes during an announcement arms the wake word when it ends`() {
        assertEquals("wake word listening, and a wake hit starts a turn", true to true, checkVerdictDuringAnnouncement(live = true))
        assertEquals("the check's foreground claim carries over to the listener", listOf(true), foregroundCalls.toList().take(2))
    }

    @Test
    fun `a microphone check that passes after an announcement ended keeps its claim and arms the wake word`() {
        assertEquals(
            "wake word listening, and a wake hit starts a turn",
            true to true,
            checkVerdictDuringAnnouncement(live = true, refuseReclaim = true, endsFirst = true),
        )
        assertEquals("the check's foreground claim was never given up", listOf(true), foregroundCalls.toList().take(2))
    }

    @Test
    fun `a microphone check that passes during an announcement arms the wake word even when Android refuses a new claim`() {
        assertEquals("wake word listening, and a wake hit starts a turn", true to true, checkVerdictDuringAnnouncement(live = true, refuseReclaim = true))
    }

    @Test
    fun `control - a microphone check that fails during an announcement arms nothing when it ends`() {
        assertEquals("nothing listens after a failed check", false to false, checkVerdictDuringAnnouncement(live = false))
        assertTrue(mic.activeLeases.isEmpty())
    }

    @Test
    fun `an unproven microphone that hears the room passes its check and then arms the wake word`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        assertTrue("nothing listens before the check passes", engines.isEmpty())
        assertEquals(listOf(MicPurpose.CALIBRATION), mic.activeLeases.map { it.purpose })
        assertEquals(MicrophoneCheck.RUNNING, c.microphoneStatus().check)
        mic.speakForCheck(live = true)
        settleUntil { engines.isNotEmpty() }
        assertEquals(1, engines.size)
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.activeLeases.map { it.purpose })
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.PASSED), c.microphoneStatus())
        assertEquals(VoiceState.IDLE, state.current())
        assertTrue(statusChanges >= 2)
        // A settings change rearms the listener without checking the same microphone again.
        c.start()
        assertEquals(1, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
    }

    @Test
    fun `an unproven microphone that records silence fails its check, says why and does not listen`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        mic.speakForCheck(live = false)
        settleUntil { c.microphoneStatus().check == MicrophoneCheck.SILENT }
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.SILENT), c.microphoneStatus())
        assertTrue(engines.isEmpty())
        settleUntil { mic.activeLeases.isEmpty() && foregroundCalls.lastOrNull() == false }
        assertTrue("the check releases the microphone", mic.activeLeases.isEmpty())
        assertEquals(listOf(true, false), foregroundCalls)
        assertEquals(VoiceState.ERROR, state.current())
        assertEquals(VoiceTestTrigger.Result.Unavailable(VoiceAssistantCoordinator.SILENT_REASON), c.trigger())
        // Rearming for another setting does not quietly retry; turning voice off and on does.
        c.start()
        assertEquals(1, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
        settings = settings.copy(enabled = false)
        c.start()
        assertEquals(MicrophoneCheck.NOT_RUN, c.microphoneStatus().check)
        settings = settings.copy(enabled = true)
        c.start()
        assertEquals(2, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
        mic.speakForCheck(live = true)
        settleUntil { engines.isNotEmpty() }
        assertEquals(MicrophoneCheck.PASSED, c.microphoneStatus().check)
    }

    /** Work queued for [parkedScope], run only by [drainParked], so a check can be cancelled before its body starts. */
    private val parked = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()

    private fun parkedScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + java.util.concurrent.Executor { parked.add(it) }.asCoroutineDispatcher())

    private fun drainParked() {
        while (true) (parked.poll() ?: return).run()
    }

    @Test
    fun `voice turned off before the check gets a thread still releases the microphone and the claim`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator(on = parkedScope())
        c.start()
        assertEquals(listOf(MicPurpose.CALIBRATION), mic.activeLeases.map { it.purpose })
        settings = settings.copy(enabled = false)
        c.start()
        drainParked()
        assertTrue("the check's lease is released", mic.activeLeases.isEmpty())
        assertEquals(listOf(true, false), foregroundCalls)
        assertEquals(MicrophoneCheck.NOT_RUN, c.microphoneStatus().check)
    }

    @Test
    fun `shutdown waits for a pending check, which releases the microphone and the claim once it runs`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator(on = parkedScope())
        c.start()
        assertFalse("shutdown does not report a drain the check has not done", c.shutdown(50))
        drainParked()
        assertTrue("the check's lease is released", mic.activeLeases.isEmpty())
        assertEquals(listOf(true, false), foregroundCalls)
    }

    @Test
    fun `an unproven microphone that delivers nothing reports no audio with the capture's own error`() {
        presence = MicrophonePresence.UNPROVEN
        checkTimeoutMs = 100
        val c = coordinator()
        c.start()
        mic.failWith("AudioRecord could not be opened")
        settleUntil { c.microphoneStatus().check == MicrophoneCheck.NO_AUDIO }
        assertEquals(
            MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.NO_AUDIO, "AudioRecord could not be opened"),
            c.microphoneStatus(),
        )
        assertTrue(engines.isEmpty())
        assertEquals(VoiceTestTrigger.Result.Unavailable(VoiceAssistantCoordinator.NO_AUDIO_REASON), c.trigger())
    }

    @Test
    fun `another audio source is another microphone to check`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        mic.speakForCheck(live = false)
        settleUntil { c.microphoneStatus().check == MicrophoneCheck.SILENT }
        val other = FakeMicrophoneSource()
        source = other
        c.start()
        assertEquals(listOf(MicPurpose.CALIBRATION), other.activeLeases.map { it.purpose })
        other.speakForCheck(live = true)
        settleUntil { engines.isNotEmpty() }
        assertEquals(MicrophoneCheck.PASSED, c.microphoneStatus().check)
        assertEquals(listOf(MicPurpose.WAKE_WORD), other.activeLeases.map { it.purpose })
    }

    @Test
    fun `the check reports only for an unproven microphone`() {
        val c = coordinator()
        MicrophonePresence.entries.forEach { each ->
            presence = each
            assertEquals(MicrophoneStatus(each, MicrophoneCheck.NOT_RUN), c.microphoneStatus())
        }
    }

    @Test
    fun `a muted unproven microphone is not judged by its silence and is checked once unmuted`() {
        presence = MicrophonePresence.UNPROVEN
        muted = true
        val c = coordinator()
        c.start()
        assertTrue("a muted microphone is not checked", mic.leases.none { it.purpose == MicPurpose.CALIBRATION })
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, muted = true), c.microphoneStatus())
        assertEquals(VoiceState.IDLE, state.current())
        assertEquals(VoiceTestTrigger.Result.Unavailable(VoiceAssistantCoordinator.MUTED_REASON), c.trigger())
        muted = false
        c.microphoneMuteChanged()
        assertEquals(listOf(MicPurpose.CALIBRATION), mic.activeLeases.map { it.purpose })
        mic.speakForCheck(live = true)
        settleUntil { engines.isNotEmpty() }
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.PASSED), c.microphoneStatus())
    }

    @Test
    fun `a panel muted again before an announcement ends is not checked`() {
        presence = MicrophonePresence.UNPROVEN
        muted = true
        sounding = CompletableDeferred()
        val c = coordinator()
        c.start()
        c.announce(VoiceAnnouncement("message.mp3", null, listenAfter = false) {})
        settleUntil { "message.mp3" in played }
        muted = false
        c.microphoneMuteChanged()
        muted = true
        c.microphoneMuteChanged()
        sounding?.complete(Unit)
        awaitRunFinished(c)
        assertTrue(mic.leases.isEmpty())
    }

    @Test
    fun `muting withdraws a failed check, and unmuting checks again`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        mic.speakForCheck(live = false)
        settleUntil { state.current() == VoiceState.ERROR }
        assertEquals(MicrophoneCheck.SILENT, c.microphoneStatus().check)
        val before = statusChanges
        muted = true
        c.microphoneMuteChanged()
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, muted = true), c.microphoneStatus())
        assertEquals("muting is not an error", VoiceState.IDLE, state.current())
        assertTrue("Home Assistant is told", statusChanges > before)
        muted = false
        c.microphoneMuteChanged()
        assertEquals(2, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
        mic.speakForCheck(live = true)
        settleUntil { engines.isNotEmpty() }
        assertEquals(MicrophoneCheck.PASSED, c.microphoneStatus().check)
    }

    @Test
    fun `a mute pressed while the check listens discards what it heard`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        muted = true
        mic.speakForCheck(live = false)
        settleUntil { mic.activeLeases.isEmpty() }
        assertTrue(mic.activeLeases.isEmpty())
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, muted = true), c.microphoneStatus())
        assertEquals(VoiceState.IDLE, state.current())
        muted = false
        c.microphoneMuteChanged()
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.RUNNING), c.microphoneStatus())
    }

    @Test
    fun `a muted proven microphone stays armed and says it is muted`() {
        val c = coordinator()
        c.start()
        muted = true
        c.microphoneMuteChanged()
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN, muted = true), c.microphoneStatus())
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.activeLeases.map { it.purpose })
        assertEquals(VoiceState.IDLE, state.current())
        muted = false
        c.microphoneMuteChanged()
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN), c.microphoneStatus())
        assertEquals(1, engines.size)
    }

    @Test
    fun `absent, failed capture, muted and unmuted are four different answers`() {
        val c = coordinator()
        presence = MicrophonePresence.ABSENT
        muted = true
        val absent = c.microphoneStatus()
        presence = MicrophonePresence.UNPROVEN
        muted = false
        c.start()
        mic.speakForCheck(live = false)
        settleUntil { c.microphoneStatus().check == MicrophoneCheck.SILENT }
        val failed = c.microphoneStatus()
        muted = true
        c.microphoneMuteChanged()
        val mutedStatus = c.microphoneStatus()
        muted = false
        c.microphoneMuteChanged()
        mic.speakForCheck(live = true)
        settleUntil { c.microphoneStatus().check == MicrophoneCheck.PASSED }
        val unmuted = c.microphoneStatus()
        assertEquals(MicrophoneStatus(MicrophonePresence.ABSENT), absent)
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.SILENT), failed)
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, muted = true), mutedStatus)
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.PASSED), unmuted)
        assertEquals(4, setOf(absent, failed, mutedStatus, unmuted).size)
        // Only the failed capture is a failed check, so only it raises Home Assistant's Repair.
        assertEquals(listOf(failed), listOf(absent, failed, mutedStatus, unmuted).filter { it.check.failed })
    }

    @Test
    fun `a restarted reader corrects a mute left on the panel by the one before it, without announcing it`() {
        // Muted, the service stops (its reader closes), the switch is unmuted meanwhile, and a new service in
        // the same process starts a new reader: the panel must not keep showing the old reader's mute.
        val c = coordinator()
        c.start()
        val shown = java.util.Collections.synchronizedList(mutableListOf<Pair<Boolean, Boolean>>())
        VoiceAttention.muteShown = { m, announce -> shown += m to announce }
        try {
            var hardware = true
            val first = io.panelassistant.android.audio.MicrophoneMute(read = { hardware }, publish = publishMicrophoneMute { c })
            muteReader = first
            first.refresh()
            assertEquals(true, VoiceAttention.muted)
            assertEquals(true, c.microphoneStatus().muted)
            first.close()
            hardware = false

            val second = io.panelassistant.android.audio.MicrophoneMute(read = { hardware }, publish = publishMicrophoneMute { c })
            muteReader = second
            second.refresh()
            assertEquals("the panel's mute follows the new reading", false, VoiceAttention.muted)
            assertEquals(false to false, shown.last())
            assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN), c.microphoneStatus())

            hardware = true
            second.refresh()
            second.refresh()
            assertEquals("a press during one reader's life is announced once", true to true, shown.last())
            assertEquals(listOf(true to false, false to false, true to true), shown.toList())
        } finally {
            VoiceAttention.muteShown = null
            VoiceAttention.microphoneMuted(false, announce = false)
        }
    }

    // ---- the owner's microphone mute: the panel's own capture closes and stays closed -----------------
    // Invariant: while the owner's mute is on, the coordinator holds no microphone lease and no turn listens;
    // a reply already being spoken finishes; muting is never a verdict on the microphone. Android's mute alone
    // keeps the wake word armed.

    @Test
    fun `nothing opens the microphone while the owner has muted it`() {
        ownerMute = true
        val c = coordinator(on = parkedScope())
        c.start()
        drainParked()
        assertTrue("starting muted opens nothing", mic.leases.isEmpty())
        assertTrue("and claims nothing", foregroundCalls.isEmpty())
        assertEquals(VoiceState.IDLE, state.current())
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN, muted = true), c.microphoneStatus())
        val triggers = mapOf<String, () -> Unit>(
            "a settings change" to { c.start() },
            "a foreground retry" to { c.retryStart() },
            "a page coming and going" to { assertTrue(c.yieldToPage()); c.resumeAfterPage() },
            "Android's mute coming and going" to { muted = true; c.microphoneMuteChanged(); muted = false; c.microphoneMuteChanged() },
            "the owner's mute reported again" to { c.microphoneMuteChanged() },
        )
        for ((name, trigger) in triggers) {
            trigger()
            drainParked()
            assertTrue("$name must not open the microphone", mic.leases.isEmpty())
        }
        assertEquals(VoiceTestTrigger.Result.Unavailable(VoiceAssistantCoordinator.MUTED_REASON), c.trigger())
        assertEquals(VoiceAssistantCoordinator.MUTED_REASON, c.diagnosticsAction("level", "tab-1"))

        // A settings change while an announcement plays is applied as it ends, and arms nothing either.
        sounding = CompletableDeferred()
        val done = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { done.complete(it) })
        drainParked()
        assertTrue(c.running)
        c.start()
        sounding?.complete(Unit)
        drainParked()
        assertTrue(done.isCompleted)
        assertFalse(c.running)
        assertEquals(listOf("question.mp3"), played)
        assertTrue("no turn listens after it", runners.isEmpty())
        assertTrue(mic.leases.isEmpty())
        assertTrue(foregroundCalls.isEmpty())
    }

    @Test
    fun `the owner's mute disarms the wake word and lets the microphone go, and unmuting arms it again`() {
        val c = coordinator()
        c.start()
        assertEquals(listOf(MicPurpose.WAKE_WORD), heldLeases())
        ownerMute = true
        c.microphoneMuteChanged()
        // The service reports a change of the setting and of the combined reading; both may arrive.
        c.microphoneMuteChanged()
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        assertTrue(engines.single().closed)
        assertFalse(c.listening)
        assertEquals(listOf(true, false), foregroundCalls)
        assertEquals(VoiceState.IDLE, state.current())
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN, muted = true), c.microphoneStatus())
        assertEquals(VoiceTestTrigger.Result.Unavailable(VoiceAssistantCoordinator.MUTED_REASON), c.trigger())

        ownerMute = false
        c.microphoneMuteChanged()
        c.microphoneMuteChanged()
        settleUntil { c.listening }
        assertEquals(listOf(MicPurpose.WAKE_WORD), heldLeases())
        assertEquals("a proven microphone is never checked", 0, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
        assertEquals(2, engines.size)
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN), c.microphoneStatus())
    }

    @Test
    fun `the owner's mute disarms a wake word Android's mute had left armed, and unmuting leaves it Android's`() {
        muted = true
        val c = coordinator()
        c.start()
        assertEquals("Android's mute keeps the wake word armed", listOf(MicPurpose.WAKE_WORD), heldLeases())
        ownerMute = true
        c.microphoneMuteChanged()
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        ownerMute = false
        c.microphoneMuteChanged()
        settleUntil { c.listening }
        assertEquals("Android's mute alone, as before", listOf(MicPurpose.WAKE_WORD), heldLeases())
        assertEquals(MicrophoneStatus(MicrophonePresence.PROVEN, muted = true), c.microphoneStatus())
    }

    @Test
    fun `the owner's mute abandons a check in progress, which is no verdict on the microphone`() {
        presence = MicrophonePresence.UNPROVEN
        // Long enough that only abandoning the check, not its own timeout, can close its lease in time.
        checkTimeoutMs = 10_000
        val seen = CopyOnWriteArrayList<VoiceState>()
        state.setChangeListener { seen += state.current() }
        val c = coordinator()
        c.start()
        assertEquals(listOf(MicPurpose.CALIBRATION), heldLeases())
        assertEquals(MicrophoneCheck.RUNNING, c.microphoneStatus().check)
        ownerMute = true
        c.microphoneMuteChanged()
        settleUntil { heldLeases().isEmpty() && foregroundCalls.lastOrNull() == false }
        assertEquals("the check lets the microphone go", emptyList<MicPurpose>(), heldLeases())
        assertEquals(listOf(true, false), foregroundCalls)
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, muted = true), c.microphoneStatus())
        assertEquals(VoiceState.IDLE, state.current())
        assertFalse("muting is not an error", VoiceState.ERROR in seen)

        ownerMute = false
        c.microphoneMuteChanged()
        settleUntil { heldLeases().isNotEmpty() }
        assertEquals(
            "the microphone is checked afresh, not judged by the mute",
            MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.RUNNING),
            c.microphoneStatus(),
        )
        assertEquals(2, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
        mic.speakForCheck(live = true)
        settleUntil { c.listening }
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.PASSED), c.microphoneStatus())
        assertFalse(VoiceState.ERROR in seen)
    }

    @Test
    fun `unmuting after a passed check arms again without checking the microphone again`() {
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        mic.speakForCheck(live = true)
        settleUntil { c.listening }
        assertEquals(MicrophoneCheck.PASSED, c.microphoneStatus().check)
        ownerMute = true
        c.microphoneMuteChanged()
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        ownerMute = false
        c.microphoneMuteChanged()
        settleUntil { c.listening }
        assertEquals(listOf(MicPurpose.WAKE_WORD), heldLeases())
        assertEquals("the passed check stands", 1, mic.leases.count { it.purpose == MicPurpose.CALIBRATION })
        assertEquals(MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.PASSED), c.microphoneStatus())
    }

    @Test
    fun `the owner's mute ends the level meter`() {
        val c = coordinator()
        c.start()
        assertNull(c.diagnosticsAction("level", "tab-1"))
        val meter = mic.leases.last()
        assertEquals(MicPurpose.CALIBRATION, meter.purpose)
        ownerMute = true
        c.microphoneMuteChanged()
        assertTrue(meter.closed)
        assertNull(c.diagnostics().level)
        assertNull(c.diagnostics().session)
        assertEquals("this tuning session has ended", c.diagnosticsAction("heartbeat", "tab-1"))
        assertEquals(VoiceAssistantCoordinator.MUTED_REASON, c.diagnosticsAction("level", "tab-1"))
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        assertEquals(listOf(true, false), foregroundCalls)
    }

    @Test
    fun `a turn still listening is cancelled by the owner's mute`() {
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val runner = awaitRunner(0)
        assertEquals(VoiceState.LISTENING, state.current())
        assertEquals(listOf(MicPurpose.WAKE_WORD, MicPurpose.ASSIST), heldLeases())
        ownerMute = true
        c.microphoneMuteChanged()
        awaitRunFinished(c)
        assertTrue(runner.finished.isCompleted)
        assertFalse("the turn never got an answer", runner.release.isCompleted)
        assertEquals(VoiceState.IDLE, state.current())
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        assertEquals(listOf(true, false), foregroundCalls)
        assertEquals(1, runners.size)
    }

    @Test
    fun `a reply being spoken when the owner mutes finishes, and no turn follows it`() {
        val requests = CopyOnWriteArrayList<VoiceTurnRequest>()
        val replied = CompletableDeferred<Boolean>()
        val runner = object : AssistRunner {
            override suspend fun run(
                request: VoiceTurnRequest,
                attachAudio: (PcmConsumer) -> AutoCloseable,
                playback: AssistPlayback,
                onReply: (String) -> Unit,
            ): AssistOutcome {
                requests += request
                attachAudio(object : PcmConsumer {
                    override fun onFrame(frame: PcmFrame) {}
                }).close()
                try {
                    playback.play("reply.mp3")
                    replied.complete(true)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    replied.complete(false)
                    throw cancelled
                }
                return AssistOutcome(continueConversation = true)
            }
        }
        sounding = CompletableDeferred()
        val c = coordinator(runner = { runner })
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        settleUntil { "reply.mp3" in played }
        assertEquals(VoiceState.RESPONDING, state.current())
        ownerMute = true
        c.microphoneMuteChanged()
        assertNull("the reply is not cut off", runBlocking { withTimeoutOrNull(300) { replied.await() } })
        sounding?.complete(Unit)
        assertTrue("the reply plays to its end", runBlocking { withTimeout(2_000) { replied.await() } })
        awaitRunFinished(c)
        assertEquals("no turn follows the reply", 1, requests.size)
        assertEquals("nothing cues a listen that does not come", 1, cues.size)
        assertEquals(VoiceState.IDLE, state.current())
        assertEquals(emptyList<MicPurpose>(), heldLeases())
        assertEquals(false, foregroundCalls.last())
    }

    @Test
    fun `an announcement asking to listen plays but does not listen while the owner has muted`() {
        ownerMute = true
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { done.complete(it) })
        assertFalse(runBlocking { withTimeout(2_000) { done.await() } })
        awaitRunFinished(c)
        assertEquals(listOf("question.mp3"), played)
        assertTrue("no turn opens the microphone", runners.isEmpty())
        assertTrue(mic.leases.isEmpty())
        assertTrue(foregroundCalls.isEmpty())
        assertEquals(VoiceState.IDLE, state.current())
    }

    @Test
    fun `a wake word heard as the owner mutes starts no turn`() {
        val c = coordinator()
        c.start()
        val engine = engines.single()
        // Muted, and the hit lands before the mute is reported.
        ownerMute = true
        engine.onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        assertFalse(c.running)
        assertTrue(runners.isEmpty())
        assertTrue(mic.leases.none { it.purpose == MicPurpose.ASSIST })
    }

    @Test
    fun `Android's mute alone keeps the wake word armed and a listening turn running, as before`() {
        val c = coordinator()
        c.start()
        muted = true
        c.microphoneMuteChanged()
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.activeLeases.map { it.purpose })
        assertFalse(engines.single().closed)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val runner = awaitRunner(0)
        c.microphoneMuteChanged()
        assertNull("Android's mute does not cancel the turn", runBlocking { withTimeoutOrNull(300) { runner.finished.await() } })
        assertEquals(listOf(MicPurpose.WAKE_WORD, MicPurpose.ASSIST), heldLeases())
        runner.release.complete(AssistOutcome())
        awaitRunFinished(c)
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) {})
        awaitRunner(1).release.complete(AssistOutcome())
        awaitRunFinished(c)
        muted = false
        c.microphoneMuteChanged()
        assertEquals("the same listener hears again", 1, engines.size)
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.activeLeases.map { it.purpose })
    }

    @Test
    fun `the owner's mute reaches the shared microphone built now, and nothing before one is built`() {
        var holds = 0
        val shared = ConfiguredMicrophoneSource(
            audioSource = { "mic" },
            build = { _ ->
                object : MicrophoneSource by FakeMicrophoneSource() {
                    override fun holdChanged() { holds += 1 }
                }
            },
            scope = scope,
            onFree = {},
        )
        shared.holdChanged()
        assertEquals(0, holds)
        shared.get()
        shared.holdChanged()
        assertEquals(1, holds)
    }

    @Test
    fun `disabled settings stand the coordinator down and release the microphone`() {
        val c = coordinator()
        c.start()
        settings = settings.copy(enabled = false)
        c.start()
        assertTrue(mic.activeLeases.isEmpty())
        assertTrue(engines.single().closed)
        assertEquals(VoiceState.OFF, state.current())
        assertEquals(listOf(true, false), foregroundCalls)
    }

    @Test
    fun `no microphone capability means nothing is armed`() {
        presence = MicrophonePresence.ABSENT
        val c = coordinator()
        c.start()
        assertTrue(engines.isEmpty())
        assertTrue(mic.leases.isEmpty())
        assertEquals(VoiceState.OFF, state.current())
    }

    @Test
    fun `an activation pauses the wake lease, runs a turn for its wake word, then resumes`() {
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("hey_jarvis", "hey jarvis", heardAtNs = 42L))
        val runner = awaitRunner(0)
        assertEquals(VoiceTurnRequest("hey_jarvis", continued = false, heardAtNs = 42L), runner.requests.single())
        assertTrue(mic.leases[0].paused)
        assertEquals(MicPurpose.ASSIST, mic.leases[1].purpose)
        assertEquals(VoiceState.LISTENING, state.current())
        runner.release.complete(AssistOutcome())
        awaitState(VoiceState.IDLE)
        assertFalse(mic.leases[0].paused)
        assertTrue(mic.leases[1].closed)
    }

    @Test
    fun `the same phrase starts another turn as soon as a long reply ends`() {
        val model = MicroWakeWordModelConfig(
            id = "okay_nabu",
            wakeWord = "Okay Nabu",
            author = "test",
            website = null,
            modelFile = "okay_nabu.tflite",
            trainedLanguages = listOf("en"),
            version = 2,
            probabilityCutoff = 0.75f,
            featureStepSizeMs = 10,
            slidingWindowSize = 2,
            tensorArenaSize = 0,
        )
        val phrase = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 1000 }
        val scorer = object : WakeWordScorer {
            override fun score(samples: ShortArray, count: Int): Int =
                if (samples.contentEquals(phrase)) WakeWordScorer.MAX_PROBABILITY else 0
            override fun reset() = Unit
            override fun close() = Unit
        }
        val c = coordinator(wakeEngineFactory = MicroWakeWordEngineFactory(load = { id ->
            if (id == model.id) LoadedWakeWordModel(model, scorer) else null
        }, speechHolds = { emptySet() }))
        val frameNs = 10_000_000L
        fun sayPhrase(atNs: Long) {
            mic.pushFrame(phrase, timestampNs = atNs)
            mic.pushFrame(phrase, timestampNs = atNs + frameNs)
        }

        c.start()
        repeat(150) { mic.pushFrame(timestampNs = it * frameNs) }
        val firstPhraseNs = 150 * frameNs
        sayPhrase(firstPhraseNs)
        val first = awaitRunner(0)
        assertEquals(VoiceTurnRequest(model.id, heardAtNs = firstPhraseNs + frameNs), first.requests.single())
        assertEquals(listOf(MicPurpose.ASSIST), mic.activeLeases.map { it.purpose })
        first.finishCapture()
        first.speak()
        assertEquals(listOf(true), pausedWhilePlaying)
        assertEquals(VoiceState.RESPONDING, state.current())

        // Five seconds pass while the wake lease is paused. The scorer receives no frames.
        val secondPhraseNs = firstPhraseNs + 5_000_000_000L
        assertTrue(mic.activeLeases.isEmpty())
        first.release.complete(AssistOutcome())
        awaitRunFinished(c)
        assertEquals(listOf(MicPurpose.WAKE_WORD), mic.activeLeases.map { it.purpose })

        sayPhrase(secondPhraseNs)
        assertTrue("the first phrase after the reply starts a turn immediately", c.running)
        val second = awaitRunner(1)
        assertEquals(VoiceTurnRequest(model.id, heardAtNs = secondPhraseNs + frameNs), second.requests.single())
        second.release.complete(AssistOutcome())
        awaitRunFinished(c)
    }

    @Test
    fun `a wake word set to require speech starts no turn on noise, starts one when spoken, and follows the setting`() {
        class Scripted(var next: Int = 0) : WakeWordScorer {
            override fun score(samples: ShortArray, count: Int) = next
            override fun reset() = Unit
            override fun close() = Unit
        }
        val wake = Scripted()
        val speech = Scripted()
        var requireSpeech = setOf("hey_jarvis")
        val c = coordinator(wakeEngineFactory = MicroWakeWordEngineFactory(
            load = { id -> LoadedWakeWordModel(model(id, id, window = 2), wake) },
            speechModel = { LoadedWakeWordModel(model("vad", "vad", window = 2).copy(probabilityCutoff = 0.5f), speech) },
            speechHolds = { requireSpeech },
        ))
        settings = settings.copy(wakeWords = listOf("hey_jarvis"))
        var frame = 0L
        fun hear(frames: Int, wakeScore: Int, speechScore: Int) {
            wake.next = wakeScore
            speech.next = speechScore
            repeat(frames) { mic.pushFrame(timestampNs = frame++ * 10_000_000L) }
        }

        c.start()
        hear(frames = 150, wakeScore = 0, speechScore = 0)
        hear(frames = 20, wakeScore = 255, speechScore = 0)
        assertFalse("noise nobody speaks starts no turn", c.running)
        hear(frames = 20, wakeScore = 0, speechScore = 0)

        hear(frames = 5, wakeScore = 0, speechScore = 255)
        hear(frames = 2, wakeScore = 255, speechScore = 255)
        assertEquals("hey_jarvis", awaitRunner(0).requests.single().wakeWordId)
        runners[0].release.complete(AssistOutcome())
        awaitRunFinished(c)

        // The owner clears the setting: the service starts the listener afresh, and noise wakes it again.
        requireSpeech = emptySet()
        c.start()
        hear(frames = 150, wakeScore = 0, speechScore = 0)
        hear(frames = 2, wakeScore = 255, speechScore = 0)
        assertEquals("hey_jarvis", awaitRunner(1).requests.single().wakeWordId)
        runners[1].release.complete(AssistOutcome())
        awaitRunFinished(c)
    }

    /**
     * The gain setting exists because these panels expose no platform noise suppression or automatic
     * gain control, so a far-field panel transcribes badly even when it wakes reliably. It must reach
     * the pipeline audio and nothing else: microWakeWord's frontend already applies PCAN adaptive gain
     * in its own feature domain, and amplifying its input would move it off the levels the models were
     * trained on and cost detections to clipping. So the two leases must see different signals for the
     * same utterance, and this is the test that fails if a future change collapses them.
     */
    @Test
    fun `configured gain amplifies the pipeline audio and never the wake-word listener`() {
        settings = settings.copy(micGainDb = 12)
        val c = coordinator()
        c.start()

        val engine = engines.single()
        mic.pushFrame(shortArrayOf(1000), timestampNs = 1L)
        assertEquals("the wake-word listener hears the captured signal", listOf(listOf<Short>(1000)), engine.heard)

        engine.onActivation(WakeWordActivation("hey_jarvis", "hey jarvis"))
        val runner = awaitRunner(0)
        mic.pushFrame(shortArrayOf(1000), timestampNs = 2L)

        assertEquals("the pipeline receives one amplified frame", listOf(listOf<Short>(3981)), runner.heard)
        assertEquals("the wake-word listener is paused during the command", listOf(listOf<Short>(1000)), engine.heard)
        runner.release.complete(AssistOutcome())
        awaitRunFinished(c)
        mic.pushFrame(shortArrayOf(1000), timestampNs = 3L)
        assertEquals("the resumed wake-word listener still hears unamplified audio", listOf(listOf<Short>(1000), listOf<Short>(1000)), engine.heard)
    }

    @Test
    fun `zero gain leaves the pipeline audio exactly as captured`() {
        settings = settings.copy(micGainDb = 0)
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("hey_jarvis", "hey jarvis"))
        val runner = awaitRunner(0)
        mic.pushFrame(shortArrayOf(1000, -1000, 0), timestampNs = 2L)
        assertEquals(listOf(listOf<Short>(1000, -1000, 0)), runner.heard)
    }

    @Test
    fun `a second activation during a run is ignored`() {
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val runner = awaitRunner(0)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        assertEquals(VoiceTestTrigger.Result.Refused("a voice run is already in progress"), c.trigger())
        assertEquals(1, runners.size)
        runner.release.complete(AssistOutcome())
        awaitState(VoiceState.IDLE)
    }

    @Test
    fun `a continued conversation keeps its wake word, is not woken again, and stops at the turn bound`() {
        val c = coordinator(maxTurns = 2)
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val first = awaitRunner(0)
        first.release.complete(AssistOutcome(continueConversation = true))
        val second = awaitRunner(1)
        assertEquals(VoiceTurnRequest("okay_nabu", continued = true), second.requests.single())
        second.release.complete(AssistOutcome(continueConversation = true))
        awaitState(VoiceState.IDLE)
        assertEquals(2, runners.size)
    }

    @Test
    fun `a failed run reports error, a silent duplicate does not`() {
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0).release.complete(AssistOutcome(error = AssistError("timeout", "no reply")))
        // Wait for the run to finish, then assert the phase. Waiting for the phase itself would let a
        // coordinator that never reports the failure fail by timing out rather than by being wrong.
        awaitRunFinished(c)
        assertEquals("a failed run must stay visibly failed", VoiceState.ERROR, state.current())
        assertFalse(mic.leases[0].paused)
        engines.single().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
        val second = awaitRunner(1)
        assertEquals(VoiceState.LISTENING, state.current())
        second.release.complete(AssistOutcome(error = AssistError(AssistError.DUPLICATE_WAKE_UP, "dup")))
        awaitRunFinished(c)
        assertEquals("a duplicate wake-up is not a failure the panel reports", VoiceState.IDLE, state.current())
    }

    @Test
    fun `the card says a reported failure went unheard, and leaves at once for a silent duplicate`() {
        // As the service wires it: every phase change reaches the card.
        state.setChangeListener { conversation.state(state.current()) }
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
        assertEquals(VoiceConversation.Phase.LISTENING, conversation.card?.phase)
        runners[0].release.complete(AssistOutcome(error = AssistError(AssistError.DUPLICATE_WAKE_UP, "dup")))
        awaitRunFinished(c)
        assertNull("a duplicate wake word shows nothing", conversation.card)

        engines.single().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(1).release.complete(AssistOutcome(error = AssistError("stt-no-text-recognized", "no text")))
        awaitRunFinished(c)
        val card = conversation.card
        assertEquals(VoiceConversation.Phase.MISSED, card?.phase)
        assertEquals("a failed exchange has no step under way", null, card?.current)
        assertEquals(VoiceConversation.LEAVE_MIN_MS, card?.leaveAtMs)

        conversation.begin()
        conversation.event(VoiceTurnEvent.Transcript("open the door"))
        conversation.state(VoiceState.ERROR)
        assertEquals(VoiceConversation.Phase.FAILED, conversation.card?.phase)
        assertEquals("a hint stands in for the missing answer, with time to read it",
            VoiceConversation.FAILED_HINT_MS, conversation.card?.leaveAtMs)

        conversation.begin()
        conversation.event(VoiceTurnEvent.Transcript("open the door"))
        conversation.event(VoiceTurnEvent.Play("http://ha.invalid/reply.mp3", continueConversation = false))
        conversation.state(VoiceState.ERROR)
        assertEquals(VoiceConversation.Phase.FAILED, conversation.card?.phase)
        assertEquals("an answer came back, so the card must not say none did", false, conversation.card?.unanswered)
        assertEquals(VoiceConversation.LEAVE_MIN_MS, conversation.card?.leaveAtMs)
    }

    /** Panel Assistant's end of the voice link, played from the test thread as the session loop plays it. */
    private inner class PanelAssistantSide {
        val voice = PanelAssistantVoice(scope, { null }, {})
        private val helloId = 1L
        private var nextId = 2L
        private val connection = object : PanelAssistantTransportConnection {
            override suspend fun send(text: String) = Unit
            override suspend fun receive(timeoutMs: Long): String? = null
            override suspend fun close() = Unit
            override suspend fun sendBinary(bytes: ByteArray) {
                heard += bytes
            }
        }
        /** Every audio frame Home Assistant received, each behind its one-byte handler. */
        val heard = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()

        init {
            voice.open(connection, "session", "https://ha.example")
        }

        private fun drain(): List<JSONObject> = buildList {
            while (true) add(JSONObject(voice.next(nextId++) ?: return@buildList))
        }

        /** Wait for the panel to ask for a turn. */
        fun asked(): JSONObject = runBlocking {
            withTimeout(2_000) {
                var run: JSONObject? = null
                while (run == null) {
                    run = drain().lastOrNull { it.optString("type") == PanelAssistantVoice.COMMAND_VOICE_RUN }
                    if (run == null) kotlinx.coroutines.delay(5)
                }
                run
            }
        }

        /** Let the panel take the turn, or say that another panel answers it. */
        fun answer(id: Long, elsewhere: Boolean = false) {
            val result = JSONObject().put("id", id).put("type", "result").put("success", !elsewhere)
            if (elsewhere) {
                result.put("error", JSONObject().put("code", "duplicate_wake_up_detected").put("message", "Another panel answers."))
            } else {
                result.put("result", JSONObject().put("handler_id", 5))
            }
            voice.onFrame(result, helloId)
        }

        /** Wait for the panel to ask for a turn, give it a handler, and return the turn's id. */
        fun turn(): Long = asked().getLong("id").also { answer(it) }

        /** Panel Assistant names the wake words another panel in the room listens for. */
        fun share(vararg words: String) {
            val event = JSONObject().put("kind", "voice_shared_wake_words").put("wake_words", org.json.JSONArray(words.toList()))
            voice.onFrame(JSONObject().put("id", helloId).put("type", "event").put("event", event), helloId)
        }

        fun event(id: Long, kind: String, vararg fields: Pair<String, Any>) {
            val event = JSONObject().put("kind", kind)
            fields.forEach { (key, value) -> event.put(key, value) }
            voice.onFrame(JSONObject().put("id", id).put("type", "event").put("event", event), helloId)
        }
    }

    /** A coordinator running the service's own turn runner against [side], with the card following it. */
    private fun shownCoordinator(side: PanelAssistantSide): VoiceAssistantCoordinator {
        state.setChangeListener { conversation.state(state.current()) }
        return coordinator(runner = { satelliteTurnRunner(side.voice, {}, conversation) }, voice = side.voice).also { it.start() }
    }

    private val sharedWake = WakeWordActivation("okay_nabu", "okay nabu", probability = 0.98f, aboveFloorDb = 24.53f)

    @Test
    fun `a wake word another panel in the room listens for is answered only once this panel is picked`() {
        val side = PanelAssistantSide()
        val phases = CopyOnWriteArrayList<VoiceState>()
        val c = shownCoordinator(side)
        state.setChangeListener { phases += state.current() }
        side.share("okay_nabu")
        engines.single().onActivation(sharedWake)

        val run = side.asked()
        assertEquals(24.5, run.getJSONObject("wake_claim").getDouble("level"), 0.0)
        assertEquals(0.98, run.getJSONObject("wake_claim").getDouble("score"), 0.0)
        assertTrue("the panel sounds nothing while it waits: $cues", cues.isEmpty())
        assertTrue("and shows nothing: $phases", phases.isEmpty())

        side.answer(run.getLong("id"))
        awaitState(VoiceState.LISTENING)
        assertEquals(listOf("okay_nabu"), cues.map { it.first })
        side.event(run.getLong("id"), "end")
        awaitRunFinished(c)
    }

    @Test
    fun `a panel that is not picked goes back to listening without a sign of it`() {
        val side = PanelAssistantSide()
        val phases = CopyOnWriteArrayList<VoiceState>()
        val c = shownCoordinator(side)
        state.setChangeListener { phases += state.current() }
        side.share("okay_nabu")
        engines.single().onActivation(sharedWake)
        side.answer(side.asked().getLong("id"), elsewhere = true)
        awaitRunFinished(c)

        assertTrue("it sounded: $cues", cues.isEmpty())
        assertTrue("it showed: $phases", phases.isEmpty())
        assertNull("another panel's command is not this panel's last", c.diagnostics().lastCommand)
        assertTrue("none of the room's sound left the panel", side.heard.isEmpty())

        // The next one is this panel's: it is listening again.
        engines.single().fireAfterTurn(sharedWake)
        side.answer(side.asked().getLong("id"))
        awaitState(VoiceState.LISTENING)
    }

    @Test
    fun `a wake word no other panel shares is answered at once`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        side.share("hey_jarvis")
        engines.single().onActivation(sharedWake)
        awaitState(VoiceState.LISTENING)
        assertEquals(1, cues.size)
        val run = side.asked()
        assertFalse(run.has("wake_claim"))
        side.answer(run.getLong("id"))
        side.event(run.getLong("id"), "end")
        awaitRunFinished(c)
    }

    @Test
    fun `a panel muted while it waits leaves the wake word to the others`() {
        val side = PanelAssistantSide()
        val c = coordinator(voice = side.voice)
        c.start()
        side.share("okay_nabu")
        engines.single().onActivation(sharedWake)
        val waiting = awaitRunner(0)
        ownerMute = true
        c.microphoneMuteChanged()
        assertNotNull("its turn ends at once", runBlocking { withTimeoutOrNull(2_000) { waiting.finished.await() } })
    }

    @Test
    fun `a panel picked just as it is muted does not start listening`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        side.share("okay_nabu")
        engines.single().onActivation(sharedWake)
        val run = side.asked()
        // The pick arrives before the coordinator has been told of the mute.
        ownerMute = true
        side.answer(run.getLong("id"))
        awaitRunFinished(c)
        assertTrue("it cued a listen that does not come", cues.isEmpty())
        assertEquals(VoiceState.IDLE, state.current())
    }

    /**
     * The owner asks "did it hear me, and what did Assist make of it?": the last command keeps the score the
     * wake word fired at, what speech-to-text heard, the reply and how Home Assistant ended the turn, in memory
     * only, and turning voice off forgets it.
     */
    @Test
    fun `a fired wake word carries its score into the last command, which turning voice off forgets`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu", probability = 0.93f, cutoff = 0.97f))
        val id = side.turn()
        side.event(id, "listen_end")
        side.event(id, "transcript", "text" to "turn on the kitchen light")
        side.event(id, "reply", "text" to "Turned on", "final" to false)
        side.event(id, "reply", "text" to "Turned on the kitchen light", "final" to true)
        side.event(id, "end", "outcome" to "action_done")
        settleUntil { c.diagnostics().lastCommand != null }

        val last = c.diagnostics().lastCommand
        assertEquals("okay_nabu", last?.wakeWord)
        assertEquals(0.93f, last?.wakeScore ?: -1f, 0.0001f)
        assertEquals("turn on the kitchen light", last?.heard)
        assertEquals("Turned on the kitchen light", last?.reply)
        assertEquals("action_done", last?.outcome)
        assertNull(last?.code)
        assertEquals(1_700_000_000_000L, last?.at)
        assertTrue("the panel streamed the command for a measured time", (last?.listenMs ?: -1L) >= 0L)

        settings = settings.copy(enabled = false)
        c.start()
        assertNull("voice off forgets what was heard", c.diagnostics().lastCommand)
    }

    @Test
    fun `the last command plays back exactly as Home Assistant got it, until the next command starts or voice goes off`() {
        val side = PanelAssistantSide()
        settings = settings.copy(micGainDb = 6)
        val c = shownCoordinator(side)
        fun command(level: Short): ByteArray {
            engines.last().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu", probability = 0.99f))
            val id = side.turn()
            settleUntil { state.current() == VoiceState.LISTENING }
            assertNull("the command before it is gone as this one starts", c.commandAudio())
            assertEquals(false, c.diagnostics().lastCommandAudio)
            side.heard.clear()
            repeat(3) { mic.pushFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { level }) }
            settleUntil { side.heard.size == 3 }
            side.event(id, "listen_end")
            // An empty payload ends the audio; nothing said after it is part of the command.
            settleUntil { side.heard.any { it.size == 1 } }
            mic.pushFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 77 })
            side.event(id, "end", "outcome" to "action_done")
            awaitRunFinished(c)
            return requireNotNull(c.commandAudio()).pcm
        }

        val first = command(100)
        val sent = side.heard.filter { it.size > 1 }.map { it.drop(1) }.flatten().toByteArray()
        assertEquals(3 * MicrophoneSource.SAMPLES_PER_FRAME * 2, first.size)
        assertArrayEquals("what is kept is what was sent, the gain included", sent, first)
        assertTrue(first[0].toInt() and 0xff > 100)
        assertEquals(c.diagnostics().lastCommand?.at, c.commandAudio()?.at)
        assertEquals(true, c.diagnostics().lastCommandAudio)

        side.share("okay_nabu")
        engines.last().fireAfterTurn(sharedWake)
        side.answer(side.asked().getLong("id"), elsewhere = true)
        awaitRunFinished(c)
        assertArrayEquals("a command another panel answered replaces nothing", first, c.commandAudio()?.pcm)
        side.share()

        assertFalse("the next command replaces it", command(50).contentEquals(first))
        settings = settings.copy(enabled = false)
        c.start()
        assertNull("voice off forgets it", c.commandAudio())
    }

    @Test
    fun `an older Panel Assistant's end leaves the result to what the panel heard`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu", probability = 0.99f))
        val id = side.turn()
        side.event(id, "listen_end")
        side.event(id, "error", "code" to "stt-no-text-recognized")
        side.event(id, "end")
        settleUntil { c.diagnostics().lastCommand != null }

        val last = c.diagnostics().lastCommand
        assertEquals("error", last?.outcome)
        assertEquals("stt-no-text-recognized", last?.code)
        assertNull(last?.heard)
    }

    /**
     * The wake-word test reads the armed listener's own scores, because a PX30 cannot run a second scorer,
     * and a wake word said during it is counted, not answered.
     */
    @Test
    fun `a wake-word test reads the live listener's scores and swallows what it hears`() {
        val c = coordinator()
        c.start()
        val engine = engines.single()
        assertNull(c.diagnosticsAction("wake_test", "tab-1"))
        val scores = requireNotNull(engine.scores) { "the test listens to the live listener" }
        scores.onScore("okay_nabu", 0.62f, 0.97f)
        scores.onScore("okay_nabu", 0.41f, 0.97f)
        engine.onActivation(WakeWordActivation("okay_nabu", "okay nabu", probability = 0.98f))

        val running = c.diagnostics().wakeTest
        assertEquals("running", running.state)
        assertEquals("okay_nabu", running.model)
        assertEquals(0.62f, running.peak ?: -1f, 0.0001f)
        assertEquals(0.97f, running.cutoff ?: -1f, 0.0001f)
        assertEquals(1, running.fired)
        assertTrue(running.remainingMs in 1..VoiceAssistantCoordinator.DEFAULT_WAKE_TEST_MS)
        assertFalse("the wake word said during the test starts no run", c.running)
        assertTrue(runners.isEmpty())
        assertEquals("another browser is tuning this panel's microphone", c.diagnosticsAction("wake_test", "tab-2"))

        assertNull(c.diagnosticsAction("stop", "tab-1"))
        assertNull("the listener's scores are let go", engine.scores)
        val done = c.diagnostics().wakeTest
        assertEquals("done", done.state)
        assertEquals(1, done.fired)
        engine.onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
    }

    @Test
    fun `a wake-word test ends by itself`() {
        val c = coordinator(wakeTestMs = 100L)
        c.start()
        assertNull(c.diagnosticsAction("wake_test", "tab-1"))
        settleUntil { c.diagnostics().wakeTest.state == "done" }
        assertEquals("done", c.diagnostics().wakeTest.state)
        assertNull(engines.single().scores)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
    }

    @Test
    fun `a voice setting changed while the owner tunes moves the wake-word test to the new listener and keeps the meter's claim`() {
        val c = coordinator()
        c.start()
        assertNull(c.diagnosticsAction("level", "tab-1"))
        assertNull(c.diagnosticsAction("wake_test", "tab-1"))
        // The owner changes a voice setting on the same card; the voice_* listener re-arms the assistant.
        c.start()
        assertEquals("the listener was replaced", 2, engines.size)
        val scores = requireNotNull(engines[1].scores) { "the test follows the listener that replaced it" }
        scores.onScore("okay_nabu", 0.7f, 0.97f)
        assertEquals("running", c.diagnostics().wakeTest.state)
        assertEquals(0.7f, c.diagnostics().wakeTest.peak ?: -1f, 0.0001f)
        assertEquals("the meter keeps the microphone claim across the re-arm", listOf(true), foregroundCalls.toList())
        assertNull(c.diagnosticsAction("stop", "tab-1"))
    }

    /**
     * What the panel receives when the owner cancels the tuning wizard while its first request is unanswered
     * (configure-voice-tuning.test.mjs pins that the page sends exactly level then Stop). Through the listener's
     * own callback, the next wake word is answered with a run. Had the late level reply started the wake-word test
     * after Stop, as it once did, the same wake word would only have been counted.
     */
    @Test
    fun `a wizard cancelled while starting leaves the wake word answered, where a test after Stop would count it`() {
        val c = coordinator()
        c.start()
        val engine = engines.single()
        assertNull(c.diagnosticsAction("level", "tab-1"))
        assertNull(c.diagnosticsAction("stop", "tab-1"))
        assertNull(c.diagnostics().session)
        assertEquals("idle", c.diagnostics().wakeTest.state)
        engine.onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0).release.complete(AssistOutcome())
        awaitState(VoiceState.IDLE)

        // The order the defect allowed: the coordinator admits a fresh test after Stop, and swallows the wake word.
        assertNull(c.diagnosticsAction("level", "tab-1"))
        assertNull(c.diagnosticsAction("stop", "tab-1"))
        assertNull(c.diagnosticsAction("wake_test", "tab-1"))
        engine.fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
        assertEquals(1, c.diagnostics().wakeTest.fired)
        assertEquals("no second run", 1, runners.size)
        assertNull(c.diagnosticsAction("stop", "tab-1"))
    }

    @Test
    fun `the level meter listens beside the wake word until the browser stops its heartbeat`() {
        val c = coordinator(levelLeaseMs = 400L)
        c.start()
        assertNull(c.diagnosticsAction("level", "tab-1"))
        val meter = mic.leases.last()
        assertEquals(MicPurpose.CALIBRATION, meter.purpose)
        assertFalse("the wake word keeps listening", mic.leases[0].paused)
        // A tenth of full scale: -20 dBFS.
        repeat(60) { mic.pushFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 3_277 }) }
        val level = requireNotNull(c.diagnostics().level)
        assertEquals(-20f, level.rmsDbfs, 0.1f)
        assertEquals(-20f, level.peakDbfs, 0.1f)
        assertEquals(0, level.clipped)
        assertEquals("tab-1", c.diagnostics().session)

        repeat(4) {
            Thread.sleep(150)
            assertNull(c.diagnosticsAction("heartbeat", "tab-1"))
        }
        assertFalse("heartbeats keep the meter", meter.closed)
        settleUntil { meter.closed }
        assertTrue("silence from the browser lets the microphone go", meter.closed)
        assertNull(c.diagnostics().level)
        assertNull(c.diagnostics().session)
        assertEquals("this tuning session has ended", c.diagnosticsAction("heartbeat", "tab-1"))
        assertEquals("the wake word's claim was never dropped", listOf(true), foregroundCalls.toList())
    }

    @Test
    fun `a heard command that then fails says something went wrong, and one never heard says it was not caught`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val heard = side.turn()
        side.event(heard, "transcript", "text" to "Turn on the lights")
        side.event(heard, "error", "code" to "intent-failed")
        side.event(heard, "end")
        awaitRunFinished(c)
        assertEquals(VoiceConversation.Phase.FAILED, conversation.card?.phase)
        assertEquals("Turn on the lights", conversation.card?.heard)

        engines.single().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
        val unheard = side.turn()
        side.event(unheard, "error", "code" to "stt-stream-failed")
        side.event(unheard, "end")
        awaitRunFinished(c)
        assertEquals(VoiceConversation.Phase.MISSED, conversation.card?.phase)

        engines.single().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
        val duplicate = side.turn()
        side.event(duplicate, "error", "code" to AssistError.DUPLICATE_WAKE_UP)
        side.event(duplicate, "end")
        awaitRunFinished(c)
        assertNull("a duplicate wake word still shows nothing", conversation.card)
    }

    @Test
    fun `a follow-up question stays readable while the panel listens for the answer`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val first = side.turn()
        side.event(first, "transcript", "text" to "Set a timer")
        side.event(first, "reply", "text" to "For how long?", "final" to true)
        side.event(first, "play", "url" to "/api/tts_proxy/q.mp3", "continue_conversation" to true)
        side.event(first, "end")
        val followUp = side.turn()
        val listening = conversation.card
        assertEquals(VoiceConversation.Phase.LISTENING, listening?.phase)
        assertEquals(listOf("Set a timer", "For how long?", 0), listOf(listening?.heard, listening?.reply, listening?.done))
        side.event(followUp, "transcript", "text" to "Ten minutes")
        settleUntil { conversation.card?.heard == "Ten minutes" }
        assertEquals(listOf<Any?>("Ten minutes", null, 1), conversation.card.let { listOf(it?.heard, it?.reply, it?.done) })
        side.event(followUp, "end")
        awaitRunFinished(c)
    }

    /** What the card's touch does, on the service's own turn runner: [VoiceOverlays] calls exactly this. */
    private fun tapCard(c: VoiceAssistantCoordinator) {
        if (conversation.close()) c.endTurn()()
    }

    @Test
    fun `a tap on the card ends the turn while it listens, thinks or replies, and the wake word hears again`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val phases = listOf(VoiceState.LISTENING, VoiceState.PROCESSING, VoiceState.RESPONDING)
        for ((index, phase) in phases.withIndex()) {
            if (index > 0) engines.single().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
            val turn = side.turn()
            if (phase != VoiceState.LISTENING) {
                side.event(turn, "listen_end")
                side.event(turn, "transcript", "text" to "What is the weather")
            }
            if (phase == VoiceState.RESPONDING) {
                sounding = CompletableDeferred()
                side.event(turn, "play", "url" to "/api/tts_proxy/x.mp3", "continue_conversation" to true)
            }
            awaitState(phase)
            tapCard(c)
            settleUntil { !c.running }
            assertFalse("$phase: the turn ended", c.running)
            assertEquals("$phase", VoiceState.IDLE, state.current())
            assertNull("$phase: the card went with it", conversation.card)
            assertTrue("$phase: no capture is left for the turn", mic.leases.none { it.purpose == MicPurpose.ASSIST && !it.closed })
            assertTrue("$phase: the wake word hears again", c.listening && !mic.leases.first().paused)
        }
        assertEquals("the question's follow-up never listened", phases.size, cues.size)
    }

    /** The tap's work runs a moment later, off the main thread: a message that arrives in between is not its business. */
    @Test
    fun `a tap ends only the exchange it was on, whenever its work runs`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        for (playing in listOf(false, true)) {
            if (playing) engines.single().fireAfterTurn(WakeWordActivation("okay_nabu", "okay nabu"))
            side.turn()
            awaitState(VoiceState.LISTENING)
            assertTrue(conversation.close())
            val endTapped = c.endTurn()
            sounding = CompletableDeferred()
            val stopped = CompletableDeferred<Boolean>()
            c.announce(VoiceAnnouncement("notice-$playing.mp3", null, listenAfter = false) { stopped.complete(it) })
            if (playing) settleUntil { "notice-true.mp3" in played }
            endTapped()
            settleUntil { "notice-$playing.mp3" in played }
            assertTrue("the message plays on", c.running && !stopped.isCompleted)
            sounding?.complete(Unit)
            assertFalse("and is reported as heard", runBlocking { withTimeout(2_000) { stopped.await() } })
            awaitRunFinished(c)
        }
    }

    @Test
    fun `the Stop Assist gesture ends a turn, and an announcement too`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        side.turn()
        awaitState(VoiceState.LISTENING)
        c.stopAssist()
        awaitRunFinished(c)
        assertTrue("the wake word hears again", c.listening && !mic.leases.first().paused)
        sounding = CompletableDeferred()
        val stopped = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("notice.mp3", null, listenAfter = false) { stopped.complete(it) })
        settleUntil { "notice.mp3" in played }
        c.stopAssist()
        assertTrue("reported as stopped", runBlocking { withTimeout(2_000) { stopped.await() } })
        awaitRunFinished(c)
    }

    @Test
    fun `a tap on a card whose exchange is over only closes it`() {
        val side = PanelAssistantSide()
        val c = shownCoordinator(side)
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val turn = side.turn()
        side.event(turn, "transcript", "text" to "Turn on the lights")
        side.event(turn, "end")
        awaitRunFinished(c)
        // An announcement plays under the finished card: the tap is not for it.
        sounding = CompletableDeferred()
        val stopped = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("notice.mp3", null, listenAfter = false) { stopped.complete(it) })
        settleUntil { "notice.mp3" in played }
        tapCard(c)
        assertNull(conversation.card)
        assertTrue("the announcement plays on", c.running)
        sounding?.complete(Unit)
        assertFalse(runBlocking { withTimeout(2_000) { stopped.await() } })
    }

    @Test
    fun `an error outside a conversation, such as a failed microphone check, shows no card`() {
        state.setChangeListener { conversation.state(state.current()) }
        presence = MicrophonePresence.UNPROVEN
        val c = coordinator()
        c.start()
        mic.speakForCheck(live = false)
        settleUntil { state.current() == VoiceState.ERROR }
        assertEquals(VoiceState.ERROR, state.current())
        assertNull(conversation.card)
    }

    @Test
    fun `a silent cue keeps the ripple and the listening card without blanking any frames`() {
        val oldRipple = VoiceAttention.ripple
        var ripples = 0
        try {
            VoiceAttention.ripple = { ripples++ }
            VoiceAttention.cue("okay_nabu", chimeEnabled = false)
            assertTrue(VoiceAttention.chime.isEmpty())
            assertEquals(1, ripples)
            assertEquals(VoiceConversation.Phase.LISTENING, VoiceAttention.conversation.card?.phase)
        } finally {
            VoiceAttention.ripple = oldRipple
            VoiceAttention.conversation.close()
            VoiceAttention.phase(VoiceState.IDLE)
        }
    }

    @Test
    fun `only a successfully played sound masks its duration and room tail`() {
        WakeSoundRig(durationNs = 946_000_000L).use { rig ->
            fun cued(enabled: Boolean, audible: Boolean): LongRange {
                rig.audible(audible)
                VoiceAttention.cue("okay_nabu", chimeEnabled = enabled)
                return rig.takeChime()
            }
            val window = cued(enabled = true, audible = true)
            assertEquals(1_046_000_000L, window.last - window.first)
            assertTrue("switched off", cued(enabled = false, audible = true).isEmpty())
            assertTrue("refused by the panel", cued(enabled = true, audible = false).isEmpty())
        }
    }

    @Test
    fun `the panel's cue opens the card and every phase reaches it, not only the start and end of attention`() {
        try {
            VoiceAttention.cue("okay_nabu")
            VoiceAttention.phase(VoiceState.LISTENING)
            assertEquals(VoiceConversation.Phase.LISTENING, VoiceAttention.conversation.card?.phase)
            VoiceAttention.phase(VoiceState.PROCESSING)
            assertEquals(VoiceConversation.Phase.THINKING, VoiceAttention.conversation.card?.phase)
            VoiceAttention.phase(VoiceState.RESPONDING)
            assertEquals(VoiceConversation.Phase.REPLYING, VoiceAttention.conversation.card?.phase)
        } finally {
            VoiceAttention.conversation.close()
            VoiceAttention.phase(VoiceState.IDLE)
        }
    }

    @Test
    fun `tap to talk without an engine leases the microphone only for the run`() {
        engineAvailable = false
        val c = coordinator()
        c.start()
        assertTrue(mic.leases.isEmpty())
        assertEquals(VoiceState.IDLE, state.current())
        assertTrue("no lease, so no foreground claim", foregroundCalls.isEmpty())
        assertEquals(VoiceTestTrigger.Result.Accepted, c.trigger())
        val runner = awaitRunner(0)
        assertEquals(listOf(MicPurpose.ASSIST), mic.activeLeases.map { it.purpose })
        assertEquals(listOf(true), foregroundCalls)
        runner.release.complete(AssistOutcome())
        awaitState(VoiceState.IDLE)
        assertTrue(mic.activeLeases.isEmpty())
        assertEquals(listOf(true, false), foregroundCalls)
    }

    @Test
    fun `a refused foreground claim reports error, holds no lease and is retried`() {
        foregroundAccepts = false
        val c = coordinator(retryMs = 20)
        c.start()
        assertEquals(VoiceState.ERROR, state.current())
        assertTrue(mic.leases.isEmpty())
        foregroundAccepts = true
        awaitState(VoiceState.IDLE)
        assertEquals(1, mic.activeLeases.size)
    }

    @Test
    fun `trigger is refused while disabled and unavailable without a microphone`() {
        val c = coordinator()
        settings = settings.copy(enabled = false)
        assertEquals(VoiceTestTrigger.Result.Refused("voice assistant is disabled"), c.trigger())
        settings = settings.copy(enabled = true)
        presence = MicrophonePresence.ABSENT
        assertEquals(VoiceTestTrigger.Result.Unavailable("this panel has no microphone"), c.trigger())
    }

    @Test
    fun `shutdown cancels a run, releases everything and reports off`() {
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
        assertTrue(c.shutdown(1_000))
        awaitState(VoiceState.OFF)
        runBlocking { withTimeout(2_000) { while (mic.activeLeases.isNotEmpty()) kotlinx.coroutines.delay(5) } }
        assertTrue(engines.single().closed)
        assertEquals(false, foregroundCalls.last())
        c.start()
        assertTrue(mic.activeLeases.isEmpty())
    }

    @Test
    fun `shutdown waits for an in-flight run to unwind before reporting complete`() {
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val runner = awaitRunner(0)
        // The run only finishes once released, so a shutdown that did not wait would report true here.
        scope.launch {
            kotlinx.coroutines.delay(150)
            runner.release.complete(AssistOutcome())
        }
        assertTrue("shutdown must wait for the run", c.shutdown(5_000))
        assertFalse(c.running)
        assertTrue(mic.activeLeases.isEmpty())
    }

    @Test
    fun `shutdown reports incomplete when a run does not finish within the deadline`() {
        val gate = CompletableDeferred<Unit>()
        teardownGate = gate
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
        // The run cannot finish unwinding while the gate is closed, so teardown must report the truth.
        assertFalse("a run still unwinding is not a completed teardown", c.shutdown(200))
        gate.complete(Unit)
    }

    @Test
    fun `Assist shutdown leaves room stream capture alive on the shared fanout`() {
        val frames = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
        val delivered = java.util.concurrent.CountDownLatch(1)
        val fanout = io.panelassistant.android.audio.MicrophoneFanOut(deviceFactory = {
            object : io.panelassistant.android.audio.PcmCaptureDevice {
                override fun open() = true
                override fun read(buffer: ShortArray, offset: Int, count: Int): Int {
                    val frame = frames.take()
                    if (frame.isEmpty()) return 0
                    frame.copyInto(buffer, offset, 0, count)
                    return count
                }
                override fun stop() { frames.offer(shortArrayOf()) }
                override fun close() {}
            }
        })
        val room = fanout.lease(MicPurpose.STREAM, consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) { delivered.countDown() }
        })
        val c = VoiceAssistantCoordinator(
            scope = scope, settings = { settings }, microphone = { MicrophonePresence.PROVEN },
            source = { fanout }, engineFactory = engineFactory,
            runnerFactory = { ScriptedRunner() }, playback = playback,
            foregroundMicrophone = { true }, state = state,
        )
        try {
            c.start()
            assertTrue(c.shutdown(1_000))
            frames.offer(ShortArray(160) { 42 })
            assertTrue("room audio still arrives after Assist shuts down", delivered.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(room.active)
        } finally {
            room.close()
            fanout.shutdown(1_000)
        }
    }

    @Test
    fun `shutdown never asks for a microphone source that was never obtained`() {
        settings = settings.copy(enabled = false)
        val c = coordinator()
        c.start()
        val before = sourceRequests
        assertTrue(c.shutdown(1_000))
        assertEquals("teardown must not open a microphone to close it", before, sourceRequests)
    }

    @Test
    fun `a settings change during a run is applied only once the run drains`() {
        val c = coordinator()
        c.start()
        val first = engines.single()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val runner = awaitRunner(0)
        assertTrue("the wake lease stands down for the run", mic.leases[0].paused)
        // A settings write lands mid-run. Reconfiguring here would close the paused wake lease and
        // open an unpaused one alongside the run's own, putting two consumers on one capture.
        settings = settings.copy(wakeWords = listOf("hey_jarvis"))
        c.start()
        assertEquals("no listener may be rebuilt underneath a run", 1, engines.size)
        assertFalse("the retired listener must not be closed mid-run", first.closed)
        assertEquals("no second wake lease may exist during a run", 1, mic.leases.count { it.purpose == MicPurpose.WAKE_WORD })
        runner.release.complete(AssistOutcome())
        awaitRunFinished(c)
        settleUntil { engines.size >= 2 }
        assertEquals("the deferred change applies when the run drains", 2, engines.size)
        assertTrue("the superseded listener is retired with it", first.closed)
    }

    @Test
    fun `the foreground claim is held until the run's capture attachment closes`() {
        val gate = CompletableDeferred<Unit>()
        teardownGate = gate
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
        assertEquals(listOf(true), foregroundCalls)
        // Standing down while the run is still unwinding must not drop the claim: the run's capture
        // attachment is still open, so the microphone is still being read.
        c.stop()
        assertFalse("the claim must outlive the capture it covers", foregroundCalls.contains(false))
        gate.complete(Unit)
        // Give the unwinding run a bounded chance to release, then assert. Swallowing the timeout is
        // what makes a coordinator that never releases fail on the assertion rather than by timing out.
        settleUntil { foregroundCalls.size >= 2 }
        assertEquals("the claim is released once the attachment has closed", listOf(true, false), foregroundCalls)
    }

    @Test
    fun `no run is admitted while a retiring run is still draining`() {
        val gate = CompletableDeferred<Unit>()
        teardownGate = gate
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        awaitRunner(0)
        // Stand down: the run is cancelled but still holds capture behind the gate. Admitting a
        // replacement here is what let a retiring run release a claim and publish a phase that
        // belonged to someone else, so the seat stays taken until its cleanup drains.
        c.stop()
        c.start()
        assertEquals(
            VoiceTestTrigger.Result.Refused("a voice run is already in progress"),
            c.trigger(),
        )
        assertEquals("no replacement may be admitted mid-drain", 1, runners.size)
        gate.complete(Unit)
        settleUntil { runners[0].finished.isCompleted && !c.running }
        assertFalse("the seat is released once cleanup drains", c.running)
        // Only now is the panel free to serve another request.
        assertEquals(VoiceTestTrigger.Result.Accepted, c.trigger())
        awaitRunner(1).release.complete(AssistOutcome())
    }

    @Test
    fun `a refused microphone claim on press-to-talk is reported as such, not as busy`() {
        engineAvailable = false
        foregroundAccepts = false
        val c = coordinator(retryMs = 20)
        c.start()
        val result = c.trigger()
        assertTrue("a refused claim is not a busy panel: $result", result is VoiceTestTrigger.Result.Unavailable)
        val reason = (result as VoiceTestTrigger.Result.Unavailable).reason
        assertTrue("the reason must name the microphone claim: $reason", reason.contains("microphone"))
        // It must tell the operator to try again rather than promise a retry: nothing retains the
        // request, and no wake-word listener ships that would rearm the panel on its own.
        assertTrue("the reason must ask for another attempt: $reason", reason.contains("try again"))
        assertEquals(VoiceState.ERROR, state.current())
        assertTrue("no run may have started", runners.isEmpty())
        // A later attempt succeeds once the platform allows the claim; nothing was queued meanwhile.
        foregroundAccepts = true
        assertEquals(VoiceTestTrigger.Result.Accepted, c.trigger())
        awaitRunner(0)
        assertEquals("only the accepted attempt runs; the refused one was not queued", 1, runners.size)
    }

    @Test
    fun `a hit from a replaced listener cannot start a run`() {
        val c = coordinator()
        c.start()
        val stale = engines.single()
        settings = settings.copy(wakeWords = listOf("hey_jarvis"))
        c.start()
        assertEquals("the listener was replaced", 2, engines.size)
        stale.onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        assertTrue("a superseded listener must not start a run", runners.isEmpty())
        assertFalse(c.running)
    }

    @Test
    fun `a hit arriving after stop cannot start a run`() {
        val c = coordinator()
        c.start()
        val engine = engines.single()
        c.stop()
        engine.onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        assertTrue("a hit after stand-down must not start a run", runners.isEmpty())
        assertEquals(VoiceState.OFF, state.current())
    }

    @Test
    fun `the panel reports processing when it stops listening and responding when it speaks`() {
        val seen = CopyOnWriteArrayList<VoiceState>()
        state.setChangeListener { seen += state.current() }
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("okay_nabu", "okay nabu"))
        val runner = awaitRunner(0)
        runner.finishCapture()
        runner.speak()
        runner.release.complete(AssistOutcome())
        awaitRunFinished(c)
        assertTrue("closing capture must report processing: $seen", seen.contains(VoiceState.PROCESSING))
        assertTrue("playing the reply must report responding: $seen", seen.contains(VoiceState.RESPONDING))
    }

    @Test
    fun `settings parsing tolerates malformed json and keeps every wake word`() {
        val parsed = VoiceSettings.parse(true, "[\"okay_nabu\",\"hey_jarvis\",\"alexa\"]", "{\"hey_jarvis\":\"p2\",\"alexa\":\"\"}")
        assertEquals(listOf("okay_nabu", "hey_jarvis", "alexa"), parsed.wakeWords)
        assertEquals(mapOf("hey_jarvis" to "p2", "alexa" to ""), parsed.pipelines)
        val broken = VoiceSettings.parse(true, "not json", "[1,2]")
        assertTrue(broken.wakeWords.isEmpty())
        assertTrue(broken.pipelines.isEmpty())
    }

    @Test
    fun `an announcement plays its chime then its message with the listener paused, then reports it played`() {
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("message.mp3", "chime.mp3", listenAfter = false) { done.complete(it) })
        assertFalse("played to the end, not stopped", runBlocking { withTimeout(2_000) { done.await() } })
        awaitRunFinished(c)
        assertEquals(listOf("chime.mp3", "message.mp3"), played)
        assertEquals("the panel must not hear itself", listOf(true, true), pausedWhilePlaying)
        assertFalse(mic.leases[0].paused)
        assertTrue("an announcement alone asks nothing of Home Assistant", runners.isEmpty())
    }

    @Test
    fun `an announcement's chime follows its volume, a timer sound plays as a chime`() {
        val c = coordinator()
        c.start()
        val first = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("message.mp3", "chime.mp3", listenAfter = false) { first.complete(it) })
        runBlocking { withTimeout(2_000) { first.await() } }
        awaitRunFinished(c)
        val timer = CompletableDeferred<Boolean>()
        val timerUrl = "http://ha.local:8123/panel_assistant_static/timer_finished.flac?token=x"
        c.announce(VoiceAnnouncement(timerUrl, null, listenAfter = false) { timer.complete(it) })
        runBlocking { withTimeout(2_000) { timer.await() } }
        awaitRunFinished(c)
        assertEquals(listOf("chime.mp3", "message.mp3", timerUrl), played)
        assertEquals(listOf(timerUrl), chimes)
    }

    @Test
    fun `the media player's Stop during the chime ends the announcement there, reported stopped once`() {
        val c = coordinator()
        c.start()
        sounding = CompletableDeferred()
        val outcomes = CopyOnWriteArrayList<Boolean>()
        c.announce(VoiceAnnouncement("question.mp3", "chime.mp3", listenAfter = true) { outcomes += it })
        runBlocking { withTimeout(2_000) { while ("chime.mp3" !in played) delay(10) } }
        c.ownerStopped()
        awaitRunFinished(c)
        assertEquals("reported once, as stopped", listOf(true), outcomes)
        assertEquals("the message never starts", listOf("chime.mp3"), played)
        assertTrue("nothing listens after a stopped announcement", runners.isEmpty())
    }

    @Test
    fun `the media player's Stop during the message ends it without listening, reported stopped once`() {
        val c = coordinator()
        c.start()
        sounding = CompletableDeferred()
        val outcomes = CopyOnWriteArrayList<Boolean>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { outcomes += it })
        runBlocking { withTimeout(2_000) { while ("question.mp3" !in played) delay(10) } }
        c.ownerStopped()
        awaitRunFinished(c)
        assertEquals(listOf(true), outcomes)
        assertTrue("nothing listens after a stopped announcement", runners.isEmpty())
    }

    @Test
    fun `the media player's Stop with no announcement playing stops nothing`() {
        val c = coordinator()
        c.start()
        c.ownerStopped()
        val done = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("message.mp3", null, listenAfter = false) { done.complete(it) })
        assertFalse(runBlocking { withTimeout(2_000) { done.await() } })
    }

    private fun coordinatorWithPlayingAnnouncement(): Pair<VoiceAssistantCoordinator, SpeakerRelease> {
        val c = coordinator(on = parkedScope())
        val cleanup = SpeakerRelease()
        sounding = CompletableDeferred()
        speakerRelease = cleanup
        c.start()
        c.announce(VoiceAnnouncement("old.mp3", null, listenAfter = false) {})
        drainParked()
        assertEquals(listOf("old.mp3"), played)
        sounding = null
        speakerRelease = null
        return c to cleanup
    }

    private fun mediaPlayer(c: VoiceAssistantCoordinator) = PanelMediaPlayer(
        streams = { _, _, _ -> error("an announcement should not use the media output") },
        post = { it() },
        announce = { url, stream -> c.announceStreamedMedia(url, requireNotNull(stream)) },
        cancelAnnouncement = {},
        ownerStopped = c::ownerStopped,
        muted = { false },
        setMuted = {},
    )

    @Test
    fun `native Stop silences an accepted streamed media announcement waiting for speaker release`() {
        val (c, oldSpeaker) = coordinatorWithPlayingAnnouncement()
        val media = mediaPlayer(c)
        assertTrue(media.command(PanelMediaCommand.Play("https://example.test/new.mp3", announce = true, stream = "next")))
        drainParked()
        assertTrue("the old speaker is still releasing", oldSpeaker.releasing.isCompleted)

        media.command(PanelMediaCommand.Stop)
        oldSpeaker.release.complete(Unit)
        drainParked()

        assertEquals(listOf("old.mp3"), played)
        assertFalse(c.running)
    }

    @Test
    fun `native Stop reports the newest waiting satellite announcement stopped once`() {
        val (c, oldSpeaker) = coordinatorWithPlayingAnnouncement()
        val media = mediaPlayer(c)
        val superseded = mutableListOf<Boolean>()
        val stopped = mutableListOf<Boolean>()
        c.announce(VoiceAnnouncement("first.mp3", null, listenAfter = false, stream = "first", done = { superseded += it }))
        drainParked()
        assertTrue("the old speaker is still releasing", oldSpeaker.releasing.isCompleted)
        c.announce(VoiceAnnouncement("new.mp3", null, listenAfter = true, stream = "new", done = { stopped += it }))
        drainParked()

        media.command(PanelMediaCommand.Stop)
        media.command(PanelMediaCommand.Stop)
        assertEquals("the latest request is stopped while the old output is still releasing", listOf(true), stopped)
        oldSpeaker.release.complete(Unit)
        drainParked()

        assertEquals(listOf("old.mp3"), played)
        assertEquals(listOf(false), superseded)
        assertEquals(listOf(true), stopped)
        assertTrue(runners.isEmpty())
    }

    @Test
    fun `a streamed announcement plays the stream alone with the listener paused, reports it played, then listens`() {
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Unit>()
        c.announce(VoiceAnnouncement("question.mp3", "chime.mp3", listenAfter = true, done = { done.complete(Unit) }, stream = "s42"))
        val runner = awaitRunner(0)
        assertTrue(done.isCompleted)
        assertEquals("the stream carries chime and speech; neither URL is fetched", listOf("stream@s42"), played)
        assertEquals("the panel must not hear itself", listOf(true), pausedWhilePlaying)
        assertEquals(VoiceTurnRequest(null), runner.requests.single())
        runner.release.complete(AssistOutcome())
        awaitState(VoiceState.IDLE)
    }

    @Test
    fun `a streamed timer plays as a chime and a streamed announcement as speech`() {
        val c = coordinator()
        c.start()
        val first = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("message.mp3", "chime.mp3", listenAfter = false, stream = "speech") { first.complete(it) })
        runBlocking { withTimeout(2_000) { first.await() } }
        awaitRunFinished(c)
        val timer = CompletableDeferred<Boolean>()
        val sound = "http://ha.local:8123/panel_assistant_static/timer_finished.flac"
        c.announce(VoiceAnnouncement("kitchen.mp3", sound, listenAfter = false, stream = "named") { timer.complete(it) })
        runBlocking { withTimeout(2_000) { timer.await() } }
        awaitRunFinished(c)
        assertEquals(listOf("stream@speech", "stream@named"), played)
        assertEquals(listOf("stream@named"), chimes)
    }

    @Test
    fun `a streamed announcement whose end says not to listen leaves the panel idle`() {
        streamListenAfter = false
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Unit>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true, done = { done.complete(Unit) }, stream = "s9"))
        runBlocking { withTimeout(5_000L) { done.await() } }
        awaitState(VoiceState.IDLE)
        assertEquals(listOf("stream@s9"), played)
        assertTrue("Panel Assistant's end withdrew the listen", runners.isEmpty())
    }

    @Test
    fun `a conversation whose question could not be played does not listen for an answer`() {
        sounding = CompletableDeferred<Unit>().apply {
            completeExceptionally(AssistPlaybackException(message = "audio download failed"))
        }
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Boolean>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { done.complete(it) })
        runBlocking { withTimeout(2_000) { done.await() } }
        settleUntil { !c.running || runners.isNotEmpty() }
        assertEquals(listOf("question.mp3"), played)
        assertTrue("nobody heard a question, so nothing listens", runners.isEmpty())
        assertEquals("only the wake word holds the microphone", listOf(MicPurpose.WAKE_WORD), heldLeases())
        assertEquals(VoiceState.IDLE, state.current())
    }

    @Test
    fun `start conversation listens after the announcement, with no wake word`() {
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Unit>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { done.complete(Unit) })
        val runner = awaitRunner(0)
        assertTrue(done.isCompleted)
        assertEquals(listOf("question.mp3"), played)
        assertEquals(VoiceTurnRequest(null), runner.requests.single())
        runner.release.complete(AssistOutcome())
        awaitState(VoiceState.IDLE)
    }

    @Test
    fun `an announcement plays with the assistant off and never opens the microphone`() {
        settings = settings.copy(enabled = false)
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Unit>()
        c.announce(VoiceAnnouncement("message.mp3", null, listenAfter = false) { done.complete(Unit) })
        runBlocking { withTimeout(2_000) { done.await() } }
        awaitRunFinished(c)
        assertEquals(listOf("message.mp3"), played)
        assertTrue(mic.leases.isEmpty())
        assertTrue(foregroundCalls.none { it })
    }

    @Test
    fun `a conversation Home Assistant starts while the assistant is off is still answered`() {
        settings = settings.copy(enabled = false)
        val c = coordinator()
        c.start()
        val done = CompletableDeferred<Unit>()
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) { done.complete(Unit) })
        runBlocking { withTimeout(2_000) { done.await() } }
        assertTrue("an off assistant never listens", mic.leases.isEmpty())
        assertTrue(runners.isEmpty())
    }

    /**
     * The listening tint takes its colour from the pipeline, which is named by the wake word; so each cue
     * names the wake word, a conversation Home Assistant started names the first armed one (whose pipeline
     * speaks it), and the cue comes before the listening phase that raises the tint.
     */
    @Test
    fun `each cue names the wake word whose pipeline listens, before the listening phase shows`() {
        settings = settings.copy(wakeWords = listOf("okay_nabu", "hey_jarvis"))
        val c = coordinator()
        c.start()
        engines.single().onActivation(WakeWordActivation("hey_jarvis", "hey jarvis"))
        awaitRunner(0).release.complete(AssistOutcome())
        awaitRunFinished(c)
        c.announce(VoiceAnnouncement("question.mp3", null, listenAfter = true) {})
        awaitRunner(1).release.complete(AssistOutcome())
        awaitRunFinished(c)
        assertEquals(listOf("hey_jarvis", "okay_nabu"), cues.map { it.first })
        assertTrue("cued after listening began: ${cues.map { it.second }}", cues.none { it.second == VoiceState.LISTENING })
    }

    // ---- the wake word after a turn: nothing heard before the turn can wake the panel again ----

    /**
     * A scorer with microWakeWord's streaming memory: what it heard stays in its state, and keeps scoring
     * high, for [memory] inferences of new audio, until [reset]. A stateless fake cannot show the defect
     * where a turn pauses the listener with the wake phrase still in that state.
     */
    private class StreamingMemoryScorer(private val phrase: ShortArray, private val memory: Int) : WakeWordScorer {
        private val heard = ArrayDeque<Boolean>()
        val scored = java.util.concurrent.atomic.AtomicInteger()
        val holding = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        @Volatile private var phrasesBeforeHold = 0

        /** Holds the scoring of the [n]th phrase frame from now, inside the delivery thread, until [release] opens. */
        fun holdOnPhrase(n: Int) {
            phrasesBeforeHold = n
        }

        override fun score(samples: ShortArray, count: Int): Int {
            val isPhrase = samples.contentEquals(phrase)
            heard.addLast(isPhrase)
            if (heard.size > memory) heard.removeFirst()
            scored.incrementAndGet()
            if (isPhrase && phrasesBeforeHold > 0 && --phrasesBeforeHold == 0) {
                holding.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            return if (heard.any { it }) WakeWordScorer.MAX_PROBABILITY else 0
        }

        override fun reset() = heard.clear()
        override fun close() = Unit
    }

    /** A scorer that hears only [word], with no memory: the stop word model. */
    private class WordScorer(private val word: ShortArray) : WakeWordScorer {
        override fun score(samples: ShortArray, count: Int): Int =
            if (samples.contentEquals(word)) WakeWordScorer.MAX_PROBABILITY else 0
        override fun reset() = Unit
        override fun close() = Unit
    }

    private fun model(id: String, word: String, window: Int) = MicroWakeWordModelConfig(
        id = id,
        wakeWord = word,
        author = "test",
        website = null,
        modelFile = "$id.tflite",
        trainedLanguages = listOf("en"),
        version = 2,
        probabilityCutoff = 0.97f,
        featureStepSizeMs = 10,
        slidingWindowSize = window,
        tensorArenaSize = 0,
    )

    /**
     * The real capture fan-out, the real microWakeWord engine and detector and the real coordinator, fed
     * 10 ms frames whose capture timestamps the test sets, so the time a turn takes can pass between frames.
     */
    private inner class ListenerRig(memory: Int = 40, clips: WakeClips? = null, refusedOpens: Int = 0) : AutoCloseable {
        /** Recorder opens the platform refuses first, as when another app holds the microphone. */
        private val refusals = java.util.concurrent.atomic.AtomicInteger(refusedOpens)
        val opens = java.util.concurrent.atomic.AtomicInteger()
        /** Rebuilds the fan-out scheduled; the test runs one to stand for its backoff elapsing. */
        val rebuilds = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()
        val phrase = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 1000 }
        val stopWord = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 2000 }
        val silence = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME)
        val scorer = StreamingMemoryScorer(phrase, memory)
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val wake = model("okay_nabu", "Okay Nabu", window = 5)
        private val stamps = java.util.concurrent.LinkedBlockingQueue<Long>()
        private val frames = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
        private var nowNs = 1_000_000_000L
        private val frameNs = 10_000_000L
        val fanout = io.panelassistant.android.audio.MicrophoneFanOut(
            deviceFactory = {
                object : io.panelassistant.android.audio.PcmCaptureDevice {
                    @Volatile private var opened = false
                    override fun open(): Boolean {
                        opens.incrementAndGet()
                        opened = refusals.getAndUpdate { if (it > 0) it - 1 else 0 } == 0
                        return opened
                    }
                    override fun read(buffer: ShortArray, offset: Int, count: Int): Int {
                        val frame = frames.take()
                        if (frame.isEmpty()) return 0
                        frame.copyInto(buffer, offset, 0, count)
                        return count
                    }
                    override fun stop() {
                        // Only an open recorder has a read to wake; a refused one's stop must not leave a stray
                        // end-of-stream for the next recorder to read.
                        if (!opened) return
                        stamps.offer(0L)
                        frames.offer(shortArrayOf())
                    }
                    override fun close() {}
                }
            },
            // Taken once per frame, just before its read: each frame carries the stamp queued with it.
            nanoTime = { stamps.take() },
            rebuildScheduler = { _, task -> rebuilds.put(task); AutoCloseable {} },
        )
        val c = VoiceAssistantCoordinator(
            scope = scope,
            settings = { settings },
            microphone = { MicrophonePresence.PROVEN },
            source = { fanout },
            engineFactory = MicroWakeWordEngineFactory(load = { id -> if (id == wake.id) LoadedWakeWordModel(wake, scorer) else null }, log = { logs += it }, speechHolds = { emptySet() }),
            runnerFactory = { ScriptedRunner().also(runners::add) },
            playback = playback,
            foregroundMicrophone = { true },
            state = state,
            stopWordModel = { LoadedWakeWordModel(model("stop", "Stop", window = 1), WordScorer(stopWord)) },
            wakeClips = clips,
            log = { logs += it },
        )

        fun say(samples: ShortArray, frames: Int = 1) = repeat(frames) {
            stamps.put(nowNs)
            this.frames.put(samples)
            nowNs += frameNs
        }

        /** Capture time that passes while the wake-word listener is paused and hears nothing. */
        fun elapse(ns: Long) {
            nowNs += ns
        }

        /**
         * Says [frames] of silence and waits until the listener has scored them, or a turn has started. Fed in
         * steps the lease's queue can hold: an overflow is a dropped-frame gap, which restarts the detector.
         */
        fun hearSilence(frames: Int) {
            var left = frames
            while (left > 0) {
                val step = minOf(left, MicrophoneSource.DEFAULT_QUEUE_FRAMES / 2)
                val target = scorer.scored.get() + step
                say(silence, step)
                runBlocking {
                    withTimeoutOrNull(10_000) {
                        while (scorer.scored.get() < target && runners.size <= turnsSeen && !c.running) kotlinx.coroutines.delay(5)
                    }
                }
                if (c.running || runners.size > turnsSeen) {
                    // A run is admitted before its runner is made: wait for the runner, so a count read next is whole.
                    awaitRunner(turnsSeen)
                    return
                }
                // Otherwise a slow machine would pass a quiet-listener assertion on silence nobody heard.
                assertTrue("the listener scored the silence it was given", scorer.scored.get() >= target)
                left -= step
            }
        }

        var turnsSeen = 0

        /** The wake phrase, as long as the model's window: enough for one hit on a listener that is not warming up. */
        fun sayPhrase() = say(phrase, phraseFrames)

        val phraseFrames: Int get() = wake.slidingWindowSize

        /** Wakes the panel with the phrase, as a person or a false positive would, and returns the turn it starts. */
        fun wake(): ScriptedRunner {
            sayPhrase()
            return awaitRunner(turnsSeen).also { turnsSeen += 1 }
        }

        override fun close() {
            sounding?.complete(Unit)
            c.shutdown(1_000)
            fanout.shutdown(1_000)
        }
    }

    /**
     * A recorder the platform refuses when the wake word first arms, because another app holds the
     * microphone for a moment, must not leave the wake word deaf once the microphone is free. Whatever
     * arrives next without the owner turning voice off and on, the phrase must start a turn again.
     */
    @Test
    fun `the wake word hears again once a microphone refused at arming is free`() {
        data class Row(val name: String, val refusedOpens: Int, val after: (ListenerRig) -> Unit)
        val rows = listOf(
            Row("the backoff elapses", 1) { },
            Row("the panel comes to the foreground", 1) { it.c.retryStart() },
            Row("control: the first open succeeds", 0) { },
            Row("control: the owner turns voice off and on", 1) { it.c.stop(); it.c.start() },
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            runners.clear()
            ListenerRig(refusedOpens = row.refusedOpens).use { rig ->
                rig.c.start()
                settleUntil { rig.opens.get() >= 1 }
                // The other app lets go of the microphone; then the row's trigger, then the backoff's time.
                row.after(rig)
                settleUntil { rig.rebuilds.isNotEmpty() || rig.opens.get() > row.refusedOpens }
                rig.rebuilds.poll()?.invoke()
                settleUntil { rig.opens.get() > row.refusedOpens }
                if (rig.opens.get() <= row.refusedOpens) {
                    failures += "${row.name}: no recorder opened after the refusal (${rig.opens.get()} opens, state ${state.current()})"
                    return@use
                }
                rig.hearSilence(WakeWordDetector.DEFAULT_WARMUP_INFERENCES + 20)
                rig.wake().release.complete(AssistOutcome())
                awaitRunFinished(rig.c)
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** How a turn ends; every ending hands the microphone back to the wake word the same way. */
    private enum class TurnEnding { ANSWERED, NOT_UNDERSTOOD, FAILED, DUPLICATE, REPLACED_BY_ANNOUNCEMENT, STOP_WORD, TAPPED }

    private fun ListenerRig.end(turn: ScriptedRunner, ending: TurnEnding) {
        when (ending) {
            TurnEnding.ANSWERED -> turn.release.complete(AssistOutcome())
            TurnEnding.NOT_UNDERSTOOD -> turn.release.complete(AssistOutcome(error = AssistError("stt-no-text-recognized", "no text")))
            TurnEnding.FAILED -> turn.release.complete(AssistOutcome(error = AssistError("intent-failed", "failed")))
            TurnEnding.DUPLICATE -> turn.release.complete(AssistOutcome(error = AssistError(AssistError.DUPLICATE_WAKE_UP, "dup")))
            TurnEnding.REPLACED_BY_ANNOUNCEMENT -> {
                val announced = CompletableDeferred<Unit>()
                c.announce(VoiceAnnouncement("notice.mp3", null, listenAfter = false) { announced.complete(Unit) })
                runBlocking { withTimeout(2_000) { announced.await() } }
            }
            TurnEnding.TAPPED -> c.endTurn()()
            TurnEnding.STOP_WORD -> {
                // The reply plays until something stops it; the owner says the stop word over it.
                sounding = CompletableDeferred()
                turn.finishCapture()
                scope.launch { turn.speak() }
                awaitState(VoiceState.RESPONDING)
                // The first frame the stop word hears while the reply plays starts its onset guard.
                say(silence)
                elapse(StopWordListener.ONSET_GUARD_MS * 1_000_000L + 500_000_000L)
                say(stopWord, 3)
                runBlocking { withTimeout(2_000) { turn.finished.await() } }
                sounding?.complete(Unit)
            }
        }
        // A reply longer than the wake word's two-second cooldown: the turn spends it.
        elapse(5_000_000_000L)
        awaitRunFinished(c)
    }

    private fun quietAfter(ending: TurnEnding) {
        settings = settings.copy(stopWord = true)
        ListenerRig().use { rig ->
            rig.c.start()
            rig.hearSilence(WakeWordDetector.DEFAULT_WARMUP_INFERENCES + 20)
            val turn = rig.wake()
            rig.end(turn, ending)

            rig.hearSilence(60)
            assertEquals("no wake may follow a turn that ended $ending without a new wake phrase", 1, runners.size)
            assertFalse("the panel is listening for its wake word again after $ending", rig.c.running)

            // The listener is not deaf: the phrase said again starts a turn.
            rig.wake().release.complete(AssistOutcome())
            awaitRunFinished(rig.c)
        }
    }

    @Test fun `an answered turn leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.ANSWERED)
    @Test fun `a turn that was not understood leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.NOT_UNDERSTOOD)
    @Test fun `a failed turn leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.FAILED)
    @Test fun `a duplicate wake turn leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.DUPLICATE)
    @Test fun `a turn an announcement replaced leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.REPLACED_BY_ANNOUNCEMENT)
    @Test fun `a turn the stop word ended leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.STOP_WORD)
    @Test fun `a turn a tap ended leaves the wake word nothing to fire on`() = quietAfter(TurnEnding.TAPPED)

    /** Clearing what the listener held must not make it deaf: the phrase said as a reply ends still wakes it. */
    @Test
    fun `the phrase said as a reply ends starts the next turn`() = ListenerRig().use { phraseAsReplyEnds(it) }

    /** The wake-clip tap sits between the lease and the listener, so a resume has to pass through it as a resume. */
    @Test
    fun `the phrase said as a reply ends starts the next turn while wake clips are collected`() {
        val dir = java.nio.file.Files.createTempDirectory("wake-clips").toFile()
        try {
            val clips = WakeClips(dir, until = { Long.MAX_VALUE }, versionCode = 1, sync = {}, configuredOwner = { "owner" }, nanoTime = { 0L })
                .apply { consentChanged(); grant(true, "owner") }
            ListenerRig(clips = clips).use { phraseAsReplyEnds(it) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun phraseAsReplyEnds(rig: ListenerRig) {
        rig.c.start()
        rig.hearSilence(WakeWordDetector.DEFAULT_WARMUP_INFERENCES + 20)
        rig.end(rig.wake(), TurnEnding.ANSWERED)
        // The first frames after the turn: a warm-up on resume would swallow them.
        rig.sayPhrase()
        settleUntil { runners.size > 1 }
        assertEquals("the phrase said as the reply ends starts the next turn", 2, runners.size)
        awaitRunner(1).release.complete(AssistOutcome())
        awaitRunFinished(rig.c)
    }

    /**
     * The delivery thread took the last frame of the phrase before a press-to-talk turn paused the listener, and
     * scores it only once that turn has ended: the hit is a leftover of the turn and must not start one of its own.
     */
    @Test
    fun `a hit scored from audio heard before a turn that has since ended starts nothing`() {
        ListenerRig().use { rig ->
            rig.c.start()
            rig.hearSilence(WakeWordDetector.DEFAULT_WARMUP_INFERENCES + 20)
            rig.scorer.holdOnPhrase(rig.phraseFrames)
            rig.sayPhrase()
            assertTrue("the listener is scoring the phrase's last frame", rig.scorer.holding.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(VoiceTestTrigger.Result.Accepted, rig.c.trigger())
            rig.end(awaitRunner(0).also { rig.turnsSeen += 1 }, TurnEnding.ANSWERED)

            val scoredBefore = rig.scorer.scored.get()
            rig.scorer.release.countDown()
            // The next frame is scored only after the held one has been acted on, on the same thread.
            rig.say(rig.silence)
            settleUntil { rig.scorer.scored.get() > scoredBefore || rig.c.running }
            assertFalse("a hit from before the turn starts no turn of its own", rig.c.running)
            assertEquals(1, runners.size)
            assertTrue("the ignored hit says why: ${rig.logs}", rig.logs.any { it.contains("before the last turn ended; ignored") })

            // The listener is not deaf: once its cooldown has passed, the phrase said again starts a turn.
            rig.elapse(3_000_000_000L)
            rig.wake().release.complete(AssistOutcome())
            awaitRunFinished(rig.c)
        }
    }

    /** The level a wake reports is what the listener heard since the turn, not the room before it. */
    @Test
    fun `a wake after a turn reports the level heard since the turn`() {
        ListenerRig().use { rig ->
            rig.c.start()
            rig.hearSilence(WakeWordDetector.DEFAULT_WARMUP_INFERENCES + 20)
            // Loud, but not the phrase: it stays inside the 1.5 s level window across a short turn.
            rig.say(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 20_000 }, 10)
            rig.end(rig.wake(), TurnEnding.ANSWERED)
            rig.sayPhrase()
            settleUntil { runners.size > 1 }
            assertEquals(2, runners.size)
            val fired = rig.logs.filter { it.startsWith("wake word okay_nabu fired") }
            assertEquals(2, fired.size)
            assertTrue("the first wake heard the loud frames: ${fired[0]}", fired[0].contains("peak -4.3 dBFS"))
            assertTrue("the second wake heard only the phrase since the turn: ${fired[1]}", fired[1].contains("peak -30.3 dBFS"))
            awaitRunner(1).release.complete(AssistOutcome())
            awaitRunFinished(rig.c)
        }
    }

    /**
     * The loop owners saw: one false wake, "could not be understood", and the panel wakes again by itself,
     * four or five times in a row. Each turn ends not understood here, so a stale wake would chain.
     */
    @Test
    fun `a false wake that is not understood does not chain into more wakes`() {
        settings = settings.copy(stopWord = true)
        ListenerRig().use { rig ->
            rig.c.start()
            rig.hearSilence(WakeWordDetector.DEFAULT_WARMUP_INFERENCES + 20)
            rig.end(rig.wake(), TurnEnding.NOT_UNDERSTOOD)
            repeat(5) {
                rig.hearSilence(40)
                // A turn the defect starts is ended the same way, so the chain can show its length.
                if (runners.size > rig.turnsSeen) rig.end(awaitRunner(rig.turnsSeen).also { rig.turnsSeen += 1 }, TurnEnding.NOT_UNDERSTOOD)
            }
            assertEquals("one false wake must start one turn, not a chain", 1, runners.size)
            assertFalse("the panel is listening for its wake word again", rig.c.running)
        }
    }

    @Test
    fun `the wake word listens over music and not over the panel's own replies unless platform AEC is armed`() {
        var aecArmed = false
        // As the service builds it: the media player's music is listened over.
        val playbackActivity = io.panelassistant.android.audio.PlaybackActivity(listenedOver = setOf("media"))
        val coord = coordinator(
            platformAecArmed = { aecArmed },
            playbackActive = playbackActivity::gatesWake,
        )
        coord.start()
        settleUntil { coord.listening }
        val engine = engines.last()
        mic.pushFrame()
        assertEquals("wake engine hears frames while idle", 1, engine.heard.size)

        playbackActivity.set("media", true)
        mic.pushFrame()
        assertEquals("the wake word is heard while the media player plays", 2, engine.heard.size)

        playbackActivity.set("announcement", true)
        mic.pushFrame()
        assertEquals("a reply or notification sound is kept from the wake word", 2, engine.heard.size)

        // Capture reopens with AEC armed while the reply plays: the wake word is heard again at once.
        aecArmed = true
        mic.pushFrame()
        assertEquals("armed AEC lets the wake word hear through the reply", 3, engine.heard.size)
        aecArmed = false
        mic.pushFrame()
        assertEquals("losing AEC gates the reply again", 3, engine.heard.size)

        // The reply ends while the music carries on.
        playbackActivity.set("announcement", false)
        mic.pushFrame()
        assertEquals("the wake word is heard again once the reply ends, music still playing", 4, engine.heard.size)
        coord.close()
    }
}
