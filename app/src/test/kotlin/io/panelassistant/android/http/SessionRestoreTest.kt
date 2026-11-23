package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.panelassistant.PanelLocalAccountCutoverTest
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.InstallProgress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Panel Assistant's session `restore`, driven through the panel's session entry against a stand-in for Panel
 * Assistant's blob view, and the sign-in rule every restore applies.
 */
internal class SessionRestoreTest : PanelRuntimeRig() {
    private lateinit var homeAssistant: HttpServer
    private val served = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val fetches = java.util.concurrent.atomic.AtomicInteger()
    /** Holds every blob download until it opens, to keep a restore in its fetch. */
    @Volatile private var fetchGate: java.util.concurrent.CountDownLatch? = null
    private val fetchStarted = java.util.concurrent.CountDownLatch(1)

    @Before fun startHomeAssistant() {
        homeAssistant = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH) { exchange ->
                fetches.incrementAndGet()
                fetchStarted.countDown()
                fetchGate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
                // Served on every request, so only the request count tells how often a restore downloaded.
                val bytes = served[exchange.requestURI.path.removePrefix(PanelAssistantBlobs.PATH)]
                if (bytes == null) exchange.sendResponseHeaders(404, -1)
                else {
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
                exchange.close()
            }
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            start()
        }
    }

    @After fun stop() {
        homeAssistant.stop(0)
        LocalApprovalBroker.instance.clear()
    }

    /** Ask as Panel Assistant does: the archive registered as a blob, `dry_run` "1" or "0". */
    private fun restore(
        fixture: PaneldServerHttpFixture,
        backup: ByteArray,
        dryRun: String,
        served: ByteArray = backup,
        token: String = "restore-token-${System.nanoTime()}",
    ): PanelAssistantManageReply {
        this.served[token] = served
        val blob = JSONObject().put("url", PanelAssistantBlobs.PATH + token).put("size", backup.size)
            .put("sha256", sha256(backup)).put("type", "application/octet-stream")
        return runBlocking {
            fixture.server.managementRequest("restore", JSONObject().put("blob", blob).put("dry_run", dryRun), {}) {
                HaApiSession("http://127.0.0.1:${homeAssistant.address.port}", "panel-token")
            }
        }!!
    }

    /** What a restore staged in the panel's cache and left behind. */
    private fun stagedRestoreFiles(fixture: PaneldServerHttpFixture) =
        fixture.directory.listFiles { file -> file.name.startsWith("panel-restore-") }.orEmpty().map { it.name }

    @Test fun aDryRunReportsWhatWouldChangeAndWritesNothing() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val reply = restore(fixture, backup("friendly_name" to "After"), dryRun = "1")
        assertEquals(reply.toString(), "applied", reply.outcome)
        val result = reply.result as JSONObject
        assertTrue(result.toString(), result.optBoolean("dry_run"))
        assertEquals(1, result.optInt("config_keys"))
        assertEquals("Before", config.friendlyName)
        assertFalse(InstallProgress.running)
        assertEquals("the fetched archive was deleted", emptyList<String>(), stagedRestoreFiles(fixture))
    }

    @Test fun anApplyRestoresAChangedSetting() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val reply = restore(fixture, backup("friendly_name" to "After"), dryRun = "0")
        assertEquals(reply.toString(), "applied", reply.outcome)
        assertEquals("started", (reply.result as? JSONObject)?.optString("status"))
        assertTrue(awaitCondition { !InstallProgress.running })
        assertEquals("After", config.friendlyName)
        assertEquals("the fetched archive was deleted", emptyList<String>(), stagedRestoreFiles(fixture))
    }

    @Test fun anArchiveThatDoesNotMatchItsDigestIsRefusedAndWritesNothing() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val backup = backup("friendly_name" to "After")
        val reply = restore(fixture, backup, dryRun = "0", served = backup("friendly_name" to "Other"))
        assertEquals(listOf("refused", "invalid_value", "blob-mismatch"), listOf(reply.outcome, reply.code, (reply.result as JSONObject).optString("error")))
        assertFalse(InstallProgress.running)
        assertEquals("Before", config.friendlyName)
        assertEquals("the fetched archive was deleted", emptyList<String>(), stagedRestoreFiles(fixture))
    }

    @Test fun aRefusalCarriesTheRoutesOwnError() = withFullReadServer { _, fixture ->
        val reply = restore(fixture, "not a backup".toByteArray(), dryRun = "1")
        assertEquals("refused", reply.outcome)
        assertEquals("not a Panel Assistant backup", (reply.result as JSONObject).optString("error"))
    }

    @Test fun aHardenedPanelsSessionRestoreAsksNoApprovalWhileTheHttpRouteStillDoes() = withFullReadServer { config, fixture ->
        assertTrue(config.setSecurityMode(Config.SecurityMode.HARDENED))
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        testApplication {
            application {
                intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                    context.mutableOriginConnectionPoint.remoteAddress = "192.168.50.20"
                }
                fixture.mount(this)
            }
            val http = client.post("/api/v1/restore") { setBody(backup("friendly_name" to "Over HTTP")) }
            assertEquals(HttpStatusCode.Accepted, http.status)
            assertEquals("approval-required", JSONObject(http.bodyAsText()).optString("error"))
        }
        LocalApprovalBroker.instance.clear()
        assertTrue(awaitCondition { !InstallProgress.running })

        // A request that waited for approval would end here in a pending-approval exception.
        val answered = runCatching { restore(fixture, backup("friendly_name" to "After"), dryRun = "0") }
        assertEquals(null, answered.exceptionOrNull()?.toString())
        assertEquals(answered.toString(), "applied", answered.getOrNull()?.outcome)
        assertTrue("nothing waits on the panel", LocalApprovalBroker.instance.pending().isEmpty())
        assertTrue(awaitCondition { !InstallProgress.running })
        assertEquals("After", config.friendlyName)
    }

    @Test fun aRestoreWhileAnotherOperationHoldsAdmissionAnswersBusyAndFetchesNothing() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val held = requireNotNull(InstallProgress.start("another restore"))
        try {
            val reply = restore(fixture, backup("friendly_name" to "After"), dryRun = "0")
            assertEquals(reply.toString(), "refused", reply.outcome)
            assertEquals("busy", (reply.result as? JSONObject)?.optString("status"))
            assertEquals("the blob was never fetched", 0, fetches.get())
            assertEquals(emptyList<String>(), stagedRestoreFiles(fixture))
        } finally {
            InstallProgress.finish(held, "released")
        }
        assertEquals("Before", config.friendlyName)
    }

    @Test fun twoConcurrentRestoresNeverBothDownload() = withFullReadServer { _, fixture ->
        fetchGate = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<PanelAssistantManageReply> { restore(fixture, backup("friendly_name" to "First"), dryRun = "1") }
            assertTrue("the first restore is fetching", fetchStarted.await(20, java.util.concurrent.TimeUnit.SECONDS))
            val second = runCatching {
                pool.submit<PanelAssistantManageReply> { restore(fixture, backup("friendly_name" to "Second"), dryRun = "1") }
                    .get(20, java.util.concurrent.TimeUnit.SECONDS)
            }.getOrNull()
            assertEquals("the second restore answers while the first is fetching", "refused", second?.outcome)
            assertEquals("busy", (second?.result as? JSONObject)?.optString("status"))
            fetchGate?.countDown()
            assertEquals("applied", first.get(20, java.util.concurrent.TimeUnit.SECONDS).outcome)
            assertEquals("only the admitted restore downloaded", 1, fetches.get())
        } finally {
            fetchGate?.countDown()
            pool.shutdownNow()
        }
    }

    // ---- the sign-in a restore keeps (maintainer, 2026-11-18) ----

    @Test fun anExpiredArchivedSignInKeepsThePanelsCurrentOneWhole() = withFullReadServer { config, fixture ->
        signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
        val before = config.haAuthSnapshot()
        val result = applyRestore(fixture, archivedSignIn(expiry = now() - 60) +
            mapOf("friendly_name" to "After", "ha_refresh_token" to ""))
        assertTrue(result.getJSONObject("config").optString("detail").contains("access token had expired"))
        assertEquals("the rest of the backup applies", "After", config.friendlyName)
        assertEquals(before, config.haAuthSnapshot())
    }

    @Test fun aRevokedArchivedRefreshKeepsTheWorkingLiveSignIn() = withFullReadServer { config, fixture ->
        withTlsTokenEndpoint(
            reply = { token -> if (token == "current-refresh") 200 else 400 },
        ) { origin, requests ->
            configureOrigin(config, origin)
            signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
            val before = config.haAuthSnapshot()
            val result = applyRestore(fixture, archivedSignIn(expiry = now() - 60) + ("friendly_name" to "Restored"))
            assertEquals(before, config.haAuthSnapshot())
            assertEquals("Restored", config.friendlyName)
            assertTrue(result.getJSONObject("config").optString("detail").contains("refused the backup's refresh token"))
            assertEquals(listOf("archived-refresh" to "archived-client"), requests.toList())
            assertEquals("minted-access", HaCredentialManager.resolve(config, force = true).session?.accessToken)
        }
    }

    @Test fun aWorkingArchivedRefreshRepairsARefusedLiveSignIn() = withFullReadServer { config, fixture ->
        withTlsTokenEndpoint(
            reply = { token -> if (token == "archived-refresh") 200 else 400 },
        ) { origin, requests ->
            configureOrigin(config, origin)
            signIn(config, "current-access", "current-refresh", expiry = now() - 10, client = "current-client")
            assertTrue(HaCredentialManager.resolve(config, force = true).rejected)
            val result = applyRestore(fixture, archivedSignIn(expiry = now() - 60))
            val after = config.haAuthSnapshot()
            assertEquals("minted-access", after.accessToken)
            assertEquals("archived-refresh", after.refreshToken)
            assertEquals("archived-client", after.clientId)
            assertTrue(after.tokenExpiry > now())
            assertEquals("minted-access", HaCredentialManager.resolve(config).session?.accessToken)
            assertEquals(listOf("current-refresh" to "current-client", "archived-refresh" to "archived-client"), requests.toList())
            assertFalse(result.getJSONObject("config").optString("detail").contains("had expired"))
        }
    }

    @Test fun unavailableArchivedRefreshKeepsTheLiveSignInEvenWithFutureAccessExpiry() =
        assertUnverifiedArchivedRefreshKeepsLiveSignIn(status = 503)

    @Test fun malformedArchivedRefreshKeepsTheLiveSignInEvenWithFutureAccessExpiry() =
        assertUnverifiedArchivedRefreshKeepsLiveSignIn(status = 200)

    private fun assertUnverifiedArchivedRefreshKeepsLiveSignIn(status: Int) = withFullReadServer { config, fixture ->
        withTlsTokenEndpoint(
            reply = { status },
            successBody = """{"access_token":true,"expires_in":1800}""".toByteArray(),
        ) { origin, requests ->
            configureOrigin(config, origin)
            signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
            val before = config.haAuthSnapshot()
            val result = applyRestore(fixture, archivedSignIn(expiry = now() + 1_800))
            assertEquals(before, config.haAuthSnapshot())
            assertEquals(listOf("archived-refresh" to "archived-client"), requests.toList())
            assertTrue(result.getJSONObject("config").optString("detail").contains("could not be verified"))
        }
    }

    @Test fun aDifferentOwnerDuringArchiveValidationKeepsTheNewSignIn() = withFullReadServer { config, fixture ->
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        withTlsTokenEndpoint(reply = {
            received.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            200
        }) { origin, _ ->
            configureOrigin(config, origin)
            signIn(config, "current-access", "current-refresh", expiry = now() - 10, client = "current-client")
            val restored = backup(*(archivedSignIn(now() - 60) + ("friendly_name" to "Outdated")).toList().toTypedArray())
            assertEquals("applied", restore(fixture, restored, dryRun = "0").outcome)
            val replacement = try {
                assertTrue(received.await(5, TimeUnit.SECONDS))
                signIn(config, "new-access", "new-refresh", expiry = now() + 1_800, client = "new-client")
                config.haAuthSnapshot()
            } finally {
                release.countDown()
            }
            assertTrue(awaitCondition { !InstallProgress.running })
            assertEquals("failed", JSONObject(InstallProgress.json()).getJSONObject("result").getString("status"))
            assertEquals(replacement, config.haAuthSnapshot())
        }
    }

    @Test fun ordinaryHttpKeepsLiveSignInWhenItsRefreshSucceedsOrEvidenceIsUncertain() {
        for (status in listOf(200, 503)) withFullReadServer { config, fixture ->
            val origin = "http://127.0.0.1:${homeAssistant.address.port}"
            val subjects = CopyOnWriteArrayList<Pair<String?, String?>>()
            homeAssistant.createContext("/auth/token") { call ->
                subjects += tokenArguments(call.requestBody.readBytes())
                if (status == 200) {
                    call.sendResponseHeaders(status, tokenResponse.size.toLong())
                    call.responseBody.use { it.write(tokenResponse) }
                } else {
                    call.sendResponseHeaders(status, -1)
                    call.close()
                }
            }
            try {
                configureOrigin(config, origin)
                signIn(config, "current-access", "current-refresh", expiry = now() - 60, client = "current-client")
                val before = config.haAuthSnapshot()
                val result = applyRestore(fixture, archivedSignIn(expiry = now() - 60) + ("friendly_name" to "Restored"))
                assertEquals(before, config.haAuthSnapshot())
                assertEquals("Restored", config.friendlyName)
                assertTrue(result.getJSONObject("config").optString("detail").contains("could not be verified"))
                assertEquals(listOf("current-refresh" to "current-client"), subjects.toList())
            } finally {
                homeAssistant.removeContext("/auth/token")
            }
        }
    }

    @Test fun ordinaryHttpCanImportTheArchivedGrantAfterCanonicalRefusalOfTheLiveGrant() = withFullReadServer { config, fixture ->
        val origin = "http://127.0.0.1:${homeAssistant.address.port}"
        val alias = "http://localhost:${homeAssistant.address.port}"
        val instanceId = "a".repeat(32)
        val subjects = CopyOnWriteArrayList<Pair<String?, String?>>()
        homeAssistant.createContext("/api/panel_assistant/instance") { call ->
            val bytes = JSONObject().put("instance_id", instanceId).toString().toByteArray()
            call.sendResponseHeaders(200, bytes.size.toLong())
            call.responseBody.use { it.write(bytes) }
        }
        homeAssistant.createContext("/auth/token") { call ->
            val subject = tokenArguments(call.requestBody.readBytes()).also(subjects::add)
            if (subject.first == "archived-refresh") {
                call.sendResponseHeaders(200, tokenResponse.size.toLong())
                call.responseBody.use { it.write(tokenResponse) }
            } else {
                call.sendResponseHeaders(400, -1)
                call.close()
            }
        }
        configureOrigin(config, origin)
        signIn(config, "current-access", "current-refresh", expiry = now() - 60, client = "current-client")
        assertTrue(HaConnectionRoutes.learn(
            config, HaConnectionRoutes.current(config), HaConnectionAdvertisement(instanceId, "b".repeat(32), listOf(alias)),
        ))
        applyRestore(fixture, archivedSignIn(expiry = now() - 60) + mapOf("ha_url" to alias, "ha_client_id" to ""))
        val after = config.haAuthSnapshot()
        assertEquals(origin, after.url)
        assertEquals("archived-refresh", after.refreshToken)
        assertEquals("$alias/", after.clientId)
        assertEquals(listOf("current-refresh" to "current-client"), subjects.toList())
        assertEquals("minted-access", HaCredentialManager.resolve(config, force = true).session?.accessToken)
        assertEquals(listOf("current-refresh" to "current-client", "archived-refresh" to "$alias/"), subjects.toList())
    }

    @Test fun aPanelWithNoSignInTakesTheArchivedOneWhateverItsExpiry() = withFullReadServer { config, fixture ->
        val expiry = now() - 60
        applyRestore(fixture, archivedSignIn(expiry))
        val after = config.haAuthSnapshot()
        assertEquals(
            listOf("archived-access", "archived-refresh", expiry, "archived-client"),
            listOf(after.accessToken, after.refreshToken, after.tokenExpiry, after.clientId),
        )
    }

    @Test fun anAcceptedLongLivedArchivedTokenIsAppliedWhole() = withFullReadServer { config, fixture ->
        withTlsTokenEndpoint(
            reply = { 500 },
            acceptsAccess = { it == "Bearer archived-static" },
        ) { origin, _ ->
            configureOrigin(config, origin)
            signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
            applyRestore(fixture, staticSignIn("archived-static"))
            val after = config.haAuthSnapshot()
            assertEquals(listOf("archived-static", "", 0L, ""), listOf(after.accessToken, after.refreshToken, after.tokenExpiry, after.clientId))
            assertTrue("the built-in sign-in can use it", signsIn(after))
        }
    }

    @Test fun aRevokedLongLivedArchivedTokenKeepsTheLiveSignIn() = withFullReadServer { config, fixture ->
        withTlsTokenEndpoint(
            reply = { 500 },
            acceptsAccess = { it == "Bearer current-static" },
        ) { origin, _ ->
            configureOrigin(config, origin)
            signIn(config, "current-static", "", expiry = 0L, client = "")
            val before = config.haAuthSnapshot()
            val result = applyRestore(fixture, staticSignIn("revoked-static"))
            assertEquals(before, config.haAuthSnapshot())
            assertTrue(result.getJSONObject("config").optString("detail").contains("refused the backup's access token"))
        }
    }

    @Test fun aProxyPageDoesNotVerifyAnArchivedAccessToken() = withFullReadServer { config, fixture ->
        withTlsTokenEndpoint(
            reply = { 500 },
            acceptsAccess = { true },
            accessBody = "<html>Sign in</html>".toByteArray(),
        ) { origin, _ ->
            configureOrigin(config, origin)
            signIn(config, "current-static", "", expiry = 0L, client = "")
            val before = config.haAuthSnapshot()
            val result = applyRestore(fixture, staticSignIn("archived-access") + ("ha_token_expiry" to (now() + 1_800).toString()))
            assertEquals(before, config.haAuthSnapshot())
            assertTrue(result.getJSONObject("config").optString("detail").contains("could not be verified"))
        }
    }

    @Test fun aLongLivedCurrentTokenIsKeptWholeWhenTheArchivedOneExpired() = withFullReadServer { config, fixture ->
        signIn(config, "current-static", "", expiry = 0, client = "")
        val before = config.haAuthSnapshot()
        applyRestore(fixture, archivedSignIn(expiry = now() - 60) + ("ha_refresh_token" to ""))
        assertEquals(before, config.haAuthSnapshot())
        assertTrue(signsIn(config.haAuthSnapshot()))
    }

    @Test fun aRestoreToAnotherHomeAssistantTakesTheArchivedSignInWhateverItsExpiry() {
        for ((name, archived) in listOf(
            "expired" to archivedSignIn(expiry = now() - 60),
            "long-lived" to staticSignIn("archived-static"),
        )) withFullReadServer { config, fixture ->
            config.setRaw(requireNotNull(SettingsRegistry.spec("ha_url")), "http://ha-a.example:8123")
            signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
            applyRestore(fixture, archived + ("ha_url" to "http://ha-b.example:8123"))
            val after = config.haAuthSnapshot()
            assertEquals(name, "http://ha-b.example:8123", after.url)
            assertEquals(
                name,
                listOf(archived["ha_token"], archived["ha_refresh_token"], archived["ha_token_expiry"]?.toLong(), archived["ha_client_id"]),
                listOf(after.accessToken, after.refreshToken, after.tokenExpiry, after.clientId),
            )
        }
    }

    private fun applyRestore(fixture: PaneldServerHttpFixture, values: Map<String, String>): JSONObject {
        val reply = restore(fixture, backup(*values.toList().toTypedArray()), dryRun = "0")
        assertEquals(reply.toString(), "applied", reply.outcome)
        assertTrue(awaitCondition { !InstallProgress.running })
        val progress = JSONObject(InstallProgress.json())
        assertTrue(progress.toString(), progress.has("result"))
        val result = progress.getJSONObject("result")
        assertTrue(result.toString(), result.optString("status") in setOf("succeeded", "partial"))
        return result
    }

    private fun configureOrigin(config: Config, origin: String) {
        config.setRaw(requireNotNull(SettingsRegistry.spec("ha_url")), origin)
    }

    private fun withTlsTokenEndpoint(
        reply: (String?) -> Int,
        successBody: ByteArray = tokenResponse,
        acceptsAccess: (String?) -> Boolean = { false },
        accessBody: ByteArray = """{"message":"API running."}""".toByteArray(),
        block: (String, List<Pair<String?, String?>>) -> Unit,
    ) {
        val tls = PanelLocalAccountCutoverTest.TestTls()
        val requests = CopyOnWriteArrayList<Pair<String?, String?>>()
        val endpoint = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(tls.serverContext)
            createContext("/api/") { call ->
                if (acceptsAccess(call.requestHeaders.getFirst("Authorization"))) {
                    call.sendResponseHeaders(200, accessBody.size.toLong())
                    call.responseBody.use { it.write(accessBody) }
                } else {
                    call.sendResponseHeaders(401, -1)
                    call.close()
                }
            }
            createContext("/auth/token") { call ->
                val subject = tokenArguments(call.requestBody.readBytes()).also(requests::add)
                val status = reply(subject.first)
                if (status == 200) {
                    call.sendResponseHeaders(status, successBody.size.toLong())
                    call.responseBody.use { it.write(successBody) }
                } else {
                    call.sendResponseHeaders(status, -1)
                    call.close()
                }
            }
            start()
        }
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.trust.socketFactory)
        try {
            block("https://localhost:${endpoint.address.port}", requests)
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            endpoint.stop(0)
            HaCredentialManager.forgetRefusal()
        }
    }

    private fun signIn(config: Config, access: String, refresh: String, expiry: Long, client: String) {
        for ((key, value) in listOf("ha_token" to access, "ha_refresh_token" to refresh, "ha_token_expiry" to expiry.toString(), "ha_client_id" to client)) {
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), value)
        }
    }

    private companion object {
        val tokenResponse = """{"access_token":"minted-access","expires_in":1800,"token_type":"Bearer"}""".toByteArray()

        fun tokenArguments(body: ByteArray): Pair<String?, String?> {
            val values = String(body, Charsets.UTF_8).split('&').associate {
                val (key, value) = it.split('=', limit = 2)
                key to URLDecoder.decode(value, "UTF-8")
            }
            check(values["grant_type"] == "refresh_token")
            return values["refresh_token"] to values["client_id"]
        }

        fun now() = System.currentTimeMillis() / 1000

        fun staticSignIn(token: String) = mapOf(
            "ha_token" to token,
            "ha_refresh_token" to "",
            "ha_token_expiry" to "0",
            "ha_client_id" to "",
        )

        /** Whether the built-in renderer's sign-in resolves a session from [auth] without refreshing. */
        fun signsIn(auth: io.panelassistant.android.HaAuthSnapshot): Boolean = io.panelassistant.android.DashboardAuth.resolve(
            "http://ha.example:8123", auth.accessToken, auth.refreshToken, auth.tokenExpiry, now(), false,
        ) { _, _ -> error("no refresh expected") }.session != null

        fun archivedSignIn(expiry: Long) = mapOf(
            "ha_token" to "archived-access",
            "ha_refresh_token" to "archived-refresh",
            "ha_token_expiry" to expiry.toString(),
            "ha_client_id" to "archived-client",
        )

        fun backup(vararg config: Pair<String, String>): ByteArray = JSONObject()
            .put("kind", "ha-paneld-backup").put("schema", SettingsRegistry.SCHEMA)
            .put("config", JSONObject(config.toMap())).toString().toByteArray()

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
