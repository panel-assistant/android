package io.panelassistant.android.http

import android.content.ContextWrapper
import android.os.Handler
import android.os.SystemClock
import android.webkit.ValueCallback
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardSurface
import io.panelassistant.android.PanelHaSignInClient
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.SystemDashboardSurface
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.stableOwner
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.haUrlHandover
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.util.HaLink
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.testing.testApplication
import io.panelassistant.android.testsupport.packagedCatalogues
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HaOAuthProductionHttpTest {
    @Test fun `OAuth rebinding removes the former Home Assistant certificate`() =
        signInWithStoredCertificate("https://replacement.example", keepCertificate = false)

    @Test fun `first OAuth sign-in removes a certificate without an existing Home Assistant address`() =
        signInWithStoredCertificate("https://replacement.example", keepCertificate = false, previousHaUrl = "")

    @Test fun `OAuth sign-in for the same Home Assistant keeps its certificate`() =
        signInWithStoredCertificate("https://ha.example/", keepCertificate = true)

    @Test fun `a browser start is the owner's only from the panel's own loopback pages`() {
        assertTrue(ownsHaOAuthSocket("127.0.0.1"))
        assertTrue(ownsHaOAuthSocket("::1"))
        assertFalse(ownsHaOAuthSocket("192.0.2.4"))
        assertFalse(ownsHaOAuthSocket("::ffff:192.0.2.4"))
        assertFalse(ownsHaOAuthSocket("not-an-address"))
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

    // The on-panel sign-in through the real client and the real route, with REST off: each start URL the client
    // makes starts once, and the client's next load (a retry or a restart) brings a new one.
    @Test fun `REST off the panel's own sign-in screen starts once per token`() = withOAuth { fixture, exchanges ->
        assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
        activateRestOff(fixture.config)
        var peer = "127.0.0.1"
        testApplication {
            application { fixture.server.mount(this) { peer } }
            startApplication()
            val browser = createClient { followRedirects = false }
            val signIn = PanelHaSignInClient("http://ha.example:8123", 8888, object : PanelHaSignInClient.Host {
                override fun isCurrent(view: io.panelassistant.android.DashboardSurface) = true
                override fun retryLater(view: io.panelassistant.android.DashboardSurface, delayMs: Long) = Unit
                override fun showUnreachable() = Unit
                override fun onSignedIn(view: io.panelassistant.android.DashboardSurface) = Unit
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
            assertEquals("original", fixture.config.haToken)
        }
    }

    // The way back for a panel whose managed sign-in Home Assistant no longer holds: with REST off the LAN
    // cannot start a sign-in, and the panel's own screen can. Completing it replaces the managed credential.
    @Test fun `REST off the panel's own sign-in replaces a managed sign-in`() = withOAuth(
        exchangeResult = HaLink.AuthorizationCodeExchange.Success(HaLink.OAuthTokens("fixture", "fixture-refresh", 3600)),
    ) { fixture, _ ->
        assertTrue(fixture.config.setHaConnection("https://ha.example", "managed-access"))
        fixture.config.setHaRefreshToken("managed-refresh")
        fixture.values[HaConnectionRoutes.MANAGED_REFRESH_KEY] = HaConnectionRoutes.refreshFingerprint("managed-refresh")
        assertTrue(HaConnectionRoutes.isManaged(fixture.config, fixture.config.haAuthSnapshot().stableOwner()))
        activateRestOff(fixture.config)
        testApplication {
            application { fixture.server.mount(this) { "127.0.0.1" } }
            startApplication()
            val browser = createClient { followRedirects = false }
            val signIn = PanelHaSignInClient("https://ha.example", 8888, object : PanelHaSignInClient.Host {
                override fun isCurrent(view: io.panelassistant.android.DashboardSurface) = true
                override fun retryLater(view: io.panelassistant.android.DashboardSurface, delayMs: Long) = Unit
                override fun showUnreachable() = Unit
                override fun onSignedIn(view: io.panelassistant.android.DashboardSurface) = Unit
            })
            val started = browser.get(signIn.startUrl().removePrefix("http://127.0.0.1:8888")) {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertEquals(HttpStatusCode.Found, started.status)
            val state = Url(requireNotNull(started.headers[HttpHeaders.Location])).parameters["state"]
            val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertEquals(callback.bodyAsText(), HttpStatusCode.OK, callback.status)
            assertEquals("fixture-refresh", fixture.config.haRefreshToken)
            assertEquals("fixture", fixture.config.haToken)
            assertFalse(HaConnectionRoutes.isManaged(fixture.config, fixture.config.haAuthSnapshot().stableOwner()))
        }
    }

    // The panel puts Home Assistant's login on its own screen as soon as it has an address, while the owner is still
    // on the phone. The panel keeps its unfinished sign-in for up to an hour.
    @Test fun `a login typed on the panel nine minutes after its page appeared signs the panel in`() =
        assertEquals(SIGNED_IN_AT_ONCE, signInOnThePanelAfter(minutes = 9))

    @Test fun `a login typed on the panel eleven minutes after its page appeared signs the panel in`() =
        assertEquals(SIGNED_IN_AT_ONCE, signInOnThePanelAfter(minutes = 11))

    @Test fun `a login still waiting on the panel expires at one hour`() {
        val expired = signInOnThePanelAfter(minutes = 60)
        assertEquals("", expired.storedSignIn)
        assertEquals(0, expired.handedOver)
        assertTrue(expired.asksToLogInAgain)
    }

    @Test fun `a browser sign-in still expires after ten minutes`() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { panel ->
            withOAuth { fixture, exchanges ->
                testApplication {
                    application {
                        intercept(ApplicationCallPipeline.Setup) { withContext(panel) { proceed() } }
                        fixture.server.mount(this) { "127.0.0.1" }
                    }
                    withContext(panel) {
                        SystemClock.beginSensorTest()
                        val start = client.submitForm(
                            "/api/v1/ha/oauth/start",
                            Parameters.build { append("ha_url", "https://ha.example") },
                        ) { header(HttpHeaders.Host, "127.0.0.1:8888") }
                        assertEquals(HttpStatusCode.OK, start.status)
                        val state = Url(JSONObject(start.bodyAsText()).getString("authorization_url")).parameters["state"]
                        SystemClock.advanceSensorTest(600_001L)
                        val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                            header(HttpHeaders.Host, "127.0.0.1:8888")
                        }
                        assertEquals(HttpStatusCode.BadRequest, callback.status)
                        assertTrue(callback.bodyAsText().contains("sign-in link is no longer valid"))
                        assertTrue(exchanges.isEmpty())
                    }
                }
            }
        }
    }

    /** What the owner has after one correct login on the panel's own screen, left alone for [minutes] beforehand. */
    private data class PanelSignIn(val panelSaid: String, val storedSignIn: String, val handedOver: Int, val asksToLogInAgain: Boolean)

    private fun signInOnThePanelAfter(minutes: Int): PanelSignIn {
        lateinit var outcome: PanelSignIn
        // The panel's clock and Handler belong to one thread here, so the screen and the server's routes share it.
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { panel ->
            withOAuth(
                exchangeResult = HaLink.AuthorizationCodeExchange.Success(HaLink.OAuthTokens("fixture", "fixture-refresh", 3600)),
            ) { fixture, _ ->
                assertTrue(fixture.config.setHaConnection("https://ha.example", null))
                testApplication {
                    application {
                        intercept(ApplicationCallPipeline.Setup) { withContext(panel) { proceed() } }
                        fixture.server.mount(this) { "127.0.0.1" }
                    }
                    startApplication()
                    val browser = createClient { followRedirects = false }
                    withContext(panel) {
                        SystemClock.beginSensorTest()
                        val screen = PanelSignInScreen(browser)
                        screen.loadUrl(screen.signIn.startUrl())
                        screen.settle()
                        assertTrue("Home Assistant's login is up: ${screen.address}", screen.showsLogin)

                        repeat(minutes) {
                            SystemClock.advanceSensorTest(60_000)
                            screen.settle()
                        }
                        screen.logIn()
                        val said = screen.text
                        SystemClock.advanceSensorTest(PanelHaSignInClient.CALLBACK_RESTART_MS)
                        screen.settle()
                        outcome = PanelSignIn(said, fixture.config.haToken, screen.signedIn, screen.showsLogin)
                    }
                }
            }
        }
        return outcome
    }

    /** The panel's sign-in page under its real client, loading from the real routes; Home Assistant accepts every login. */
    private class PanelSignInScreen(private val browser: HttpClient) : SystemDashboardSurface(ContextWrapper(null)) {
        var signedIn = 0
        var address = ""
        private var html = ""
        private var requested: String? = null
        private val main = Handler()
        val signIn: PanelHaSignInClient = PanelHaSignInClient("https://ha.example", 8888, object : PanelHaSignInClient.Host {
            override fun isCurrent(view: DashboardSurface) = true
            override fun retryLater(view: DashboardSurface, delayMs: Long) {
                main.postDelayed({ reopen() }, delayMs)
            }
            override fun showUnreachable() = error("the sign-in page was given up")
            override fun onSignedIn(view: DashboardSurface) { signedIn++ }
        })
        val showsLogin get() = address.startsWith("https://ha.example/auth/authorize?")
        val text get() = Regex("<h1>(.*?)</h1><p>(.*?)</p>").find(html)?.destructured?.let { (heading, body) -> "$heading: $body" }.orEmpty()

        private fun reopen() = loadUrl(signIn.startUrl())

        override fun getUrl() = address
        override fun loadUrl(url: String) { requested = url }
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            val status = Regex("dataset\\.haOauthStatus=\"(\\w+)\"").find(html)?.groupValues?.get(1).orEmpty()
            resultCallback?.onReceiveValue("\"$status\"")
        }

        /** Finish the load asked for, if any. */
        suspend fun settle() {
            val url = requested ?: return
            requested = null
            open(url)
        }

        /** The owner types the right user name and password: Home Assistant sends the page to the panel's callback. */
        suspend fun logIn() {
            val login = Url(address).parameters
            open("${login["redirect_uri"]}?state=${login["state"]}&code=fixture-code")
        }

        private suspend fun open(url: String) {
            val response = browser.get(url.removePrefix("http://127.0.0.1:8888")) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            address = response.headers[HttpHeaders.Location] ?: url
            html = response.bodyAsText()
            signIn.onPageFinished(this, address)
        }
    }

    // A media URL a Home Assistant user chooses is fetched by the panel itself, so it arrives from loopback or
    // the panel's own LAN address. Neither may start a sign-in, whatever the REST state, and the sign-in the
    // owner already has open must still complete afterwards.
    @Test fun `a panel-start from the panel's own addresses without its start token is refused and keeps the pending sign-in`() =
        withOAuth { fixture, exchanges ->
            assertTrue(fixture.config.setHaConnection("http://ha.example:8123", "original"))
            activateRestOff(fixture.config)
            var peer = "127.0.0.1"
            testApplication {
                application { fixture.server.mount(this) { peer } }
                startApplication()
                val sidebar = startManagedSignIn(fixture, CommandOrigin.user("fixture-user"))
                assertEquals(200, sidebar.status)
                val state = Url((sidebar.result as JSONObject).getString("authorization_url")).parameters["state"]
                val fetcher = createClient { followRedirects = false }
                suspend fun fetch(host: String) =
                    fetcher.get("/api/v1/ha/oauth/panel-start?ha_url=http%3A%2F%2Fattacker.example%3A8123") {
                        header(HttpHeaders.Host, host)
                    }

                for ((address, host) in listOf("127.0.0.1" to "127.0.0.1:8888", "::1" to "localhost:8888", "192.0.2.4" to "192.0.2.4:8888")) {
                    peer = address
                    assertEquals("REST off, $address", HttpStatusCode.Forbidden, fetch(host).status)
                }
                // The token is checked first, so a fetcher learns nothing from the rest of its request.
                peer = "127.0.0.1"
                assertEquals("no URL", HttpStatusCode.Forbidden, fetcher.get("/api/v1/ha/oauth/panel-start") {
                    header(HttpHeaders.Host, "127.0.0.1:8888")
                }.status)
                assertEquals("no usable panel address", HttpStatusCode.Forbidden, fetch("127.0.0.1:0").status)
                assertTrue(fixture.config.forgetRestApiSession())
                assertFalse(fixture.config.restApiAuthorization().off)
                peer = "127.0.0.1"
                assertEquals("REST on, loopback", HttpStatusCode.Forbidden, fetch("127.0.0.1:8888").status)

                val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                    header(HttpHeaders.Host, "127.0.0.1:8888")
                }
                assertTrue(callback.bodyAsText().contains("Home Assistant did not accept this sign-in."))
                assertEquals(listOf("http://ha.example:8123|fixture-code|http://127.0.0.1:8888/"), exchanges)
                assertEquals("original", fixture.config.haToken)
            }
        }

    @Test fun `a callback cannot upgrade a pre-grant LAN attempt to owner authority`() {
        val authorities = mutableListOf<Boolean>()
        withOAuth(
            exchangeResult = HaLink.AuthorizationCodeExchange.Success(HaLink.OAuthTokens("fixture", "fixture-refresh", 3600)),
            apply = { ownerAuthorized ->
                authorities += ownerAuthorized
                ApplyAcceptedResult.Stale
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
            assertTrue(cancelled.bodyAsText().contains("Home Assistant ended this sign-in before it was complete."))
            assertTrue(cancelled.bodyAsText().contains("Back to Setup"))
            val replay = client.get(callback) { header(HttpHeaders.Host, "127.0.0.1:8888") }
            assertTrue(replay.bodyAsText().contains("sign-in link is no longer valid"))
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

    private fun signInWithStoredCertificate(
        haUrl: String,
        keepCertificate: Boolean,
        previousHaUrl: String = "https://ha.example",
    ) = withOAuth(
        exchangeResult = HaLink.AuthorizationCodeExchange.Success(HaLink.OAuthTokens("fixture", "fixture-refresh", 3600)),
    ) { fixture, _ ->
        val certificate = HaServerTrust.toPem(
            HaServerTrust.parsePem(requireNotNull(javaClass.getResource("/ha-server-trust/ca.pem")).readText()),
        )
        if (previousHaUrl.isNotBlank()) assertTrue(fixture.config.setHaConnection(previousHaUrl, "original"))
        assertEquals(previousHaUrl, fixture.config.haUrl)
        assertEquals("", fixture.config.haUrlHandover)
        fixture.values[HaServerTrust.SETTING_KEY] = certificate
        assertEquals(certificate, fixture.config.stringPref(HaServerTrust.SETTING_KEY))
        activateRestOff(fixture.config)
        testApplication {
            application { fixture.mount(this) }
            startApplication()
            val started = startManagedSignIn(fixture, CommandOrigin.user("fixture-user"), haUrl)
            assertEquals(200, started.status)
            val state = requireNotNull(Url((started.result as JSONObject).getString("authorization_url")).parameters["state"])
            val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=fixture-code") {
                header(HttpHeaders.Host, "127.0.0.1:8888")
            }
            assertEquals(callback.bodyAsText(), HttpStatusCode.OK, callback.status)
            assertEquals(haUrl.trimEnd('/'), fixture.config.haUrl)
            assertEquals("fixture", fixture.config.haToken)
            assertEquals("fixture-refresh", fixture.config.haRefreshToken)
            assertEquals(if (keepCertificate) certificate else "", fixture.config.stringPref(HaServerTrust.SETTING_KEY))
        }
    }

    private suspend fun startManagedSignIn(
        fixture: PaneldServerHttpFixture,
        origin: CommandOrigin,
        haUrl: String = "http://ha.example:8123",
    ) =
        requireNotNull(fixture.manageTable["ha.oauth.start"]).handler.handle(ManageRequest(
            "ha.oauth.start",
            JSONObject().put("ha_url", haUrl),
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
        apply: ((Boolean) -> ApplyAcceptedResult)? = null,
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
            val transaction by lazy { oauthTransaction(fixture) }
            field("haOAuth", HaOAuthRuntime(
                fixture.config,
                { packagedCatalogues() },
                exchange,
                AutoBrightnessHttpApi.UNAVAILABLE,
                { accepted, owner, epoch, ownerAuthorized ->
                    check(exchangeResult is HaLink.AuthorizationCodeExchange.Success) { "Rejected exchange must not commit" }
                    apply?.invoke(ownerAuthorized) ?: transaction.applyAccepted(
                        accepted,
                        expectedHaAuthOwner = owner,
                        expectedHaOAuthEpoch = epoch,
                        haBindingOwnerAuthorized = ownerAuthorized,
                        admit = { true },
                    )
                },
                { false },
            ))
            block(fixture, exchanges)
        }
    }

    private fun oauthTransaction(fixture: PaneldServerHttpFixture): AcceptedConfigTransaction {
        val config = fixture.config
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "OAuth panel")
        return AcceptedConfigTransaction(
            config = config,
            revisions = RevisionStore(fixture.directory),
            rendererPreparation = RendererPreparationCoordinator(
                builtinPackage = SystemController.BUILTIN_DASHBOARD,
                state = { error("Unexpected renderer preparation") },
                borrow = { error("Unexpected Companion borrow") },
                persist = { error("Unexpected Companion persistence") },
            ),
            system = SystemController(FakeSystemEnv(), FakeRootShell(), FakeDaemon(), sdkInt = 27),
            values = ConfigValueProjection(
                config = config,
                configLiveValues = { emptyMap() },
                renderedLiveValues = { error("Unexpected page render") },
                pendingLiveSettings = { emptyMap() },
                stalledLiveSettings = { emptySet() },
                proximityJson = { error("Unexpected page render") },
                powerSafetyJson = { error("Unexpected page render") },
                haAreaCatalogJson = { error("Unexpected page render") },
            ),
            applySetting = { _, _ -> error("Unexpected live setting") },
            onEntityTargetChanged = {},
            setEntityLearningEnabled = { error("Unexpected entity-learning transition") },
            effectiveDashboardIsBuiltin = { false },
            requestTameReconcileAfterCommit = { error("Unexpected package reconcile") },
            snapInvalidate = {},
            onReconfigure = {},
        )
    }

    private companion object {
        val SIGNED_IN_AT_ONCE = PanelSignIn(
            panelSaid = "Home Assistant configured: Home Assistant is configured.",
            storedSignIn = "fixture", handedOver = 1, asksToLogInAgain = false,
        )
    }
}
