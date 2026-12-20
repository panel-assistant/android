package io.panelassistant.android.http

import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.applyRequestedArea
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get as routeGet
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.commitPanelAssistantHaFacts
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class HaAreaRoutesHttpTest {
    @Test fun `a recorded HA peer reads the stated area with REST off and adopts it only after opt in`() = withArea { fixture ->
        val peer = java.net.InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 12))
        fixture.config.setHaConnection("http://127.0.0.1:9", "test-token")
        bind(fixture, area("hall", admin = false))
        activateManagedRestPolicy(fixture.config)
        val key = requireNotNull(fixture.config.restApiAuthorization().fallbackKey)
        assertTrue(fixture.config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), peer,
            fallbackKey = key.encoded.joinToString("") { "%02x".format(it) },
        ))
        testApplication {
            application { fixture.server.mount(this) { peer.hostAddress!! } }
            val read = client.get("/api/v1/config/ha-area")
            assertEquals(HttpStatusCode.OK, read.status)
            assertEquals("Hall", JSONObject(read.bodyAsText()).getJSONObject("device").getString("area_name"))
            assertEquals("", fixture.config.haArea)

            assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/config/ha-area").status)
            assertEquals("Hall", fixture.config.haArea)
        }
    }

    @Test fun `an unconfigured panel reports an unqueried registry through the production mount`() = withArea { fixture ->
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.get("/api/v1/config/ha-area")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("nosniff", response.headers["X-Content-Type-Options"])
                val expected = JSONObject(
                    "{\"areas\":[],\"device\":{\"found\":false,\"area_id\":\"\",\"area_name\":\"\"}," +
                        "\"admin\":false,\"queried\":false,\"requested\":\"\"}",
                )
                val actual = JSONObject(response.bodyAsText())
                assertEquals(expected.toString(), actual.toString())
            }
        }
    }

    @Test fun `an unavailable HA registry never clears a requested local area`() = withArea { fixture ->
        fixture.config.commitHaArea("Chosen area", userOverride = true)
        fixture.config.setHaConnection("http://127.0.0.1:9", "")
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.get("/api/v1/config/ha-area")
                assertEquals(HttpStatusCode.OK, response.status)
                val body = JSONObject(response.bodyAsText())
                assertEquals(false, body.getBoolean("queried"))
                assertEquals("Chosen area", body.getString("requested"))
                assertEquals(false, body.getJSONObject("device").getBoolean("found"))
            }
        }
        assertEquals("Chosen area", fixture.config.haArea)
        assertEquals(true, fixture.config.haAreaUserOverride)
    }

    @Test fun `the area endpoint retains production host admission`() = withArea { fixture ->
        testApplication {
            application { fixture.mount(this) }
            val response = client.get("/api/v1/config/ha-area") {
                header(HttpHeaders.Host, "elsewhere.example")
            }
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("host not allowed\n", response.bodyAsText())
        }
    }

    @Test fun `the Area Panel Assistant states is adopted without the panel reading Home Assistant`() = withArea { fixture ->
        // Nothing listens here: any registry read the panel made would fail, and the Area would not move.
        fixture.config.setHaConnection("http://127.0.0.1:9", "test-token")
        bind(fixture, area("kitchen", admin = false))
        fixture.haArea().startHaAreaConvergence()
        // The hello stated the device's Area, so the panel follows it unprompted.
        awaitArea(fixture, "Kitchen")

        // Someone moves the panel's device in Home Assistant; Panel Assistant states the new Area.
        val reply = PanelAssistantHaFactsStore.mergePush(fixture.config, "ha_area.refresh", stated(area("hall", admin = false)), "s1") { true }

        assertEquals(setOf("area"), reply)
        awaitArea(fixture, "Hall")
        assertEquals("Home Assistant's value is adopted, never recorded as a person's choice", false, fixture.config.haAreaUserOverride)
    }

    @Test fun `a refresh with no stated Area answers failed and changes nothing`() = withArea { fixture ->
        fixture.config.setHaConnection("http://127.0.0.1:9", "test-token")
        bind(fixture, area(null, admin = false))

        // An older Panel Assistant asks without the value; there is nothing the panel reads it from now.
        val reply = PanelAssistantHaFactsStore.mergePush(fixture.config, "ha_area.refresh", JSONObject(), "s1") { true }

        assertEquals(emptySet<String>(), reply)
        assertEquals("", fixture.config.haArea)
    }

    @Test fun `the owner's Area is written back to the stated device, then kept when Panel Assistant states it`() = withArea { fixture ->
        val commands = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val ha = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                // The learned connection proves its instance before a token leaves.
                routeGet("/api/panel_assistant/instance") { call.respondText("""{"instance_id":"${"c".repeat(32)}"}""") }
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    incoming.receive()
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    for (frame in incoming) {
                        val command = JSONObject((frame as Frame.Text).readText())
                        commands += command
                        val result: Any = when (command.getString("type")) {
                            "config/device_registry/update" -> JSONObject().put("id", command.getString("device_id"))
                            else -> error("unexpected HA command: ${command.getString("type")}")
                        }
                        send(Frame.Text(JSONObject().put("id", command.getInt("id")).put("type", "result")
                            .put("success", true).put("result", result).toString()))
                    }
                }
            }
        }.start(wait = false)
        try {
            val port = runBlocking { ha.engine.resolvedConnectors() }.single().port
            fixture.config.setHaConnection("http://127.0.0.1:$port", "test-token")
            fixture.config.commitHaArea("Kitchen", userOverride = true)
            bind(fixture, area(null, admin = true))
            fixture.haArea().startHaAreaConvergence()

            awaitCondition("the write-back reached Home Assistant") { commands.isNotEmpty() }
            assertEquals(
                "only the write goes to Home Assistant, on the device Panel Assistant named",
                listOf("config/device_registry/update"), commands.map { it.getString("type") },
            )
            assertEquals("panel-device", commands.single().getString("device_id"))
            assertEquals("kitchen", commands.single().getString("area_id"))

            // Home Assistant reports the move, and Panel Assistant states it: the panel keeps its Area and the
            // override no longer overrides anything.
            val reply = PanelAssistantHaFactsStore.mergePush(fixture.config, "ha_area.refresh", stated(area("kitchen", admin = true)), "s1") { true }
            assertEquals(setOf("area"), reply)
            awaitCondition("the agreeing Area clears the override") { !fixture.config.haAreaUserOverride }
            assertEquals("Kitchen", fixture.config.haArea)
            assertEquals("no second write once Home Assistant agrees", 1, commands.size)
        } finally {
            ha.stop(100, 1_000)
        }
    }

    @Test fun `facts kept from before the app started are never written back`() = withArea { fixture ->
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ha = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                routeGet("/api/panel_assistant/instance") { call.respondText("""{"instance_id":"${"c".repeat(32)}"}""") }
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    incoming.receive()
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    for (frame in incoming) commands += JSONObject((frame as Frame.Text).readText()).getString("type")
                }
            }
        }.start(wait = false)
        try {
            val port = runBlocking { ha.engine.resolvedConnectors() }.single().port
            fixture.config.setHaConnection("http://127.0.0.1:$port", "test-token")
            fixture.config.commitHaArea("Kitchen", userOverride = true)
            val route = HaConnectionRoutes.current(fixture.config)
            assertTrue(HaConnectionRoutes.learn(
                fixture.config, route, HaConnectionAdvertisement("c".repeat(32), "d".repeat(32), emptyList()), "entry-test",
            ))
            // Stored by an earlier run of the app: Home Assistant had no Area for the device then.
            assertTrue(fixture.config.commitPanelAssistantHaFacts(JSONObject()
                .put("owner", HaConnectionRoutes.ownerKey(fixture.config))
                .put("ha", JSONObject().put("device_id", "panel-device").put("area", area(null, admin = true))).toString()))
            fixture.haArea().startHaAreaConvergence()
            val reply = PanelAssistantHaFactsStore.mergePush(fixture.config, "ha_area.refresh", JSONObject(), "s1") { true }
            assertEquals(emptySet<String>(), reply)

            Thread.sleep(500)
            assertEquals("no write until Panel Assistant states the Area again", emptyList<String>(), commands.toList())
            assertEquals("Kitchen", fixture.config.haArea)
        } finally {
            ha.stop(100, 1_000)
        }
    }

    @Test fun `a write-back decided before Panel Assistant stated an Area is not sent`() = withArea { fixture ->
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ha = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                routeGet("/api/panel_assistant/instance") { call.respondText("""{"instance_id":"${"c".repeat(32)}"}""") }
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    incoming.receive()
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    for (frame in incoming) commands += JSONObject((frame as Frame.Text).readText()).getString("type")
                }
            }
        }.start(wait = false)
        try {
            val port = runBlocking { ha.engine.resolvedConnectors() }.single().port
            fixture.config.setHaConnection("http://127.0.0.1:$port", "test-token")
            // Since the decision, the first hello stated that Home Assistant has the device in Hall.
            bind(fixture, area("hall", admin = true))

            assertFalse(runBlocking { applyRequestedArea(fixture.config, "Kitchen") })
            Thread.sleep(200)
            assertEquals("Home Assistant's Area wins; nothing is written", emptyList<String>(), commands.toList())
        } finally {
            ha.stop(100, 1_000)
        }
    }

    private val noSession = HaApiSessionProvider { error("no Home Assistant session in this test") }

    private fun area(id: String?, admin: Boolean) = JSONObject()
        .put("id", id ?: JSONObject.NULL).put("name", JSONObject.NULL).put("admin", admin)
        .put("areas", JSONArray()
            .put(JSONObject().put("area_id", "kitchen").put("name", "Kitchen"))
            .put(JSONObject().put("area_id", "hall").put("name", "Hall")))

    private fun stated(area: JSONObject) = JSONObject().put("ha", JSONObject().put("area", area))

    /** The accepted hello: the learned connection, and the facts it states. */
    private fun bind(fixture: PaneldServerHttpFixture, area: JSONObject) {
        val route = HaConnectionRoutes.current(fixture.config)
        assertTrue(HaConnectionRoutes.learn(
            fixture.config, route, HaConnectionAdvertisement("c".repeat(32), "d".repeat(32), emptyList()), "entry-test",
        ))
        assertTrue(PanelAssistantHaFactsStore.replace(
            fixture.config, route, JSONObject().put("device_id", "panel-device").put("area", area), "s1",
        ))
    }

    private fun PaneldServerHttpFixture.haArea(): HaAreaRuntime =
        PaneldServer::class.java.getDeclaredField("haArea").apply { isAccessible = true }.get(server) as HaAreaRuntime

    private fun awaitArea(fixture: PaneldServerHttpFixture, expected: String) =
        awaitCondition("the panel adopts $expected") { fixture.config.haArea == expected }

    private fun awaitCondition(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting: $what" }
            Thread.sleep(10)
        }
    }

    private fun withArea(block: (PaneldServerHttpFixture) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            PaneldServerHttpFixture().use { fixture ->
                // Match the existing mount fixture: these paths need Config, not Android catalog storage.
                val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
                    isAccessible = true
                    get(null) as Unsafe
                }
                val learning = unsafe.allocateInstance(EntityLearningManager::class.java) as EntityLearningManager
                EntityLearningManager::class.java.getDeclaredField("config").apply { isAccessible = true }
                    .set(learning, fixture.config)
                fun field(name: String, value: Any) {
                    PaneldServer::class.java.getDeclaredField(name).apply { isAccessible = true }
                        .set(fixture.server, value)
                }
                field("entityLearning", learning)
                field("scope", scope)
                val mutationLock = Any()
                field("directConfigMutationLock", mutationLock)
                val runtime = HaAreaRuntime(fixture.config, scope, mutationLock) { false }
                field("haArea", runtime)
                try {
                    block(fixture)
                } finally {
                    runtime.stop()
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
