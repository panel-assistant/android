package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.assist.SatelliteTurnRunner
import io.panelassistant.android.assist.VoiceAssistantCoordinator
import io.panelassistant.android.assist.VoiceSettings
import io.panelassistant.android.assist.VoiceStateAuthority
import io.panelassistant.android.assist.WakeWordEngineFactory
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Invariant: the session loop's voice configuration read and the voice coordinator's microphone-status
 * publication never wait on each other; both finish, the published status reaches Home Assistant as a later
 * configuration on the same session, and that session goes on processing traffic. Excludes a coordinator
 * blocked inside its own monitor for other reasons.
 *
 * The production pair, wired as ServiceVoiceAudio wires it, on real threads: the real transport owner runs
 * the session against an accepting peer; its configuration reads the real coordinator's microphoneStatus
 * (its monitor, on an unmuted unproven microphone), and the coordinator's status callback enqueues a
 * Configure on the session. The collision is forced: the session loop is inside its configuration read
 * exactly when the coordinator's self-check publishes RUNNING, and the check stays RUNNING throughout.
 */
internal class VoiceConfigureLockOrderTest {
    private val settings = VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap())

    /** Home Assistant's side of the socket: accepts hello with voice and every configuration, records them. */
    private class Peer : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val configurations = CopyOnWriteArrayList<JSONObject>()
        val helloId = AtomicReference<Long>()

        private fun reply(request: JSONObject, result: JSONObject) {
            inbound.trySend(
                JSONObject().put("id", request.getLong("id")).put("type", "result").put("success", true)
                    .put("result", result).toString(),
            )
        }

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            when (frame.getString("type")) {
                "panel_assistant/hello" -> {
                    helloId.set(frame.getLong("id"))
                    reply(
                        frame,
                        JSONObject().put("protocol", 5).put("session", "opaque-session")
                            .put("capabilities", JSONArray(listOf("voice")))
                            .put("integration", JSONObject().put("version", "0.7.0")),
                    )
                }
                PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION -> {
                    configurations += frame
                    reply(frame, JSONObject())
                }
                "ping" -> inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
            }
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() { inbound.close() }
    }

    private class Wired(
        val scope: CoroutineScope,
        val peer: Peer,
        val coordinator: VoiceAssistantCoordinator,
        val colors: CopyOnWriteArrayList<Map<String, Int>>,
    )

    private fun wired(
        beforeStatusRead: (Peer) -> Unit = {},
        onStatusPublished: (PanelAssistantVoice) -> Unit = { it.configurationChanged() },
    ): Wired {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinatorRef = AtomicReference<VoiceAssistantCoordinator>()
        val voiceRef = AtomicReference<PanelAssistantVoice>()
        val colors = CopyOnWriteArrayList<Map<String, Int>>()
        val peerRef = AtomicReference(Peer())
        val voice = PanelAssistantVoice(
            scope,
            configuration = {
                beforeStatusRead(peerRef.get())
                PanelAssistantVoiceConfiguration.of(coordinatorRef.get().microphoneStatus(), settings, emptyList())
            },
            onAnnouncement = {},
            onColors = { colors += it },
        )
        voiceRef.set(voice)
        val mic = FakeMicrophoneSource()
        val coordinator = VoiceAssistantCoordinator(
            scope = scope,
            settings = { settings },
            microphone = { MicrophonePresence.UNPROVEN },
            source = { mic },
            engineFactory = WakeWordEngineFactory.NONE,
            runnerFactory = { SatelliteTurnRunner(voice) },
            playback = {},
            foregroundMicrophone = { true },
            state = VoiceStateAuthority(),
            onMicrophoneStatus = { onStatusPublished(voiceRef.get()) },
            // The silent fake microphone never completes the check; it stays RUNNING for the whole test.
            checkTimeoutMs = 600_000L,
        )
        coordinatorRef.set(coordinator)
        val peer = peerRef.get()
        val owner = PanelAssistantTransportOwner(
            scope = scope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            connector = { _, _ -> peer },
            jitter = { bound -> bound },
            observeForHello = { true },
            voice = voice,
        )
        owner.replaceDemand(PanelAssistantTransportDemand(OWNER, IDENTITY))
        return Wired(scope, peer, coordinator, colors)
    }

    private fun awaitCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(10)
        }
        return true
    }

    @Test(timeout = 60_000)
    fun aStatusPublicationDuringTheConfigurationReadDoesNotFreezeTheSession() {
        val sessionReading = CountDownLatch(1)
        val statusPublishing = CountDownLatch(1)
        val published = CountDownLatch(1)
        // The callbacks run on the session and coordinator threads, so each records whether its first rendezvous
        // met the other side rather than timing out; a timeout there would let the two reads run apart.
        val readMetPublication = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val publicationMetRead = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val wired = wired(
            beforeStatusRead = { peer ->
                // Hello's own offer check reads the configuration before hello goes out; collide with the
                // session loop's read after it.
                if (peer.helloId.get() != null) {
                    sessionReading.countDown()
                    readMetPublication.compareAndSet(null, statusPublishing.await(5, TimeUnit.SECONDS))
                }
            },
            onStatusPublished = { voice ->
                // Runs under the coordinator's monitor, as setCheckLocked calls it.
                publicationMetRead.compareAndSet(null, sessionReading.await(5, TimeUnit.SECONDS))
                statusPublishing.countDown()
                voice.configurationChanged()
                published.countDown()
            },
        )
        val check = Thread({ wired.coordinator.start() }, "coordinator start").apply { isDaemon = true }
        try {
            assertTrue("the session loop reached its configuration read", sessionReading.await(10, TimeUnit.SECONDS))
            check.start()
            assertTrue("the coordinator published RUNNING during that read", statusPublishing.await(10, TimeUnit.SECONDS))
            assertTrue("the coordinator's publication finished", published.await(10, TimeUnit.SECONDS))
            check.join(10_000)
            assertTrue("the coordinator start returned", !check.isAlive)
            assertEquals("the publication began while the session loop was still reading", true, publicationMetRead.get())
            assertTrue(
                "the session loop's read waited for the publication instead of timing out",
                awaitCondition(10_000) { readMetPublication.get() != null } && readMetPublication.get() == true,
            )

            assertTrue(
                "Home Assistant receives the published status as a later configuration",
                awaitCondition(10_000) { wired.peer.configurations.size >= 2 },
            )
            assertEquals("running", wired.peer.configurations.last().getJSONObject("microphone").getString("check"))

            // The same session goes on processing traffic.
            val helloId = requireNotNull(wired.peer.helloId.get())
            wired.peer.inbound.trySend(
                JSONObject().put("id", helloId).put("type", "event")
                    .put("event", JSONObject().put("kind", "voice_colors").put("colors", JSONObject().put("okay_nabu", "#FF0000")))
                    .toString(),
            )
            assertTrue("the session handled a later frame", awaitCondition(10_000) { wired.colors.isNotEmpty() })
        } finally {
            // A frozen pair holds the coordinator's monitor for good; shutting it down would wait on it too.
            if (published.count == 0L && !check.isAlive) wired.coordinator.shutdown(timeoutMs = 0)
            wired.scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun withoutACollisionTheSessionSendsOneConfiguration() {
        val wired = wired()
        try {
            assertTrue(awaitCondition(10_000) { wired.peer.configurations.isNotEmpty() })
            val first = wired.peer.configurations.first()
            assertEquals("unproven", first.getJSONObject("microphone").getString("presence"))
            assertEquals("not_run", first.getJSONObject("microphone").getString("check"))
            Thread.sleep(200)
            assertEquals(1, wired.peer.configurations.size)
        } finally {
            wired.coordinator.shutdown(timeoutMs = 0)
            wired.scope.cancel()
        }
    }

    private companion object {
        val OWNER = HaAuthOwner(url = "https://ha.example", refreshToken = "refresh", clientId = "", staticAccessToken = "")
        val IDENTITY = PanelAssistantHelloIdentity(did = "0".repeat(64), appVersion = "0.9.9-rc1", appVersionCode = 990)
    }
}
