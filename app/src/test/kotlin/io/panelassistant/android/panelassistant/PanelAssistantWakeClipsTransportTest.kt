package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.assist.WakeClips
import io.panelassistant.android.assist.WakeWordActivation
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Wake clips over the real transport owner (protocol section 29): offer, grant, one report, its acknowledgement. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantWakeClipsTransportTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun queuedClips(): WakeClips {
        val clips = WakeClips(temporary.newFolder(), until = { Long.MAX_VALUE }, versionCode = 7, sync = {})
        clips.grant(true)
        val tap = clips.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) = Unit })
        repeat(5) { n -> tap.onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME), timestampNs = n * 10_000_000L)) }
        clips.finished(requireNotNull(tap.take(WakeWordActivation("okay_nabu", "Okay Nabu", 0L, 0.95f, 0.9f))), true)
        clips.grant(false)
        return clips
    }

    private fun TestScope.owner(clips: WakeClips?, connection: Connection) = PanelAssistantTransportOwner(
        scope = backgroundScope,
        auth = HaApiSessionProvider { HaApiSession("https://ha.example", "access", owner = CREDENTIAL) },
        connector = PanelAssistantTransportConnector { _, _ -> connection.takeIf { !it.used }?.also { it.used = true } ?: throw IOException("offline") },
        workerDispatcher = StandardTestDispatcher(testScheduler),
        monotonicMillis = { testScheduler.currentTime },
        jitter = { 0 },
        observeForHello = { true },
        log = {},
        wakeClips = clips,
    ).also {
        it.replaceDemand(PanelAssistantTransportDemand(CREDENTIAL, IDENTITY))
        runCurrent()
    }

    @Test fun `a granted session hands over the queued clip and an acknowledgement deletes it`() = runTest {
        val clips = queuedClips()
        val connection = Connection(grant = true)
        val owner = owner(clips, connection)
        try {
            assertEquals(1, connection.hello.getInt("wake_clips"))
            assertTrue(clips.isGranted)
            val report = connection.reports.single()
            assertEquals("session", report.getString("session"))
            assertEquals(1, clips.size())
            connection.inbound.trySend(JSONObject().put("id", report.getLong("id")).put("type", "result").put("success", true)
                .put("result", JSONObject().put("clip", report.getString("clip")).put("stored", true)).toString())
            runCurrent()
            assertEquals(0, clips.size())
            assertEquals("nothing more to send", 1, connection.reports.size)
        } finally { owner.close() }
    }

    @Test fun `a Panel Assistant that does not answer the offer gets no clips`() = runTest {
        val clips = queuedClips()
        val connection = Connection(grant = false)
        val owner = owner(clips, connection)
        try {
            assertEquals(1, connection.hello.getInt("wake_clips"))
            assertFalse(clips.isGranted)
            assertTrue(connection.reports.isEmpty())
            assertEquals(1, clips.size())
        } finally { owner.close() }
    }

    @Test fun `no wake clips, no offer`() {
        val hello = JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY))
        assertFalse(hello.has("wake_clips"))
        assertEquals(1, JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY, wakeClips = true)).getInt("wake_clips"))
    }

    private class Connection(private val grant: Boolean) : PanelAssistantTransportConnection {
        var used = false
        val inbound = Channel<String>(Channel.UNLIMITED)
        private val sent = mutableListOf<JSONObject>()
        val hello: JSONObject get() = sent.single { it.optString("type") == "panel_assistant/hello" }
        val reports: List<JSONObject> get() = sent.filter { it.optString("type") == PanelAssistantTransportProtocol.COMMAND_REPORT_WAKE_CLIP }

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            when (frame.getString("type")) {
                "panel_assistant/hello" -> inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                    .put("success", true).put("result", JSONObject()
                        .put("protocol", 5).put("session", "session")
                        .put("integration", JSONObject().put("version", "1.1.0"))
                        .put("capabilities", JSONArray())
                        .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))
                        .apply { if (grant) put("wake_clips", 1) }).toString())
                "ping" -> inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
            }
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() { inbound.close() }
    }

    private companion object {
        val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "", "")
        val IDENTITY = PanelAssistantHelloIdentity("0".repeat(64), "1.0.0-rc1", 1234)
    }
}
