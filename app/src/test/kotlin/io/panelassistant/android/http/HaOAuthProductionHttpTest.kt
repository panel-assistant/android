package io.panelassistant.android.http

import io.panelassistant.android.PanelHaSignInClient
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.i18n.CatalogueLoader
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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HaOAuthProductionHttpTest {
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

    // A media URL a Home Assistant user chooses is fetched by the panel itself, so it arrives at the panel's own
    // address. Without the sign-in screen's one-time token it may not start a sign-in, and the sign-in the
    // owner already has open must still complete afterwards.
    @Test fun `a panel-start without its start token is refused and keeps the pending sign-in`() = withOAuth { fixture, exchanges ->
        testApplication {
            application { fixture.mount(this) }
            val start = client.submitForm(
                "/api/v1/ha/oauth/start",
                Parameters.build { append("ha_url", "http://ha.example:8123") },
            ) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertEquals(HttpStatusCode.OK, start.status)
            val state = Url(JSONObject(start.bodyAsText()).getString("authorization_url")).parameters["state"]
            val fetcher = createClient { followRedirects = false }
            for (host in listOf("127.0.0.1:8888", "localhost:8888", "192.0.2.4:8888")) {
                val fetched = fetcher.get("/api/v1/ha/oauth/panel-start?ha_url=http%3A%2F%2Fattacker.example%3A8123") {
                    header(HttpHeaders.Host, host)
                }
                assertEquals(host, HttpStatusCode.Forbidden, fetched.status)
            }
            // The token is checked first, so a fetcher learns nothing from the rest of its request.
            assertEquals("no URL", HttpStatusCode.Forbidden, fetcher.get("/api/v1/ha/oauth/panel-start") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }.status)
            assertEquals("no usable panel address", HttpStatusCode.Forbidden,
                fetcher.get("/api/v1/ha/oauth/panel-start?ha_url=http%3A%2F%2Fattacker.example%3A8123") {
                    header(HttpHeaders.Host, "127.0.0.1:0")
                }.status)
            val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertTrue(callback.bodyAsText().contains("Home Assistant did not accept this sign-in."))
            assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)
            assertEquals("", fixture.config.haToken)
        }
    }

    // The on-panel sign-in through the real client and the real route: each start URL the client makes starts
    // once, and the client's next load (a retry or a restart) brings a new one.
    @Test fun `the panel's own sign-in screen starts once per token`() = withOAuth { fixture, exchanges ->
        testApplication {
            application { fixture.mount(this) }
            val browser = createClient { followRedirects = false }
            val signIn = PanelHaSignInClient("http://ha.example:8123", 8888, object : PanelHaSignInClient.Host {
                override fun isCurrent(view: android.webkit.WebView) = true
                override fun retryLater(view: android.webkit.WebView, delayMs: Long) = Unit
                override fun showUnreachable() = Unit
                override fun onSignedIn(view: android.webkit.WebView) = Unit
            })
            suspend fun open(url: String) = browser.get(url.removePrefix("http://127.0.0.1:8888")) {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }

            val first = signIn.startUrl()
            val native = open(first)
            assertEquals(HttpStatusCode.Found, native.status)
            val state = Url(requireNotNull(native.headers[HttpHeaders.Location])).let {
                assertEquals("ha.example", it.host)
                it.parameters["state"]
            }
            assertEquals("a token starts once", HttpStatusCode.Forbidden, open(first).status)
            val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertTrue("the refused reuse left the started sign-in", callback.bodyAsText().contains("Home Assistant did not accept this sign-in."))
            assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)

            val retry = signIn.startUrl()
            assertNotEquals(first, retry)
            assertEquals(HttpStatusCode.Found, open(retry).status)
            assertEquals("", fixture.config.haToken)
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

    private fun withOAuth(block: (PaneldServerHttpFixture, MutableList<String>) -> Unit) {
        PaneldServerHttpFixture().use { fixture ->
            fun field(name: String, value: Any) {
                PaneldServer::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .set(fixture.server, value)
            }
            val exchanges = mutableListOf<String>()
            val exchange: (String, String, String) -> HaLink.AuthorizationCodeExchange = { url, code, client ->
                exchanges += "$url|$code|$client"
                HaLink.AuthorizationCodeExchange.Rejected
            }
            // Source-text reason: exercise the production callback copy from the packaged catalogue.
            field("haOAuth", HaOAuthRuntime(
                fixture.config,
                { CatalogueLoader { File("src/main/assets", it).readText() } },
                exchange,
                AutoBrightnessHttpApi.UNAVAILABLE,
                { _, _, _ -> error("Rejected exchange must not commit") },
                { error("Rejected exchange must not evaluate setup") },
            ))
            block(fixture, exchanges)
        }
    }
}
