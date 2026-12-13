package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.setHaConnection
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Live settings: the Configure page follows the panel through the `config` family and sends each field as it is
 *  committed, through the production routes and the stub socket door. */
class LiveSettingsRouteTest {
    @Test fun `a config subscription over the stub socket follows a setting changed through another door`() =
        withFullReadServer { config, fixture ->
            config.setHaConnection("http://ha.test", "private-test-token")
            testApplication {
                application { fixture.mount(this) }
                val read = client.get("/api/v1/config/values")
                assertEquals(HttpStatusCode.OK, read.status)
                assertEquals("no-store", read.headers[HttpHeaders.CacheControl])
                createClient { install(io.ktor.client.plugins.websocket.WebSockets) }.webSocket("/ui") {
                    send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "s1").put("op", "subscribe")
                        .put("args", JSONObject().put("family", "config")).toString()))
                    /** The next known value the subscription carries that satisfies [done]. */
                    suspend fun next(done: (JSONObject) -> Boolean): JSONObject = kotlinx.coroutines.withTimeout(10_000) {
                        var found: JSONObject? = null
                        while (found == null) {
                            val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                            if (!frame.has("subscription")) {
                                if (frame.optString("command_id") == "s1") assertEquals("applied", frame.getString("outcome"))
                                continue
                            }
                            val observation = frame.getJSONArray("observations").getJSONObject(0)
                            assertEquals("known", observation.getString("state"))
                            val value = observation.get("value")
                            val body = value as? JSONObject ?: JSONObject(value.toString())
                            if (done(body)) found = body
                        }
                        found!!
                    }
                    val first = next { true }
                    assertEquals("Contract panel", first.getJSONObject("settings").getString("friendly_name"))
                    assertEquals("", first.getJSONObject("settings").getString("ha_token"), "a secret reads blank")
                    assertTrue(first.getJSONObject("ha_auth").getBoolean("configured"))
                    assertTrue(first.isNull("renderer_pending"), "no built-in renderer runs")

                    // Another origin changes the setting; the subscription carries the new value without a reload.
                    val saved = client.submitForm("/api/v1/config", Parameters.build { append("friendly_name", "Renamed panel") }) {
                        accept(ContentType.Application.Json)
                    }
                    assertEquals(HttpStatusCode.OK, saved.status)
                    val changed = next { it.getJSONObject("settings").getString("friendly_name") != "Contract panel" }
                    assertEquals("Renamed panel", changed.getJSONObject("settings").getString("friendly_name"))
                }
            }
        }

    @Test fun `time sync defaults on and Configure opt-out survives a durable reload without reconnect`() =
        withRouteConfig { config, persistence, _, live ->
            val spec = requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec("ha_time_sync"))
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").run {
                isAccessible = true
                get(null) as sun.misc.Unsafe
            }
            val commands = unsafe.allocateInstance(io.panelassistant.android.PanelCommandDispatcher::class.java)
                as io.panelassistant.android.PanelCommandDispatcher
            fixtureSetField(commands, "config", config)
            val server = routeServer(config) { key, value ->
                io.panelassistant.android.dispatchLiveSetting(
                    key, io.panelassistant.android.liveSettingValue(spec, value), config.getRaw(spec), commands,
                )
                live += key
                io.panelassistant.android.LiveSettingRequestOutcome.APPLIED
            }
            fixtureSetField(server, "onReconfigure", { _: Set<String> -> live += "reconfigure" })
            assertTrue(config.haTimeSyncEnabled)
            testApplication {
                application {
                    paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                        route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } }
                    }
                }
                val response = client.submitForm("/api/v1/config", Parameters.build { append("ha_time_sync", "false") }) {
                    accept(ContentType.Application.Json)
                }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(false, config.haTimeSyncEnabled)
                val reopenedWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
                try {
                    val reopened = io.panelassistant.android.Config(
                        io.panelassistant.android.persistence.SqliteStatePreferences(persistence, reopenedWriter),
                    )
                    assertEquals(false, reopened.haTimeSyncEnabled)
                } finally {
                    reopenedWriter.shutdownNow()
                }
                assertEquals(listOf("ha_time_sync"), live, "opt-out is live and must not rebuild the HA connection")
            }
        }

    @Test fun `time sync uses the ordinary per-panel Configure boolean row`() =
        withFullReadServer { _, fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/config/schema?lang=en")
                assertEquals(HttpStatusCode.OK, response.status)
                val entries = org.json.JSONArray(response.bodyAsText())
                val row = (0 until entries.length()).map(entries::getJSONObject)
                    .single { it.getString("key") == "ha_time_sync" }
                assertEquals("Use Home Assistant time and timezone", row.getString("label"))
                assertEquals("BOOL", row.getString("type"))
                assertEquals("System", row.getString("group"))
                assertEquals("true", row.getString("default"))
                assertTrue(row.getString("help").contains("existing connection every five minutes"))
            }
        }

    // Configure sends each field as it is committed, so a token can reach the panel before its first address.
    @Test fun `a token sent before the first address stays with it and never follows the panel to another`() =
        withRouteConfig { config, _, server, _ ->
            testApplication {
                application {
                    paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                        route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } }
                    }
                }
                suspend fun send(key: String, value: String) {
                    val response = client.submitForm("/api/v1/config", Parameters.build { append(key, value) }) {
                        accept(ContentType.Application.Json)
                    }
                    // This rig's renderer effect fails for credential changes; what matters is what was stored.
                    val applied = JSONObject(response.bodyAsText()).getJSONArray("applied")
                    assertTrue((0 until applied.length()).any { applied.getString(it) == key }, "$key was not applied")
                }
                assertEquals("", config.haUrl)
                send("ha_token", "first-token")
                send("ha_url", "http://ha.first.test:8123")
                assertEquals("http://ha.first.test:8123", config.haUrl)
                assertEquals("first-token", config.haToken, "the token sent first belongs to the first address")
                send("ha_url", "http://ha.other.test:8123")
                assertEquals("", config.haToken, "a token never follows the panel to another Home Assistant")
            }
        }
}
