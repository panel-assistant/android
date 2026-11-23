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
import io.panelassistant.android.ManageReply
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
import io.panelassistant.android.security.LocalApprovalBroker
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The REST API off by default: once Panel Assistant grants `rest_api_optional` and the owner's `rest_api` is off,
 * a LAN peer reaches only the stub, while the panel itself and the session's own address keep the whole API. Only
 * the owner changes the switch. Everything runs through the production root, its guards and its writers.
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

    @Test fun `granted and off a LAN peer reaches only the stub while the panel and the session address keep the API`() =
        served { config, _, peer ->
            assertApi(read("/api/v1/config"), "not granted: served as today")
            assertServed(read("/api/v1/setup"), "not granted: setup served")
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
            peer("::ffff:$session")
            assertApi(read("/api/v1/config"), "the session's address in IPv4-mapped form")
            peer("192.168.50.10")
            assertOff(read("/api/v1/config"), "a neighbour of the session address")

            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            peer(lan)
            assertApi(read("/api/v1/config"), "the owner turned the REST API on")
        }

    @Test fun `a dual-stack Home Assistant is served from either family and nothing else`() = served { config, _, peer ->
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

    @Test fun `a panel Panel Assistant removed serves another Home Assistant's Add panel`() = served { config, _, peer ->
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
    }

    @Test fun `a hello without the grant reopens the API and forgetting the binding clears it`() = served { config, _, peer ->
        peer(lan)
        grant(config)
        assertOff(read("/api/v1/config"), "granted")
        assertTrue(config.recordRestApiSession(listOf(PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT), InetAddress.getByName(session)))
        assertApi(read("/api/v1/config"), "a later hello that does not grant it")

        grant(config)
        assertOff(read("/api/v1/config"), "granted again")
        // Moving to another Home Assistant forgets the binding: setup calls are served until a new grant.
        assertTrue(config.setHaConnection("http://other-ha.test:8123", "other-access"))
        assertFalse(config.restApiOptionalGranted)
        assertEquals("", config.haSessionPeer)
        assertApi(read("/api/v1/config"), "binding forgotten")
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
        origin: String? = null,
        update: String? = null,
    ): HttpResponse = client.request(path) {
        this.method = method
        header("X-Panel-REST-Challenge", nonce)
        header("X-Panel-REST-Proof", proof)
        update?.let { header("X-Panel-REST-Update", it) }
        forwardedFor?.let { header("X-Forwarded-For", it) }
        origin?.let { header(HttpHeaders.Origin, it) }
        if (form != null) {
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody(form)
        }
    }

    @Test fun `paired proof admits one update request from a changed address`() = served { config, _, peer ->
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

    @Test fun `signed update request retains its form body and the origin guard`() = served { config, _, _ ->
        grant(config)
        val nonce = challenge()
        val signed = proof(nonce, HttpMethod.Post, discard)
        val crossOrigin = proved(discard, nonce, signed, HttpMethod.Post, form = "token=discarded", origin = "https://elsewhere.example")
        assertEquals(HttpStatusCode.Forbidden, crossOrigin.status)
        assertTrue(crossOrigin.bodyAsText().contains("cross-origin refused"))
        val discarded = proved(discard, nonce, signed, HttpMethod.Post, form = "token=discarded")
        assertApi(discarded, "the original discard operation read the token")
        assertFalse(JSONObject(discarded.bodyAsText()).getBoolean("discarded"))
        val missing = challenge()
        val empty = proved(discard, missing, proof(missing, HttpMethod.Post, discard), HttpMethod.Post, form = "token=")
        assertEquals(HttpStatusCode.BadRequest, empty.status)
        assertEquals("invalid-request", JSONObject(empty.bodyAsText()).getString("error"))
    }

    @Test fun `signed hand-back from a changed address still requires Hardened approval`() = served { config, _, peer ->
        val handBack = "/api/v1/hand-back-home"
        assertTrue(config.setSecurityMode(Config.SecurityMode.HARDENED))
        grant(config)
        assertOff(client.post(handBack), "unsigned hand-back")

        val forged = challenge()
        assertOff(proved(handBack, forged, proof(forged, HttpMethod.Post, handBack, newPairing()), HttpMethod.Post), "unpaired signer")

        val nonce = challenge()
        val signed = proof(nonce, HttpMethod.Post, handBack)
        peer("192.168.50.21")
        assertOff(proved(handBack, nonce, signed, HttpMethod.Post, forwardedFor = lan), "proof from another direct source")
        peer(lan)
        val pending = proved(handBack, nonce, signed, HttpMethod.Post)
        val body = pending.bodyAsText()
        assertEquals(HttpStatusCode.Accepted, pending.status, body)
        val answer = JSONObject(body)
        try {
            assertEquals("approval-required", answer.getString("error"))
            assertOff(proved(handBack, nonce, signed, HttpMethod.Post), "replayed hand-back")
        } finally {
            LocalApprovalBroker.instance.deny(answer.getString("approval_id"))
        }
    }

    @Test fun `signed info from a changed address returns the production dashboard payload`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            grant(fixture.config)
            served(fixture) {
                val info = "/api/v1/info"
                assertOff(read(info), "unsigned info")
                val wrongPath = challenge()
                assertOff(proved(info, wrongPath, proof(wrongPath, HttpMethod.Get, installStatus)), "proof for another read")

                val nonce = challenge()
                val response = proved(info, nonce, proof(nonce, HttpMethod.Get, info))
                assertApi(response, "paired info fallback")
                val facts = JSONObject(response.bodyAsText()).getJSONObject("cards").getString("infotbl")
                assertTrue(facts.contains("Warm &lt;panel&gt;"), facts)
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

    @Test fun `signed commit still needs Hardened approval for the staged APK`() = served { config, fixture, _ ->
        assertTrue(config.setSecurityMode(Config.SecurityMode.HARDENED))
        grant(config)
        val file = File(fixture.context.cacheDir, "inspected.apk").apply { writeText("fixture APK") }
        val lease = (fixture.pending.begin() as PendingUploadStore.BeginResult.Granted).lease
        val staged = assertNotNull(fixture.pending.stage(
            lease, file, UploadedApkIdentity(fixture.context.packageName, "1.0.1", null),
        ))
        val nonce = challenge()
        val update = "5:5:0:${staged.token}"
        val response = proved(
            commit, nonce, proof(nonce, HttpMethod.Post, commit, update = update), HttpMethod.Post,
            form = "token=${staged.token}", update = update,
        )
        assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
        val answer = JSONObject(response.bodyAsText())
        try {
            assertEquals("approval-required", answer.getString("error"))
            assertNotNull(fixture.pending.peek(staged.token))
            assertTrue(file.isFile)
        } finally {
            if (answer.has("approval_id")) LocalApprovalBroker.instance.deny(answer.getString("approval_id"))
        }
    }

    @Test fun `signed commit requires the exact valid update authority header`() = served { config, _, _ ->
        grant(config)
        val missing = challenge()
        assertOff(proved(commit, missing, proof(missing, HttpMethod.Post, commit), HttpMethod.Post), "omitted update policy")

        val corrupt = challenge()
        val invalidPolicy = "6:5:0:stage-token"
        assertOff(proved(
            commit, corrupt, proof(corrupt, HttpMethod.Post, commit, update = invalidPolicy), HttpMethod.Post,
            update = invalidPolicy,
        ), "signed but inverted protocol range")

        val tampered = challenge()
        val validPolicy = "5:5:0:stage-token"
        assertOff(proved(
            commit, tampered, proof(tampered, HttpMethod.Post, commit, update = validPolicy), HttpMethod.Post,
            update = "5:5:1:stage-token",
        ), "altered prerelease policy")

        val wrongRoute = challenge()
        assertOff(proved(
            discard, wrongRoute, proof(wrongRoute, HttpMethod.Post, discard, update = validPolicy), HttpMethod.Post,
            update = validPolicy,
        ), "update authority on a non-commit route")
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

    private fun manage(fixture: PaneldServerHttpFixture, args: JSONObject, origin: CommandOrigin): ManageReply {
        val answer = LinkedBlockingQueue<ManageReply>()
        fixture.door.manage(UUID.randomUUID().toString(), "settings", args, origin) { answer.put(it) }
        return requireNotNull(answer.poll(20, TimeUnit.SECONDS)) { "no answer" }
    }

    private suspend fun ApplicationTestBuilder.post(values: Map<String, Any>) = client.post("/api/v1/config") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        setBody(JSONObject(values).toString())
    }

    private fun restSetting(config: Config, enabled: Boolean) =
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), enabled.toString()))

    private suspend fun ApplicationTestBuilder.socketSettings(values: Map<String, Any>): JSONObject {
        val client = createClient { install(WebSockets) }
        lateinit var answer: JSONObject
        client.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
            val id = UUID.randomUUID().toString()
            send(Frame.Text(settingsEvent(id, values).toString()))
            answer = withTimeout(20_000) {
                var frame: JSONObject
                do frame = JSONObject((incoming.receive() as Frame.Text).readText())
                while (frame.optString("command_id") != id || frame.optBoolean("interim"))
                frame
            }
        }
        return answer
    }

    private fun settingsEvent(id: String, values: Map<String, Any>) =
        JSONObject().put("kind", "manage").put("command_id", id).put("op", "settings").put("args", JSONObject(values))

    private suspend fun relaySettings(fixture: PaneldServerHttpFixture, values: Map<String, Any>): JSONObject = coroutineScope {
        val session = "settings-relay-session"
        val requests = PanelAssistantManagementRequests(
            this,
            PanelAssistantManagement.of({ error("unused") }, { _, _ -> error("unused") }, { fixture.door }),
            PanelAssistantSession(5, session, listOf("management", "ui_subscribe", "ui_bundle"), "1.1.0"),
            { System.nanoTime() / 1_000_000 },
        )
        try {
            val id = UUID.randomUUID().toString()
            val event = settingsEvent(id, values).put("session", session).put(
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
            Row("HTTP from Home Assistant's address", "owner-only-setting") { values ->
                grant(config); peer(session)
                try {
                    val response = post(values)
                    assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
                    JSONObject(response.bodyAsText()).getString("error")
                } finally {
                    assertTrue(config.recordRestApiSession(emptyList(), null))
                }
            },
            Row("LAN /ui socket", "owner-only-setting") { values ->
                peer(lan)
                val answer = socketSettings(values)
                assertEquals("refused", answer.getString("outcome"), answer.toString())
                answer.getJSONObject("result").getString("error")
            },
            Row("Panel Assistant's settings op", "not-commandable") { values ->
                val reply = manage(fixture, JSONObject(values), CommandOrigin.panelAssistant())
                assertEquals("refused", reply.outcome, reply.toString())
                (reply.result as String).trim()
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

    @Test fun `LAN settings requests that leave rest_api unchanged still save`() = served { config, _, peer ->
        peer(lan)
        for (enabled in listOf(false, true)) {
            restSetting(config, enabled)
            val saved = post(mapOf("rest_api" to enabled, "friendly_name" to "HTTP $enabled"))
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            assertEquals("HTTP $enabled", config.friendlyName)
            val answer = socketSettings(mapOf("rest_api" to enabled, "friendly_name" to "Socket $enabled"))
            assertEquals("applied", answer.getString("outcome"), answer.toString())
            assertEquals("Socket $enabled", config.friendlyName)
            assertEquals(enabled, config.restApi)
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
