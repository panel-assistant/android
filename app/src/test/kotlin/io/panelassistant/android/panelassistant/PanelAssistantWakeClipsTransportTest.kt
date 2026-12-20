package io.panelassistant.android.panelassistant

import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionRoutes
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
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress

/** Wake clips over the real transport owner (protocol section 29): offer, grant, one report, its acknowledgement. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantWakeClipsTransportTest {
    @get:Rule val temporary = TemporaryFolder()

    private val dir by lazy { temporary.newFolder("wake-clips") }

    private fun clips(configured: HaAuthOwner = CREDENTIAL) = WakeClips(
        dir, until = { Long.MAX_VALUE }, versionCode = 7, sync = {}, configuredOwner = { HaConnectionRoutes.ownerKey(configured) },
        nanoTime = { 0L },
    )

    /** One clip queued under [recordedFor]'s grant, left as a hello that withheld the grant would leave it. */
    private fun queuedClips(recordedFor: HaAuthOwner = CREDENTIAL): WakeClips {
        val clips = clips(recordedFor).also { it.consentChanged() }
        clips.grant(true, HaConnectionRoutes.ownerKey(recordedFor))
        val tap = clips.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) = Unit })
        repeat(5) { n -> tap.onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { (n * 7 + it).toShort() }, timestampNs = n * 10_000_000L)) }
        clips.finished(requireNotNull(tap.take(WakeWordActivation("okay_nabu", "Okay Nabu", 0L, 0.95f, 0.9f))), true)
        clips.grant(false, HaConnectionRoutes.ownerKey(recordedFor))
        return clips
    }

    private var homeAssistant: HttpServer? = null
    private class Put(val token: String, val type: String?, val authorization: String?, val body: ByteArray)
    private val puts = java.util.concurrent.CopyOnWriteArrayList<Put>()

    /** Panel Assistant's blob view on a local Home Assistant: a PUT answers its receipt, or [status] when not 200. */
    private fun serveBlobs(status: Int = 200): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH) { exchange ->
                val body = exchange.requestBody.readBytes()
                puts += Put(exchange.requestURI.path.removePrefix(PanelAssistantBlobs.PATH), exchange.requestHeaders.getFirst("Content-Type"),
                    exchange.requestHeaders.getFirst("Authorization"), body)
                if (exchange.requestMethod != "PUT" || status != 200) {
                    exchange.sendResponseHeaders(if (status != 200) status else 405, -1)
                } else {
                    val receipt = JSONObject().put("size", body.size).put("sha256", WakeClips.sha256(body)).toString().toByteArray()
                    exchange.sendResponseHeaders(200, receipt.size.toLong())
                    exchange.responseBody.write(receipt)
                }
                exchange.close()
            }
            start()
        }
        homeAssistant = server
        return "http://127.0.0.1:${server.address.port}"
    }

    @After fun stopHomeAssistant() { homeAssistant?.stop(0) }

    /** The PUT runs on a real I/O thread: drain the test dispatcher until [done], within real seconds. */
    private fun TestScope.awaitReal(what: String, done: () -> Boolean) {
        repeat(500) {
            runCurrent()
            if (done()) return
            Thread.sleep(10)
        }
        fail("timed out waiting for $what")
    }

    private fun TestScope.owner(
        clips: WakeClips?,
        connection: Connection,
        credential: HaAuthOwner = CREDENTIAL,
        baseUrl: String = "https://ha.example",
    ) = PanelAssistantTransportOwner(
        scope = backgroundScope,
        auth = HaApiSessionProvider { HaApiSession(baseUrl, "access", owner = credential) },
        connector = PanelAssistantTransportConnector { _, _ -> connection.takeIf { !it.used }?.also { it.used = true } ?: throw IOException("offline") },
        workerDispatcher = StandardTestDispatcher(testScheduler),
        monotonicMillis = { testScheduler.currentTime },
        jitter = { 0 },
        observeForHello = { true },
        log = {},
        wakeClips = clips,
    ).also {
        it.replaceDemand(PanelAssistantTransportDemand(credential, IDENTITY))
        runCurrent()
    }

    private fun Connection.answer(report: JSONObject, result: JSONObject) = inbound.trySend(JSONObject()
        .put("id", report.getLong("id")).put("type", "result").put("success", true)
        .put("result", result.put("clip", report.getString("clip"))).toString())

    @Test fun `the WAV goes by PUT to the slot Panel Assistant opens, never in a frame, and the confirmed clip is deleted`() = runTest {
        val clips = queuedClips()
        val wav = dir.listFiles()!!.single { it.name.endsWith(".wav") }
        val audio = wav.readBytes()
        val connection = Connection(grant = true)
        val owner = owner(clips, connection, baseUrl = serveBlobs())
        try {
            val offer = connection.reports.single()
            assertFalse("no audio in the report", offer.has("wav"))
            assertEquals(WakeClips.sha256(audio), offer.getString("sha256"))
            assertEquals(audio.size, offer.getInt("bytes"))
            assertFalse(offer.has("upload"))
            connection.answer(offer, JSONObject().put("upload", PanelAssistantBlobs.PATH + TOKEN))
            awaitReal("the confirming report") { connection.reports.size == 2 }
            val put = puts.single()
            assertEquals(TOKEN, put.token)
            assertEquals("audio/wav", put.type)
            assertEquals("Bearer access", put.authorization)
            assertArrayEquals(audio, put.body)
            val confirm = connection.reports[1]
            assertEquals(PanelAssistantBlobs.PATH + TOKEN, confirm.getString("upload"))
            assertEquals(offer.getString("clip"), confirm.getString("clip"))
            assertEquals(offer.getString("sha256"), confirm.getString("sha256"))
            assertEquals(1, clips.size())
            connection.answer(confirm, JSONObject().put("stored", true))
            runCurrent()
            assertEquals(0, clips.size())
            assertFalse(wav.exists())
            assertTrue("no frame ever carried audio", connection.sent.none { it.has("wav") })
        } finally { owner.close() }
    }

    @Test fun `a failed PUT keeps the clip and sends no confirming report`() = runTest {
        val clips = queuedClips()
        val connection = Connection(grant = true)
        val owner = owner(clips, connection, baseUrl = serveBlobs(status = 500))
        try {
            connection.answer(connection.reports.single(), JSONObject().put("upload", PanelAssistantBlobs.PATH + TOKEN))
            awaitReal("the PUT to end") { clips.deadline() != null }
            assertEquals(1, puts.size)
            assertEquals(1, connection.reports.size)
            assertEquals(1, clips.size())
        } finally { owner.close() }
    }

    @Test fun `a hello from another Home Assistant owner sends none of the first owner's clips and deletes them`() = runTest {
        val clips = queuedClips(recordedFor = CREDENTIAL)
        assertEquals(2, dir.list()!!.size)
        val connection = Connection(grant = true)
        val owner = owner(clips, connection, credential = OTHER_CREDENTIAL)
        try {
            assertTrue(clips.isGranted)
            assertTrue("nothing recorded under the first owner is sent", connection.reports.isEmpty())
            assertEquals(0, clips.size())
            assertEquals(emptyList<String>(), dir.list()!!.toList())
        } finally { owner.close() }
    }

    @Test fun `a reconnect as the same owner after a restart keeps the queue and sends it`() = runTest {
        queuedClips(recordedFor = CREDENTIAL)
        val restarted = clips()
        val connection = Connection(grant = true)
        val owner = owner(restarted, connection, credential = CREDENTIAL)
        try {
            assertEquals(1, connection.reports.size)
            assertEquals(1, restarted.size())
        } finally { owner.close() }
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
        val sent = mutableListOf<JSONObject>()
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
        val OTHER_CREDENTIAL = HaAuthOwner("https://ha.example", "another-refresh", "", "")
        const val TOKEN = "u4lbZp1y6wVKw3ZQx7_3iA"
        val IDENTITY = PanelAssistantHelloIdentity("0".repeat(64), "1.0.0-rc1", 1234)
    }
}
