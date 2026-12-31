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
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.bindAcceptedHello
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haEffectiveUrl
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.sensors.DashboardHaApiSessionProvider
import io.panelassistant.android.sensors.KtorHaCurrentUserTransport
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaSetupHandover
import io.panelassistant.android.setHaRefreshedTokenIfOwned
import io.panelassistant.android.setupRenderAttestation
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.HaWebSocketClients
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PanelLocalAccountCutoverTest {
    // The check of the other addresses that follows a sign-in attempt has ended before the next attempt.
    private val inBackground = HaConnectionRoutes.inBackground
    @Before fun finishBackgroundChecksAtOnce() { HaConnectionRoutes.inBackground = Runnable::run }
    @After fun restoreBackgroundChecks() { HaConnectionRoutes.inBackground = inBackground }

    @Test fun `accepted signed-in user replaces the entire stored connection with the serving route`() =
        withCutover { endpoint, database, config, oldRoute, reopened ->
            val oldAuth = config.haAuthSnapshot()
            val liveRoute = config.haEffectiveUrl
            val commitsBefore = database.written.size
            val callback = mutableListOf<String>()
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) {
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
                // The address and client are the ones already stored, so the one write leaves them out.
                assertTrue(database.written.last().containsAll(setOf(
                    "ha_token", "ha_refresh_token", "ha_token_expiry",
                    HaConnectionRoutes.RECORD_KEY, HaConnectionRoutes.EPOCH_KEY,
                )))
                assertTrue(HaConnectionRoutes.verify(stored, HaConnectionRoutes.current(stored), endpoint.trust))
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
                        localAccount = PanelLocalAccountManagement(config, PanelLocalAccountCutover(config, endpoint.trust) {}),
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
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) { error("Rejected offer committed") }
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
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) { error("Rejected offer committed") }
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
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) { error("Rejected offer committed") }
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

    @Test fun `HTTP setup session refuses the offer before any credential is sent`() =
        withCutover(origin = Endpoint::httpUrl) { endpoint, _, config, route, reopened ->
            val previous = reopened().haAuthSnapshot()
            config.setHaSetupHandover(true)
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) { error("HTTP committed") }
            val session = PanelAssistantSession(
                5, "test-panel-session", listOf("management"), "1.1",
                HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(endpoint.httpUrl)),
            )
            val management = PanelLocalAccountManagement(config, cutover)
            assertFalse(management.request(PanelLocalAccountManagement.PROBE, null, session, route) { true })
            assertFalse(cutover.accept(route, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertEquals(previous, reopened().haAuthSnapshot())
            assertEquals(0, endpoint.instanceRequests.get())
            assertTrue(endpoint.tokenArguments.isEmpty())
            assertTrue(endpoint.webSocketArguments.isEmpty())
        }

    @Test fun `certificate trust and hostname must be proved before exchanging the grant`() =
        withCutover(origin = { it.url.replace("localhost", "127.0.0.1") }) { endpoint, _, config, route, reopened ->
            val previous = reopened().haAuthSnapshot()
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) { error("Mismatched certificate committed") }
            assertFalse(cutover.accept(route, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertEquals(previous, reopened().haAuthSnapshot())
            assertTrue(endpoint.tokenArguments.isEmpty())
        }

    @Test fun `managed refresh refuses an advertised HTTP route and keeps that policy without learned routes`() =
        withCutover { endpoint, _, config, oldRoute, reopened ->
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) {}
            assertTrue(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })

            val live = HaConnectionRoutes.current(config)
            assertTrue(HaConnectionRoutes.learn(config, live,
                HaConnectionAdvertisement(INSTANCE, PANEL_USER, listOf(endpoint.httpUrl))))
            val requests = endpoint.instanceRequests.get()
            // The real refresh caller cannot reach the serving HTTPS origin during this attempt.
            // Its platform CA store deliberately does not include the fixture's certificate.
            assertEquals(null, HaCredentialManager.resolve(reopened(), force = true).session)
            assertEquals(requests, endpoint.instanceRequests.get())
            assertEquals(1, endpoint.tokenArguments.size)

            // A settings caller can discard route observations without replacing the durable refresh grant.
            assertTrue(config.applyBatch { check(config.setHaConnection(endpoint.httpUrl, null)) })
            val stored = reopened()
            assertEquals(CANDIDATE, stored.haRefreshToken)
            assertEquals("", stored.haEffectiveUrl)
            assertEquals(null, HaCredentialManager.resolve(stored, force = true).session)
            assertEquals(requests, endpoint.instanceRequests.get())
            assertEquals(1, endpoint.tokenArguments.size)
        }

    @Test fun `a managed origin must prove the original Core again before native auth`() =
        withCutover { endpoint, _, config, oldRoute, reopened ->
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) {}
            assertTrue(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })

            val restored = reopened()
            assertEquals(endpoint.url, restored.haEffectiveUrl)
            val provider = DashboardHaApiSessionProvider(restored, tls = endpoint.trust)
            endpoint.instance = "d".repeat(32)
            val proofs = endpoint.instanceRequests.get()
            assertEquals(null, provider.resolve(force = false).accessToken)
            assertEquals(null, provider.resolve(force = true).accessToken)
            assertEquals("asked for each attempt and once more behind each refusal", proofs + 4, endpoint.instanceRequests.get())
            assertEquals(1, endpoint.tokenArguments.size)
            assertTrue(endpoint.proofHeaders.all { (authorization, cookie) -> authorization == null && cookie == null })

            endpoint.instanceStatus = HttpStatusCode.NotFound
            assertEquals(null, provider.resolve(force = false).accessToken)
            assertEquals(null, provider.resolve(force = true).accessToken)
            assertEquals(1, endpoint.tokenArguments.size)

            endpoint.instanceStatus = HttpStatusCode.OK
            endpoint.instance = INSTANCE
            assertEquals(CANDIDATE_ACCESS, provider.resolve(force = true).accessToken)
            assertEquals(2, endpoint.tokenArguments.size)
        }

    @Test fun `a managed refresh without its Core identity cannot reach the configured HTTPS origin`() =
        withCutover { endpoint, _, config, oldRoute, reopened ->
            val cutover = PanelLocalAccountCutover(config, endpoint.trust) {}
            assertTrue(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            assertTrue(config.durableCommit { remove(HaConnectionRoutes.RECORD_KEY) })

            val restored = reopened()
            val provider = DashboardHaApiSessionProvider(restored, tls = endpoint.trust)
            val proofs = endpoint.instanceRequests.get()
            assertEquals("", restored.haEffectiveUrl)
            assertEquals(null, provider.resolve(force = false).accessToken)
            assertEquals(null, provider.resolve(force = true).accessToken)
            assertEquals(proofs, endpoint.instanceRequests.get())
            assertEquals(1, endpoint.tokenArguments.size)
        }

    @Test fun `restart before the managed hello recovers on a learned peer only after proving its Core`() =
        verifyLearnedHttpsRecovery()

    @Test fun `restart after the managed hello recovers on a peer that is still advertised`() =
        verifyLearnedHttpsRecovery { listOf(it.url) }

    @Test fun `restart after the managed hello recovers on a learned peer omitted from that hello`() =
        verifyLearnedHttpsRecovery { emptyList() }

    private fun verifyLearnedHttpsRecovery(managedHelloUrls: ((Endpoint) -> List<String>)? = null) =
        withCutover { configured, _, config, setupRoute, reopened ->
            Endpoint(tlsFiles).use { peer ->
                assertTrue(HaConnectionRoutes.learn(config, setupRoute,
                    HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(peer.httpUrl, peer.url)), "setup-entry"))
                val cutover = PanelLocalAccountCutover(config, configured.trust) {}
                assertTrue(cutover.accept(setupRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
                assertEquals(null, HaConnectionRoutes.panelAssistantEntryId(reopened()))
                if (managedHelloUrls != null) {
                    acceptManagedHello(reopened(), configured.trust, managedHelloUrls(peer))
                    assertEquals("managed-entry", HaConnectionRoutes.panelAssistantEntryId(reopened()))
                }
                configured.stopIngress()

                val provider = DashboardHaApiSessionProvider(reopened(), tls = configured.trust)
                peer.instance = "e".repeat(32)
                assertEquals(null, provider.resolve(force = true).accessToken)
                assertTrue(peer.tokenArguments.isEmpty())
                assertTrue(peer.webSocketArguments.isEmpty())
                peer.instance = INSTANCE
                // Never reached from this account, so it is asked behind the first refusal rather than during it.
                if (managedHelloUrls == null) assertEquals(null, provider.resolve(force = true).accessToken)
                assertTrue(peer.tokenArguments.isEmpty())
                val proofs = peer.instanceRequests.get()
                val session = provider.resolve(force = true)
                assertEquals("Managed sign-in should recover on the learned HTTPS peer", CANDIDATE_ACCESS,
                    session.accessToken)
                assertEquals(peer.url, session.baseUrl)
                assertEquals(listOf("refresh_token" to CANDIDATE, "client_id" to CLIENT), peer.tokenArguments.single())
                assertEquals(PANEL_USER, KtorHaCurrentUserTransport(includeLanguage = false, tls = configured.trust)
                    .read(session.baseUrl, checkNotNull(session.accessToken)).user?.getString("id"))
                assertEquals(listOf(CANDIDATE_ACCESS, "auth/current_user"), peer.webSocketArguments)
                assertEquals(proofs + 1, peer.instanceRequests.get())
                assertTrue(peer.proofHeaders.all { (auth, cookie) -> auth == null && cookie == null })
                val stored = reopened()
                assertEquals(configured.url, stored.haAuthSnapshot().url)
                assertEquals(peer.url, stored.haEffectiveUrl)
            }
        }

    @Test fun `restart after cutover on an advertised peer recovers at the unadvertised configured HTTPS origin`() =
        verifyConfiguredHttpsRecovery(afterManagedHello = false)

    @Test fun `restart after an alternate managed hello still recovers at the unadvertised configured HTTPS origin`() =
        verifyConfiguredHttpsRecovery(afterManagedHello = true)

    private fun verifyConfiguredHttpsRecovery(afterManagedHello: Boolean) =
        withCutover { configured, _, config, setupRoute, reopened ->
            Endpoint(tlsFiles).use { peer ->
                assertTrue(HaConnectionRoutes.learn(config, setupRoute,
                    HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(peer.url)), "setup-entry"))
                // The owner could only reach the configured proxy's foreign Core during setup.
                configured.instance = "e".repeat(32)
                assertEquals(null, HaConnectionRoutes.resolve(config, configured.trust).route)
                val serving = checkNotNull(HaConnectionRoutes.resolve(config, configured.trust).route)
                assertEquals(peer.url, serving.url)
                assertEquals(configured.url, serving.owner.url)

                val expectedExchange = listOf("refresh_token" to CANDIDATE, "client_id" to CLIENT)
                val cutover = PanelLocalAccountCutover(config, configured.trust) {}
                assertTrue(cutover.accept(serving, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
                assertEquals(expectedExchange, peer.tokenArguments.single())
                assertEquals(listOf(CANDIDATE_ACCESS, "auth/current_user"), peer.webSocketArguments)
                val stored = reopened()
                assertEquals(peer.url, stored.haEffectiveUrl)
                assertEquals(null, HaConnectionRoutes.panelAssistantEntryId(stored))
                if (afterManagedHello) {
                    acceptManagedHello(stored, configured.trust, emptyList())
                    assertEquals("managed-entry", HaConnectionRoutes.panelAssistantEntryId(reopened()))
                }
                peer.stopIngress()

                val restarted = reopened()
                val provider = DashboardHaApiSessionProvider(restarted, tls = configured.trust)
                assertEquals(null, provider.resolve(force = true).accessToken)
                assertTrue(configured.tokenArguments.isEmpty())
                assertTrue(configured.webSocketArguments.isEmpty())

                configured.instance = INSTANCE
                val proofs = configured.instanceRequests.get()
                val session = provider.resolve(force = true)
                assertEquals("Managed sign-in should recover using the configured HTTPS origin",
                    CANDIDATE_ACCESS, session.accessToken)
                assertEquals(configured.url, session.baseUrl)
                assertEquals(expectedExchange, configured.tokenArguments.single())
                assertEquals(PANEL_USER, KtorHaCurrentUserTransport(includeLanguage = false, tls = configured.trust)
                    .read(session.baseUrl, checkNotNull(session.accessToken)).user?.getString("id"))
                assertEquals(listOf(CANDIDATE_ACCESS, "auth/current_user"), configured.webSocketArguments)
                assertEquals(proofs + 1, configured.instanceRequests.get())
                assertTrue(configured.proofHeaders.all { (auth, cookie) -> auth == null && cookie == null })
                val durable = reopened()
                assertEquals(configured.url, durable.haAuthSnapshot().url)
                assertEquals(configured.url, durable.haEffectiveUrl)
                assertEquals(CANDIDATE, durable.haRefreshToken)
            }
        }

    private fun acceptManagedHello(config: Config, tls: HaWebSocketClients.TlsTrust, urls: List<String>) {
        val active = DashboardHaApiSessionProvider(config, tls = tls).resolve(force = false)
        assertEquals(CANDIDATE_ACCESS, active.accessToken)
        val hello = PanelAssistantSession(5, "managed-session", listOf("management"), "1.1",
            HaConnectionAdvertisement(INSTANCE, PANEL_USER, urls), entryId = "managed-entry")
        assertTrue(bindAcceptedHello(config, active.route, hello))
    }

    @Test fun `an HTTP configured origin is replaced by the proved HTTPS serving origin at cutover`() =
        withCutover(origin = Endpoint::httpUrl) { configured, _, config, _, reopened ->
            // A transport failure demotes the owner's HTTP address in the actual route manager.
            HaConnectionRoutes.failed(config, HaConnectionRoutes.current(config))
            // The only address known to work serves this attempt; the check behind it finds the HTTPS one.
            assertEquals(configured.httpUrl, HaConnectionRoutes.resolve(config, configured.trust).route?.url)
            val serving = checkNotNull(HaConnectionRoutes.resolve(config, configured.trust).route)
            assertEquals(configured.url, serving.url)
            assertEquals(configured.httpUrl, serving.owner.url)

            val cutover = PanelLocalAccountCutover(config, configured.trust) {}
            assertTrue(cutover.accept(serving, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            val stored = reopened()
            assertEquals(configured.url, stored.haAuthSnapshot().url)
            assertEquals(configured.url, stored.haEffectiveUrl)
        }

    @Test fun `a refusal at the configured HTTPS origin yields to a proved HTTPS peer`() =
        withCutover { configured, _, config, oldRoute, reopened ->
            val cutover = PanelLocalAccountCutover(config, configured.trust) {}
            assertTrue(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })

            assertTrue(config.setHaRefreshedTokenIfOwned(config.haAuthSnapshot(), "expired-managed-access", 1))
            Endpoint(tlsFiles).use { peer ->
                val route = HaConnectionRoutes.current(config)
                assertTrue(HaConnectionRoutes.learn(config, route,
                    HaConnectionAdvertisement(INSTANCE, PANEL_USER, listOf(peer.httpUrl, peer.url))))
                val restored = reopened()
                val provider = DashboardHaApiSessionProvider(restored, tls = configured.trust)
                configured.tokenStatus = HttpStatusCode.Forbidden
                val failed = provider.resolve(force = false)
                assertEquals(null, failed.accessToken)
                assertFalse(failed.rejected)
                assertFalse(HaCredentialManager.signInRejected(restored))

                val session = provider.resolve(force = false)
                assertEquals(peer.url, session.baseUrl)
                assertEquals(CANDIDATE_ACCESS, session.accessToken)
                assertEquals(configured.url, reopened().haAuthSnapshot().url)
                assertEquals(peer.url, reopened().haEffectiveUrl)
                assertEquals(listOf("refresh_token" to CANDIDATE, "client_id" to CLIENT), peer.tokenArguments.single())
                assertEquals("once by the background check, once before the sign-in", 2, peer.instanceRequests.get())
                assertEquals(2, configured.tokenArguments.size)
            }
        }

    // Core 2026.8.3 answers 400 `invalid_grant` to a refresh for a grant it does not hold, whichever way
    // it went: the token revoked or expired, its user deleted or deactivated, an older store restored.
    @Test fun `a managed grant Home Assistant no longer holds is refused once and never sent again`() {
        // The panel was online with an expired token, or came back holding one that still looks valid
        // and is told to refresh by the first socket Home Assistant turns away.
        for (wasOffline in listOf(false, true)) withCutover { configured, _, config, oldRoute, reopened ->
            val cutover = PanelLocalAccountCutover(config, configured.trust) {}
            assertTrue(cutover.accept(oldRoute, INSTANCE, PANEL_USER, CANDIDATE, CLIENT) { true })
            if (!wasOffline) assertTrue(config.setHaRefreshedTokenIfOwned(config.haAuthSnapshot(), "expired-managed-access", 1))
            Endpoint(tlsFiles).use { peer ->
                assertTrue(HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config),
                    HaConnectionAdvertisement(INSTANCE, PANEL_USER, listOf(peer.url))))
                val restored = reopened()
                val provider = DashboardHaApiSessionProvider(restored, tls = configured.trust)
                val sent = configured.tokenArguments.size
                configured.tokenStatus = HttpStatusCode.BadRequest
                try {
                    val refused = provider.resolve(force = wasOffline)
                    assertEquals(null, refused.accessToken)
                    assertTrue("the owner is told the sign-in was refused, not that Home Assistant is unreachable",
                        refused.rejected)
                    assertTrue(HaCredentialManager.signInRejected(restored))
                    // Every connection asks again on its own schedule, and while Home Assistant is down.
                    repeat(3) { assertTrue(provider.resolve(force = it % 2 == 0).rejected) }
                    configured.instance = "d".repeat(32)
                    assertTrue(provider.resolve(force = true).rejected)
                    configured.instance = INSTANCE
                    assertEquals("the refused token is sent once", sent + 1, configured.tokenArguments.size)
                    assertTrue("and is not carried to another address", peer.tokenArguments.isEmpty())

                    // Signing in again is a new credential, and it is put to Home Assistant.
                    configured.tokenStatus = HttpStatusCode.OK
                    assertTrue(restored.applyBatch { restored.setHaRefreshToken("signed-in-again") })
                    val again = reopened()
                    assertFalse(HaCredentialManager.signInRejected(again))
                    assertEquals(CANDIDATE_ACCESS,
                        DashboardHaApiSessionProvider(again, tls = configured.trust).resolve(force = true).accessToken)
                    assertEquals("refresh_token" to "signed-in-again", configured.tokenArguments.last().first())
                } finally {
                    HaCredentialManager.forgetRefusal()
                }
            }
        }
    }

    private fun withCutover(
        origin: (Endpoint) -> String = Endpoint::url,
        block: suspend (Endpoint, JdbcStatePersistence, Config, HaConnectionRoute, () -> Config) -> Unit,
    ) {
        val directory = scratchDirectory("local-account-cutover").toFile()
        val writer = Executors.newSingleThreadExecutor()
        try {
            Endpoint(tlsFiles).use { endpoint ->
                val persistence = JdbcStatePersistence(directory.resolve("ha-paneld.db"))
                fun reopened() = Config(SqliteStatePreferences(persistence, writer))
                val config = reopened()
                assertTrue(config.applyBatch {
                    config.setHaConnection(origin(endpoint), "old-admin-access")
                    config.setHaRefreshToken("old-admin-refresh")
                    config.setHaClientId(CLIENT)
                    config.setHomeDashboard("/dashboard-wall")
                })
                config.setupRenderAttestation = "old-render-attestation"
                val initial = HaConnectionRoutes.current(config)
                assertTrue(HaConnectionRoutes.learn(
                    config, initial, HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(endpoint.url)), "entry",
                ))
                // The address book is saved behind the hello; a test that counts writes starts after it.
                writer.submit {}.get()
                runBlocking { block(endpoint, persistence, config, HaConnectionRoutes.current(config), ::reopened) }
            }
        } finally {
            writer.shutdownNow()
            directory.deleteRecursively()
        }
    }

    internal class Endpoint(tlsFiles: TestTls) : AutoCloseable {
        @Volatile var instance = INSTANCE
        @Volatile var instanceStatus = HttpStatusCode.OK
        @Volatile var redirect = false
        @Volatile var tokenStatus = HttpStatusCode.OK
        @Volatile var userId = PANEL_USER
        @Volatile var isAdmin = false
        @Volatile var beforeUser: () -> Unit = {}
        val redirectFollowed = AtomicBoolean()
        val instanceRequests = AtomicInteger()
        val proofHeaders = CopyOnWriteArrayList<Pair<String?, String?>>()
        val tokenArguments = CopyOnWriteArrayList<List<Pair<String, String?>>>()
        val webSocketArguments = CopyOnWriteArrayList<String>()
        private val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("/api/panel_assistant/instance") {
                    instanceRequests.incrementAndGet()
                    proofHeaders += call.request.headers[HttpHeaders.Authorization] to call.request.headers[HttpHeaders.Cookie]
                    call.respondText(JSONObject().put("instance_id", instance).toString(), status = instanceStatus)
                }
                post("/auth/token") {
                    val form = call.receiveParameters()
                    tokenArguments += listOf("refresh_token" to form["refresh_token"], "client_id" to form["client_id"])
                    if (redirect) {
                        call.response.headers.append(HttpHeaders.Location, "/forwarded")
                        call.respond(HttpStatusCode.TemporaryRedirect)
                    } else if (tokenStatus != HttpStatusCode.OK) {
                        call.respond(tokenStatus)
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
        private val port = runBlocking { server.engine.resolvedConnectors().single().port }
        private val proxy = TlsProxy(tlsFiles.serverContext, port)
        val httpUrl = "http://127.0.0.1:$port"
        val url = "https://localhost:${proxy.port}"
        val trust = tlsFiles.trust

        fun stopIngress() = proxy.close()

        override fun close() {
            stopIngress()
            server.stop(50, 1_000)
        }
    }

    internal class TestTls {
        private val keyStore = makeKeyStore()
        val serverContext: SSLContext = SSLContext.getInstance("TLS").apply {
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keys.init(keyStore, "test-password".toCharArray())
            init(keys.keyManagers, null, null)
        }
        val trust: HaWebSocketClients.TlsTrust = run {
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            managers.init(keyStore)
            val manager = managers.trustManagers.filterIsInstance<X509TrustManager>().single()
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
            HaWebSocketClients.TlsTrust(context.socketFactory, manager)
        }

        private fun makeKeyStore(): KeyStore {
            val directory = scratchDirectory("panel-cutover-ca").toFile()
            try {
                val store = directory.resolve("localhost.p12")
                val log = directory.resolve("keytool.log")
                val tool = File(System.getProperty("java.home"), "bin/keytool")
                val process = ProcessBuilder(
                    tool.absolutePath, "-genkeypair", "-alias", "test", "-keyalg", "RSA",
                    "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "2",
                    "-keystore", store.absolutePath, "-storetype", "PKCS12", "-storepass", "test-password",
                ).redirectErrorStream(true).redirectOutput(log).start()
                check(process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    "keytool timed out"
                }
                check(process.exitValue() == 0) { log.readText() }
                return KeyStore.getInstance("PKCS12").apply {
                    store.inputStream().use { load(it, "test-password".toCharArray()) }
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    /** CIO serves the real HTTP and WebSocket handlers; this listener adds loopback TLS in front of it. */
    private class TlsProxy(context: SSLContext, private val httpPort: Int) : AutoCloseable {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val listener = context.serverSocketFactory.createServerSocket(0, 8, loopback)
        private val openSockets = ConcurrentHashMap.newKeySet<Socket>()
        private val workers = Executors.newCachedThreadPool { Thread(it, "cutover-tls-copy").apply { isDaemon = true } }
        val port = listener.localPort
        private val acceptor = thread(name = "cutover-tls-accept", isDaemon = true) {
            while (!listener.isClosed) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                openSockets += client
                workers.execute { forward(client) }
            }
        }

        private fun forward(client: Socket) {
            try {
                client.use {
                    Socket(loopback, httpPort).use { upstream ->
                        workers.execute {
                            runCatching {
                                client.getInputStream().copyTo(upstream.getOutputStream())
                                upstream.shutdownOutput()
                            }
                        }
                        runCatching { upstream.getInputStream().copyTo(client.getOutputStream()) }
                    }
                }
            } finally {
                openSockets -= client
            }
        }

        override fun close() {
            listener.close()
            acceptor.join(1_000)
            openSockets.forEach { it.close() }
            workers.shutdownNow()
        }
    }

    private companion object {
        val tlsFiles by lazy { TestTls() }
        const val INSTANCE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val ADMIN_USER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val PANEL_USER = "dddddddddddddddddddddddddddddddd"
        const val CANDIDATE = "panel-refresh"
        const val CANDIDATE_ACCESS = "panel-access"
        const val CLIENT = "https://panel.example/"
    }
}
