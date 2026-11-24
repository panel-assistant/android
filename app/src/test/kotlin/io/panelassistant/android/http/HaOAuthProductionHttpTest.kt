package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.util.HaLink
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.server.testing.testApplication
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaOAuthProductionHttpTest {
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

    @Test fun `REST off refuses a LAN panel sign-in start and keeps the panel's own`() = withOAuth { fixture, exchanges ->
        assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
        activateRestOff(fixture.config)
        var peer = "192.0.2.5"
        testApplication {
            application { fixture.server.mount(this) { peer } }
            val browser = createClient { followRedirects = false }
            suspend fun start() = browser.get("/api/v1/ha/oauth/panel-start?ha_url=http%3A%2F%2Fha.example%3A8123") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertEquals(HttpStatusCode.Forbidden, start().status)
            assertEquals("original", fixture.config.haToken)

            peer = "127.0.0.1"
            val native = start()
            assertEquals(HttpStatusCode.Found, native.status)
            assertEquals("ha.example", Url(requireNotNull(native.headers[HttpHeaders.Location])).host)
            assertTrue(exchanges.isEmpty())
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
                { CatalogueLoader { File("src/main/assets", it).readText() } },
                exchange,
                AutoBrightnessHttpApi.UNAVAILABLE,
                { _, _, _, ownerAuthorized -> apply(ownerAuthorized) },
                { error("Rejected exchange must not evaluate setup") },
            ))
            block(fixture, exchanges)
        }
    }
}
