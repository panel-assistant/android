package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.setupIdentityConfirmed
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.releaseRemovedEntry
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.util.HaLink
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.device.profile.DataDeviceProfile
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.testProfileDocument
import io.panelassistant.android.haUrl
import io.panelassistant.android.panelassistant.PanelAssistantManagement
import io.panelassistant.android.panelassistant.PanelAssistantManagementRequests
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * After a verified Panel Assistant grant, the owner's REST API setting applies across binding changes.
 * Loopback keeps access. The recorded session addresses and paired proofs allow remote reads.
 */
class RestApiOffTest {
    private val lan = "192.168.50.20"
    private val session = "192.168.50.9"

    private val pairing by lazy { newPairing() }
    private val capability = listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL)

    private fun newPairing(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun grant(config: Config, peer: String? = session, key: KeyPair = pairing) =
        assertTrue(config.recordRestApiSession(
            capability, listOfNotNull(peer?.let(InetAddress::getByName)), fallbackKey = key.public.encoded.hex(),
        ))

    /** The full production mount with the request's peer set as the listener would see it. */
    private fun served(block: suspend ApplicationTestBuilder.(config: Config, fixture: PaneldServerHttpFixture, peer: (String) -> Unit) -> Unit) =
        withFullReadServer { config, fixture -> served(fixture) { peer -> block(config, fixture, peer) } }

    private fun served(fixture: PaneldServerHttpFixture, block: suspend ApplicationTestBuilder.(peer: (String) -> Unit) -> Unit) {
        var current = lan
        testApplication {
            application {
                intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = current }
                fixture.server.mount(this) { current }
            }
            block { current = it }
        }
    }

    private suspend fun ApplicationTestBuilder.read(path: String): HttpResponse =
        client.get(path) { header(HttpHeaders.Cookie, "wiz_escape=1") }

    private suspend fun assertOff(response: HttpResponse, what: String) {
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.Forbidden, response.status, "$what: $text")
        assertEquals("rest_api_off", JSONObject(text).getString("error"), what)
    }

    /** The API read itself answers: the gate let it through. */
    private suspend fun assertApi(response: HttpResponse, what: String) =
        assertEquals(HttpStatusCode.OK, response.status, "$what: ${response.bodyAsText()}")

    /** A path this fixture cannot render (it may answer 500), but the gate did not refuse it. */
    private suspend fun assertServed(response: HttpResponse, what: String) {
        val text = response.bodyAsText()
        assertNotEquals(HttpStatusCode.Forbidden, response.status, "$what: $text")
        assertFalse(text.contains("rest_api_off"), "$what: $text")
    }

    @Test fun `granted and off a LAN peer reaches only the stub while the session address retains reads`() =
        served { config, _, peer ->
            assertApi(read("/api/v1/config"), "configuration is available before the first grant")
            assertServed(read("/api/v1/setup"), "setup is available before the first grant")
            grant(config)

            peer(lan)
            assertOff(read("/api/v1/config"), "LAN config read")
            assertOff(read("/api/v1/setup"), "setup is not a stub path")
            assertOff(read("/api//config"), "another spelling of a non-stub path")
            assertServed(read("/health"), "health")
            assertServed(read("/api/v1/health"), "health under /api/v1")
            assertServed(read("/configure"), "the Configure page")
            assertServed(read("/"), "the info page")

            peer("127.0.0.1")
            assertServed(read("/api/v1/setup"), "loopback setup read (MainActivity)")
            assertApi(read("/api/v1/config"), "loopback config read")

            peer(session)
            assertApi(read("/api/v1/config"), "the session's own address")
            assertOff(read("/api/v1/config/export?include_secrets=1"), "unsigned credential export")
            peer("::ffff:$session")
            assertApi(read("/api/v1/config"), "the session's address in IPv4-mapped form")
            peer("192.168.50.10")
            assertOff(read("/api/v1/config"), "a neighbour of the session address")

            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            peer(lan)
            assertApi(read("/api/v1/config"), "the owner turned the REST API on")
        }

    @Test fun `a dual-stack Home Assistant can read from either family`() = served { config, _, peer ->
        val v4 = "192.168.50.8"
        // A ULA: the listener's LAN guard refuses a global IPv6 source before this gate is reached.
        val v6 = "fd12:3456:789a::8"
        assertTrue(config.recordRestApiSession(
            capability, listOf(InetAddress.getByName(v6), InetAddress.getByName(v4)), fallbackKey = pairing.public.encoded.hex(),
        ))
        peer(v4)
        assertApi(read("/api/v1/config"), "Home Assistant's IPv4 address")
        peer(v6)
        assertApi(read("/api/v1/config"), "Home Assistant's IPv6 address (the session's)")
        peer("fd12:3456:789a::9")
        assertOff(read("/api/v1/config"), "a third address")
        // A later hello with no reported address keeps the whole set.
        grant(config, peer = null)
        peer(v4)
        assertApi(read("/api/v1/config"), "the set survives a hello with no address")
    }

    @Test fun `a hello with no reported address keeps the last session address`() = served { config, _, peer ->
        grant(config)
        grant(config, peer = null)
        assertEquals(session, config.haSessionPeer)
        peer(session)
        assertApi(read("/api/v1/config"), "the last session address")
        peer(lan)
        assertOff(read("/api/v1/config"), "a LAN peer")
    }

    @Test fun `authenticated removal lets Home Assistant add the panel again`() = served { config, _, peer ->
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        grant(config)
        peer(lan)
        assertOff(read("/api/v1/setup"), "granted and off")
        // The current route's Panel Assistant refused the hello entry_removed.
        assertTrue(io.panelassistant.android.releaseRemovedEntry(config, io.panelassistant.android.HaConnectionRoutes.current(config)))
        assertFalse(config.restApiOptionalGranted)
        assertServed(read("/api/v1/setup"), "the next Home Assistant's setup read")
        val handover = post(mapOf("friendly_name" to "Added again"))
        assertEquals(HttpStatusCode.OK, handover.status, handover.bodyAsText())
        assertEquals("Added again", config.friendlyName)
        assertFalse(config.restApi)
        grant(config, peer = "192.168.50.10", key = newPairing())
        assertOff(read("/api/v1/config"), "REST is off after re-enrollment")
    }

    @Test fun `explicit recovery sign-in admits only the new Core setup read after managed removal`() =
        verifyReadd(previouslyManaged = true, restEnabled = false)

    @Test fun `explicit recovery sign-in admits only the new Core setup read after ordinary sign-in`() =
        verifyReadd(previouslyManaged = false, restEnabled = false)

    @Test fun `managed re-add also verifies the scoped proof with REST enabled`() =
        verifyReadd(previouslyManaged = true, restEnabled = true)

    private fun verifyReadd(previouslyManaged: Boolean, restEnabled: Boolean) =
        withFullReadServer { config, fixture ->
            assertTrue(config.setHaConnection("https://old-ha.example", "previous-access"))
            config.setHaRefreshToken("previous-refresh")
            if (previouslyManaged) {
                assertTrue(config.commit(config.editor().putString(
                    HaConnectionRoutes.MANAGED_REFRESH_KEY, HaConnectionRoutes.refreshFingerprint("previous-refresh"),
                )))
            }
            grant(config)
            if (restEnabled) assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            val oldBinding = HaConnectionRoutes.current(config)
            if (previouslyManaged) assertFalse(releaseRemovedEntry(config, oldBinding))
            fun field(name: String) =
                PaneldServer::class.java.getDeclaredField(name).apply { isAccessible = true }
            fun collaborator(name: String): Any = field(name).get(fixture.server)
            assertTrue(config.commit(config.editor().putString("dashboard_package", "com.example.dashboard")))
            config.setupIdentityConfirmed = true
            val setup = SetupState(
                config,
                collaborator("system") as io.panelassistant.android.control.SystemController,
                collaborator("entityLearning") as io.panelassistant.android.dashboard.EntityLearningManager,
                collaborator("profile") as io.panelassistant.android.device.DeviceProfile,
                object : android.content.ContextWrapper(null) {},
                { 0 },
                { io.panelassistant.android.DiscoveryResult() },
                { error("A foreign renderer does not use the built-in WebView") },
                { false },
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                collaborator("rendererPreparation") as io.panelassistant.android.util.RendererPreparationCoordinator,
                { false },
            )
            field("setupState").set(fixture.server, setup)
            field("haOAuth").set(fixture.server, HaOAuthRuntime(
                config,
                // Source-text reason: use the production callback copy from the packaged catalogue.
                { io.panelassistant.android.i18n.CatalogueLoader { File("src/main/assets", it).readText() } },
                { _, _, _ -> HaLink.AuthorizationCodeExchange.Success(HaLink.OAuthTokens("owner-access", "owner-refresh", 3600)) },
                AutoBrightnessHttpApi.UNAVAILABLE,
                { accepted, owner, epoch, ownerAuthorized ->
                    val tx = PaneldServer::class.java.getDeclaredMethod("acceptedConfigTransaction").apply {
                        isAccessible = true
                    }.invoke(fixture.server) as AcceptedConfigTransaction
                    tx.applyAccepted(
                        accepted, expectedHaAuthOwner = owner, expectedHaOAuthEpoch = epoch,
                        haBindingOwnerAuthorized = ownerAuthorized, admit = { true },
                    )
                },
                { false },
            ))
            served(fixture) { peer ->
                startApplication()
                val newCore = "192.168.50.18"
                peer(newCore)
                if (!restEnabled) assertOff(read("/api/v1/setup"), "setup before recovery")
                val start = requireNotNull(fixture.manageTable["ha.oauth.start"]).handler.handle(ManageRequest(
                    "ha.oauth.start",
                    JSONObject().put("ha_url", "https://new-ha.example"),
                    CommandOrigin.user("owner").withHeaders(mapOf(HttpHeaders.Host to "127.0.0.1:8888")),
                    null,
                ))
                assertEquals(200, start.status)
                val state = io.ktor.http.Url((start.result as JSONObject).getString("authorization_url")).parameters["state"]
                peer("127.0.0.1")
                val callback = client.get("/api/v1/ha/oauth/callback?state=$state&code=owner-code") {
                    header(HttpHeaders.Host, "127.0.0.1:8888")
                }
                assertEquals(HttpStatusCode.OK, callback.status, callback.bodyAsText())
                assertEquals("owner-refresh", config.haRefreshToken)
                val currentBinding = HaConnectionRoutes.current(config)
                peer(newCore)
                val proof = config.managedReaddSetupProof()
                    ?: throw AssertionError("Explicit recovery sign-in must stage a setup proof")
                suspend fun setupRead(supplied: String = proof) = client.get("/api/v1/setup") {
                    header(READD_SETUP_PROOF_HEADER, supplied)
                }
                assertFalse(releaseRemovedEntry(config, oldBinding, proof))
                assertFalse(releaseRemovedEntry(config, currentBinding))
                assertOff(setupRead(), "without a removal response carrying the proof for the new sign-in")

                assertTrue(releaseRemovedEntry(config, currentBinding, proof))
                assertOff(setupRead("invalid"), "wrong proof")
                if (!restEnabled) {
                    assertOff(read("/api/v1/setup"), "missing proof")
                    assertOff(post(mapOf("friendly_name" to "Blocked")), "writes stay off")
                }
                assertOff(client.get("/api/v1/config") { header(READD_SETUP_PROOF_HEADER, proof) }, "proof on another route")
                peer("127.0.0.1")
                assertOff(setupRead("invalid"), "wrong proof from loopback")
                setup.attest()
                peer(lan)
                val response = setupRead()
                assertApi(response, "setup read independently of the Core connection's ingress")
                val status = JSONObject(response.bodyAsText())
                assertEquals(setOf("complete"), status.keys().asSequence().toSet())
                assertTrue(status.getBoolean("complete"))
                assertFalse(config.restApiOptionalGranted)
                assertEquals(restEnabled, config.restApi)
                grant(config, "192.168.50.19", newPairing())
                assertOff(setupRead(), "recovery permission after the new session connects")
            }
        }

    @Test fun `the API stays off while a verified grant is unavailable`() = served { config, _, peer ->
        val configPath = "/api/v1/config"
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        grant(config)
        assertTrue(config.recordRestApiSession(listOf(PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT), InetAddress.getByName(session)))
        assertOff(read(configPath), "hello without the capability")
        assertFalse(read("/api/v1/health?rest_api_challenge=1").bodyAsText().contains("rest_api_challenge="))
        peer(session)
        assertOff(read(configPath), "former session peer without a grant")

        grant(config)
        assertTrue(config.recordRestApiSession(capability, InetAddress.getByName(session)))
        peer(lan)
        assertOff(read(configPath), "hello without a verifier after enrollment")
        assertFalse(read("/api/v1/health?rest_api_challenge=1").bodyAsText().contains("rest_api_challenge="))
        io.panelassistant.android.releaseRemovedEntry(config, io.panelassistant.android.HaConnectionRoutes.current(config))
        assertOff(read(configPath), "removal reported without a verified grant")
        peer("127.0.0.1")
        assertApi(read(configPath), "loopback remains available")
    }

    @Test fun `an owner binding change keeps the API off and clears the old session's access`() = served { config, _, peer ->
        val configPath = "/api/v1/config"
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        grant(config)
        peer(session)
        assertApi(read(configPath), "original Home Assistant access")

        peer("127.0.0.1")
        val newUrl = "http://other-ha.test:8123"
        val saved = post(mapOf("ha_url" to newUrl))
        assertApi(saved, "owner saves a different Home Assistant address")
        assertEquals(newUrl, config.haUrl)
        assertFalse(config.restApi)
        assertFalse(config.restApiOptionalGranted)
        assertServed(read("/api/v1/setup"), "panel can complete setup")
        peer(session)
        assertOff(read(configPath), "former Home Assistant address")
        peer(lan)
        assertOff(read(configPath), "LAN access while setup is pending")
    }

    private val challengeToken = Regex("""(?:^| )rest_api_challenge=([0-9a-f]{64})(?: |\n|$)""")
    private val installStatus = "/api/v1/install/status"
    private val discard = "/api/v1/install/apk/discard"
    private val commit = "/api/v1/install/apk/commit"

    private suspend fun ApplicationTestBuilder.challenge(path: String = "/api/v1/health"): String {
        val response = read("$path?rest_api_challenge=1")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        return assertNotNull(challengeToken.find(response.bodyAsText())).groupValues[1]
    }

    private fun proof(
        nonce: String,
        method: HttpMethod,
        target: String,
        key: KeyPair = pairing,
        update: String? = null,
    ): String =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            val message = "rest-api-v1\n$nonce\n${method.value}\n$target" + (update?.let { "\n$it" } ?: "")
            update(message.toByteArray(Charsets.UTF_8))
            sign().hex()
        }

    private suspend fun ApplicationTestBuilder.proved(
        path: String,
        nonce: String,
        proof: String,
        method: HttpMethod = HttpMethod.Get,
        form: String? = null,
        forwardedFor: String? = null,
        update: String? = null,
    ): HttpResponse = client.request(path) {
        this.method = method
        header("X-Panel-REST-Challenge", nonce)
        header("X-Panel-REST-Proof", proof)
        update?.let { header("X-Panel-REST-Update", it) }
        forwardedFor?.let { header("X-Forwarded-For", it) }
        if (form != null) {
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody(form)
        }
    }

    @Test fun `paired proof admits one install status read from a changed address`() = served { config, _, peer ->
        assertTrue(config.recordRestApiSession(capability, InetAddress.getByName(session)))
        assertServed(read(installStatus), "old capability without a verifier leaves REST reachable")
        assertFalse(read("/api/v1/health?rest_api_challenge=1").bodyAsText().contains("rest_api_challenge="))
        grant(config)
        assertOff(read(installStatus), "new address without proof")
        assertFalse(read("/api/v1/health").bodyAsText().contains("rest_api_challenge="))

        val nonce = challenge("/health")
        val signed = proof(nonce, HttpMethod.Get, installStatus)
        peer("192.168.50.21")
        assertOff(proved(installStatus, nonce, signed, forwardedFor = lan), "other direct peer spoofing forwarded address")
        peer("::ffff:$lan")
        assertApi(proved(installStatus, nonce, signed), "normalized direct peer reads install progress")
        assertOff(proved(installStatus, nonce, signed), "same proof reused")

        val outsider = challenge()
        assertOff(proved(installStatus, outsider, proof(outsider, HttpMethod.Get, installStatus, newPairing())), "unpaired signer")
    }

    @Test fun `proof is scoped to the signed method and exact updater paths`() = served { config, _, _ ->
        grant(config)
        val wrongPath = challenge()
        assertOff(proved(installStatus, wrongPath, proof(wrongPath, HttpMethod.Get, "/api/v1/status")), "proof for another updater path")
        val wrongQuery = challenge()
        assertOff(proved("$installStatus?poll=2", wrongQuery, proof(wrongQuery, HttpMethod.Get, "$installStatus?poll=1")), "changed query")
        val withQuery = challenge()
        assertApi(proved("$installStatus?poll=1", withQuery, proof(withQuery, HttpMethod.Get, "$installStatus?poll=1")), "signed query")
        val wrongMethod = challenge()
        assertOff(proved(discard, wrongMethod, proof(wrongMethod, HttpMethod.Get, discard), HttpMethod.Post), "proof for another method")
        val configPath = "/api/v1/config"
        val unrelated = challenge()
        assertOff(proved(configPath, unrelated, proof(unrelated, HttpMethod.Get, configPath)), "valid signature for non-updater route")
        val alternate = challenge()
        assertOff(proved("${installStatus}/", alternate, proof(alternate, HttpMethod.Get, "${installStatus}/")), "alternate path")
        assertFalse(config.restApi)
    }

    @Test fun `managed REST off refuses writes from both recorded and signed peers`() = served { config, fixture, peer ->
        grant(config)
        val originalName = config.friendlyName
        peer(session)
        assertOff(post(mapOf("friendly_name" to "Remote change")), "config write from the recorded address")
        assertEquals(originalName, config.friendlyName)

        val file = File(fixture.context.cacheDir, "inspected.apk").apply { writeText("fixture APK") }
        val lease = (fixture.pending.begin() as PendingUploadStore.BeginResult.Granted).lease
        val staged = assertNotNull(fixture.pending.stage(
            lease, file, UploadedApkIdentity(fixture.context.packageName, "1.0.1", null),
        ))
        val writes = listOf("/api/v1/backup", "/api/v1/install/apk", commit, discard, "/api/v1/hand-back-home")
        for (address in listOf(session, lan)) {
            peer(address)
            for (path in writes) {
                val nonce = challenge()
                val update = "5:5:0:${staged.token}".takeIf { path == commit }
                val signed = proof(nonce, HttpMethod.Post, path, update = update)
                assertOff(
                    proved(path, nonce, signed, HttpMethod.Post, form = "token=${staged.token}", update = update),
                    "signed write to $path from $address",
                )
            }
        }
        assertNotNull(fixture.pending.peek(staged.token))
        assertTrue(file.isFile)

        peer("127.0.0.1")
        assertApi(post(mapOf("rest_api" to true)), "owner explicitly turns on REST")
        for (address in listOf(session, lan)) {
            peer(address)
            assertApi(post(mapOf("friendly_name" to address)), "config write from $address with REST on")
            assertEquals(address, config.friendlyName)
        }
        val response = client.post(discard) {
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody("token=${staged.token}")
        }
        assertApi(response, "discard with REST on")
        assertTrue(JSONObject(response.bodyAsText()).getBoolean("discarded"))
        assertFalse(file.exists())
    }

    @Test fun `managed REST off refuses a Home Assistant rebinding from the LAN by import, rollback or restore`() =
        served { config, _, peer ->
            grant(config)
            val binding = HaConnectionRoutes.current(config)
            val rebinding = ConfigBundle.fromValues(mapOf("ha_url" to "http://other-home.example:8123")).serialize()
            for (address in listOf(session, lan)) {
                peer(address)
                assertOff(client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(rebinding)
                }, "import from $address")
                assertOff(client.post("/api/v1/config/revisions/1/restore"), "revision rollback from $address")
                assertOff(client.post("/api/v1/restore") { setBody(rebinding) }, "backup restore from $address")
            }
            assertEquals(binding, HaConnectionRoutes.current(config))
        }

    @Test fun `signed info from a changed address is refused because Panel Assistant never signs it`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            grant(fixture.config)
            served(fixture) {
                val info = "/api/v1/info"
                assertOff(read(info), "unsigned info")
                val nonce = challenge()
                assertOff(proved(info, nonce, proof(nonce, HttpMethod.Get, info)), "signed info")
                val statusNonce = challenge()
                assertApi(proved(installStatus, statusNonce, proof(statusNonce, HttpMethod.Get, installStatus)), "signed install status")
            }
        }
    }

    @Test fun `paired saved-account proof only serves the exact narrow config read`() = served { config, _, peer ->
        val configPath = "/api/v1/config"
        val savedAccount = "$configPath?saved_account=1"
        val storedUrl = "https://ha.test:8123/private-path?credential=private-query#private-fragment"
        // Older persisted values can carry a query or fragment that the current settings writer refuses.
        assertTrue(config.durableCommit { putString("ha_url", storedUrl) })
        grant(config)

        suspend fun signed(target: String, method: HttpMethod = HttpMethod.Get): HttpResponse {
            val nonce = challenge()
            return proved(target, nonce, proof(nonce, method, target), method)
        }

        suspend fun assertAccount(configured: Boolean, origin: String? = null) {
            val response = signed(savedAccount)
            assertApi(response, "paired saved-account read")
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val document = JSONObject(response.bodyAsText())
            assertEquals(setOf("ha_auth", "settings"), document.keys().asSequence().toSet())
            val auth = document.getJSONObject("ha_auth")
            assertEquals(setOf("configured"), auth.keys().asSequence().toSet())
            assertEquals(configured, auth.getBoolean("configured"))
            val settings = document.getJSONObject("settings")
            assertEquals(if (origin == null) emptySet() else setOf("ha_url"), settings.keys().asSequence().toSet())
            if (origin != null) assertEquals(origin, settings.getString("ha_url"))
        }

        assertOff(read(savedAccount), "unsigned saved-account read")
        assertAccount(configured = false)
        assertTrue(config.durableCommit { putString("ha_token", "access-secret") })
        assertAccount(configured = true, origin = "https://ha.test:8123")
        assertTrue(config.durableCommit {
            remove("ha_token")
            putString("ha_refresh_token", "refresh-secret")
        })
        assertAccount(configured = true, origin = "https://ha.test:8123")
        assertTrue(config.durableCommit { putString("ha_url", "https://user:password@ha.test:8123/private-path") })
        assertAccount(configured = true)

        assertOff(signed(configPath), "signed full config read")
        assertOff(signed("$savedAccount&lang=en"), "signed config with an extra query parameter")
        assertOff(signed("$savedAccount&saved_account=1"), "signed config with a repeated query parameter")
        assertOff(signed(savedAccount, HttpMethod.Post), "signed config write")

        peer("127.0.0.1")
        val full = read(configPath)
        assertApi(full, "existing local config read")
        val document = JSONObject(full.bodyAsText())
        assertTrue(document.getJSONObject("ha_auth").getBoolean("configured"))
        assertEquals(config.friendlyName, document.getString("friendly_name"))
    }

    @Test fun `a challenge is invalid after Home Assistant is replaced or its verifier rotates`() = served { config, _, _ ->
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        grant(config)
        val oldBinding = challenge()
        assertTrue(config.setHaConnection("http://other-ha.test:8123", "other-access"))
        grant(config)
        assertOff(proved(installStatus, oldBinding, proof(oldBinding, HttpMethod.Get, installStatus)), "challenge from former binding")

        val oldKey = challenge()
        val replacement = newPairing()
        grant(config, key = replacement)
        assertOff(proved(installStatus, oldKey, proof(oldKey, HttpMethod.Get, installStatus, replacement)), "challenge issued under former verifier")
        val current = challenge()
        assertApi(proved(installStatus, current, proof(current, HttpMethod.Get, installStatus, replacement)), "fresh challenge under the new verifier")
    }

    // ---- Writers of rest_api ------------------------------------------------------------------------------

    private suspend fun ApplicationTestBuilder.post(values: Map<String, Any>) = client.post("/api/v1/config") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        setBody(JSONObject(values).toString())
    }

    private fun restSetting(config: Config, enabled: Boolean) =
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), enabled.toString()))

    private suspend fun ApplicationTestBuilder.socketSettings(values: Map<String, Any>, op: String = "settings"): JSONObject {
        val client = createClient { install(WebSockets) }
        lateinit var answer: JSONObject
        client.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
            val id = UUID.randomUUID().toString()
            send(Frame.Text(settingsEvent(id, values, op).toString()))
            answer = withTimeout(20_000) {
                var frame: JSONObject
                do frame = JSONObject((incoming.receive() as Frame.Text).readText())
                while (frame.optString("command_id") != id || frame.optBoolean("interim"))
                frame
            }
        }
        return answer
    }

    private fun settingsEvent(id: String, values: Map<String, Any>, op: String = "settings") =
        JSONObject().put("kind", "manage").put("command_id", id).put("op", op).put("args", JSONObject(values))

    private suspend fun relaySettings(
        fixture: PaneldServerHttpFixture, values: Map<String, Any>, op: String = "settings",
    ): JSONObject = coroutineScope {
        val session = "settings-relay-session"
        val requests = PanelAssistantManagementRequests(
            this,
            PanelAssistantManagement.of({ error("unused") }, { _, _ -> error("unused") }, { fixture.door }),
            PanelAssistantSession(5, session, listOf("management", "ui_subscribe", "ui_bundle"), "1.1.0"),
            { System.nanoTime() / 1_000_000 },
        )
        try {
            val id = UUID.randomUUID().toString()
            val event = settingsEvent(id, values, op).put("session", session).put(
                "origin", JSONObject().put("user", "0123456789abcdef0123456789abcdef").put("connection", "sidebar-1"),
            )
            val frame = JSONObject().put("id", 1).put("type", "event").put("event", event)
            requests.onRequest(PanelAssistantTransportProtocol.sessionEvent(frame, 1L) as PanelAssistantSessionEvent.Manage)
            withTimeout(20_000) {
                var answer: JSONObject?
                do {
                    answer = requests.next(2L)?.let(::JSONObject)
                    if (answer == null) delay(10)
                } while (answer?.optString("command_id") != id || answer.optBoolean("interim"))
                requireNotNull(answer)
            }
        } finally {
            requests.close()
        }
    }

    @Test fun `only loopback and authenticated sidebar requests change rest_api`() = served { config, fixture, peer ->
        data class Row(val writer: String, val expected: String, val write: suspend (Map<String, Any>) -> String)
        val rows = listOf(
            Row("HTTP from a LAN peer", "owner-only-setting") { values ->
                peer(lan)
                val response = post(values)
                assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
                JSONObject(response.bodyAsText()).getString("error")
            },
            Row("HTTP from Home Assistant's address", "forbidden") { values ->
                grant(config); peer(session)
                try {
                    val response = post(values)
                    assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
                    val error = JSONObject(response.bodyAsText()).getString("error")
                    assertEquals(if (config.restApi) "owner-only-setting" else "rest_api_off", error)
                    "forbidden"
                } finally {
                    assertTrue(config.recordRestApiSession(emptyList(), null))
                }
            },
            Row("LAN /ui socket", "forbidden") { values ->
                grant(config)
                peer(lan)
                try {
                    val answer = socketSettings(values)
                    assertEquals("refused", answer.getString("outcome"), answer.toString())
                    val error = answer.getJSONObject("result").getString("error")
                    assertEquals(if (config.restApi) "owner-only-setting" else "rest_api_off", error)
                    "forbidden"
                } finally {
                    assertTrue(config.recordRestApiSession(emptyList(), null))
                }
            },
            Row("Panel Assistant's managed settings", "not_commandable") { values ->
                requireNotNull(fixture.server.applyManagedSettings(values.mapValues { it.value.toString() }) { true })
            },
            Row("loopback HTTP", "applied") { values ->
                peer("127.0.0.1")
                val response = post(values)
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                "applied"
            },
            Row("loopback /ui socket", "applied") { values ->
                peer("127.0.0.1")
                socketSettings(values).getString("outcome")
            },
            Row("authenticated sidebar relay", "applied") { values ->
                relaySettings(fixture, values).getString("outcome")
            },
        )
        for (row in rows) for (requested in listOf(true, false)) {
            restSetting(config, !requested)
            val originalName = config.friendlyName
            val label = "${row.writer} requests rest_api=$requested"
            val allowed = row.expected == "applied"
            assertEquals(row.expected, row.write(mapOf("rest_api" to requested, "friendly_name" to label)), label)
            assertEquals(if (allowed) requested else !requested, config.restApi, label)
            assertEquals(if (allowed) label else originalName, config.friendlyName, label)
        }
    }

    @Test fun `only loopback and authenticated sidebar requests start wake clips`() = served { config, fixture, peer ->
        val key = "voice_wake_clips_until"
        restSetting(config, true)
        data class Row(val writer: String, val allowed: Boolean, val write: suspend (Map<String, Any>) -> String)
        val rows = listOf(
            Row("HTTP from a LAN peer", false) { values ->
                peer(lan)
                val response = post(values)
                assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
                JSONObject(response.bodyAsText()).getString("error").also { assertEquals("owner-only-setting", it) }
            },
            Row("Panel Assistant's managed settings", false) { values ->
                requireNotNull(fixture.server.applyManagedSettings(values.mapValues { it.value.toString() }) { true })
            },
            Row("loopback HTTP", true) { values ->
                peer("127.0.0.1")
                val response = post(values)
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                "applied"
            },
            Row("loopback /ui socket", true) { values -> peer("127.0.0.1"); socketSettings(values).getString("outcome") },
            Row("authenticated sidebar relay", true) { values -> relaySettings(fixture, values).getString("outcome") },
        )
        for (row in rows) {
            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec(key)), "0"))
            val until = System.currentTimeMillis() + 3_600_000L
            val outcome = row.write(mapOf(key to until))
            assertEquals(if (row.allowed) "applied" else outcome, outcome, row.writer)
            assertEquals(if (row.allowed) until else 0L, config.voiceWakeClipsUntil, row.writer)
        }
        assertTrue(key in SettingsRegistry.ownerOnlyKeys)
    }

    /** What the Configure page reads decides what it offers, so the flag must match the save's own answer per door. */
    @Test fun `the schema locks the owner-only settings for exactly the viewers whose change is refused`() = served { config, fixture, peer ->
        restSetting(config, true)
        val key = "voice_wake_clips_until"
        class Viewer(
            val name: String, val locked: Boolean, val address: String?,
            val schema: suspend () -> JSONArray, val save: suspend (Map<String, Any>) -> Boolean,
        )
        val viewers = listOf(
            Viewer("LAN HTTP", true, lan, { JSONArray(read("/api/v1/config/schema").bodyAsText()) }) { post(it).status == HttpStatusCode.OK },
            Viewer("LAN /ui socket", true, lan, { socketSettings(emptyMap(), "config.schema").getJSONArray("result") }) {
                socketSettings(it).getString("outcome") == "applied"
            },
            Viewer("loopback HTTP", false, "127.0.0.1", { JSONArray(read("/api/v1/config/schema").bodyAsText()) }) {
                post(it).status == HttpStatusCode.OK
            },
            Viewer("loopback /ui socket", false, "127.0.0.1", { socketSettings(emptyMap(), "config.schema").getJSONArray("result") }) {
                socketSettings(it).getString("outcome") == "applied"
            },
            Viewer("authenticated sidebar relay", false, null, { relaySettings(fixture, emptyMap(), "config.schema").getJSONArray("result") }) {
                relaySettings(fixture, it).getString("outcome") == "applied"
            },
        )
        for (viewer in viewers) {
            viewer.address?.let(peer)
            val schema = viewer.schema()
            val locked = (0 until schema.length()).map(schema::getJSONObject)
                .filter { it.getBoolean("lockedForViewer") }.map { it.getString("key") }.toSet()
            assertEquals(if (viewer.locked) SettingsRegistry.ownerOnlyKeys else emptySet(), locked, viewer.name)
            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec(key)), "0"))
            val until = System.currentTimeMillis() + 3_600_000L
            assertEquals(!viewer.locked, viewer.save(mapOf(key to until)), viewer.name)
            assertEquals(if (viewer.locked) 0L else until, config.voiceWakeClipsUntil, viewer.name)
        }
    }

    @Test fun `a live LAN socket loses write and export access when the owner turns REST off`() = served { config, _, peer ->
        grant(config)
        peer(lan)
        restSetting(config, true)
        val browser = createClient { install(WebSockets) }
        browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
            suspend fun exchange(frame: JSONObject): JSONObject {
                send(Frame.Text(frame.toString()))
                return withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
            }
            assertEquals("applied", exchange(settingsEvent("before-off", mapOf("friendly_name" to "Visit"))).getString("outcome"))
            restSetting(config, false)
            val denied = exchange(settingsEvent("after-off", mapOf("friendly_name" to "Refused")))
            assertEquals("refused", denied.optString("outcome"), denied.toString())
            assertEquals(403, denied.optInt("status"), denied.toString())
            assertEquals("rest_api_off", denied.getJSONObject("result").getString("error"))
            assertEquals("Visit", config.friendlyName)

            fun manage(id: String, op: String) = JSONObject().put("kind", "manage").put("command_id", id).put("op", op)
            assertEquals("applied", exchange(manage("visible-status", "health")).getString("outcome"))
            assertEquals(403, exchange(manage("export", "config.export").put("args", JSONObject().put("include_secrets", "1"))).optInt("status"))
            assertEquals(403, exchange(manage("upload", "blob.upload")).optInt("status"))
            assertEquals(403, exchange(JSONObject().put("kind", "command").put("command_id", "restart")
                .put("channel", "reboot")).optInt("status"))
        }
        peer("127.0.0.1")
        assertEquals("applied", socketSettings(mapOf("friendly_name" to "Panel")).getString("outcome"))
        assertEquals("Panel", config.friendlyName)
    }

    @Test fun `Visit keeps passive Install reads and refuses privileged operations over the direct socket`() =
        served { config, _, _ ->
            grant(config)
            val browser = createClient { install(WebSockets) }
            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                suspend fun request(op: String, args: JSONObject = JSONObject()): JSONObject {
                    val id = UUID.randomUUID().toString()
                    send(Frame.Text(JSONObject().put("kind", "manage").put("op", op).put("command_id", id)
                        .put("args", args).toString()))
                    val reply = withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                    assertEquals(id, reply.optString("command_id"), reply.toString())
                    return reply
                }
                val pending = request("install.apk.pending")
                assertEquals("applied", pending.getString("outcome"), pending.toString())
                assertFalse(pending.getJSONObject("result").getBoolean("pending"))
                val install = request("subscribe", JSONObject().put("family", "install"))
                assertEquals("applied", install.getString("outcome"), install.toString())
                val installId = install.getJSONObject("result").getString("subscription")
                val initialInstall = withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals(installId, initialInstall.getString("subscription"))
                assertTrue(initialInstall.getJSONArray("observations").getJSONObject(0)
                    .getJSONObject("value").has("install.apk.pending"))
                request("unsubscribe", JSONObject().put("subscription", installId))

                assertEquals("applied", request("health").getString("outcome"))
                for ((op, args) in listOf(
                    "subscribe" to JSONObject().put("family", "logs"),
                    "status" to JSONObject().put("refresh", 1),
                    "status" to JSONObject().put("database_observation_nonce", "visit"),
                    "status" to JSONObject().put("home_proof", 1).put("setup_foreground", 1),
                    "setup" to JSONObject().put("presence", "active"),
                    "ha.oauth.status" to JSONObject(),
                    "subscribe" to JSONObject().put("family", "setup"),
                    "screenshot" to JSONObject(),
                    "profiles.probe" to JSONObject(),
                    "dashboard.entities.export" to JSONObject(),
                    "perf" to JSONObject(),
                )) {
                    val refused = request(op, args)
                    assertEquals(403, refused.optInt("status"), "$op: $refused")
                    assertEquals("rest_api_off", refused.getJSONObject("result").getString("error"))
                }
            }
        }

    @Test fun `managed REST opt-out protects existing direct blob downloads`() = served { config, fixture, peer ->
        val blob = fixture.stubBlobs.put("sample bytes".toByteArray(), "text/plain").getString("url")
        grant(config)
        assertOff(read(blob), "existing direct blob")
        peer("127.0.0.1")
        val local = read(blob)
        assertApi(local, "loopback can claim the same one-use blob")
        assertEquals("sample bytes", local.bodyAsText())
    }

    @Test fun `turning REST off releases a live direct log follower without ending Visit`() =
        served { config, fixture, _ ->
            grant(config)
            restSetting(config, true)
            startApplication()
            val closed = CompletableDeferred<Unit>()
            fixture.manageTable.logSources = io.panelassistant.android.ManageLogSources {
                object : io.panelassistant.android.ManageLogSource {
                    override fun backlog(): List<String> = listOf("sample local log")
                    override fun follow(onLine: (String) -> Unit): AutoCloseable = AutoCloseable { closed.complete(Unit) }
                }
            }
            val browser = createClient { install(WebSockets) }
            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                val subscribe = JSONObject().put("kind", "manage").put("command_id", "follow")
                    .put("op", "subscribe").put("args", JSONObject().put("family", "logs"))
                send(Frame.Text(subscribe.toString()))
                val admitted = withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals("applied", admitted.getString("outcome"), admitted.toString())
                val sample = withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals("follow", sample.getString("subscription"))
                assertTrue(sample.toString().contains("sample local log"))
                assertFalse(closed.isCompleted)

                restSetting(config, false)
                withTimeout(5_000) { closed.await() }
                send(Frame.Text(subscribe.put("command_id", "after-off").toString()))
                val denied = withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals("after-off", denied.optString("command_id"), denied.toString())
                assertEquals(403, denied.optInt("status"), denied.toString())
                send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "health").put("op", "health").toString()))
                val health = withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals("health", health.optString("command_id"), health.toString())
                assertEquals("applied", health.getString("outcome"))
            }
        }


    @Test fun `Visit rejects a reused live subscription id and lets it be used after unsubscribe`() =
        served { config, _, _ ->
            grant(config)
            val browser = createClient { install(WebSockets) }
            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                suspend fun receive() =
                    withTimeout(20_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }

                suspend fun request(id: String, op: String, args: JSONObject): JSONObject {
                    send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id)
                        .put("op", op).put("args", args).toString()))
                    return receive().also { assertEquals(id, it.optString("command_id"), it.toString()) }
                }

                suspend fun subscribe(family: String) =
                    request("visible", "subscribe", JSONObject().put("family", family))

                suspend fun assertSubscription(family: String) {
                    val sample = receive()
                    assertEquals("visible", sample.getString("subscription"))
                    assertEquals(family, sample.getJSONArray("observations").getJSONObject(0).getString("channel"))
                }

                val install = subscribe("install")
                assertEquals("visible", install.getJSONObject("result").getString("subscription"))
                assertSubscription("install")

                val duplicate = subscribe("health")
                assertEquals("refused", duplicate.getString("outcome"), duplicate.toString())
                assertEquals("invalid_value", duplicate.getString("code"))

                val removed = request("remove", "unsubscribe", JSONObject().put("subscription", "visible"))
                assertEquals("applied", removed.getString("outcome"), removed.toString())
                val health = subscribe("health")
                assertEquals("visible", health.getJSONObject("result").getString("subscription"))
                assertSubscription("health")
            }
        }

    @Test fun `ordinary settings saves preserve the owner's REST API setting`() = served { config, fixture, peer ->
        grant(config)
        val configPath = "/api/v1/config"
        peer(lan)
        assertOff(read(configPath), "before Configure saves")
        val originalName = config.friendlyName
        assertOff(post(mapOf("friendly_name" to "LAN configuration")), "direct LAN Configure write")
        assertEquals(originalName, config.friendlyName)
        for (enabled in listOf(false, true)) {
            restSetting(config, enabled)
            val saved = post(mapOf("rest_api" to enabled, "friendly_name" to "HTTP $enabled"))
            if (enabled) {
                assertApi(saved, "direct REST write with REST on")
                assertEquals("HTTP $enabled", config.friendlyName)
            } else {
                assertOff(saved, "direct REST write with REST off")
            }
            val answer = socketSettings(mapOf("rest_api" to enabled, "friendly_name" to "Socket $enabled"))
            if (enabled) {
                assertEquals("applied", answer.getString("outcome"), answer.toString())
                assertEquals("Socket $enabled", config.friendlyName)
            } else {
                assertEquals("refused", answer.getString("outcome"), answer.toString())
                assertEquals("rest_api_off", answer.getJSONObject("result").getString("error"))
                assertEquals(originalName, config.friendlyName)
            }
            val relay = relaySettings(fixture, mapOf("friendly_name" to "Sidebar $enabled"))
            assertEquals("applied", relay.getString("outcome"), relay.toString())
            assertEquals("Sidebar $enabled", config.friendlyName)
            assertEquals(enabled, config.restApi)
            if (enabled) assertApi(read(configPath), "after the settings saves")
            else assertOff(read(configPath), "after the settings saves")
        }
    }

    @Test fun `a change to rest_api during a handover cannot reclassify a LAN save`() = served { config, _, peer ->
        for (posted in listOf(false, true)) {
            restSetting(config, false)
            peer(lan)
            val probing = CompletableDeferred<Unit>()
            val resume = CountDownLatch(1)
            val ha = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/auth/providers") { exchange ->
                    probing.complete(Unit)
                    resume.await(5, TimeUnit.SECONDS)
                    val body = """{"providers":[{"name":"Local","id":null,"type":"homeassistant"}]}""".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
            try {
                coroutineScope {
                    val queued = async {
                        post(mapOf(
                            "rest_api" to posted,
                            "friendly_name" to "Queued LAN settings",
                            "ha_setup_handover" to true,
                            "ha_url_handover" to "http://127.0.0.1:${ha.address.port}",
                        ))
                    }
                    try {
                        withTimeout(10_000) { probing.await() }
                        peer("127.0.0.1")
                        val ownerSave = post(mapOf("rest_api" to true, "friendly_name" to "Owner settings"))
                        assertEquals(HttpStatusCode.OK, ownerSave.status, ownerSave.bodyAsText())
                        resume.countDown()

                        val response = withTimeout(10_000) { queued.await() }
                        val body = JSONObject(response.bodyAsText())
                        if (posted) {
                            assertEquals(HttpStatusCode.Forbidden, response.status, body.toString())
                            assertEquals("owner-only-setting", body.getString("error"), body.toString())
                        } else {
                            assertEquals(HttpStatusCode.Conflict, response.status, body.toString())
                            assertEquals("configuration-stale", body.getString("status"), body.toString())
                        }
                        assertTrue(config.restApi)
                        assertEquals("Owner settings", config.friendlyName)
                        assertEquals("", config.haUrl)
                    } finally {
                        resume.countDown()
                        queued.cancelAndJoin()
                    }
                }
            } finally {
                ha.stop(0)
            }
        }
    }

    @Test fun `configuration imports and revision rollbacks preserve the current rest_api value`() = served { config, fixture, peer ->
        peer("127.0.0.1")
        // The import reads a fresh capability snapshot; this fixture never probes, so the current one is renewed.
        val observations = fixture.server.javaClass.getDeclaredField("managementObservations")
            .apply { isAccessible = true }.get(fixture.server) as ManagementObservations
        fun renew() = observations.snapCache.set(requireNotNull(observations.snapCache.peek()))
        suspend fun import(values: Map<String, String>): JSONObject {
            renew()
            val response = client.post("/api/v1/config/import") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(ConfigBundle.fromValues(values).serialize())
            }
            val text = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, text)
            return JSONObject(text)
        }
        for (enabled in listOf(false, true)) {
            restSetting(config, enabled)
            val importedName = "Imported $enabled"
            val result = import(mapOf("rest_api" to (!enabled).toString(), "friendly_name" to importedName))
            val skipped = result.getJSONArray("skipped")
            assertTrue((0 until skipped.length()).any { skipped.getString(it) == "rest_api" }, result.toString())
            assertEquals(enabled, config.restApi)
            assertEquals(importedName, config.friendlyName)

            // An owner save records both old values in the rollback revision.
            val saved = post(mapOf("rest_api" to !enabled, "friendly_name" to "Changed $enabled"))
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            assertEquals(!enabled, config.restApi)
            val revisions = JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
            renew()
            val restored = client.post("/api/v1/config/revisions/${revisions.getJSONObject(0).getLong("id")}/restore")
            assertEquals(HttpStatusCode.OK, restored.status, restored.bodyAsText())
            assertEquals(!enabled, config.restApi)
            assertEquals(importedName, config.friendlyName)
        }
        import(mapOf("friendly_name" to "Absent"))
        assertFalse(config.restApi)
        assertEquals("Absent", config.friendlyName)
    }

    @Test fun `a device profile cannot recommend rest_api`() {
        val control = testProfileDocument().copy(settingDefaults = mapOf("dashboard_zoom" to 85))
        assertTrue(ProfileValidator.validate(control, "1.0.0", bundled = false).isEmpty())
        assertEquals(mapOf("dashboard_zoom" to "85"), DataDeviceProfile(control, "1.0.0", "test", false).settingDefaults)
        for (enabled in listOf(false, true)) {
            val document = control.copy(settingDefaults = control.settingDefaults + ("rest_api" to enabled))
            val parsed = ProfileYaml.parse(ProfileYaml.serialize(document))
            assertTrue(parsed.issues.isEmpty(), parsed.issues.toString())
            val profile = requireNotNull(parsed.document)
            val issues = ProfileValidator.validate(profile, "1.0.0", bundled = false)
            assertEquals(listOf("setting_defaults.rest_api"), issues.map { it.path }, issues.toString())
            val refused = assertFailsWith<IllegalStateException> { DataDeviceProfile(profile, "1.0.0", "test", false) }
            assertTrue(refused.message.orEmpty().contains("rest_api"))
        }
    }

    @Test fun `the session address matches in every spelling and nothing is resolved`() {
        assertEquals(RestApiGate.literal("192.168.50.9"), RestApiGate.literal("::ffff:192.168.50.9"))
        assertEquals(RestApiGate.literal("192.168.50.9"), RestApiGate.literal("/192.168.50.9"))
        assertEquals(RestApiGate.literal("fe80::1"), RestApiGate.literal("fe80::1%wlan0"))
        assertEquals(null, RestApiGate.literal("localhost"))
        assertEquals(null, RestApiGate.literal("ha.example"))
        assertEquals(null, RestApiGate.literal(""))
    }
}
