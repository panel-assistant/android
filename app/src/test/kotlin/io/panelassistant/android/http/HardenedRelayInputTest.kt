package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantManagement
import io.panelassistant.android.panelassistant.PanelAssistantManagementRequests
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HardenedRelayInputTest {
    private companion object {
        const val SESSION = "relay-session"
        const val LAN_PEER = "192.168.50.20"
        const val CAPTURE_TOKEN = "relay-capture-0001"
        val SCREENSHOT = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
    }

    @Test fun `an authenticated relayed tap reaches the input backend with REST off`() = rig {
        val answer = relayed("input", tapArgs(11, 22, capture = false))
        assertEquals("applied", answer.getString("outcome"), answer.toString())
        assertEquals(202, answer.getInt("status"), answer.toString())
        settle()
        assertEquals(listOf(11 to 22), taps)
        assertEquals(0, captures.get())
    }

    @Test fun `an authenticated relayed tap and capture reaches both backends with REST off`() {
        val uploaded = CopyOnWriteArrayList<ByteArray>()
        val homeAssistant = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH + CAPTURE_TOKEN) { exchange ->
                try {
                    if (exchange.requestMethod != "PUT") {
                        exchange.sendResponseHeaders(405, -1)
                    } else {
                        val bytes = exchange.requestBody.use { it.readBytes() }
                        uploaded += bytes
                        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                            "%02x".format(it)
                        }
                        val receipt = JSONObject().put("size", bytes.size).put("sha256", hash)
                            .toString().toByteArray()
                        exchange.sendResponseHeaders(200, receipt.size.toLong())
                        exchange.responseBody.use { it.write(receipt) }
                    }
                } finally {
                    exchange.close()
                }
            }
            start()
        }
        try {
            val auth = HaApiSessionProvider { HaApiSession("http://127.0.0.1:${homeAssistant.address.port}", "token") }
            rig(blobs = PanelAssistantBlobs(auth)) {
                val answer = relayed("input", tapArgs(33, 44, capture = true).put("blob_token", CAPTURE_TOKEN))
                assertEquals("applied", answer.getString("outcome"), answer.toString())
                assertEquals(200, answer.getInt("status"), answer.toString())
                val blob = answer.getJSONObject("result").getJSONObject("blob")
                assertEquals("image/png", blob.getString("type"))
                assertEquals(PanelAssistantBlobs.PATH + CAPTURE_TOKEN, blob.getString("url"))
                assertEquals(listOf(33 to 44), taps)
                assertEquals(1, captures.get())
                assertEquals(SCREENSHOT.toList(), uploaded.single().toList())
            }
        } finally {
            homeAssistant.stop(0)
        }
    }

    @Test fun `software on the panel still taps over HTTP and its page socket with REST off`() = rig {
        val plain = http(11, 22, capture = false)
        assertEquals(HttpStatusCode.Accepted, plain.status, plain.bodyAsText())
        settle()
        assertEquals(listOf(11 to 22), taps)
        val captured = http(33, 44, capture = true)
        assertEquals(HttpStatusCode.OK, captured.status, captured.bodyAsText())
        assertEquals(listOf(11 to 22, 33 to 44), taps)
        assertEquals(1, captures.get())
        val socket = socket("input", tapArgs(55, 66, capture = false))
        assertEquals("applied", socket.getString("outcome"), socket.toString())
        settle()
        assertEquals(listOf(11 to 22, 33 to 44, 55 to 66), taps)
    }

    @Test fun `a combined LAN config write needs REST opt-in and then persists both changes without approval`() =
        withFullReadServer { config, fixture ->
            assertTrue(config.applyBatch {
                config.setKeepAwake(true)
                config.edit { putBoolean("device_local_hardened_security", true) }
            })
            activateManagedRestPolicy(config)
            val broker = LocalApprovalBroker.instance
            val before = broker.pending().map { it.id }.toSet()
            try {
                testApplication {
                    application {
                        intercept(ApplicationCallPipeline.Setup) {
                            context.mutableOriginConnectionPoint.remoteAddress = LAN_PEER
                        }
                        fixture.server.mount(this) { LAN_PEER }
                    }
                    suspend fun submit() = client.post("/api/v1/config") {
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(
                            JSONObject().put("keep_awake", false)
                                .put("tame_vendor_packages", "com.example.vendor").toString(),
                        )
                    }

                    val blocked = submit()
                    assertEquals(HttpStatusCode.Forbidden, blocked.status, blocked.bodyAsText())
                    assertEquals("rest_api_off", JSONObject(blocked.bodyAsText()).getString("error"))
                    assertTrue(config.keepAwake)
                    assertEquals(emptyList(), config.tameVendorPackages)
                    assertEquals(before, broker.pending().map { it.id }.toSet())

                    assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
                    val saved = submit()
                    assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
                    assertEquals(false, config.keepAwake)
                    assertEquals(listOf("com.example.vendor"), config.tameVendorPackages)
                    assertEquals(before, broker.pending().map { it.id }.toSet())
                }
            } finally {
                broker.pending().filter { it.id !in before }.forEach { broker.deny(it.id) }
            }
        }

    @Test fun `an authenticated relayed administrator still changes power safety and vendor packages`() =
        withFullReadServer { config, fixture ->
            assertTrue(config.applyBatch {
                config.setKeepAwake(true)
                config.edit { putBoolean("device_local_hardened_security", true) }
            })
            val broker = LocalApprovalBroker.instance
            val before = broker.pending().map { it.id }.toSet()
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val requests = relaySession(fixture, scope)
            try {
                testApplication {
                    application { fixture.mount(this) }
                    startApplication()
                    val both = relayed(
                        requests, "settings",
                        JSONObject().put("keep_awake", "false").put("tame_vendor_packages", "com.example.vendor"),
                    )
                    assertEquals("applied", both.getString("outcome"), both.toString())
                    assertEquals(false, config.keepAwake)
                    assertEquals(listOf("com.example.vendor"), config.tameVendorPackages)
                    assertEquals(before, broker.pending().map { it.id }.toSet())
                }
            } finally {
                requests.close()
                scope.cancel()
                broker.pending().filter { it.id !in before }.forEach { broker.deny(it.id) }
            }
        }

    private class Rig(
        private val test: ApplicationTestBuilder,
        private val requests: PanelAssistantManagementRequests,
        private val volume: Semaphore,
        val taps: List<Pair<Int, Int>>,
        val captures: AtomicInteger,
    ) {
        fun tapArgs(x: Int, y: Int, capture: Boolean): JSONObject =
            JSONObject().put("x", x).put("y", y).apply { if (capture) put("capture", "1") }

        /** The production caller: a `manage` event of the Panel Assistant session that names the browser's user. */
        fun relayed(op: String, args: JSONObject): JSONObject = relayed(requests, op, args)

        suspend fun http(x: Int, y: Int, capture: Boolean): HttpResponse =
            test.client.submitForm("/api/v1/input", Parameters.build {
                append("x", "$x"); append("y", "$y"); if (capture) append("capture", "1")
            })

        /** One request over the page socket, from the address the test engine connects from: loopback. */
        suspend fun socket(op: String, args: JSONObject): JSONObject {
            var answer: JSONObject? = null
            test.createClient { install(WebSockets) }.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "socket-1").put("op", op).put("args", args).toString()))
                answer = withTimeout(20_000) {
                    var frame: JSONObject
                    do frame = JSONObject((incoming.receive() as Frame.Text).readText())
                    while (frame.optString("command_id") != "socket-1" || frame.optBoolean("interim"))
                    frame
                }
            }
            return checkNotNull(answer)
        }

        /**
         * Wait until every tap admitted so far has run: the control queue runs its keys in admission order, so a
         * volume step admitted now runs after any tap already queued.
         */
        suspend fun settle() {
            val step = test.client.submitForm("/api/v1/action", Parameters.build { append("a", "volup") })
            assertEquals(HttpStatusCode.Accepted, step.status, step.bodyAsText())
            assertTrue(volume.tryAcquire(20, TimeUnit.SECONDS), "the control queue never reached the volume step")
        }
    }

    private fun rig(blobs: PanelAssistantBlobs? = null, block: suspend Rig.() -> Unit) {
        PaneldServerHttpFixture().use { fixture ->
            val taps = CopyOnWriteArrayList<Pair<Int, Int>>()
            val captures = AtomicInteger()
            val volume = Semaphore(0)
            val accessibility = object : AccessibilityActions {
                override fun back() = false
                override fun recents() = false
                override fun tap(x: Int, y: Int): Boolean { taps += x to y; return true }
                override fun canScreenshot() = true
                override fun screenshot(timeoutMs: Long): ByteArray {
                    captures.incrementAndGet()
                    return SCREENSHOT
                }
            }
            val owner = RemoteControlRoutes(
                fixture.config,
                InteractiveController(
                    canSu = false,
                    root = FakeRootShell(available = false, runResult = false),
                    daemon = FakeDaemon(available = false),
                    accessibility = accessibility,
                ),
                SystemController(FakeSystemEnv(), FakeRootShell(), FakeDaemon(), isDeviceSecure = { false }),
                stepVolume = { volume.release() }, stopping = { false }, cacheScreenshot = { null },
            )
            PaneldServer::class.java.getDeclaredField("remoteControlRoutes").apply { isAccessible = true }.set(fixture.server, owner)
            fixture.config.edit { putBoolean("device_local_hardened_security", true) }
            activateManagedRestPolicy(fixture.config)
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val requests = relaySession(fixture, scope, blobs)
            try {
                testApplication {
                    application { fixture.mount(this) }
                    startApplication()
                    Rig(this, requests, volume, taps, captures).block()
                }
            } finally {
                requests.close()
                scope.cancel()
                owner.closeAndJoin(1_000)
            }
        }
    }

    /** The session's own request handling over the fixture's production operations table. */
    private fun relaySession(
        fixture: PaneldServerHttpFixture,
        scope: CoroutineScope,
        blobs: PanelAssistantBlobs? = null,
    ) = PanelAssistantManagementRequests(
        scope,
        PanelAssistantManagement.of({ error("unused") }, { _, _ -> error("unused") }, { fixture.door }, blobs),
        PanelAssistantSession(5, SESSION, listOf("management", "ui_subscribe", "ui_bundle"), "1.0.0"),
        { System.nanoTime() / 1_000_000 },
    )
}

private val relayedCommandIds = AtomicInteger()

/** Send one relayed `manage` event as Panel Assistant frames it, and return the session's first answer to it. */
private fun relayed(requests: PanelAssistantManagementRequests, op: String, args: JSONObject): JSONObject {
    val id = "relayed-${relayedCommandIds.incrementAndGet()}"
    val event = JSONObject().put("kind", "manage").put("command_id", id).put("op", op).put("args", args)
        .put("session", "relay-session")
        .put("origin", JSONObject().put("user", "0123456789abcdef0123456789abcdef").put("connection", "relay-1"))
    val frame = JSONObject().put("id", 1).put("type", "event").put("event", event)
    requests.onRequest(PanelAssistantTransportProtocol.sessionEvent(frame, 1L) as PanelAssistantSessionEvent.Manage)
    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
    while (System.nanoTime() < until) {
        val answer = requests.next(2L)?.let(::JSONObject)
        if (answer == null) Thread.sleep(5)
        else if (answer.optString("command_id") == id) return answer
    }
    error("no answer to relayed $op")
}
