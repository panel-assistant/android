package io.panelassistant.android.panelassistant

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haEffectiveUrl
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaSetupHandover
import io.panelassistant.android.setHaRefreshedTokenIfOwned
import io.panelassistant.android.setupRenderAttestation
import io.panelassistant.android.testsupport.scratchDirectory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelLocalAccountCutoverTest {
    @Test fun `accepted signed-in user replaces the entire stored connection with the serving route`() =
        withCutover { endpoint, database, config, oldRoute, reopened ->
            val oldAuth = config.haAuthSnapshot()
            val liveRoute = config.haEffectiveUrl
            val commitsBefore = database.written.size
            val callback = mutableListOf<String>()
            val cutover = PanelLocalAccountCutover(config) {
                callback += reopened().haRefreshToken
            }
            BuiltinDashboard.recordConnected(10)
            endpoint.beforeUser = {
                // Regular access-token refresh keeps the same stable OAuth owner.
                assertTrue(config.setHaRefreshedTokenIfOwned(oldAuth, "new-admin-access", 20))
            }
            try {
                assertTrue(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
                val stored = reopened()
                val newAuth = stored.haAuthSnapshot()
                assertEquals(liveRoute, newAuth.url)
                assertEquals(liveRoute, stored.haEffectiveUrl)
                assertEquals(CANDIDATE, newAuth.refreshToken)
                assertEquals(CLIENT, newAuth.clientId)
                assertEquals(CANDIDATE_ACCESS, newAuth.accessToken)
                assertTrue(newAuth.tokenExpiry > System.currentTimeMillis() / 1_000)
                assertEquals("/dashboard-wall", stored.homeDashboard)
                assertEquals("", stored.setupRenderAttestation)
                assertFalse(BuiltinDashboard.frontendEverConnected)
                assertEquals(listOf(CANDIDATE), callback)
                assertEquals(
                    listOf(setOf("ha_token", "ha_token_expiry"), database.written.last()),
                    database.written.drop(commitsBefore),
                )
                assertTrue(database.written.last().containsAll(setOf(
                    "ha_url", "ha_token", "ha_refresh_token", "ha_token_expiry", "ha_client_id",
                    HaConnectionRoutes.RECORD_KEY, HaConnectionRoutes.EPOCH_KEY,
                )))
                assertTrue(HaConnectionRoutes.verify(stored, HaConnectionRoutes.current(stored)))
                assertEquals(listOf("refresh_token" to CANDIDATE, "client_id" to CLIENT),
                    endpoint.tokenArguments.single())
                assertEquals(listOf(CANDIDATE_ACCESS, "auth/current_user"), endpoint.webSocketArguments)
                assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
                assertEquals(1, endpoint.tokenArguments.size)
            } finally {
                BuiltinDashboard.invalidateSetupRenderProof()
            }
        }

    @Test fun `first-party Panel Assistant envelope is accepted only on its original session`() =
        withCutover { endpoint, _, config, oldRoute, reopened ->
            coroutineScope {
                val session = PanelAssistantSession(
                    5, "test-panel-session", listOf("management"), "1.1",
                    HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(endpoint.url)),
                )
                val requests = PanelAssistantManagementRequests(
                    this,
                    PanelAssistantManagement.of(
                        read = { error("Unexpected status request") },
                        write = { _, _ -> error("Unexpected settings request") },
                        localAccount = PanelLocalAccountManagement(config, PanelLocalAccountCutover(config) {}),
                    ),
                    session, { System.nanoTime() / 1_000_000 }, route = oldRoute,
                )
                // Generated by Panel Assistant's _seal with the fixed ID and nonce below.
                val ciphertext = "3ff996265cdd68f29bcbde7c92c75ad482327e02ae8ff24710b7f4bdbc6f8afbb2a1d5bd3" +
                    "c27ce4a41a1ae5315803f5d324bdf62520025d5b560bf201215f9ca74754a085ff5d181cf7" +
                    "b5cb1b54565a1cbf2d4980607670f6c6aa21f5ded7a2c6f2742fe2a9759c98f69e09900da" +
                    "d812f43b44cdafdfe031f4162fb6e3f28383efefc9"
                suspend fun send(id: Long, envelope: String, offerId: String = "c".repeat(32)): JSONObject {
                    val args = JSONObject().put("offer_id", offerId)
                        .put("nonce", "000102030405060708090a0b").put("ciphertext", envelope)
                    val event = JSONObject().put("kind", "manage").put("session", session.token)
                        .put("op", "local_account.offer").put("args", args).put("deadline_ms", 40_000)
                        .put("command_id", id.toString(16).padStart(32, '0'))
                    val frame = JSONObject().put("id", 1).put("type", "event").put("event", event)
                    requests.onRequest(PanelAssistantTransportProtocol.sessionEvent(frame, 1)
                        as PanelAssistantSessionEvent.Manage)
                    withTimeout(5_000) { requests.wake.receive() }
                    return JSONObject(checkNotNull(requests.next(id)))
                }
                try {
                    assertEquals("refused", send(2, ciphertext).getString("outcome"))
                    config.setHaSetupHandover(true)
                    assertEquals("refused", send(3, "0" + ciphertext.drop(1)).getString("outcome"))
                    assertEquals("refused", send(4, ciphertext, "e".repeat(32)).getString("outcome"))
                    assertTrue(endpoint.tokenArguments.isEmpty())
                    val reply = send(5, ciphertext)
                    assertEquals("applied", reply.getString("outcome"))
                    assertFalse(reply.toString().contains(CANDIDATE))
                    assertEquals(CANDIDATE, reopened().haRefreshToken)
                    assertEquals(1, endpoint.tokenArguments.size)
                } finally {
                    requests.close()
                }
            }
        }

    @Test fun `instance ambiguity and token redirects never reach another endpoint or commit`() =
        withCutover { endpoint, _, config, oldRoute, reopened ->
            val previous = reopened().haAuthSnapshot()
            val cutover = PanelLocalAccountCutover(config) { error("Rejected offer committed") }
            endpoint.instance = "c".repeat(32)
            assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertTrue(endpoint.tokenArguments.isEmpty())
            endpoint.instance = INSTANCE
            endpoint.redirect = true
            assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertEquals(1, endpoint.tokenArguments.size)
            assertFalse(endpoint.redirectFollowed.get())
            assertTrue(endpoint.webSocketArguments.isEmpty())
            assertEquals(previous, config.haAuthSnapshot())
            assertEquals(previous, reopened().haAuthSnapshot())
        }

    @Test fun `wrong or administrator user cannot replace the old sign-in`() =
        withCutover { endpoint, _, config, oldRoute, reopened ->
            val previous = reopened().haAuthSnapshot()
            val cutover = PanelLocalAccountCutover(config) { error("Rejected offer committed") }
            endpoint.userId = ADMIN_USER
            assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            endpoint.userId = PANEL_USER
            endpoint.isAdmin = true
            assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertEquals(previous, config.haAuthSnapshot())
            assertEquals(previous, reopened().haAuthSnapshot())
        }

    @Test fun `retired session and failed durable write leave the old sign-in usable`() =
        withCutover { endpoint, database, config, oldRoute, reopened ->
            val previous = reopened().haAuthSnapshot()
            val live = AtomicBoolean(true)
            val cutover = PanelLocalAccountCutover(config) { error("Rejected offer committed") }
            endpoint.beforeUser = { live.set(false) }
            assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT, live::get))
            assertEquals(previous, config.haAuthSnapshot())
            endpoint.beforeUser = {}
            database.failWrites = true
            assertFalse(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertEquals(previous, config.haAuthSnapshot())
            assertEquals(previous, reopened().haAuthSnapshot())
            assertEquals("old-render-attestation", reopened().setupRenderAttestation)
        }

    private fun withCutover(
        block: suspend (Endpoint, JdbcStatePersistence, Config, HaConnectionRoute, () -> Config) -> Unit,
    ) {
        val directory = scratchDirectory("local-account-cutover").toFile()
        val writer = Executors.newSingleThreadExecutor()
        try {
            Endpoint().use { endpoint ->
                val persistence = JdbcStatePersistence(directory.resolve("ha-paneld.db"))
                fun reopened() = Config(SqliteStatePreferences(persistence, writer))
                val config = reopened()
                assertTrue(config.applyBatch {
                    config.setHaConnection("https://ha.example", "old-admin-access")
                    config.setHaRefreshToken("old-admin-refresh")
                    config.setHaClientId(CLIENT)
                    config.setHomeDashboard("/dashboard-wall")
                })
                config.setupRenderAttestation = "old-render-attestation"
                val initial = HaConnectionRoutes.current(config)
                assertTrue(HaConnectionRoutes.learn(
                    config, initial, HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(endpoint.url)), "entry",
                ))
                assertEquals(endpoint.url, HaConnectionRoutes.resolve(config)?.url)
                runBlocking { block(endpoint, persistence, config, HaConnectionRoutes.current(config), ::reopened) }
            }
        } finally {
            writer.shutdownNow()
            directory.deleteRecursively()
        }
    }

    private class Endpoint : AutoCloseable {
        @Volatile var instance = INSTANCE
        @Volatile var redirect = false
        @Volatile var userId = PANEL_USER
        @Volatile var isAdmin = false
        @Volatile var beforeUser: () -> Unit = {}
        val redirectFollowed = AtomicBoolean()
        val tokenArguments = CopyOnWriteArrayList<List<Pair<String, String?>>>()
        val webSocketArguments = CopyOnWriteArrayList<String>()
        private val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("/api/panel_assistant/instance") {
                    call.respondText(JSONObject().put("instance_id", instance).toString())
                }
                post("/auth/token") {
                    val form = call.receiveParameters()
                    tokenArguments += listOf("refresh_token" to form["refresh_token"], "client_id" to form["client_id"])
                    if (redirect) {
                        call.response.headers.append(HttpHeaders.Location, "/forwarded")
                        call.respond(HttpStatusCode.TemporaryRedirect)
                    } else if (form["grant_type"] == "refresh_token") {
                        call.respondText(JSONObject().put("access_token", CANDIDATE_ACCESS)
                            .put("expires_in", 1800).put("token_type", "Bearer").toString())
                    }
                }
                post("/forwarded") {
                    redirectFollowed.set(true)
                    call.respond(HttpStatusCode.BadRequest)
                }
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    val auth = JSONObject((incoming.receive() as Frame.Text).readText())
                    webSocketArguments += auth.getString("access_token")
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    val command = JSONObject((incoming.receive() as Frame.Text).readText())
                    webSocketArguments += command.getString("type")
                    beforeUser()
                    val user = JSONObject().put("id", userId).put("is_admin", isAdmin).put("is_owner", false)
                    val reply = JSONObject().put("id", command.getInt("id")).put("type", "result")
                        .put("success", true).put("result", user)
                    send(Frame.Text(reply.toString()))
                    incoming.receiveCatching()
                }
            }
        }.start(wait = false)
        val url = "http://127.0.0.1:" + runBlocking { server.engine.resolvedConnectors().single().port }
        override fun close() { server.stop(50, 1_000) }
    }

    private companion object {
        const val INSTANCE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val ADMIN_USER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val PANEL_USER = "dddddddddddddddddddddddddddddddd"
        const val CANDIDATE = "panel-refresh"
        const val CANDIDATE_ACCESS = "panel-access"
        const val CLIENT = "https://panel.example/"
    }
}
