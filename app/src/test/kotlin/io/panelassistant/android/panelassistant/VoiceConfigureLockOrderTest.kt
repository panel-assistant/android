package io.panelassistant.android.panelassistant

import io.panelassistant.android.assist.SatelliteTurnRunner
import io.panelassistant.android.assist.VoiceAssistantCoordinator
import io.panelassistant.android.assist.VoiceSettings
import io.panelassistant.android.assist.VoiceStateAuthority
import io.panelassistant.android.assist.WakeWordEngineFactory
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicrophonePresence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Invariant: the session loop's voice configuration read and the voice coordinator's microphone-status
 * publication never wait on each other; both finish, and the published change reaches the session as a
 * later configuration. Excludes a coordinator that blocks inside its own monitor for other reasons.
 *
 * The production pair, wired as ServiceVoiceAudio wires it: the session's configuration reads the real
 * coordinator's microphoneStatus (its monitor, on an unmuted unproven microphone), and the coordinator's
 * status callback enqueues a Configure on the session. The collision is forced: the session loop is
 * inside its configuration read exactly when the coordinator's self-check publishes RUNNING.
 */
internal class VoiceConfigureLockOrderTest {
    private val settings = VoiceSettings(enabled = true, wakeWords = emptyList(), pipelines = emptyMap())

    private object Connection : PanelAssistantTransportConnection {
        override suspend fun send(text: String) = Unit
        override suspend fun receive(timeoutMs: Long): String? = null
        override suspend fun close() = Unit
        override suspend fun sendBinary(bytes: ByteArray) = Unit
    }

    private class Pair(val scope: CoroutineScope, val voice: PanelAssistantVoice, val coordinator: VoiceAssistantCoordinator)

    private fun pair(
        beforeStatusRead: () -> Unit = {},
        onStatusPublished: (PanelAssistantVoice) -> Unit = { it.configurationChanged() },
    ): Pair {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinatorRef = AtomicReference<VoiceAssistantCoordinator>()
        val voiceRef = AtomicReference<PanelAssistantVoice>()
        val voice = PanelAssistantVoice(
            scope,
            configuration = {
                beforeStatusRead()
                PanelAssistantVoiceConfiguration.of(coordinatorRef.get().microphoneStatus(), settings, emptyList())
            },
            onAnnouncement = {},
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
        )
        coordinatorRef.set(coordinator)
        voice.open(Connection, "session", "https://ha.example")
        return Pair(scope, voice, coordinator)
    }

    private fun daemon(name: String, body: () -> Unit) = Thread(body, name).apply { isDaemon = true; start() }

    @Test(timeout = 60_000)
    fun aStatusPublicationDuringTheConfigurationReadDoesNotFreezeTheSession() {
        val sessionReading = CountDownLatch(1)
        val statusPublishing = CountDownLatch(1)
        val pair = pair(
            beforeStatusRead = {
                sessionReading.countDown()
                statusPublishing.await(5, TimeUnit.SECONDS)
            },
            onStatusPublished = { voice ->
                // Runs under the coordinator's monitor, as setCheckLocked calls it.
                sessionReading.await(5, TimeUnit.SECONDS)
                statusPublishing.countDown()
                voice.configurationChanged()
            },
        )
        val first = AtomicReference<String?>()
        val session = daemon("session loop") { first.set(pair.voice.next(1)) }
        val check = daemon("coordinator start") { pair.coordinator.start() }
        try {
            session.join(10_000)
            check.join(10_000)
            assertFalse("the session loop finished its configuration read", session.isAlive)
            assertFalse("the coordinator finished publishing its check", check.isAlive)
            assertNotNull(first.get())

            // The status change it published reaches the session as the next configuration.
            val later = JSONObject(requireNotNull(pair.voice.next(2)) { "a later configuration is sent" })
            assertEquals(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION, later.getString("type"))
            assertTrue(later.getJSONObject("microphone").has("check"))
        } finally {
            // A frozen pair holds the coordinator's monitor for good; shutting it down would wait on it too.
            if (!session.isAlive && !check.isAlive) pair.coordinator.shutdown(timeoutMs = 0)
            pair.scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun withoutACollisionTheSessionSendsItsConfigurationOnce() {
        val pair = pair()
        try {
            val first = JSONObject(requireNotNull(pair.voice.next(1)))
            assertEquals(PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION, first.getString("type"))
            assertEquals("unproven", first.getJSONObject("microphone").getString("presence"))
            assertEquals(null, pair.voice.next(2))
        } finally {
            pair.coordinator.shutdown(timeoutMs = 0)
            pair.scope.cancel()
        }
    }
}
