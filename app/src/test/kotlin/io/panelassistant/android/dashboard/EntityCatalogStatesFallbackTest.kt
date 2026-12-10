package io.panelassistant.android.dashboard

import android.content.SharedPreferences
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The entity catalogue read the scan makes, against a stand-in Home Assistant. Home Assistant answers
 * `GET /api/states` with HTTP 500 when one entity's attributes cannot be serialised, while its WebSocket
 * `get_states` leaves that entity out and answers; the scan must then still have a catalogue.
 */
class EntityCatalogStatesFallbackTest {
    private val statesJson = """[{"entity_id":"light.kitchen","state":"on","attributes":{"friendly_name":"Kitchen","big":[1,2,3]}},""" +
        """{"entity_id":"sensor.power","state":"412","attributes":{}}]"""

    private class StandIn(val restStatus: HttpStatusCode, val socketReply: (Int) -> String) {
        val commands = ConcurrentLinkedQueue<String>()
        val restCalls = ConcurrentLinkedQueue<String>()
    }

    private fun withStandIn(standIn: StandIn, restBody: String, block: suspend (Config) -> Unit) = runBlocking {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("/api/panel_assistant/instance") { call.respondText("""{"instance_id":"${"c".repeat(32)}"}""") }
                get("/api/states") {
                    standIn.restCalls.add("states")
                    if (standIn.restStatus == HttpStatusCode.OK) call.respondText(restBody)
                    else call.respondText("500 Internal Server Error\n\nServer got itself in trouble", status = standIn.restStatus)
                }
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    assertEquals("auth", JSONObject((incoming.receive() as Frame.Text).readText()).getString("type"))
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    for (frame in incoming) {
                        val command = JSONObject((frame as Frame.Text).readText())
                        standIn.commands.add(command.getString("type"))
                        // An unrelated message first: the reply is found by its id, not by arriving next.
                        send(Frame.Text("""{"id":999,"type":"event","event":{"a":{"x.y":{"s":"on"}}}}"""))
                        send(Frame.Text(standIn.socketReply(command.getInt("id"))))
                    }
                }
            }
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val config = Config(prefs("http://127.0.0.1:$port"))
            assertTrue(HaConnectionRoutes.learn(
                config, HaConnectionRoutes.current(config),
                HaConnectionAdvertisement("c".repeat(32), "d".repeat(32), emptyList()), "entry-test",
            ))
            block(config)
        } finally {
            server.stop(100, 1_000)
        }
    }

    private suspend fun fetch(config: Config): HaCatalogStates {
        val route = HaConnectionRoutes.current(config)
        return fetchHaCatalogStates(config, route.url, "test-token", route)
    }

    @Test fun `a server error on api states reads the catalogue over the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError) { id ->
            """{"id":$id,"type":"result","success":true,"result":$statesJson}"""
        }
        withStandIn(standIn, restBody = "") { config ->
            val states = fetch(config)
            assertEquals(listOf("light.kitchen", "sensor.power"), states.rows.map { it.entityId })
            assertEquals("Kitchen", states.rows.first().friendlyName)
            assertEquals(500, states.restFailure?.status)
            assertEquals(listOf("get_states"), standIn.commands.toList())
            val notice = statesFallbackNotice(checkNotNull(states.restFailure))
            assertTrue(notice, notice.contains("HTTP 500 Internal Server Error"))
            assertTrue(notice, notice.contains("Unable to serialize to JSON"))
        }
    }

    @Test fun `a refused credential is not retried over the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.Unauthorized) { error("no WebSocket command expected") }
        withStandIn(standIn, restBody = "") { config ->
            try {
                fetch(config)
                fail("a 401 must fail the read")
            } catch (failure: HaStatesHttpFailure) {
                assertEquals(401, failure.status)
                // The bootstrap hold reads this wording to show the sign-in problem.
                assertEquals(EntityBootstrapProblem.AUTHENTICATION, classifyEntityBootstrapProblem("degraded", failure.message!!))
            }
            assertTrue(standIn.commands.isEmpty())
        }
    }

    @Test fun `when both reads fail the error names both of Home Assistant's answers`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError) { id ->
            """{"id":$id,"type":"result","success":false,"error":{"code":"unknown_error","message":"Unknown error"}}"""
        }
        withStandIn(standIn, restBody = "") { config ->
            try {
                fetch(config)
                fail("both reads failed")
            } catch (failure: IllegalStateException) {
                val message = failure.message.orEmpty()
                assertTrue(message, message.contains("states request failed: HTTP 500"))
                assertTrue(message, message.contains("WebSocket get_states"))
                assertTrue(message, message.contains("Unknown error"))
            }
        }
    }

    @Test fun `a healthy api states never opens the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.OK) { error("no WebSocket command expected") }
        withStandIn(standIn, restBody = statesJson) { config ->
            val states = fetch(config)
            assertEquals(2, states.rows.size)
            assertNull(states.restFailure)
            assertTrue(standIn.commands.isEmpty())
            assertEquals(1, standIn.restCalls.size)
        }
    }

    private fun prefs(url: String): SharedPreferences {
        val stored = ConcurrentHashMap<String, Any>()
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "contains" -> stored.containsKey(args!![0])
                "getLong" -> stored[args!![0]] ?: args[1]
                "getInt" -> stored[args!![0]] ?: args[1]
                "getBoolean" -> stored[args!![0]] ?: args[1]
                "edit" -> editor(stored)
                "getString" -> stored[args!![0]] ?: when (args[0]) {
                    "ha_url" -> url
                    "ha_token" -> "test-token"
                    Config.DEVICE_UID_PREF -> "a".repeat(32)
                    else -> args[1] ?: ""
                }
                "getAll" -> mapOf("ha_url" to url, "ha_token" to "test-token")
                else -> error("unexpected preference read: ${method.name}")
            }
        } as SharedPreferences
    }

    private fun editor(stored: MutableMap<String, Any>): SharedPreferences.Editor {
        val pending = mutableMapOf<String, Any>()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putString", "putLong", "putInt", "putBoolean" -> editor.also { pending[args!![0] as String] = args[1] as Any }
                "commit" -> { stored.putAll(pending); true }
                "apply" -> { stored.putAll(pending); null }
                else -> error("unexpected preference write: ${method.name}")
            }
        } as SharedPreferences.Editor
        return editor
    }
}
