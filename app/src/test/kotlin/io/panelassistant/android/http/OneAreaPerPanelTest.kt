package io.panelassistant.android.http

import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.autoSleep
import io.panelassistant.android.bindAcceptedHello
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haUrl
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.panelassistant.PanelAssistantManagement
import io.panelassistant.android.panelassistant.PanelAssistantPresenceStated
import io.panelassistant.android.panelassistant.PanelAssistantSessionRequests
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnector
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaExactEntityStreamOwner
import io.panelassistant.android.sensors.HaExactEntityStreamTransport
import io.panelassistant.android.sensors.HaPresenceChosenSources
import io.panelassistant.android.sensors.HaPresenceSourceManager
import io.panelassistant.android.presenceHaSources
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setPresenceHaSources
import io.panelassistant.android.stableOwner
import io.panelassistant.android.storeStatedPush
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A panel has one Area, its device's in Home Assistant. Every case saves through the panel's own settings route and
 * its real Panel Assistant session; [Home] stands for Panel Assistant and the device registry behind it.
 */
class OneAreaPerPanelTest {
    @Test fun `choosing another Area moves the panel's device, without an administrator account`() = rig(Home("office")) {
        val saved = choose("Kitchen")

        assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
        assertEquals("kitchen", home.area)
        assertEquals("the reply already shows the Area Home Assistant stated", "Kitchen", settings().getString("ha_area"))
        assertFalse("no override exists to show", JSONObject(client.get("/api/v1/config").bodyAsText()).has("ha_area_user_override"))
        val area = area()
        assertEquals("Kitchen", area.getString("requested"))
        assertTrue(area.getBoolean("editable"))
        assertTrue("Auto-sleep hears of the new Area", adoptions.get() >= 2)
    }

    @Test fun `the last of two choices to reach Home Assistant wins`() = rig(Home("office")) {
        assertEquals(HttpStatusCode.OK, choose("Kitchen").status)
        assertEquals(HttpStatusCode.OK, choose("Hall").status)
        assertEquals("hall", home.area)
        assertEquals("Hall", config.haArea)
    }

    @Test fun `choosing no Area clears it in Home Assistant`() = rig(Home("office")) {
        assertEquals(HttpStatusCode.OK, choose("").status)
        assertEquals(null, home.area)
        assertEquals("", config.haArea)
        assertEquals(listOf<String?>(null), home.moves)
    }

    @Test fun `an Area deleted meanwhile is refused, and the list no longer offers it`() = rig(Home("office")) {
        home.areas.remove("kitchen") // Deleted in Home Assistant; this panel has not heard yet.
        val refused = choose("Kitchen")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("ha-area-refused", JSONObject(refused.bodyAsText()).getString("error"))
        assertEquals("office", home.area)
        assertEquals("Office", config.haArea)

        home.stateArea()
        await("the new list") { areaNames() == listOf("Office", "Hall") }
        assertEquals(HttpStatusCode.Conflict, choose("Kitchen").status)
        assertEquals("an Area the list does not hold is never sent", 1, home.moves.size)
    }

    @Test fun `a disconnected panel refuses the change and stores nothing for later`() = rig(Home("office")) {
        home.online = false
        await("the lost session") { !area().getBoolean("editable") }

        val refused = choose("Kitchen", "friendly_name" to "Renamed")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("Office", config.haArea)
        assertEquals("nothing else in the refused save is stored", "Contract panel", config.friendlyName)

        home.online = true
        await("the next session") { area().getBoolean("editable") }
        assertEquals("office", home.area)
        assertEquals(emptyList<String?>(), home.moves)
    }

    @Test fun `an Area beside another Home Assistant's address is refused, and moves no device`() = rig(Home("office")) {
        val refused = choose("Kitchen", "ha_url" to "http://127.0.0.2:9")
        assertEquals(refused.bodyAsText(), HttpStatusCode.Conflict, refused.status)
        assertEquals("ha-area-connection-change", JSONObject(refused.bodyAsText()).getString("error"))
        assertEquals(emptyList<String?>(), home.moves)
        assertEquals("http://127.0.0.1:9", config.haUrl)

        // The same Home Assistant spelled another way is no move.
        assertEquals(HttpStatusCode.OK, choose("Kitchen", "ha_url" to "http://127.0.0.1:9/").status)
        assertEquals("kitchen", home.area)
    }

    @Test fun `Auto-sleep is judged by the Area chosen beside it`() = rig(Home("office")) {
        val autoSleep = arrayOf("auto_sleep" to "true", "presence_mode" to "home_assistant")
        val refused = choose("", *autoSleep)
        assertEquals(refused.bodyAsText(), HttpStatusCode.Conflict, refused.status)
        assertEquals("auto-sleep-area-required", JSONObject(refused.bodyAsText()).getString("error"))
        assertEquals("a refused save moves nothing", emptyList<String?>(), home.moves)
        assertFalse(config.autoSleep)

        assertTrue(config.setPresenceHaSources(listOf("binary_sensor.kitchen_motion")))
        val saved = choose("", *autoSleep)
        assertEquals("sensors chosen one by one need no Area", HttpStatusCode.OK, saved.status)
        assertEquals(null, home.area)
    }

    @Test fun `a panel without an Area can take one and Auto-sleep in one save`() = rig(Home(null)) {
        val saved = choose("Kitchen", "auto_sleep" to "true", "presence_mode" to "home_assistant")
        assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
        assertEquals("kitchen", home.area)
    }

    @Test fun `a Panel Assistant without the command is never sent one`() = rig(Home("office", supportsMove = false)) {
        assertFalse(area().getBoolean("editable"))
        assertEquals(HttpStatusCode.Conflict, choose("Kitchen").status)
        assertEquals("Office", config.haArea)
        assertEquals(emptyList<String?>(), home.moves)
    }

    @Test fun `an override from an earlier version gives way to Home Assistant's Area`() =
        rig(Home("office"), before = { it.legacyOverride("Kitchen") }) {
            await("Home Assistant's Area") { config.haArea == "Office" }
            assertEquals("an update never moves a device", emptyList<String?>(), home.moves)
            home.area = null
            home.stateArea()
            await("the cleared Area") { config.haArea == "" }
            assertEquals("the dropped override is not kept for later", emptyList<String?>(), home.moves)
        }

    @Test fun `an earlier choice Home Assistant never had is sent once, and an owner who clears it keeps it cleared`() =
        rig(Home(null), before = { it.legacyOverride("Kitchen") }) {
            await("the choice in Home Assistant") { home.area == "kitchen" && config.haArea == "Kitchen" }
            // This Home states the move from another thread: cleared sooner, that statement could arrive after the clearing.
            await("one Area") { area().getJSONObject("device").getString("area_name") == "Kitchen" }
            home.area = null
            home.stateArea()
            await("the cleared Area") { config.haArea == "" }
            home.reconnect()
            await("the next session") { home.sessions.get() == 2 && area().getBoolean("editable") }
            assertEquals(null, home.area)
            assertEquals(listOf<String?>("kitchen"), home.moves)
        }

    @Test fun `an unsent choice survives a session that ends before Home Assistant answers`() =
        rig(Home(null).apply { endSessionOnMove = true }, before = { it.legacyOverride("Kitchen") }) {
            await("the choice in Home Assistant") { home.area == "kitchen" && config.haArea == "Kitchen" }
            assertEquals("asked again on the next session", listOf<String?>("kitchen", "kitchen"), home.moves)
        }

    @Test fun `an Area chosen before the panel is added reaches Home Assistant`() =
        rig(Home(null, hasDevice = false).apply { online = false }, connected = false) {
            assertTrue("nothing to move yet, so the choice is free", area().getBoolean("editable"))
            assertEquals(HttpStatusCode.OK, choose("Kitchen").status)

            home.online = true
            await("the first session") { area().getBoolean("queried") }
            assertEquals("no device yet, so 'no Area' is not an answer", "Kitchen", config.haArea)
            assertEquals(emptyList<String?>(), home.moves)

            home.hasDevice = true
            home.stateFacts()
            await("the choice in Home Assistant") { home.area == "kitchen" }
            await("one Area") { area().getJSONObject("device").getString("area_name") == "Kitchen" }
            assertEquals("Kitchen", config.haArea)
        }

    @Test fun `an imported configuration never moves the device`() = rig(Home("office")) {
        val imported = client.post("/api/v1/config/import") {
            setBody(ConfigBundle.fromValues(mapOf("ha_area" to "Kitchen", "friendly_name" to "Imported")).serialize())
        }
        assertTrue(imported.bodyAsText(), imported.status.value in 200..299)
        assertEquals("Imported", config.friendlyName)
        assertEquals("Office", config.haArea)
        home.reconnect()
        await("the next session") { home.sessions.get() == 2 && area().getBoolean("editable") }
        assertEquals(emptyList<String?>(), home.moves)
        assertEquals("office", home.area)
    }

    private class Rig(val config: Config, val home: Home, val adoptions: AtomicInteger, val client: HttpClient) {
        suspend fun choose(area: String, vararg beside: Pair<String, String>): HttpResponse =
            client.submitForm("/api/v1/config", Parameters.build {
                append("ha_area", area)
                beside.forEach { (key, value) -> append(key, value) }
            }) { accept(ContentType.Application.Json) }

        suspend fun area() = JSONObject(client.get("/api/v1/config/ha-area").bodyAsText())
        suspend fun areaNames() = area().getJSONArray("areas").let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it).getString("name") }
        }
        suspend fun settings(): JSONObject = JSONObject(client.get("/api/v1/config").bodyAsText()).getJSONObject("settings")

        suspend fun await(what: String, condition: suspend () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < deadline) { "timed out waiting for $what: area=${config.haArea}, home=${home.area}, moves=${home.moves}" }
                kotlinx.coroutines.delay(10)
            }
        }
    }

    /** What an app before this one stored for an Area a person chose. */
    private fun Config.legacyOverride(area: String) = assertTrue(durableCommit {
        putString("ha_area", area)
        putBoolean("device_local_ha_area_user_override", true)
    })

    private fun rig(home: Home, before: (Config) -> Unit = {}, connected: Boolean = true, block: suspend Rig.() -> Unit) =
        withFullReadServer { config, fixture ->
            config.setHaConnection("http://127.0.0.1:9", "token")
            before(config)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val adoptions = AtomicInteger()
            val requests = PanelAssistantSessionRequests(offer = { null })
            val runtime = HaAreaRuntime(config, scope, requests, { adoptions.incrementAndGet() }) { false }
            fixtureSetField(fixture.server, "haArea", runtime)
            fixtureSetField(fixture.server, "stopping", false)
            val credential = config.haAuthSnapshot().stableOwner()
            val auth = object : HaApiSessionProvider {
                override fun resolve(force: Boolean) =
                    HaApiSession("http://127.0.0.1:9", "token", owner = credential, route = HaConnectionRoutes.current(config))
                override fun isCurrent(route: HaConnectionRoute) = HaConnectionRoutes.isCurrent(config, route)
            }
            val presence = HaPresenceSourceManager(
                HaExactEntityStreamOwner(scope, auth, object : HaExactEntityStreamTransport {
                    override suspend fun subscribe(baseUrl: String, accessToken: String, entityIds: Set<String>) = error("no sensor is read")
                    override suspend fun state(baseUrl: String, accessToken: String, entityId: String) = error("no sensor is read")
                }),
                offerAggregate = { true },
                stated = { PanelAssistantPresenceStated.Pending },
                auth = auth,
                areaFacts = { PanelAssistantHaFactsStore.read(config)?.area },
                chosenSources = object : HaPresenceChosenSources {
                    override fun chosen() = config.presenceHaSources()
                    override fun setChosen(entityIds: List<String>) = config.setPresenceHaSources(entityIds)
                },
            )
            fixtureSetField(fixture.server, "autoSleepHttpApi", object : AutoSleepHttpApi by AutoSleepHttpApi.UNAVAILABLE {
                override suspend fun prerequisite(chosenArea: String?) = presence.prerequisite(chosenArea)
            })
            val owner = PanelAssistantTransportOwner(
                scope = scope,
                auth = auth,
                connector = home,
                monotonicMillis = { System.nanoTime() / 1_000_000L },
                jitter = { 20L },
                observeForHello = { true },
                // The hello's Area is heard well before the session takes requests, as on a slow panel.
                onConnection = { source, accepted, _ -> bindAcceptedHello(config, source.route, accepted).also { Thread.sleep(100) } },
                management = PanelAssistantManagement.of(
                    { error("snapshot") }, { _, _ -> null },
                    haFacts = { op, args, session, admit -> storeStatedPush(config, op, args, session, admit) },
                ),
                requests = requests,
            )
            try {
                testApplication {
                    application { fixture.mount(this) }
                    val rig = Rig(config, home, adoptions, client)
                    runtime.startHaAreaConvergence()
                    owner.replaceDemand(PanelAssistantTransportDemand(
                        credential, PanelAssistantHelloIdentity(did = "0".repeat(64), appVersion = "1.1.0", appVersionCode = 2660),
                    ))
                    if (connected) rig.await("the first session") {
                        rig.area().let { it.getBoolean("queried") && it.getBoolean("editable") == home.supportsMove } &&
                            (home.area == null || config.haArea == home.areas[home.area])
                    }
                    rig.block()
                }
            } finally {
                owner.close()
                runtime.stop()
                scope.cancel()
            }
        }

    /** Panel Assistant and Home Assistant's registries, for one panel whose account is not an administrator. */
    private class Home(
        @Volatile var area: String?,
        val supportsMove: Boolean = true,
        @Volatile var hasDevice: Boolean = true,
    ) : PanelAssistantTransportConnector {
        val areas = java.util.Collections.synchronizedMap(linkedMapOf("office" to "Office", "kitchen" to "Kitchen", "hall" to "Hall"))
        /** Every Area this panel asked for, in order. */
        val moves = CopyOnWriteArrayList<String?>()
        val sessions = AtomicInteger()
        @Volatile var endSessionOnMove = false
        @Volatile private var connection: Socket? = null
        @Volatile var online = true
            set(value) {
                field = value
                if (!value) reconnect()
            }

        fun reconnect() { connection?.inbound?.close() }

        /** What Panel Assistant pushes when the registries change. */
        fun stateArea() = push("ha_area.refresh", JSONObject().put("area", areaJson()))
        fun stateFacts() = push("ha_facts.update", facts())

        override suspend fun connect(baseUrl: String, accessToken: String): PanelAssistantTransportConnection {
            if (!online) throw IOException("Home Assistant is off")
            return Socket().also { connection = it }
        }

        private fun areaJson() = JSONObject().put("id", area ?: JSONObject.NULL).put("name", areas[area] ?: JSONObject.NULL)
            .put("admin", false)
            .put("areas", JSONArray(areas.map { (id, name) -> JSONObject().put("area_id", id).put("name", name) }))

        private fun facts() = JSONObject().put("area", areaJson()).apply { if (hasDevice) put("device_id", "panel-device") }

        private fun push(op: String, ha: JSONObject) {
            val socket = requireNotNull(connection)
            socket.inbound.trySend(JSONObject().put("id", socket.hello).put("type", "event").put("event", JSONObject()
                .put("kind", "manage").put("command_id", java.util.UUID.randomUUID().toString().replace("-", ""))
                .put("session", socket.token).put("op", op).put("deadline_ms", 10_000)
                .put("args", JSONObject().put("ha", ha))).toString())
        }

        private inner class Socket : PanelAssistantTransportConnection {
            val inbound = Channel<String>(Channel.UNLIMITED)
            val token = "session-${sessions.get() + 1}"
            @Volatile var hello = 0L

            override suspend fun send(text: String) {
                val frame = JSONObject(text)
                val id = frame.getLong("id")
                fun answer(reply: JSONObject) { inbound.trySend(reply.put("id", id).put("type", "result").toString()) }
                fun ok(result: JSONObject = JSONObject()) = answer(JSONObject().put("success", true).put("result", result))
                when (frame.getString("type")) {
                    "panel_assistant/hello" -> {
                        hello = id
                        sessions.incrementAndGet()
                        ok(JSONObject().put("protocol", 5).put("session", token).put("entry_id", "entry-test")
                            .put("capabilities", JSONArray(listOf("management")))
                            .put("integration", JSONObject().put("version", "1.1.0"))
                            .put("connection", JSONObject().put("instance_id", "a".repeat(32)).put("user_id", "b".repeat(32)).put("urls", JSONArray()))
                            .put("ha", facts())
                            .apply { if (supportsMove) put("area_command", true) })
                    }
                    "panel_assistant/area" -> {
                        val asked = if (frame.isNull("area_id")) null else frame.getString("area_id")
                        moves += asked
                        when {
                            endSessionOnMove -> { endSessionOnMove = false; inbound.close() }
                            asked != null && asked !in areas -> answer(JSONObject().put("success", false)
                                .put("error", JSONObject().put("code", "invalid_value").put("message", "unknown area")))
                            else -> { area = asked; ok(); stateArea() }
                        }
                    }
                    "ping" -> inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
                    else -> ok()
                }
            }

            override suspend fun receive(timeoutMs: Long): String? =
                withTimeoutOrNull(timeoutMs) { inbound.receiveCatching().getOrNull() ?: throw IOException("closed") }

            override suspend fun close() { inbound.close() }
        }
    }
}
