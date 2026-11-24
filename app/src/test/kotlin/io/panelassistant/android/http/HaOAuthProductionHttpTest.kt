package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.util.HaLink
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaOAuthProductionHttpTest {
    @Test fun `restoring REST cannot let a waiting Visit replace a sidebar sign-in`() {
        val selectingCopy = CountDownLatch(1)
        val releaseCopy = CountDownLatch(1)
        withOAuth(beforeCatalogue = {
            selectingCopy.countDown()
            check(releaseCopy.await(15, TimeUnit.SECONDS))
        }) { fixture, exchanges ->
            assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
            activateRestOff(fixture.config)
            val rest = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(fixture.config.commitRaw(rest, "true"))
            testApplication {
                application { fixture.server.mount(this) { "192.0.2.5" } }
                startApplication()
                val sidebar = startManagedSignIn(fixture, CommandOrigin.user("fixture-user"))
                assertEquals(200, sidebar.status)
                val state = Url((sidebar.result as JSONObject).getString("authorization_url")).parameters["state"]
                val browser = createClient { install(WebSockets) }
                browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost:8888") }) {
                    fun command(id: String) = JSONObject().put("kind", "manage").put("op", "ha.oauth.start")
                        .put("command_id", id).put("args", JSONObject().put("ha_url", "http://ha.example:8123")
                            .put("ui_locale", "en").put("return_surface", "configure"))
                    try {
                        send(command("revoked").toString())
                        assertTrue(withContext(Dispatchers.IO) { selectingCopy.await(10, TimeUnit.SECONDS) })
                        assertTrue(fixture.config.commitRaw(rest, "false"))
                        assertTrue(fixture.config.commitRaw(rest, "true"))
                    } finally {
                        releaseCopy.countDown()
                    }
                    val refused = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                    assertEquals("revoked", refused.getString("command_id"))
                    assertEquals(refused.toString(), 403, refused.optInt("status"))
                    assertEquals("rest_api_off", refused.getJSONObject("result").getString("error"))

                    client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                        header(HttpHeaders.Host, "127.0.0.1:8888")
                    }
                    assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)
                    send(command("fresh").toString())
                    val started = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                    assertEquals(started.toString(), "applied", started.getString("outcome"))
                    assertEquals("ha.example", Url(started.getJSONObject("result").getString("authorization_url")).host)
                }
            }
        }
    }

    @Test fun `restoring REST cannot let an earlier HTTP sign-in replace a sidebar sign-in`() =
        assertHttpStartDoesNotOutliveItsGrant(initiallyEnabled = true)

    @Test fun `enabling REST cannot admit an HTTP sign-in that arrived while off`() =
        assertHttpStartDoesNotOutliveItsGrant(initiallyEnabled = false)

    private fun assertHttpStartDoesNotOutliveItsGrant(initiallyEnabled: Boolean) {
        val selectingCopy = CountDownLatch(1)
        val releaseCopy = CountDownLatch(1)
        withOAuth(beforeCatalogue = {
            selectingCopy.countDown()
            check(releaseCopy.await(15, TimeUnit.SECONDS))
        }) { fixture, exchanges ->
            assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
            activateRestOff(fixture.config)
            val rest = requireNotNull(SettingsRegistry.spec("rest_api"))
            if (initiallyEnabled) assertTrue(fixture.config.commitRaw(rest, "true"))
            testApplication {
                application { fixture.server.mount(this) { "192.0.2.5" } }
                startApplication()
                val browser = createClient { followRedirects = false }
                val start = "/api/v1/ha/oauth/panel-start?ha_url=http%3A%2F%2Fha.example%3A8123"
                val panelHost = "127.0.0.1:8888"
                val sidebarState = coroutineScope {
                    val earlier = async {
                        browser.get("$start&ui_locale=en&return_surface=configure") {
                            header(HttpHeaders.Host, panelHost)
                        }
                    }
                    val state = try {
                        assertTrue(withContext(Dispatchers.IO) { selectingCopy.await(10, TimeUnit.SECONDS) })
                        if (initiallyEnabled) assertTrue(fixture.config.commitRaw(rest, "false"))
                        val sidebar = startManagedSignIn(fixture, CommandOrigin.user("fixture-user"))
                        assertEquals(200, sidebar.status)
                        assertTrue(fixture.config.commitRaw(rest, "true"))
                        Url((sidebar.result as JSONObject).getString("authorization_url")).parameters["state"]
                    } finally {
                        releaseCopy.countDown()
                    }
                    val refused = earlier.await()
                    assertEquals(HttpStatusCode.Forbidden, refused.status)
                    assertEquals("rest_api_off", JSONObject(refused.bodyAsText()).getString("error"))
                    state
                }
                browser.get("/api/v1/ha/oauth/callback?state=$sidebarState&code=fixture-code") {
                    header(HttpHeaders.Host, panelHost)
                }
                assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)
                assertEquals(HttpStatusCode.Found, browser.get(start) { header(HttpHeaders.Host, panelHost) }.status)
            }
        }
    }

    @Test fun `REST off preserves native loopback sign-in`() = withOAuth { fixture, _ ->
        activateRestOff(fixture.config)
        testApplication {
            application { fixture.server.mount(this) { "127.0.0.1" } }
            val browser = createClient { followRedirects = false }
            val response = browser.get("/api/v1/ha/oauth/panel-start?ha_url=http%3A%2F%2Fha.example%3A8123") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertEquals(HttpStatusCode.Found, response.status)
            assertEquals("ha.example", Url(requireNotNull(response.headers[HttpHeaders.Location])).host)
        }
    }

    @Test fun `native sign-in trusts local socket addresses for the chosen panel address`() {
        val panel = "192.0.2.4"
        assertTrue(ownsHaOAuthSocket("127.0.0.1", "127.0.0.1", null))
        assertTrue(ownsHaOAuthSocket("::1", "::1", null))
        assertTrue(ownsHaOAuthSocket("::ffff:$panel", panel, panel))
        assertFalse(ownsHaOAuthSocket("192.0.2.5", panel, panel))
        assertFalse(ownsHaOAuthSocket(panel, "192.0.2.5", panel))
        assertFalse(ownsHaOAuthSocket(panel, panel, null))
    }

    @Test fun `REST-off refuses a LAN start and preserves an authenticated sidebar attempt`() = withOAuth { fixture, exchanges ->
        assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
        activateRestOff(fixture.config)
        testApplication {
            application { fixture.mount(this) }
            startApplication()
            val sidebar = startManagedSignIn(fixture, CommandOrigin.user("fixture-user"))
            assertEquals(200, sidebar.status)
            val state = Url((sidebar.result as JSONObject).getString("authorization_url")).parameters["state"]

            val lan = startManagedSignIn(fixture, CommandOrigin.peer("192.0.2.5"))
            assertEquals(403, lan.status)
            assertEquals("ha-binding-owner-required", (lan.result as JSONObject).getString("error"))

            val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertTrue(callback.bodyAsText().contains("Home Assistant did not accept this sign-in."))
            assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)
        }
    }

    @Test fun `a callback cannot upgrade a pre-grant LAN attempt to owner authority`() {
        val authorities = mutableListOf<Boolean>()
        withOAuth(
            exchangeResult = HaLink.AuthorizationCodeExchange.Success(HaLink.OAuthTokens("fixture", "fixture-refresh", 3600)),
            apply = { ownerAuthorized ->
                authorities += ownerAuthorized
                ApplyAcceptedResult.HaBindingOwnerRequired
            },
        ) { fixture, _ ->
            assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                val fresh = startManagedSignIn(fixture, CommandOrigin.peer("192.0.2.5"))
                assertEquals(200, fresh.status)
                val state = Url((fresh.result as JSONObject).getString("authorization_url")).parameters["state"]
                activateRestOff(fixture.config)

                val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                    header(HttpHeaders.Host, "127.0.0.1:8888")
                }
                assertEquals(HttpStatusCode.BadRequest, callback.status)
                assertEquals(listOf(false), authorities)
                assertEquals("original", fixture.config.haToken)
                assertTrue(fixture.config.restApiAuthorization().off)
            }
        }
    }

    @Test fun `unconfigured OAuth status is a passive no-store read`() = withOAuth { fixture, _ ->
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.get("/api/v1/ha/oauth/status")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("no-store", response.headers["Cache-Control"])
                assertEquals("{\"phase\":\"not_configured\"}", response.bodyAsText())
            }
        }
    }

    @Test fun `cancelled browser sign-in consumes its state without saving credentials`() = withOAuth { fixture, exchanges ->
        testApplication {
            application { fixture.mount(this) }
            val start = client.submitForm(
                "/api/v1/ha/oauth/start",
                Parameters.build {
                    append("ha_url", "http://ha.example:8123")
                    append("return_surface", "setup")
                    append("ui_locale", "en")
                },
            ) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertEquals(HttpStatusCode.OK, start.status)
            val authorization = Url(JSONObject(start.bodyAsText()).getString("authorization_url"))
            assertEquals("ha.example", authorization.host)
            val state = requireNotNull(authorization.parameters["state"])
            val callback = "/api/v1/ha/oauth/callback?state=$state&error=access_denied"
            val cancelled = client.get(callback) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertEquals(HttpStatusCode.BadRequest, cancelled.status)
            assertTrue(cancelled.bodyAsText().contains("Home Assistant sign-in was cancelled."))
            assertTrue(cancelled.bodyAsText().contains("Back to Setup"))
            val replay = client.get(callback) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertTrue(replay.bodyAsText().contains("expired or was already used"))
            assertEquals(0, exchanges.size)
            assertEquals("", fixture.config.haToken)
            assertEquals("", fixture.config.haUrl)
        }
    }

    @Test fun `rejected code reaches the exchange once and never changes the HA owner`() = withOAuth { fixture, exchanges ->
        testApplication {
            application { fixture.mount(this) }
            val start = client.submitForm(
                "/api/v1/ha/oauth/start",
                Parameters.build { append("ha_url", "http://ha.example:8123") },
            ) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertEquals(HttpStatusCode.OK, start.status)
            val state = Url(JSONObject(start.bodyAsText()).getString("authorization_url")).parameters["state"]
            val callback = "/api/v1/ha/oauth/callback?state=$state&code=fixture-code"
            val rejected = client.get(callback) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertEquals(HttpStatusCode.BadRequest, rejected.status)
            assertTrue(rejected.bodyAsText().contains("Home Assistant did not accept this sign-in."))
            client.get(callback) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)
            assertEquals("", fixture.config.haToken)
            assertEquals("", fixture.config.haRefreshToken)
        }
    }

    private suspend fun startManagedSignIn(fixture: PaneldServerHttpFixture, origin: CommandOrigin) =
        requireNotNull(fixture.manageTable["ha.oauth.start"]).handler.handle(ManageRequest(
            "ha.oauth.start",
            JSONObject().put("ha_url", "http://ha.example:8123"),
            origin.withHeaders(mapOf(HttpHeaders.Host to "127.0.0.1:8888")),
            null,
        ))

    private fun activateRestOff(config: Config) {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), null, fallbackKey = key,
        ))
        assertTrue(config.restApiAuthorization().off)
    }

    private fun withOAuth(
        exchangeResult: HaLink.AuthorizationCodeExchange = HaLink.AuthorizationCodeExchange.Rejected,
        apply: (Boolean) -> ApplyAcceptedResult = { error("Rejected exchange must not commit") },
        beforeCatalogue: () -> Unit = {},
        block: (PaneldServerHttpFixture, MutableList<String>) -> Unit,
    ) {
        PaneldServerHttpFixture().use { fixture ->
            fun field(name: String, value: Any) {
                PaneldServer::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .set(fixture.server, value)
            }
            val exchanges = mutableListOf<String>()
            val exchange: (String, String, String) -> HaLink.AuthorizationCodeExchange = { url, code, client ->
                exchanges += "$url|$code|$client"
                exchangeResult
            }
            // Source-text reason: exercise the production callback copy from the packaged catalogue.
            field("haOAuth", HaOAuthRuntime(
                fixture.config,
                { beforeCatalogue(); CatalogueLoader { File("src/main/assets", it).readText() } },
                exchange,
                AutoBrightnessHttpApi.UNAVAILABLE,
                { _, attempt -> apply(attempt.haBindingOwnerAuthorized) },
                { error("Rejected exchange must not evaluate setup") },
            ))
            block(fixture, exchanges)
        }
    }
}
