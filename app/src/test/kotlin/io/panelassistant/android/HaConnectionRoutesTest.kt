package io.panelassistant.android

import android.content.SharedPreferences
import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.assist.CentralVoice
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsRevision
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.sensors.DashboardHaApiSessionProvider
import io.panelassistant.android.util.HaTransportFault
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Real requests prove that an untrusted address sees no credential-bearing request. */
class HaConnectionRoutesTest {
    private val servers = mutableListOf<Endpoint>()
    private val instance = "a".repeat(32)
    private val user = "b".repeat(32)
    private val helloIdentity = PanelAssistantHelloIdentity(did = "0".repeat(64), appVersion = "1.0.0", appVersionCode = 1)
    // Standard P-256 generator, encoded as a named-curve SubjectPublicKeyInfo.
    private val verifierHex = "3059301306072a8648ce3d020106082a8648ce3d03010703420004" +
        "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
        "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
    private fun server() = Endpoint().also { servers += it }
    // Background checks have tests of their own (HaAddressBookTest); held here, they add no request to a count.
    private val heldChecks = CopyOnWriteArrayList<Runnable>()
    private val inBackground = HaConnectionRoutes.inBackground
    @org.junit.Before fun holdBackgroundChecks() { HaConnectionRoutes.inBackground = { heldChecks += it } }
    @After fun close() {
        servers.forEach { it.close() }
        heldChecks.forEach(Runnable::run)
        HaConnectionRoutes.inBackground = inBackground
        HaCredentialManager.forgetRefusal()
    }

    @Test fun oldPeerWithoutAdvertisementKeepsConfiguredCredentialRoute() {
        val ha = server()
        val (config, _) = config(ha.url)
        val result = DashboardHaApiSessionProvider(config).resolve(false)
        assertEquals("fresh", result.accessToken)
        assertEquals(ha.url, result.baseUrl)
        assertEquals(listOf("/auth/token"), ha.requests.map { it.path })
    }

    @Test fun dnsFailureRecoversRefreshAndNativeSessionWithConfiguredClientIdentity() {
        val alternate = server()
        val configured = "http://home-assistant.invalid:8123"
        val (config, values) = config(configured)
        val owner = config.haAuthSnapshot().stableOwner()
        assertTrue(learn(config, alternate.url))
        val session = DashboardHaApiSessionProvider(config).resolve(false)
        assertEquals("fresh", session.accessToken)
        assertEquals(alternate.url, session.baseUrl)
        assertEquals(owner, session.owner)
        assertEquals(configured, config.haUrl)
        assertEquals(listOf("/api/panel_assistant/instance", "/auth/token"), alternate.requests.map { it.path })
        assertNoProofCredentials(alternate)
        val form = alternate.requests.single { it.path == "/auth/token" }.body.split('&').associate {
            val pair = it.split('=', limit = 2)
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
        }
        assertEquals("$configured/", form["client_id"])
        assertEquals("refresh", form["refresh_token"])
        val restarted = Config(preferences(values, true))
        assertEquals(alternate.url, HaConnectionRoutes.current(restarted).url)
        assertEquals(owner, HaConnectionRoutes.current(restarted).owner)
    }

    @Test fun deliveredCertificatePreventsUsingAPreviouslySelectedPlaintextRoute() {
        val alternate = server()
        val configured = "https://unavailable.invalid:8124"
        val (config, values) = config(configured)
        assertTrue(learn(config, alternate.url))
        assertEquals("fresh", DashboardHaApiSessionProvider(config).resolve(false).accessToken)
        assertEquals(alternate.url, HaConnectionRoutes.current(config).url)

        values[io.panelassistant.android.security.HaServerTrust.SETTING_KEY] =
            requireNotNull(javaClass.getResource("/ha-server-trust/ca.pem")).readText()
        val restarted = Config(preferences(values, true))
        val previousRequests = alternate.requests.toList()
        val result = DashboardHaApiSessionProvider(restarted).resolve(false)
        assertNull(result.accessToken)
        assertEquals(configured, HaConnectionRoutes.current(restarted).url)
        assertEquals(previousRequests, alternate.requests.toList())
    }

    @Test fun identityOnlyAlternativeDoesNotPreventTryingNextReachableServer() {
        val broken = server().also { it.tokenStatus = 503 }
        val working = server()
        val (config, _) = config("http://unavailable.invalid:8123")
        assertTrue(learn(config, broken.url, working.url))
        assertNull(HaCredentialManager.resolve(config).session)
        val recovered = DashboardHaApiSessionProvider(config).resolve(false)
        assertEquals("fresh", recovered.accessToken)
        assertEquals(working.url, recovered.baseUrl)
        assertEquals(1, broken.requests.count { it.path == "/auth/token" })
        assertEquals(listOf("/api/panel_assistant/instance", "/auth/token"), working.requests.map { it.path })
    }

    @Test fun repeatedIdenticalRouteRefusalLogsOnceUntilReasonChangesOrRouteProvesItself() {
        val candidate = server().also { it.status = 503 }
        val (config, _) = config("http://unavailable.invalid:8123")
        assertTrue(learn(config, candidate.url))
        val logged = CopyOnWriteArrayList<String>()
        val previousLogger = HaConnectionRoutes.logRefusal
        HaConnectionRoutes.logRefusal = { logged += it }
        try {
            repeat(5) {
                assertNull(DashboardHaApiSessionProvider(config).resolve(false).accessToken)
            }
            assertEquals(
                "candidate must have been probed five times",
                5,
                candidate.requests.count { it.path == "/api/panel_assistant/instance" },
            )
            assertEquals(
                "identical refusal on the same route must log once: $logged",
                1,
                logged.count { it == "Home Assistant route ${candidate.url} did not prove itself: HTTP 503" },
            )

            // A different refusal reason logs once.
            candidate.status = 404
            repeat(3) {
                assertNull(DashboardHaApiSessionProvider(config).resolve(false).accessToken)
            }
            assertEquals(
                "changed refusal reason must log once: $logged",
                1,
                logged.count { it == "Home Assistant route ${candidate.url} did not prove itself: HTTP 404" },
            )

            // Proving the route clears the suppression so a later failure logs again.
            candidate.status = 200
            assertEquals("fresh", DashboardHaApiSessionProvider(config).resolve(false).accessToken)
            candidate.status = 404
            candidate.tokenStatus = 503
            val (config2, _) = config("http://unavailable.invalid:8123")
            assertTrue(learn(config2, candidate.url))
            assertNull(DashboardHaApiSessionProvider(config2).resolve(false).accessToken)
            assertEquals(
                "failure after a successful proof must log again: $logged",
                2,
                logged.count { it == "Home Assistant route ${candidate.url} did not prove itself: HTTP 404" },
            )
        } finally {
            HaConnectionRoutes.logRefusal = previousLogger
        }
    }

    @Test fun repeatedSocketTimeoutWithVaryingTimeoutAndPortLogsFirstDetailOnceUntilReasonChangesOrRouteProvesItself() {
        val base = "http://silent-ha.invalid:8123"
        val logged = CopyOnWriteArrayList<String>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        var failMode = "timeout"
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val n = attempts.incrementAndGet()
                val timeoutMs = chain.connectTimeoutMillis()
                when (failMode) {
                    "timeout" -> throw java.net.SocketTimeoutException(
                        "failed to connect to silent-ha.invalid/192.0.2.1 (port 8123) from /192.0.2.2 (port ${41000 + n}) after ${timeoutMs}ms",
                    )
                    "http503" -> okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("".toResponseBody(null))
                        .build()
                    else -> okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"instance_id":"$instance"}""".toResponseBody(null))
                        .build()
                }
            }
            .build()
        val previousLogger = HaConnectionRoutes.logRefusal
        HaConnectionRoutes.logRefusal = { logged += it }
        try {
            // Three full proveRoute calls exercise six attempts alternating 2000ms and 4000ms with distinct ports.
            repeat(3) {
                assertFalse(HaConnectionRoutes.proveRoute(base, instance, client).matched)
            }
            assertEquals("each proveRoute must try initial 2s and retry 4s pass", 6, attempts.get())
            assertEquals(
                "alternating 2000ms/4000ms SocketTimeoutExceptions must log only the first detail: $logged",
                listOf(
                    "Home Assistant route $base did not prove itself: SocketTimeoutException: failed to connect to silent-ha.invalid/192.0.2.1 (port 8123) from /192.0.2.2 (port 41001) after 2000ms",
                ),
                logged.toList(),
            )

            // A different failure reason logs once.
            failMode = "http503"
            repeat(2) { assertFalse(HaConnectionRoutes.proveRoute(base, instance, client).matched) }
            assertEquals(2, logged.size)
            assertEquals("Home Assistant route $base did not prove itself: HTTP 503", logged.last())

            // Returning to SocketTimeoutException logs once again with the new first detail.
            failMode = "timeout"
            repeat(2) { assertFalse(HaConnectionRoutes.proveRoute(base, instance, client).matched) }
            assertEquals(3, logged.size)
            assertTrue(logged.last().contains("SocketTimeoutException: failed to connect") && logged.last().contains("after 2000ms"))

            // Proving the route clears suppression so a later SocketTimeoutException logs again.
            failMode = "ok"
            assertTrue(HaConnectionRoutes.proveRoute(base, instance, client).matched)
            failMode = "timeout"
            assertFalse(HaConnectionRoutes.proveRoute(base, instance, client).matched)
            assertEquals(4, logged.size)
        } finally {
            HaConnectionRoutes.logRefusal = previousLogger
        }
    }

    @Test fun alternateRefusalRecoversOnConfiguredRouteWithoutAnotherSignIn() {
        val configured = server().also { it.status = 503 }
        val alternate = server().also { it.tokenStatus = 403 }
        val (config, values) = config(configured.url)
        val owner = config.haAuthSnapshot().stableOwner()
        // An already deployed peer may still advertise the cloud route to a local-only user.
        assertTrue(learn(config, alternate.url))
        val unavailable = DashboardHaApiSessionProvider(config).resolve(false)
        assertNull(unavailable.accessToken)
        assertFalse("a fallback refusal must not ask the user to sign in", unavailable.rejected)
        assertNotNull("the existing reconnect lane must retry", unavailable.transientDetail)
        assertEquals("refresh", values["ha_refresh_token"])
        assertEquals("expired", values["ha_token"])
        assertEquals(1, alternate.requests.count { it.path == "/auth/token" })

        configured.status = 200
        // No sign-in, operator retry, credential replacement or new advertisement intervenes.
        val renderer = HaCredentialManager.resolve(config)
        assertEquals("fresh", renderer.session?.accessToken)
        assertFalse(renderer.rejected)
        assertEquals(configured.url, renderer.route?.url)
        val native = DashboardHaApiSessionProvider(config).resolve(false)
        assertEquals("fresh", native.accessToken)
        assertEquals(configured.url, native.baseUrl)
        assertEquals(owner, native.owner)
        assertEquals("refresh", values["ha_refresh_token"])
        assertEquals(configured.url, config.haUrl)
        assertEquals(1, configured.requests.count { it.path == "/auth/token" })
        assertEquals("the rejected fallback yields to the configured route", 1,
            alternate.requests.count { it.path == "/auth/token" })
        assertNoProofCredentials(configured)
        assertNoProofCredentials(alternate)
    }

    @Test fun failedOnlyRouteIsStillTriedOnceItAnswersAgain() {
        val ha = server()
        val (config, _) = config(ha.url)
        assertTrue(learn(config))
        // The native owner's onTransportFailure after a connect that failed (a Core restart refusing it).
        HaConnectionRoutes.failed(config, HaConnectionRoutes.current(config))
        val session = DashboardHaApiSessionProvider(config).resolve(false)
        assertEquals(listOf("/api/panel_assistant/instance", "/auth/token"), ha.requests.map { it.path })
        assertEquals("fresh", session.accessToken)
        assertEquals(ha.url, session.baseUrl)
        assertNoProofCredentials(ha)
    }

    @Test fun aDroppedSessionReconnectsOnTheSameRouteSoTheRendererKeepsItsPage() = runTest {
        val configured = server()
        val peer = server()
        val (config, _) = config(configured.url)
        assertTrue(learn(config, peer.url))
        val before = HaConnectionRoutes.current(config)
        var acceptedConnections = 0
        val native = native(config, Socket(answerPings = false), Socket()) { acceptedConnections++ }
        native.owner.replaceDemand(PanelAssistantTransportDemand(before.owner, helloIdentity))
        runCurrent()
        assertEquals(1, acceptedConnections)
        // Home Assistant stops answering the live session: its ping times out and the session drops while the
        // configured address still answers, as on ha-integration #25.
        advanceTimeBy(45_000L)
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        val after = HaConnectionRoutes.current(config)
        assertEquals(listOf(configured.url, configured.url), native.connects)
        assertEquals("the reconnect retries work pending an accepted session", 2, acceptedConnections)
        assertEquals("the reconnect keeps the route and its epoch", before, after)
        assertEquals("nothing the renderer embodies changed", emptyList<RendererRebuildCause>(), rebuildCauses(before, after))
        native.owner.close()
    }

    @Test fun aFirstBindingHelloStoresTheHomeAssistantFactsItStates() = runTest {
        val ha = server()
        val (config, _) = config(ha.url)
        val owner = HaConnectionRoutes.current(config).owner
        // The first binding learns the connection, which moves the route's epoch as the facts are stored.
        val native = native(config, Socket { result ->
            result.put("entry_id", "entry")
                .put("connection", JSONObject().put("instance_id", instance).put("user_id", user).put("urls", JSONArray()))
                .put("ha", JSONObject().put("device_id", "dev1"))
        })
        native.owner.replaceDemand(PanelAssistantTransportDemand(owner, helloIdentity))
        runCurrent()

        assertTrue(HaConnectionRoutes.hasLearned(config))
        assertEquals("dev1", io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.read(config)?.deviceId)
        // The facts now belong to that session: its own push lands, another session's does not.
        fun push(session: String) = io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.mergePush(
            config, "ha_facts.update", JSONObject().put("ha", JSONObject().put("device_id", "dev2")), session,
        ) { true }
        assertEquals(emptySet<String>(), push("another"))
        assertEquals(setOf("device_id"), push("opaque"))
        native.owner.close()
    }

    @Test fun anAcceptedHelloRecordsItsRestApiGrantAndTheAddressItsSocketReached() = runTest {
        val ha = server()
        val (config, values) = config(ha.url)
        val owner = HaConnectionRoutes.current(config).owner
        val native = native(config, Socket(connectedPeer = java.net.InetAddress.getByName("192.0.2.5")))
        native.owner.replaceDemand(PanelAssistantTransportDemand(owner, helloIdentity))
        runCurrent()
        assertEquals("the session's socket address, recorded first at bind", "192.0.2.5", config.haSessionPeers.first())
        assertFalse("no grant in this hello", config.restApiOptionalGranted)
        native.owner.close()

        val granted = io.panelassistant.android.panelassistant.PanelAssistantSession(
            protocol = 5, token = "opaque", integrationVersion = "1.1.0",
            capabilities = listOf(io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL),
            connectedPeer = java.net.InetAddress.getByName("::ffff:192.0.2.6"),
            restApiFallbackKey = verifierHex,
        )
        // A dual-stack Home Assistant: the route's host resolves to both families, recorded beside the socket's.
        val resolved = mutableListOf<String>()
        assertTrue(bindAcceptedHello(config, HaConnectionRoutes.current(config), granted) { host ->
            resolved += host
            listOf(java.net.InetAddress.getByName("192.168.50.8"), java.net.InetAddress.getByName("2001:db8:0:0:0:0:0:8"))
        })
        assertEquals(listOf(java.net.URI(HaConnectionRoutes.current(config).url).host), resolved)
        assertTrue(config.restApiOptionalGranted)
        assertTrue(Config(preferences(values, true)).restApiAuthorization().off)
        assertEquals(listOf("192.0.2.6", "192.168.50.8", "2001:db8:0:0:0:0:0:8"), config.haSessionPeers)
        // A failed lookup keeps the connected peer alone.
        assertTrue(bindAcceptedHello(config, HaConnectionRoutes.current(config), granted) { throw java.net.UnknownHostException(it) })
        assertEquals(listOf("192.0.2.6"), config.haSessionPeers)

        // Panel Assistant removed the panel: its next hello is refused entry_removed, and the grant goes with it.
        val removed = native(config, Socket(refuse = io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol.CODE_ENTRY_REMOVED))
        removed.owner.replaceDemand(PanelAssistantTransportDemand(owner, helloIdentity))
        runCurrent()
        assertFalse(config.restApiOptionalGranted)
        val reopened = Config(preferences(values, true)).restApiAuthorization()
        assertFalse(reopened.off)
        assertNull(reopened.fallbackKey)
        assertEquals("", config.haSessionPeer)
        removed.owner.close()

        assertTrue(config.setHaConnection("http://replacement.invalid:8123", "replacement"))
        assertFalse(config.restApiAuthorization().off)
        assertTrue(bindAcceptedHello(config, HaConnectionRoutes.current(config), granted) { emptyList() })
        assertTrue(Config(preferences(values, true)).restApiAuthorization().off)
    }

    @Test fun aLegacyOrMalformedHelloKeepsTheRestApiAvailableUntilAValidGrant() {
        val (config, values) = config("http://original.invalid:8123")
        val capability = PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL
        val route = HaConnectionRoutes.current(config)
        values[Config.REST_API_OPTIONAL_GRANTED_PREF] = true
        assertFalse("a persisted capability-only grant predates fallback proof", config.restApiAuthorization().off)

        fun accept(capabilities: List<String>, key: Any?, offeredFallback: Boolean = true) {
            val result = JSONObject().put("protocol", 5).put("session", "opaque")
                .put("integration", JSONObject().put("version", "1.1.0"))
                .put("capabilities", JSONArray(capabilities))
                .put("rest_api_fallback_key", key)
            val frame = JSONObject().put("id", 1L).put("type", "result").put("success", true).put("result", result)
            val hello = PanelAssistantTransportProtocol.helloOutcome(frame, 1L, restApiFallback = offeredFallback)
                as io.panelassistant.android.panelassistant.PanelAssistantHelloOutcome.Accepted
            assertTrue(bindAcceptedHello(config, route, hello.session))
        }

        val malformed = listOf(null, JSONObject(), "0".repeat(182), verifierHex.uppercase(),
            verifierHex.dropLast(128) + "0".repeat(128))
        for (key in malformed) {
            accept(listOf(capability), key)
            assertFalse(config.restApiAuthorization().off)
            assertNull(config.restApiAuthorization().fallbackKey)
        }
        accept(emptyList(), verifierHex)
        assertFalse(config.restApiAuthorization().off)
        accept(listOf(capability), verifierHex, offeredFallback = false)
        assertFalse(config.restApiAuthorization().off)
        accept(listOf(capability), verifierHex)
        assertTrue(config.restApiAuthorization().off)
        val original = config.restApiAuthorization().fallbackKey
        assertNotNull(original)
        val next = java.security.KeyPairGenerator.getInstance("EC")
            .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public
        accept(listOf(capability), next.encoded.joinToString("") { "%02x".format(it) })
        assertArrayEquals(next.encoded, config.restApiAuthorization().fallbackKey?.encoded)

        assertTrue(config.commitRaw(config.specOf("rest_api"), "true"))
        assertFalse(config.restApiAuthorization().off)
        accept(listOf(capability), null)
        assertNull(config.restApiAuthorization().fallbackKey)
        accept(listOf(capability), verifierHex)
        assertTrue(config.restApi)
        assertFalse(config.restApiAuthorization().off)
        assertNotNull(config.restApiAuthorization().fallbackKey)

        assertTrue(config.setHaConnection("http://replacement.invalid:8123", null))
        val restarted = Config(preferences(values, true)).restApiAuthorization()
        assertFalse(restarted.off)
        assertNull(restarted.fallbackKey)
        assertTrue(config.commitRaw(config.specOf("rest_api"), "false"))
        assertTrue(Config(preferences(values, true)).restApiAuthorization().off)
    }

    @Test fun acceptedHellosReturnControlToStableAndReapplyTheSameVoiceRevisionOnUpgrade() {
        val stable = PanelAssistantSession(protocol = 5, token = "opaque", integrationVersion = "1.0.10",
            capabilities = listOf("management"))
        val managed = stable.copy(integrationVersion = "1.1.0-rc1",
            capabilities = stable.capabilities + PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL,
            restApiFallbackKey = verifierHex)
        val revision = PanelAssistantSharedSettingsRevision("fleet", 1)
        val voice = CentralVoice(listOf("hey_jarvis"), emptyMap(), true)
        data class Step(val hello: PanelAssistantSession?, val restOff: Boolean, val holdsVoice: Boolean, val applyVoice: Boolean = false)
        val upgrade = Step(managed, true, true, applyVoice = true)
        val rollback = Step(stable, false, false)
        val removed = Step(null, false, true)
        val noKey = Step(managed.copy(restApiFallbackKey = null), true, true)
        val noGrant = Step(stable.copy(integrationVersion = managed.integrationVersion), true, true)
        val restOnly = Step(managed.copy(integrationVersion = stable.integrationVersion, restApiFallbackKey = null), true, true)
        val sequences = listOf(
            listOf(upgrade, rollback), listOf(rollback, upgrade),
            listOf(upgrade, rollback, upgrade, rollback, upgrade),
            listOf(upgrade, removed), listOf(upgrade, noKey, noGrant, restOnly, rollback),
            listOf(noKey.copy(restOff = false, applyVoice = true), rollback),
        )
        for (sequence in sequences) {
            val (config, values) = config("http://original.invalid:8123")
            val store = PanelAssistantSharedSettingsStore.of(config)
            for ((hello, restOff, holdsVoice, applyVoice) in sequence) {
                val route = HaConnectionRoutes.current(config)
                if (hello == null) {
                    assertTrue(releaseRemovedEntry(config, route))
                } else {
                    assertTrue(bindAcceptedHello(config, route, hello) { emptyList() })
                    if (applyVoice) {
                        assertNull(store.applied())
                        assertTrue(store.record(revision, emptyMap(), voice = voice))
                    }
                }
                val restarted = Config(preferences(values, true))
                val label = "$sequence at $hello"
                assertEquals(label, restOff, restarted.restApiAuthorization().off)
                assertFalse(label, restarted.restApi)
                assertEquals(label, if (holdsVoice) revision else null, store.applied())
                val change = mapOf("voice_wake_words" to "ok_nabu")
                assertEquals(label, holdsVoice, CentralVoice.refusedKeys(restarted, change).isNotEmpty())
            }
        }
    }

    @Test fun aHelloRetiredDuringPeerLookupCannotReleaseItsSuccessorsPolicyOnTheSameRoute() {
        val (config, values) = config("http://original.invalid:8123")
        val route = HaConnectionRoutes.current(config)
        val stable = PanelAssistantSession(protocol = 5, token = "old", integrationVersion = "1.0.10",
            capabilities = listOf("management"), connectedPeer = InetAddress.getByName("192.0.2.6"))
        val successor = stable.copy(token = "new", integrationVersion = "1.1.0",
            capabilities = stable.capabilities + PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL,
            restApiFallbackKey = verifierHex)
        val voice = CentralVoice(listOf("hey_jarvis"), emptyMap(), true)
        var current = true
        val bound = bindAcceptedHello(config, route, stable, whileCurrent = { if (current) it() }) {
            current = false
            assertTrue(bindAcceptedHello(config, route, successor) { emptyList() })
            assertTrue(PanelAssistantSharedSettingsStore.of(config).record(
                PanelAssistantSharedSettingsRevision("fleet", 1), emptyMap(), voice = voice,
            ))
            emptyList()
        }
        val restarted = Config(preferences(values, true))
        assertTrue(restarted.restApiAuthorization().off)
        assertTrue(restarted.restApiOptionalGranted)
        assertEquals(voice, CentralVoice.of(restarted))
        assertFalse(bound)
    }

    @Test fun previouslyVerifiedPolicySurvivesLegacyMigrationAndFallbackLoss() {
        val capability = listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL)
        val legacyCases: List<Pair<String, (Config) -> Boolean>> = listOf(
            "binding replacement" to { config: Config -> config.setHaConnection("http://replacement.invalid:8123", "replacement") },
            "legacy hello" to { config: Config ->
                bindAcceptedHello(config, HaConnectionRoutes.current(config), PanelAssistantSession(
                    protocol = 5, token = "opaque", integrationVersion = "1.1.0",
                    capabilities = emptyList(), connectedPeer = InetAddress.getByName("192.0.2.8"),
                )) { emptyList() }
            },
        )
        for ((scenario, loseFallback) in legacyCases) {
            val (config, values) = config("http://original.invalid:8123")
            // Stored by builds before activation became separate from the verifier.
            values[Config.REST_API_OPTIONAL_GRANTED_PREF] = true
            values["device_local_rest_api_fallback_key"] = verifierHex
            values[Config.HA_SESSION_PEER_PREF] = "192.0.2.6"
            assertTrue(scenario, config.restApiAuthorization().off)
            assertTrue(scenario, loseFallback(config))

            val restarted = Config(preferences(values, true))
            val state = restarted.restApiAuthorization()
            assertTrue(scenario, state.off)
            assertNull(scenario, state.fallbackKey)
            assertTrue(scenario, state.peers.isEmpty())
            assertFalse(scenario, releaseRemovedEntry(restarted, HaConnectionRoutes.current(restarted)))
            assertTrue(scenario, restarted.restApiAuthorization().off)

            assertTrue(scenario, restarted.recordRestApiSession(capability, peer = null, fallbackKey = verifierHex))
            assertTrue(scenario, restarted.restApiAuthorization().peers.isEmpty())
            assertTrue(scenario, releaseRemovedEntry(restarted, HaConnectionRoutes.current(restarted)))
            assertFalse(scenario, Config(preferences(values, true)).restApiAuthorization().off)
        }
    }

    @Test fun onlyTheRouteThatSurvivesAddressLookupMayLearnAndRecordGrants() {
        val interleavings = listOf(
            BindingChange.NONE to false,
            BindingChange.SAME_OWNER to false,
            BindingChange.SAME_OWNER to true,
            BindingChange.DIFFERENT_OWNER to false,
            BindingChange.DIFFERENT_OWNER to true,
        )
        for ((change, duringLookup) in interleavings) {
            for (advertisesRoutes in listOf(false, true)) {
                val case = "$change, duringLookup=$duringLookup, advertisesRoutes=$advertisesRoutes"
                val (config, _) = config("http://original.invalid:8123")
                val route = HaConnectionRoutes.current(config)
                val hello = PanelAssistantSession(
                    protocol = 5, token = "hello-token", integrationVersion = "1.1.0",
                    capabilities = listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL),
                    connectedPeer = InetAddress.getByName("192.0.2.6"),
                    restApiFallbackKey = verifierHex,
                    connection = advertisement().takeIf { advertisesRoutes },
                    entryId = "entry",
                    haFacts = JSONObject().put("device_id", "dev1"),
                )
                val rebind = FutureTask { changeBinding(config, route, change) }
                if (!duringLookup) rebind.run()
                var lookedUp = false
                var completedDuringLookup = false
                var wroteBeforeLookup = false
                val accepted = bindAcceptedHello(config, route, hello) {
                    lookedUp = true
                    wroteBeforeLookup = config.restApiOptionalGranted ||
                        HaConnectionRoutes.panelAssistantEntryId(config) != null
                    if (duringLookup) {
                        Thread(rebind).start()
                        rebind.get(5, TimeUnit.SECONDS)
                        completedDuringLookup = true
                    }
                    listOf(InetAddress.getByName("192.168.50.8"))
                }

                if (!duringLookup || lookedUp) rebind.get(5, TimeUnit.SECONDS)
                val current = change == BindingChange.NONE
                assertEquals(case, current || duringLookup, lookedUp)
                assertFalse(case, wroteBeforeLookup)
                assertEquals(case, duringLookup, completedDuringLookup)
                assertEquals(case, current, accepted)
                assertEquals(case, current, config.restApiOptionalGranted)
                assertEquals(case, if (current) listOf("192.0.2.6", "192.168.50.8") else emptyList<String>(), config.haSessionPeers)
                assertEquals(case, if (current && advertisesRoutes) "entry" else null, HaConnectionRoutes.panelAssistantEntryId(config))
                assertEquals(case, if (current) "dev1" else null, PanelAssistantHaFactsStore.read(config)?.deviceId)
            }
        }
    }

    @Test fun onlyTheCurrentBindingCanClearTheRestApiGrantOnEntryRemoved() = runTest {
        val ha = server()
        val capability = listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL)
        val granted = PanelAssistantSession(protocol = 5, token = "opaque", integrationVersion = "1.1.0",
            capabilities = capability, connectedPeer = InetAddress.getByName("192.0.2.6"), restApiFallbackKey = verifierHex)
        for (change in BindingChange.entries) {
            val (config, _) = config(ha.url)
            val route = HaConnectionRoutes.current(config)
            assertTrue(bindAcceptedHello(config, route, granted) { emptyList() })
            val removed = native(config, Socket(refuse = PanelAssistantTransportProtocol.CODE_ENTRY_REMOVED, beforeRefusal = {
                if (change != BindingChange.NONE) {
                    changeBinding(config, route, change)
                    val replacement = granted.copy(connectedPeer = InetAddress.getByName("192.0.2.7"))
                    assertTrue(bindAcceptedHello(config, HaConnectionRoutes.current(config), replacement) { emptyList() })
                }
            }))
            removed.owner.replaceDemand(PanelAssistantTransportDemand(route.owner, helloIdentity))
            runCurrent()
            assertEquals(change.name, PanelAssistantTransportProtocol.CODE_ENTRY_REMOVED, removed.owner.status.refusal)
            assertEquals(change.name, change != BindingChange.NONE, config.restApiOptionalGranted)
            assertEquals(change.name, change != BindingChange.NONE, config.restApiAuthorization().off)
            assertEquals(change.name, if (change == BindingChange.NONE) "" else "192.0.2.7", config.haSessionPeer)
            removed.owner.close()
        }
    }

    private enum class BindingChange { NONE, SAME_OWNER, DIFFERENT_OWNER }

    private fun changeBinding(config: Config, route: HaConnectionRoute, change: BindingChange) {
        when (change) {
            BindingChange.NONE -> assertEquals(route, HaConnectionRoutes.current(config))
            BindingChange.SAME_OWNER -> {
                // Provisioning replaces the access token. This owner is still identified by its refresh token.
                assertTrue(config.setHaConnection(route.owner.url, "replacement-access"))
                val replacement = HaConnectionRoutes.current(config)
                assertEquals(route.owner, replacement.owner)
                assertNotEquals(route.epoch, replacement.epoch)
            }
            BindingChange.DIFFERENT_OWNER -> {
                assertTrue(config.setHaConnection("http://replacement.invalid:8123", null))
                assertNotEquals(route.owner, HaConnectionRoutes.current(config).owner)
            }
        }
    }

    @Test fun aRouteThatStopsAnsweringStillMovesTheRendererToItsPeer() = runTest {
        val configured = server()
        val peer = server()
        val (config, _) = config(configured.url)
        assertTrue(learn(config, peer.url))
        val before = HaConnectionRoutes.current(config)
        val native = native(config, Socket(answerPings = false), Socket())
        native.owner.replaceDemand(PanelAssistantTransportDemand(before.owner, helloIdentity))
        runCurrent()
        configured.status = 503
        advanceTimeBy(45_000L)
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        val after = HaConnectionRoutes.current(config)
        assertEquals(listOf(configured.url, peer.url), native.connects)
        assertEquals(peer.url, after.url)
        assertEquals(before.epoch + 1, after.epoch)
        assertEquals(listOf(RendererRebuildCause.ROUTE, RendererRebuildCause.ENDPOINT), rebuildCauses(before, after))
        native.owner.close()
    }

    @Test fun aReusedConnectionThatStopsAnsweringDoesNotMoveTheRendererOffAWorkingRoute() {
        val configured = StallingEndpoint(instance).also { servers += it }
        val peer = server()
        val (config, values) = config(configured.url)
        values["ha_token_expiry"] = Long.MAX_VALUE
        assertTrue(learn(config, peer.url))
        val before = HaConnectionRoutes.current(config)
        assertEquals(configured.url, HaCredentialManager.resolve(config).route?.url)
        // The network silently drops the kept-alive connection, as it did every existing socket on
        // ha-integration #25, while a new connection to the same address is answered at once.
        val renderer = HaCredentialManager.resolve(config)
        val after = HaConnectionRoutes.current(config)
        assertEquals(configured.url, renderer.route?.url)
        assertEquals("the route and its epoch hold", before, after)
        assertEquals(emptyList<RendererRebuildCause>(), rebuildCauses(before, after))
        assertEquals("the stalled connection was retried on a fresh one", 2, configured.connections.get())
        assertTrue("the peer is asked who it is and never signed in to",
            peer.requests.all { it.path == "/api/panel_assistant/instance" })
        assertNoProofCredentials(peer)
    }

    @Test fun reusedAccessTokenStillRequiresInstanceProof() {
        val endpoint = server()
        val (config, values) = config(endpoint.url)
        values["ha_token_expiry"] = Long.MAX_VALUE
        assertTrue(learn(config))
        endpoint.identity = "c".repeat(32)
        assertNull(DashboardHaApiSessionProvider(config).resolve(false).accessToken)
        assertEquals(listOf("/api/panel_assistant/instance"), endpoint.requests.map { it.path })
    }

    @Test fun helloEntryIsKeptForThisAccountOnlyWhileHellosNameIt() {
        val (config, _) = config(server().url)
        assertNull(HaConnectionRoutes.panelAssistantEntryId(config))
        assertTrue(HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config), advertisement(), "01J00000000000000000000CCC"))
        assertEquals("01J00000000000000000000CCC", HaConnectionRoutes.panelAssistantEntryId(config))
        // A hello without the field names no entry, so none is kept.
        assertTrue(learn(config))
        assertNull(HaConnectionRoutes.panelAssistantEntryId(config))
        assertTrue(HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config), advertisement(), "01J00000000000000000000CCC"))
        val spec = requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec("ha_refresh_token"))
        assertTrue(config.commitRaw(spec, "replacement"))
        assertNull("another account never inherits the entry", HaConnectionRoutes.panelAssistantEntryId(config))
    }

    @Test fun rawAccountReplacementForgetsRoutesEvenWhenOriginalValueReturns() {
        val endpoint = server()
        val (config, _) = config(endpoint.url)
        assertTrue(learn(config))
        val spec = requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec("ha_refresh_token"))
        assertTrue(config.commitRaw(spec, "replacement"))
        assertTrue(config.commitRaw(spec, "refresh"))
        assertEquals("", config.haConnectionRecord())
    }

    @Test fun wrongInstanceUnauthorizedAndRedirectNeverReceiveTokens() {
        for (failure in listOf("wrong-instance", "unauthorized", "redirect")) {
            val candidate = server()
            val redirected = server()
            when (failure) {
                "wrong-instance" -> candidate.identity = "c".repeat(32)
                "unauthorized" -> candidate.status = 401
                "redirect" -> { candidate.status = 302; candidate.location = redirected.url + "/api/panel_assistant/instance" }
            }
            val (config, _) = config("http://unavailable.invalid:8123")
            assertTrue(learn(config, candidate.url))
            val result = HaCredentialManager.resolve(config)
            assertNull(failure, result.session)
            assertFalse(failure, result.rejected)
            assertEquals(failure, listOf("/api/panel_assistant/instance"), candidate.requests.map { it.path })
            assertNoProofCredentials(candidate)
            assertTrue(failure, redirected.requests.isEmpty())
        }
    }

    @Test fun sameConfiguredAddressReassignedToAnotherInstanceAlsoGetsNoToken() {
        val configured = server()
        val (config, _) = config(configured.url)
        assertTrue(learn(config))
        configured.identity = "d".repeat(32)
        assertNull(HaCredentialManager.resolve(config).session)
        assertEquals(listOf("/api/panel_assistant/instance"), configured.requests.map { it.path })
        assertNoProofCredentials(configured)
    }

    @Test fun aHeldCredentialWithNoProvedRouteIsReportedAsANetworkRefusal() = runTest {
        val configured = server()
        val (config, _) = config(configured.url)
        assertTrue(learn(config))
        configured.identity = "d".repeat(32)
        val result = HaCredentialManager.resolve(config)
        assertNull(result.session)
        assertFalse(result.rejected)
        assertNotEquals(io.panelassistant.android.util.HaTransportFault.NONE, result.transientEvidence.fault)
        val native = native(config)
        native.owner.replaceDemand(PanelAssistantTransportDemand(HaConnectionRoutes.current(config).owner, helloIdentity))
        runCurrent()
        assertEquals(PanelAssistantTransportOwner.REFUSAL_ROUTE_UNAVAILABLE, native.owner.status.refusal)
        assertFalse(native.owner.status.slowRetry)
        assertTrue("no socket opens without a proved route", native.connects.isEmpty())
        native.owner.close()
    }

    @Test fun nativeCertificateRefusalRequiresTheBoundOriginEvenWhenAFallbackRunsFirst() = runTest {
        withUntrustedHttps { untrusted ->
            val unavailable = server().apply { status = 503 }
            for (boundRefused in listOf(false, true)) {
                val bound = if (boundRefused) untrusted else unavailable.url
                val peer = if (boundRefused) unavailable.url else untrusted
                val (config, _) = config(bound)
                assertTrue(learn(config, peer))
                // The native transport can cool a route after a failed connection. This guarantees
                // the proof plan tries its learned peer before returning to its bound origin.
                HaConnectionRoutes.failed(config, HaConnectionRoutes.current(config))
                val resolved = DashboardHaApiSessionProvider(config).resolve(false)
                assertNull(resolved.accessToken)
                assertEquals(HaTransportFault.TLS_TRUST, resolved.transientEvidence.fault)
                assertEquals(untrusted, resolved.connectionFailure?.url)
                val native = native(config)
                try {
                    native.owner.replaceDemand(PanelAssistantTransportDemand(HaConnectionRoutes.current(config).owner, helloIdentity))
                    runCurrent()
                    val expected = if (boundRefused) PanelAssistantTransportOwner.REFUSAL_CERTIFICATE_UNTRUSTED
                        else PanelAssistantTransportOwner.REFUSAL_ROUTE_UNAVAILABLE
                    assertEquals(expected, native.owner.status.refusal)
                    assertTrue("no socket opens without a proved route", native.connects.isEmpty())
                } finally {
                    native.owner.close()
                    runCurrent()
                }
            }
        }
    }

    private fun withUntrustedHttps(action: (String) -> Unit) {
        val store = java.io.File.createTempFile("routes-tls", ".p12").apply { delete(); deleteOnExit() }
        val pass = "throwaway-test-store"
        val keytool = java.io.File(System.getProperty("java.home"), "bin/keytool")
        org.junit.Assume.assumeTrue("JDK keytool is needed", keytool.canExecute())
        val made = ProcessBuilder(
            keytool.absolutePath, "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=ha.example", "-ext", "SAN=IP:127.0.0.1", "-validity", "2",
            "-keystore", store.absolutePath, "-storetype", "PKCS12", "-storepass", pass, "-keypass", pass,
        ).redirectErrorStream(true).start().waitFor() == 0
        org.junit.Assume.assumeTrue("keytool made a store", made && store.length() > 0)
        val keys = java.security.KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, pass.toCharArray()) } }
        val context = javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(keys, pass.toCharArray()) }.keyManagers, null, null)
        }
        val https = com.sun.net.httpserver.HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 4).apply {
            httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(context)
            createContext("/") { exchange ->
                val bytes = """{"instance_id":"$instance"}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            action("https://127.0.0.1:${https.address.port}")
        } finally {
            https.stop(0)
            store.delete()
        }
    }

    @Test fun explicitServerReplacementAndReturnCannotResurrectLearnedAuthority() {
        val configured = server()
        val alternate = server()
        val (config, _) = config(configured.url)
        val original = HaConnectionRoutes.current(config)
        assertTrue(learn(config, alternate.url))
        config.setHaConnection("http://replacement.invalid:8123", null)
        config.setHaConnection(configured.url, null)
        assertEquals("", config.haConnectionRecord())
        assertFalse(HaConnectionRoutes.isCurrent(config, original))
        assertFalse(HaConnectionRoutes.learn(config, original, advertisement(alternate.url)))
        assertEquals("fresh", HaCredentialManager.resolve(config).session?.accessToken)
        assertEquals(listOf("/auth/token"), configured.requests.map { it.path })
        assertTrue(alternate.requests.isEmpty())
    }

    @Test fun authenticatedAccountAndInstanceCannotBeReboundByAnotherHello() {
        val ha = server()
        val (config, _) = config(ha.url)
        assertTrue(learn(config))
        val route = HaConnectionRoutes.current(config)
        assertFalse(HaConnectionRoutes.learn(config, route, advertisement().copy(userId = "c".repeat(32))))
        assertFalse(HaConnectionRoutes.learn(config, route, advertisement().copy(instanceId = "d".repeat(32))))
    }

    @Test fun lateRefreshAfterServerReplacementIsNeitherReturnedNorStored() {
        val alternate = server()
        val (config, values) = config("http://original.invalid:8123")
        assertTrue(learn(config, alternate.url))
        alternate.holdToken = CountDownLatch(1)
        var result: DashboardAuth.Result? = null
        val caller = Thread { result = HaCredentialManager.resolve(config) }.apply { start() }
        try {
            assertTrue(alternate.tokenArrived.await(5, TimeUnit.SECONDS))
            config.setHaConnection("http://replacement.invalid:8123", null)
            alternate.holdToken.countDown()
            caller.join(5_000)
            assertFalse(caller.isAlive)
            assertNull(result?.session)
            assertTrue(result?.notAttempted == true)
            assertEquals("expired", values["ha_token"])
        } finally { alternate.holdToken.countDown(); caller.join(5_000) }
    }

    @Test fun preferredRouteNeedsHoldSpacedProofsAndSuccessfulAuthentication() {
        val preferred = server().also { it.status = 503 }
        val alternate = server()
        val (config, _) = config(preferred.url)
        assertTrue(learn(config, alternate.url))
        val fallback = checkNotNull(HaConnectionRoutes.resolve(config).route)
        assertEquals(alternate.url, fallback.url)
        preferred.status = 200
        preferred.requests.clear()
        assertNull(HaConnectionRoutes.preferredCandidate(config, 0))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 299_999))
        assertTrue(preferred.requests.isEmpty())
        assertNull(HaConnectionRoutes.preferredCandidate(config, 300_000))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 359_999))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 360_000))
        assertEquals(fallback, HaConnectionRoutes.preferredCandidate(config, 420_000))
        assertEquals(3, preferred.requests.size)
        assertFalse(HaConnectionRoutes.preferredResult(config, fallback, authenticated = false, nowMs = 420_000))
        assertEquals(fallback, HaConnectionRoutes.current(config))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 719_999))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 720_000))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 780_000))
        assertEquals(fallback, HaConnectionRoutes.preferredCandidate(config, 840_000))
        assertTrue(HaConnectionRoutes.preferredResult(config, fallback, authenticated = true, nowMs = 840_000))
        assertEquals(preferred.url, HaConnectionRoutes.current(config).url)
        assertFalse(HaConnectionRoutes.isCurrent(config, fallback))
        assertFalse(HaConnectionRoutes.learn(config, fallback, advertisement(alternate.url)))
        assertNoProofCredentials(preferred)
    }

    @Test fun intermittentPreferredReachabilityResetsConsecutiveProofs() {
        val preferred = server().also { it.status = 503 }
        val alternate = server()
        val (config, _) = config(preferred.url)
        assertTrue(learn(config, alternate.url))
        val fallback = checkNotNull(HaConnectionRoutes.resolve(config).route)
        HaConnectionRoutes.preferredCandidate(config, 0)
        preferred.status = 200
        assertNull(HaConnectionRoutes.preferredCandidate(config, 300_000))
        preferred.status = 503
        assertNull(HaConnectionRoutes.preferredCandidate(config, 360_000))
        preferred.status = 200
        assertNull(HaConnectionRoutes.preferredCandidate(config, 420_000))
        assertNull(HaConnectionRoutes.preferredCandidate(config, 480_000))
        assertEquals(fallback, HaConnectionRoutes.preferredCandidate(config, 540_000))
        assertEquals(alternate.url, config.haEffectiveUrl)
    }

    @Test fun provedRendererRouteCannotUpgradeOrInheritAnotherAdvertisedOrigin() {
        val route = "http://ha.example:8123"
        assertTrue(dashboardNavigationAllowed(route, "$route/dashboard", allowHttpsUpgrade = false))
        assertFalse(dashboardNavigationAllowed(route, "https://ha.example:8123/dashboard", allowHttpsUpgrade = false))
        assertFalse(dashboardNavigationAllowed(route, "http://other.example:8123/dashboard", allowHttpsUpgrade = false))
        assertEquals(setOf(route), dashboardDocumentStartOrigins(route, allowHttpsUpgrade = false))
    }

    @Test fun learnedRevokedAccountStillRequiresSignInRatherThanRetryingConnectionProof() = kotlinx.coroutines.test.runTest {
        val endpoint = server().also { it.tokenStatus = 400 }
        val (config, _) = config(endpoint.url)
        assertTrue(learn(config))
        assertEquals(DashboardV2ProbeResult.AuthenticationFailed, DashboardV2CompatibilityProbe(config).check())
        assertEquals(1, endpoint.requests.count { it.path == "/auth/token" })
    }

    /** Home Assistant answers at the configured address but did not load Panel Assistant: safe mode, a failed
     *  setup, or the last panel entry deleted before a restart. */
    @Test fun theDashboardStillOpensAfterHomeAssistantRestartsWithoutPanelAssistant() = runTest {
        val ha = server()
        val (config, values) = config(ha.url)
        values["ha_token"] = "held"
        values["ha_token_expiry"] = Long.MAX_VALUE
        val native = native(config, Socket { result ->
            result.put("entry_id", "entry")
                .put("connection", JSONObject().put("instance_id", instance).put("user_id", user).put("urls", JSONArray()))
        })
        native.owner.replaceDemand(PanelAssistantTransportDemand(HaConnectionRoutes.current(config).owner, helloIdentity))
        runCurrent()
        assertTrue(HaConnectionRoutes.hasLearned(config))
        native.owner.close()
        runCurrent()

        suspend fun dashboard() = DashboardV2CompatibilityProbe(Config(preferences(values, true))).check()
        val live = DashboardV2ProbeResult.Compatible("2026.5.0")
        assertEquals(live, dashboard())
        ha.panelAssistantLoaded = false
        assertEquals(live, dashboard())
        assertEquals(2, ha.requests.count { it.path == "/api/config" && it.authorization == "Bearer held" })
        ha.panelAssistantLoaded = true
        ha.identity = "d".repeat(32)
        assertTrue(dashboard() is DashboardV2ProbeResult.Unavailable)
        assertEquals(2, ha.requests.count { it.path == "/api/config" })
    }

    @Test fun onlyTheConfiguredAddressCanRefreshWithoutPanelAssistantAndAProvedPeerWinsAgain() {
        val ha = server()
        val peer = server()
        val other = server().apply { panelAssistantLoaded = false }
        val (config, _) = config(ha.url)
        assertTrue(learn(config, peer.url, other.url))
        val provider = DashboardHaApiSessionProvider(config)
        ha.status = 401
        assertEquals(peer.url, provider.resolve(force = true).baseUrl)
        peer.panelAssistantLoaded = false
        assertNull(provider.resolve(force = true).accessToken)
        ha.status = 200
        ha.panelAssistantLoaded = false
        val fallback = provider.resolve(force = true)
        assertEquals("fresh", fallback.accessToken)
        assertEquals(ha.url, fallback.baseUrl)
        assertEquals(1, ha.requests.count { it.path == "/auth/token" })
        assertEquals(1, peer.requests.count { it.path == "/auth/token" })

        peer.panelAssistantLoaded = true
        assertEquals(peer.url, provider.resolve(force = true).baseUrl)
        assertEquals(2, peer.requests.count { it.path == "/auth/token" })
        assertNoProofCredentials(peer)
        assertEquals(setOf("/api/panel_assistant/instance"), other.requests.map { it.path }.toSet())
        assertNoProofCredentials(ha)
    }

    @Test fun advertisedRoutesRejectNonOriginsAndUnsupportedSchemes() {
        for (url in listOf("ftp://ha.example", "https://user:password@ha.example", "https://ha.example/path",
                "https://ha.example?token=x", "https://ha.example#fragment", "https://ha.example:0")) {
            val raw = org.json.JSONObject().put("instance_id", instance).put("user_id", user)
                .put("urls", org.json.JSONArray(listOf(url)))
            assertNull(url, HaConnectionAdvertisement.parse(raw))
        }
        assertEquals("https://ha.example", HaConnectionRoutes.normalize("https://HA.example:443/"))
    }

    /** What the dashboard compares when the route epoch moves (DashboardActivity.handleNewIntent); the entity
     *  filter's signature carries the same effective address, so it follows [RendererRebuildCause.ENDPOINT]. */
    private fun rebuildCauses(before: HaConnectionRoute, after: HaConnectionRoute) = rendererRebuildCauses(
        routeChanged = after.epoch != before.epoch,
        signedIn = false,
        embodied = RendererConfiguration(before.url, null, null, null, null),
        wanted = RendererConfiguration(after.url, null, null, null, null),
    )

    private class Native(val owner: PanelAssistantTransportOwner, val connects: List<String>)

    /** The native session owner wired to the routes as ServiceHaLinks wires it. */
    private fun TestScope.native(config: Config, vararg sockets: Socket, onBound: () -> Unit = {}): Native {
        val queue = ArrayDeque(sockets.toList())
        val connects = CopyOnWriteArrayList<String>()
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = DashboardHaApiSessionProvider(config),
            connector = { baseUrl, _ -> connects += baseUrl; queue.removeFirstOrNull() ?: throw IOException("unreachable") },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime },
            jitter = { bound -> bound },
            log = {},
            observeForHello = { true },
            onConnection = { session, accepted, whileCurrent ->
                bindAcceptedHello(config, session.route, accepted, onBound = onBound, whileCurrent = whileCurrent)
            },
            onEntryRemoved = { session, proof -> releaseRemovedEntry(config, session.route, proof) },
            onTransportFailure = { route -> HaConnectionRoutes.failed(config, route) },
        )
        return Native(owner, connects)
    }

    /** Panel Assistant's side of one native socket: accepts the hello and, unless told not to, answers pings. */
    private class Socket(
        private val answerPings: Boolean = true,
        override val connectedPeer: java.net.InetAddress? = null,
        private val refuse: String? = null,
        private val beforeRefusal: () -> Unit = {},
        private val hello: (JSONObject) -> Unit = {},
    ) : PanelAssistantTransportConnection {
        private val inbound = Channel<String>(Channel.UNLIMITED)

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            val id = frame.getLong("id")
            when (frame.getString("type")) {
                "panel_assistant/hello" -> if (refuse != null) {
                    beforeRefusal()
                    inbound.trySend(JSONObject().put("id", id).put("type", "result").put("success", false)
                        .put("error", JSONObject().put("code", refuse).put("message", "refused")).toString())
                }
                else inbound.trySend(JSONObject().put("id", id).put("type", "result")
                    .put("success", true).put("result", JSONObject().put("protocol", 5).put("session", "opaque")
                        .put("capabilities", JSONArray()).put("integration", JSONObject().put("version", "1.0.0"))
                        .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray())).also(hello)).toString())
                "ping" -> if (answerPings) inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
            }
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() { inbound.close() }
    }

    private fun advertisement(vararg urls: String) = HaConnectionAdvertisement(instance, user, urls.toList())
    /** An accepted hello naming [urls], each of which this panel has reached before. */
    private fun learn(config: Config, vararg urls: String): Boolean =
        HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config), advertisement(*urls)).also {
            val owner = HaConnectionRoutes.ownerKey(config)
            HaAddressBook.write(config, owner, instance, HaAddressBook.read(config, owner, instance).map(HaAddress::answered))
        }
    private fun assertNoProofCredentials(endpoint: Endpoint) {
        endpoint.requests.filter { it.path == "/api/panel_assistant/instance" }.forEach {
            assertNull(it.authorization)
            assertTrue(it.cookie.isNullOrBlank())
            assertEquals("", it.body)
        }
    }
    private fun config(url: String): Pair<Config, MutableMap<String, Any>> {
        val values = ConcurrentHashMap<String, Any>(mapOf(
            "ha_url" to url, "ha_token" to "expired", "ha_refresh_token" to "refresh",
            "ha_token_expiry" to 0L, "ha_client_id" to "",
        ))
        return Config(preferences(values, true)) to values
    }

    private data class Request(val path: String, val body: String, val authorization: String?, val cookie: String?)
    /** Answers one instance proof per connection and keeps the connection open, then never answers on it again. */
    private class StallingEndpoint(private val answered: String) : Endpoint() {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        private val socket = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        private val accepted = CopyOnWriteArrayList<java.net.Socket>()
        override val url = "http://127.0.0.1:${socket.localPort}"

        init {
            Thread {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    connections.incrementAndGet()
                    accepted += client
                    Thread {
                        runCatching {
                            val reader = client.getInputStream().bufferedReader()
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val body = """{"instance_id":"$answered"}"""
                            client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.length}\r\nConnection: keep-alive\r\n\r\n$body").toByteArray())
                            client.getOutputStream().flush()
                            // A second request on this connection is read and never answered.
                            reader.readLine()
                        }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }

        override fun close() {
            runCatching { socket.close() }
            accepted.forEach { runCatching { it.close() } }
            super.close()
        }
    }

    private open class Endpoint : AutoCloseable {
        @Volatile var status = 200
        @Volatile var tokenStatus = 200
        @Volatile var identity = "a".repeat(32)
        @Volatile var location = ""
        /** False answers 404 at Panel Assistant's own paths while the rest of Home Assistant works. */
        @Volatile var panelAssistantLoaded = true
        @Volatile var holdToken = CountDownLatch(0)
        val tokenArrived = CountDownLatch(1)
        val requests = CopyOnWriteArrayList<Request>()
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16).apply {
            this.executor = this@Endpoint.executor
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                requests += Request(path, exchange.requestBody.bufferedReader().readText(),
                    exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("Cookie"))
                val token = path == "/auth/token"
                if (token) { tokenArrived.countDown(); holdToken.await(10, TimeUnit.SECONDS) }
                val body = if (token) """{"access_token":"fresh","expires_in":1800}"""
                    else if (path == "/api/config") """{"version":"2026.5.0"}"""
                    else """{"instance_id":"$identity"}"""
                if (location.isNotBlank()) exchange.responseHeaders.set("Location", location)
                val bytes = body.toByteArray()
                val code = when {
                    token -> tokenStatus
                    !panelAssistantLoaded && path.startsWith("/api/panel_assistant/") -> 404
                    else -> status
                }
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        open val url = "http://127.0.0.1:${server.address.port}"
        override fun close() { holdToken.countDown(); server.stop(0); executor.shutdownNow() }
    }

    private fun preferences(values: MutableMap<String, Any>, commits: Boolean): SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getAll" -> HashMap(values)
            "getString" -> values[args!![0]] as? String ?: args[1]
            "getStringSet" -> values[args!![0]] as? Set<*> ?: args[1]
            "getInt" -> values[args!![0]] as? Int ?: args[1]
            "getLong" -> values[args!![0]] as? Long ?: args[1]
            "getFloat" -> values[args!![0]] as? Float ?: args[1]
            "getBoolean" -> values[args!![0]] as? Boolean ?: args[1]
            "contains" -> values.containsKey(args!![0])
            "edit" -> editor(values, commits)
            "registerOnSharedPreferenceChangeListener", "unregisterOnSharedPreferenceChangeListener" -> null
            "toString" -> "LoopbackPreferences"
            else -> error("unexpected SharedPreferences call: ${method.name}")
        }
    } as SharedPreferences

    private fun editor(values: MutableMap<String, Any>, commits: Boolean): SharedPreferences.Editor {
        val writes = LinkedHashMap<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when {
                method.name.startsWith("put") -> editor.also { writes[args!![0] as String] = args[1] }
                method.name == "remove" -> editor.also { writes[args!![0] as String] = null }
                method.name == "commit" || method.name == "apply" -> {
                    if (commits) {
                        writes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                    }
                    if (method.name == "commit") commits else null
                }
                method.name == "toString" -> "LoopbackEditor"
                else -> error("unexpected Editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        return editor
    }
}
