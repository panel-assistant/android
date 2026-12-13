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
 * rows as pages of a rendered template, which lists that entity too.
 *
 * What the stand-in serves was captured from Home Assistant itself (the fixture's `source`): the `/api/states`
 * body while every state could be serialised, and the pages its template engine rendered from the app's template
 * for the same states once some could not. The stand-in answers only that template and that budget, so a change
 * to either fails here until the fixture is captured again. The message sequence is the one a real Home Assistant
 * sent: `result` with a null result, then an `event` whose `result` is the rendered string; for a template
 * error, the `event` with `error` arrives before the `result`.
 */
class EntityCatalogStatesFallbackTest {
    private val statesJson = """[{"entity_id":"light.kitchen","state":"on","attributes":{"friendly_name":"Kitchen","big":[1,2,3]}},""" +
        """{"entity_id":"sensor.power","state":"412","attributes":{}}]"""

    private enum class Template { PAGES, ERROR, REFUSED, STUCK }

    private class StandIn(
        val restStatus: HttpStatusCode,
        case: String = "catalogue",
        val template: Template = Template.PAGES,
        account: String = "admin",
    ) {
        val commands = ConcurrentLinkedQueue<JSONObject>()
        val restCalls = ConcurrentLinkedQueue<String>()
        val restBody: String = fixture.getJSONObject("cases").getJSONObject(case).optString("rest")
        val answers: JSONObject = fixture.getJSONObject("cases").getJSONObject(case).getJSONObject("accounts").getJSONObject(account)
        private val sources = answers.getJSONArray("entity_sources")
        private val others = answers.getJSONArray("others")
        private var sourcesAsked = 0

        private fun keys(index: Int, withOthers: Boolean): Set<String> =
            sources.getJSONObject(index).keys().asSequence().toSet() +
                (if (withOthers) others.getJSONObject(index).optJSONObject("a")?.keys()?.asSequence()?.toSet().orEmpty() else emptySet())

        /** The captured page for this cursor and this list of the account's entities (null for an administrator). */
        fun page(after: String, shown: Int?): String? {
            val pages = answers.getJSONArray("pages")
            return (0 until pages.length()).map(pages::getJSONObject)
                .firstOrNull { it.getString("after") == after && (if (shown == null) it.isNull("shown") else it.optInt("shown", -1) == shown) }
                ?.getString("result")
        }

        /** Which captured list the command's `shown` is: null for none, -1 for one Home Assistant never gave. */
        private fun shownIndex(variables: JSONObject): Int? {
            if (variables.isNull("shown")) return null
            val shown = variables.getJSONObject("shown").keys().asSequence().toSet()
            return (0 until sources.length()).firstOrNull { keys(it, withOthers = true) == shown } ?: -1
        }

        fun replies(command: JSONObject): List<String> {
            val id = command.getInt("id")
            val accepted = """{"id":$id,"type":"result","success":true,"result":null}"""
            fun result(value: Any) = JSONObject().put("id", id).put("type", "result").put("success", true).put("result", value).toString()
            when (command.getString("type")) {
                "render_template" -> Unit
                "auth/current_user" -> return listOf(result(answers.getJSONObject("current_user")))
                // Each call gets the next captured list; the last one repeats.
                "entity/source" -> return listOf(result(sources.getJSONObject(minOf(sourcesAsked++, sources.length() - 1))))
                "subscribe_entities" -> {
                    // The account's other states, for the list just given: answered only for exactly that list.
                    val index = minOf(sourcesAsked, sources.length()) - 1
                    val excluded = command.getJSONObject("exclude").getJSONArray("entities")
                    if ((0 until excluded.length()).map(excluded::getString).toSet() != keys(index, withOthers = false))
                        return listOf("""{"id":$id,"type":"result","success":false,"error":{"code":"not_captured","message":"the fixture holds no answer for this exclusion"}}""")
                    return listOf(accepted, JSONObject().put("id", id).put("type", "event").put("event", others.getJSONObject(index)).toString())
                }
                else -> return listOf(accepted)
            }
            val variables = command.getJSONObject("variables")
            val listeners = JSONObject("""{"all":true,"entities":[],"domains":[],"time":false}""")
            val rendered = page(if (template == Template.STUCK) "" else variables.getString("after"), shownIndex(variables))
            return when {
                template == Template.REFUSED -> listOf("""{"id":$id,"type":"result","success":false,"error":{"code":"unknown_error","message":"Unknown error"}}""")
                template == Template.ERROR || variables.getInt("budget") != fixture.getInt("budget") -> listOf(tooLarge(id), accepted)
                command.getString("template") != fixture.getString("template") ->
                    listOf(templateError(id, "the fixture was captured from a different template; capture it again"), accepted)
                rendered == null -> listOf(templateError(id, "the fixture holds no page for this cursor and list"), accepted)
                else -> listOf(
                    accepted,
                    // An earlier page's subscription firing again: found by id, so it must be passed over.
                    JSONObject().put("id", id - 2).put("type", "event")
                        .put("event", JSONObject().put("result", "rows:[]").put("listeners", listeners)).toString(),
                    JSONObject().put("id", id).put("type", "event").put(
                        "event",
                        JSONObject().put("listeners", listeners).put("result", rendered),
                    ).toString(),
                )
            }
        }
    }

    private companion object {
        val fixture = JSONObject(
            requireNotNull(EntityCatalogStatesFallbackTest::class.java.getResource("/fixtures/ha-states-fallback.json")).readText(),
        )

        /** Home Assistant's `MAX_TEMPLATE_OUTPUT`. */
        const val OUTPUT_LIMIT = 262_144

        /** The entities whose own name is what `/api/states` cannot serialise, beside the boiler's extra attribute. */
        val UNLISTABLE = setOf(
            "sensor.b_dec", "sensor.b_i1024", "sensor.b_i5000", "sensor.b_i64", "sensor.b_i70", "sensor.b_n5000", "sensor.b_n63m",
            "sensor.b_obj", "sensor.b_surrogate",
        )

        fun templateError(id: Int, error: String) =
            JSONObject().put("id", id).put("type", "event").put("event", JSONObject().put("error", error).put("level", "ERROR")).toString()

        /** Home Assistant's answer to a template whose output passes its limit, as captured. */
        fun tooLarge(id: Int) = templateError(id, "Template output exceeded maximum size of 262144 characters")
    }

    private fun withStandIn(standIn: StandIn, restBody: String = standIn.restBody, block: suspend (Config) -> Unit) = runBlocking {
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

    private suspend fun fetch(config: Config, limits: HaStatesReadLimits = HaStatesReadLimits()): HaCatalogStates {
        val route = HaConnectionRoutes.current(config)
        return fetchHaCatalogStates(config, route.url, "test-token", route, limits)
    }

    private fun failureOf(standIn: StandIn, limits: HaStatesReadLimits = HaStatesReadLimits()): String {
        var message = ""
        withStandIn(standIn) { config ->
            try {
                fetch(config, limits)
                fail("the read must fail")
            } catch (failure: IllegalStateException) {
                message = failure.message.orEmpty()
            }
        }
        return message
    }

    private fun rowsOf(standIn: StandIn): List<EntityCatalogStore.StateRow> {
        var rows = emptyList<EntityCatalogStore.StateRow>()
        withStandIn(standIn) { config -> rows = fetch(config).rows }
        return rows
    }

    /** The scan's own two projections of a read, then its analysis of an auto-entities name rule. */
    private fun nameRuleMatches(states: List<EntityCatalogStore.StateRow>, rule: String): Set<String> {
        val catalogIds = states.asSequence().map { it.entityId.lowercase() }.toHashSet()
        val friendlyNames = states.asSequence().filter { it.friendlyName.isNotBlank() }
            .associate { it.entityId.lowercase() to it.friendlyName }
        val dashboard = """{"views":[{"cards":[{"type":"custom:auto-entities","filter":{"include":[
          {"domain":"sensor","name":"$rule"}
        ]}}]}]}"""
        return DashboardConfigurationLint.analyze(dashboard, catalogIds, emptyMap(), friendlyNames).safeEntityIds
    }

    @Test fun `a server error on api states reads the rows api states would have given`() {
        val healthy = rowsOf(StandIn(HttpStatusCode.OK)).associateBy { it.entityId }
        val fallback = rowsOf(StandIn(HttpStatusCode.InternalServerError)).associateBy { it.entityId }
        // Zero, floats, booleans, null, lists, escapes and the longest emoji state and name: row for row the same.
        assertEquals(77, healthy.size)
        assertEquals(healthy, fallback.filterKeys { it in healthy })
        assertEquals("0", healthy.getValue("sensor.v_int0").friendlyName)
        assertEquals("1e-7", healthy.getValue("sensor.v_em7").friendlyName)
        assertEquals("false", healthy.getValue("sensor.v_false").friendlyName)
        assertEquals("", healthy.getValue("sensor.v_list").friendlyName)
        assertEquals("\uD83D\uDE00".repeat(512), healthy.getValue("sensor.wide_039").friendlyName)
        // The entities api states could not serialise are listed too.
        assertEquals(UNLISTABLE, fallback.keys - healthy.keys)
        assertEquals("Boiler return", fallback.getValue("sensor.boiler_unserialisable").friendlyName)
        // A whole number past Home Assistant's own range, even one too long to write, costs no other row.
        assertEquals("-9223372036854775808", healthy.getValue("sensor.v_n63").friendlyName)
        assertEquals("", fallback.getValue("sensor.b_i5000").friendlyName)
    }

    private fun commandTypes(standIn: StandIn) = standIn.commands.map { it.getString("type") }

    private val hiddenFromAccount = "states request failed: HTTP 500 Internal Server Error, and reading the states over the " +
        "WebSocket failed too: Home Assistant does not list every entity for this account, so the entities were not read"

    @Test fun `an administrator is listed every state as api states lists it`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError)
        assertEquals(86, rowsOf(standIn).size)
        // Home Assistant does not filter /api/states for an administrator, so its list is not asked for.
        assertEquals("auth/current_user", commandTypes(standIn).first())
        assertTrue(commandTypes(standIn).none { it == "entity/source" })
        assertTrue(standIn.commands.filter { it.getString("type") == "render_template" }.all { it.getJSONObject("variables").isNull("shown") })
    }

    @Test fun `a panel account reads the rows api states would have given it`() {
        val healthy = rowsOf(StandIn(HttpStatusCode.OK, "accounts", account = "user"))
        val standIn = StandIn(HttpStatusCode.InternalServerError, "accounts", account = "user")
        val fallback = rowsOf(standIn)
        assertEquals(27, healthy.size)
        assertEquals(healthy.associateBy { it.entityId }, fallback.associateBy { it.entityId })
        assertEquals(setOf("sensor.zero_name"), nameRuleMatches(healthy, "/^0$/"))
        assertEquals(setOf("sensor.zero_name"), nameRuleMatches(fallback, "/^0$/"))
        // The account's own list is read once and travels with every page, so Home Assistant applies it.
        assertEquals(listOf("auth/current_user", "entity/source", "subscribe_entities", "unsubscribe_events"), commandTypes(standIn).take(4))
        assertEquals(1, commandTypes(standIn).count { it == "entity/source" })
        // 25 entities an integration provides and two restored states, which only the second command lists.
        assertEquals(25, standIn.commands.first { it.getString("type") == "subscribe_entities" }.getJSONObject("exclude").getJSONArray("entities").length())
        assertTrue(fallback.any { it.entityId == "sensor.restored_unit" })
        assertTrue(standIn.commands.filter { it.getString("type") == "render_template" }.all { it.getJSONObject("variables").getJSONObject("shown").length() == 27 })
    }

    @Test fun `an account whose read policy hides entities is told nothing about them`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError, "accounts", account = "restricted")
        // The whole error, which the scan stores and the Entities page shows: no entity, no state, no count.
        assertEquals(hiddenFromAccount, failureOf(standIn))
        // Nothing Home Assistant sent this account's read carried a hidden entity either.
        assertEquals("hidden:[]", standIn.page("", 0))
        // One fresh list in case an entity had only just appeared, then no more.
        assertEquals(2, commandTypes(standIn).count { it == "entity/source" })
        assertEquals(2, commandTypes(standIn).count { it == "render_template" })
    }

    @Test fun `an entity that appears after the account's list is read with a fresh list`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError, "accounts", account = "late")
        val rows = rowsOf(standIn)
        assertEquals(28, rows.size)
        assertTrue(rows.any { it.entityId == "sensor.late_arrival" })
        assertEquals(2, commandTypes(standIn).count { it == "entity/source" })
    }

    @Test fun `a state no integration provides fails the read for a panel account`() {
        // Home Assistant lists such a state for no account, so only an administrator's read can include it.
        val admin = rowsOf(StandIn(HttpStatusCode.InternalServerError, "unprovided"))
        assertEquals(listOf("sensor.boiler_flow", "sensor.script_unserialisable"), admin.map { it.entityId })
        assertEquals(hiddenFromAccount, failureOf(StandIn(HttpStatusCode.InternalServerError, "unprovided", account = "user")))
    }

    @Test fun `a name rule selects the same entities after a failed api states`() {
        val healthy = rowsOf(StandIn(HttpStatusCode.OK))
        val fallback = rowsOf(StandIn(HttpStatusCode.InternalServerError))
        assertEquals(setOf("sensor.v_int0", "sensor.v_s0"), nameRuleMatches(healthy, "/^0$/"))
        assertEquals(setOf("sensor.v_int0", "sensor.v_s0"), nameRuleMatches(fallback, "/^0$/"))
        assertEquals(setOf("sensor.v_strue", "sensor.v_true"), nameRuleMatches(healthy, "/^true$/"))
        assertEquals(setOf("sensor.v_strue", "sensor.v_true"), nameRuleMatches(fallback, "/^true$/"))
        assertEquals(setOf("sensor.v_em7"), nameRuleMatches(fallback, "/^1e-7$/"))
        assertEquals(setOf("sensor.boiler_flow", "sensor.boiler_unserialisable"), nameRuleMatches(fallback, "/^Boiler /"))
    }

    @Test fun `a page that ends at the output limit is not the end of the list`() {
        val standIn = StandIn(HttpStatusCode.InternalServerError)
        withStandIn(standIn) { config ->
            val states = fetch(config)
            assertEquals(500, states.restFailure?.status)
            val pages = standIn.commands.filter { it.getString("type") == "render_template" }
            val served = pages.map { standIn.page(it.getJSONObject("variables").getString("after"), null)!! }
            // Two pages of rows, the first cut by the limit, then the empty page that ends the list.
            assertEquals(3, pages.size)
            assertTrue(served.all { it.length <= OUTPUT_LIMIT })
            assertTrue(served[0].length > OUTPUT_LIMIT - 16_000)
            assertEquals("rows:[]", served[2])
            val firstPageRows = JSONArray(served[0].removePrefix("rows:")).length()
            assertEquals(86, states.rows.size)
            assertTrue(firstPageRows < states.rows.size)
            // The cursor travels as a variable, the last entity id of the page before; the template is one text.
            assertEquals(
                listOf("", states.rows[firstPageRows - 1].entityId, states.rows.last().entityId),
                pages.map { it.getJSONObject("variables").getString("after") },
            )
            assertEquals(1, pages.map { it.getString("template") }.distinct().size)
            assertTrue(pages.all { it.getBoolean("report_errors") })
            assertTrue(pages.all { it.getJSONObject("variables").getInt("budget") == OUTPUT_LIMIT })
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

    @Test fun `a name over the reader's limit fails both reads the same way`() {
        val healthy = failureOf(StandIn(HttpStatusCode.OK, "overlong"))
        val fallback = failureOf(StandIn(HttpStatusCode.InternalServerError, "overlong"))
        assertEquals("states friendly_name exceeds 1024 characters", healthy)
        assertTrue(fallback, fallback.contains("states friendly_name exceeds 1024 characters"))
    }

    @Test fun `the row limit holds across pages as it does for api states`() {
        assertEquals("states response exceeds 76 rows", failureOf(StandIn(HttpStatusCode.OK), HaStatesReadLimits(maxRows = 76)))
        // 86 rows over the WebSocket: the first page's 79 are under this limit, the second page passes it.
        val fallback = failureOf(StandIn(HttpStatusCode.InternalServerError), HaStatesReadLimits(maxRows = 85))
        assertTrue(fallback, fallback.contains("states response exceeds 85 rows"))
    }

    @Test fun `a refused credential is not retried over the WebSocket`() {
        val standIn = StandIn(HttpStatusCode.Unauthorized)
        withStandIn(standIn) { config ->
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
        val refused = failureOf(StandIn(HttpStatusCode.InternalServerError, template = Template.REFUSED))
        assertTrue(refused, refused.contains("states request failed: HTTP 500"))
        assertTrue(refused, refused.contains("over the WebSocket failed too: Unknown error"))
    }

    @Test fun `a template error is named at once instead of waiting out the deadline`() {
        val message = failureOf(StandIn(HttpStatusCode.InternalServerError, template = Template.ERROR))
        assertTrue(message, message.contains("states request failed: HTTP 500"))
        assertTrue(message, message.contains("Template output exceeded maximum size of 262144 characters"))
    }

    @Test fun `an empty list keeps Home Assistant's own error`() {
        val message = failureOf(StandIn(HttpStatusCode.InternalServerError, "empty"))
        assertTrue(message, message.contains("states request failed: HTTP 500"))
        assertTrue(message, message.contains("listed no states"))
    }

    @Test fun `pages that do not advance end the read`() {
        val message = failureOf(StandIn(HttpStatusCode.InternalServerError, template = Template.STUCK))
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
