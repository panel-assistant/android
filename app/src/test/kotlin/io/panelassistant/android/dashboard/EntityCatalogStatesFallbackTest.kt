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
import org.json.JSONArray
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
 * `GET /api/states` with HTTP 500 when one entity's attributes cannot be serialised; the scan then reads the same
 * three fields as pages of a rendered template, which lists that entity too.
 *
 * The stand-in's messages are the ones a real Home Assistant 2026.8 sent for these commands: `result` with a null
 * result, then an `event` whose `result` is the rendered string; for a template error, the `event` with `error`
 * arrives before the `result`. A page is written as Jinja's `tojson` writes it, and refused over 262,144 characters.
 */
class EntityCatalogStatesFallbackTest {
    private val statesJson = """[{"entity_id":"light.kitchen","state":"on","attributes":{"friendly_name":"Kitchen","big":[1,2,3]}},""" +
        """{"entity_id":"sensor.power","state":"412","attributes":{}}]"""

    /** 150 states, so five pages: among them the entity that breaks `/api/states`, and a name JSON must escape. */
    private val machine: List<Triple<String, String, String>> = (
        (0 until 147).map { Triple("sensor.sample_%03d".format(it), "$it", "Sample $it") } + listOf(
            Triple("light.kitchen", "on", "Kitchen \"main\" \u00e9"),
            Triple("sensor.boiler_flow", "61.5", "Boiler flow"),
            Triple("sensor.boiler_unserialisable", "on", "Boiler return"),
        )
    ).sortedBy { it.first }

    private enum class Template { PAGES, ERROR, REFUSED, STUCK }

    private class StandIn(
        val restStatus: HttpStatusCode,
        val states: List<Triple<String, String, String>> = emptyList(),
        val template: Template = Template.PAGES,
    ) {
        val commands = ConcurrentLinkedQueue<JSONObject>()
        val restCalls = ConcurrentLinkedQueue<String>()

        fun replies(command: JSONObject): List<String> {
            val id = command.getInt("id")
            val accepted = """{"id":$id,"type":"result","success":true,"result":null}"""
            if (command.getString("type") != "render_template") return listOf(accepted)
            val variables = command.getJSONObject("variables")
            val after = if (template == Template.STUCK) "" else variables.getString("after")
            val page = states.filter { it.first > after }.take(variables.getInt("limit"))
            val rendered = "rows:" + page.joinToString(", ", "[", "]") { row ->
                row.toList().joinToString(", ", "[", "]") { jinjaJson(it) }
            }
            if (rendered.length > 262_144) return listOf(tooLarge(id), accepted)
            val listeners = JSONObject("""{"all":true,"entities":[],"domains":[],"time":false}""")
            return when (template) {
                Template.REFUSED -> listOf("""{"id":$id,"type":"result","success":false,"error":{"code":"unknown_error","message":"Unknown error"}}""")
                Template.ERROR -> listOf(tooLarge(id), accepted)
                else -> listOf(
                    accepted,
                    // An earlier page's subscription firing again: found by id, so it must be passed over.
                    JSONObject().put("id", id - 2).put("type", "event")
                        .put("event", JSONObject().put("result", "rows:[]").put("listeners", listeners)).toString(),
                    JSONObject().put("id", id).put("type", "event")
                        .put("event", JSONObject().put("result", rendered).put("listeners", listeners)).toString(),
                )
            }
        }
    }

    private companion object {
        /** Home Assistant's answer to a template whose output passes its limit, as captured. */
        fun tooLarge(id: Int) =
            """{"id":$id,"type":"event","event":{"error":"Template output exceeded maximum size of 262144 characters","level":"ERROR"}}"""

        /** A string as Jinja's `tojson` writes it: ASCII only, every other UTF-16 unit as a six-character escape. */
        fun jinjaJson(text: String): String = buildString {
            append('"')
            for (c in text) when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c.code in 0x20..0x7E && c !in "<>&'" -> append(c)
                else -> append("\\u%04x".format(c.code))
            }
            append('"')
        }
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
                        standIn.commands.add(command)
                        standIn.replies(command).forEach { send(Frame.Text(it)) }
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

    private fun failureOf(standIn: StandIn): String {
        var message = ""
        withStandIn(standIn, restBody = "") { config ->
            try {
                fetch(config)
                fail("the read must fail")
            } catch (failure: IllegalStateException) {
                message = failure.message.orEmpty()
            }
        }
        return message
    }

    @Test fun `a server error on api states reads every state in pages over the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError, machine)
        withStandIn(standIn, restBody = "") { config ->
            val states = fetch(config)
            assertEquals(machine, states.rows.map { Triple(it.entityId, it.state, it.friendlyName) })
            assertEquals(500, states.restFailure?.status)
            val pages = standIn.commands.filter { it.getString("type") == "render_template" }
            // The cursor travels as a variable; the template is the same text for every page.
            assertEquals(listOf("") + listOf(31, 63, 95, 127).map { machine[it].first }, pages.map { it.getJSONObject("variables").getString("after") })
            assertEquals(1, pages.map { it.getString("template") }.distinct().size)
            assertTrue(pages.all { it.getBoolean("report_errors") })
            // Each page's subscription is ended before the next page is asked for.
            assertEquals(
                pages.map { it.getInt("id") },
                standIn.commands.filter { it.getString("type") == "unsubscribe_events" }.map { it.getInt("subscription") },
            )
            val notice = statesFallbackNotice(checkNotNull(states.restFailure))
            assertTrue(notice, notice.contains("HTTP 500 Internal Server Error"))
            assertTrue(notice, notice.contains("Unable to serialize to JSON"))
        }
    }

    @Test fun `states and names full of emoji still fit Home Assistant's page limit`() {
        // The longest state the catalogue accepts (255 UTF-16 units) and the longest name the template sends,
        // each written by Home Assistant as twelve characters a code point.
        val emoji = "\uD83D\uDE00"
        val wide = (0 until 70).map { Triple("sensor.wide_%03d".format(it), emoji.repeat(127), emoji.repeat(255)) }
        val standIn = StandIn(HttpStatusCode.InternalServerError, wide)
        withStandIn(standIn, restBody = "") { config ->
            assertEquals(wide, fetch(config).rows.map { Triple(it.entityId, it.state, it.friendlyName) })
            assertEquals(3, standIn.commands.count { it.getString("type") == "render_template" })
        }
    }

    @Test fun `a name rule still selects the entity that breaks api states`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError, machine)
        withStandIn(standIn, restBody = "") { config ->
            val states = fetch(config).rows
            // The scan's own two projections of the read, then its analysis of an auto-entities name rule.
            val catalogIds = states.asSequence().map { it.entityId.lowercase() }.toHashSet()
            val friendlyNames = states.asSequence().filter { it.friendlyName.isNotBlank() }
                .associate { it.entityId.lowercase() to it.friendlyName }
            val dashboard = """{"views":[{"cards":[{"type":"custom:auto-entities","filter":{"include":[
              {"domain":"sensor","name":"/^Boiler /"}
            ]}}]}]}"""
            val result = DashboardConfigurationLint.analyze(dashboard, catalogIds, emptyMap(), friendlyNames)
            assertEquals(setOf("sensor.boiler_flow", "sensor.boiler_unserialisable"), result.safeEntityIds)
        }
    }

    @Test fun `a refused credential is not retried over the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.Unauthorized)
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
        val refused = failureOf(StandIn(HttpStatusCode.InternalServerError, machine, Template.REFUSED))
        assertTrue(refused, refused.contains("states request failed: HTTP 500"))
        assertTrue(refused, refused.contains("over the WebSocket failed too: Unknown error"))
    }

    @Test fun `a template error is named at once instead of waiting out the deadline`() {
        val message = failureOf(StandIn(HttpStatusCode.InternalServerError, machine, Template.ERROR))
        assertTrue(message, message.contains("states request failed: HTTP 500"))
        assertTrue(message, message.contains("Template output exceeded maximum size of 262144 characters"))
    }

    @Test fun `an empty list keeps Home Assistant's own error`() {
        val message = failureOf(StandIn(HttpStatusCode.InternalServerError, emptyList()))
        assertTrue(message, message.contains("states request failed: HTTP 500"))
        assertTrue(message, message.contains("listed no states"))
    }

    @Test fun `pages that do not advance end the read`() {
        val message = failureOf(StandIn(HttpStatusCode.InternalServerError, machine, Template.STUCK))
        assertTrue(message, message.contains("states pages did not advance"))
    }

    @Test fun `a healthy api states never opens the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.OK)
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
