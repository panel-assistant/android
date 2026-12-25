package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.KtorHaCurrentUserTransport
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.InstallProgress
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.security.MessageDigest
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
        operation: String = "restore",
    ): PanelAssistantManageReply {
        this.served[token] = served
        val blob = JSONObject().put("url", PanelAssistantBlobs.PATH + token).put("size", backup.size)
            .put("sha256", sha256(backup)).put("type", "application/octet-stream")
        return runBlocking {
            fixture.server.managementRequest(operation, JSONObject().put("blob", blob).put("dry_run", dryRun)) {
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

    @Test fun reclaimPreviewsTheVerifiedArchiveWhileAnUpdateOwnsAdmission() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val held = requireNotNull(InstallProgress.start("active update"))
        try {
            fun preview(vararg settings: Pair<String, String>): PanelAssistantManageReply {
                val bytes = java.io.ByteArrayOutputStream()
                io.panelassistant.android.backup.PanelBackup.writeArchiveBytes(
                    bytes, String(backup(*settings), Charsets.UTF_8), emptyList(),
                )
                // The maintenance operation always previews, even when the caller asks to apply.
                return restore(fixture, bytes.toByteArray(), dryRun = "0", operation = "backup_reclaim_preview")
            }
            val accepted = preview("friendly_name" to "After")
            assertEquals(accepted.toString(), "applied", accepted.outcome)
            assertTrue((accepted.result as JSONObject).getBoolean("dry_run"))
            val rejected = preview("auto_brightness_minimum_percent" to "70", "auto_brightness_maximum_percent" to "60")
            assertEquals(rejected.toString(), "refused", rejected.outcome)
            assertEquals("invalid backup config", (rejected.result as JSONObject).getString("error"))
            assertEquals("Before", config.friendlyName)
            assertTrue("the update retains its admission", InstallProgress.running)
            assertEquals(emptyList<String>(), stagedRestoreFiles(fixture))
        } finally {
            InstallProgress.finish(held, "released")
        }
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

    @Test fun anOldModePreferenceDoesNotHoldRestOrSessionRestoresForApproval() = withFullReadServer { config, fixture ->
        fixture.enableRestoreCapabilityRefresh()
        config.edit { putBoolean("device_local_hardened_security", true) }
        activateManagedRestPolicy(config)
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val lan = "192.168.50.20"
        testApplication {
            application {
                intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                    context.mutableOriginConnectionPoint.remoteAddress = lan
                }
                fixture.server.mount(this) { lan }
            }
            val http = client.post("/api/v1/restore") { setBody(backup("friendly_name" to "Over HTTP")) }
            val body = http.bodyAsText()
            assertEquals(body, HttpStatusCode.OK, http.status)
            assertEquals("started", JSONObject(body).optString("status"))
            assertRestoreCompleted()
            assertEquals("Over HTTP", config.friendlyName)
        }

        val reply = restore(fixture, backup("friendly_name" to "Over the session"), dryRun = "0")
        assertEquals(reply.toString(), "applied", reply.outcome)
        assertEquals("started", (reply.result as JSONObject).optString("status"))
        assertRestoreCompleted()
        assertEquals("Over the session", config.friendlyName)
        assertTrue("no restore waits on local approval", LocalApprovalBroker.instance.pending().isEmpty())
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
        applyRestore(fixture, archivedSignIn(expiry = now() - 60) + ("friendly_name" to "After"))
        assertEquals("the rest of the backup applies", "After", config.friendlyName)
        assertEquals(before, config.haAuthSnapshot())
    }

    @Test fun anExplicitlyEmptyArchivedSignInKeepsThePanelsCurrentOneWhole() = withFullReadServer { config, fixture ->
        val url = "http://ha-a.example:8123"
        config.setRaw(requireNotNull(SettingsRegistry.spec("ha_url")), url)
        signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
        val before = config.haAuthSnapshot()
        // Expiry 0 reads as a long-lived token, so only the blank credentials say this group cannot sign in.
        applyRestore(fixture, archivedSignIn(expiry = 0) + mapOf(
            "ha_token" to "", "ha_refresh_token" to "", "ha_url" to url, "friendly_name" to "After",
        ))
        assertEquals("the rest of the backup applies", "After", config.friendlyName)
        assertEquals(before, config.haAuthSnapshot())
    }

    @Test fun aStillValidArchivedSignInIsAppliedWhole() = withFullReadServer { config, fixture ->
        signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
        val expiry = now() + 3_600
        applyRestore(fixture, archivedSignIn(expiry))
        val after = config.haAuthSnapshot()
        assertEquals(
            listOf("archived-access", "archived-refresh", expiry, "archived-client"),
            listOf(after.accessToken, after.refreshToken, after.tokenExpiry, after.clientId),
        )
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

    @Test fun aLongLivedArchivedTokenIsAppliedWholeAndSignsIn() = withFullReadServer { config, fixture ->
        signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
        applyRestore(fixture, staticSignIn("archived-static"))
        val after = config.haAuthSnapshot()
        assertEquals(listOf("archived-static", "", 0L, ""), listOf(after.accessToken, after.refreshToken, after.tokenExpiry, after.clientId))
        assertTrue("the built-in sign-in can use it", signsIn(after))
    }

    @Test fun aLongLivedCurrentTokenIsKeptWholeWhenTheArchivedOneExpired() = withFullReadServer { config, fixture ->
        signIn(config, "current-static", "", expiry = 0, client = "")
        val before = config.haAuthSnapshot()
        applyRestore(fixture, archivedSignIn(expiry = now() - 60))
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

    @Test fun ordinaryRestoreKeepsWorkingWebSocketSignInWhenRestReturnsForbidden() =
        withFullReadServer { config, fixture ->
            val instance = "a".repeat(32)
            val user = "b".repeat(32)
            val restCalls = java.util.concurrent.atomic.AtomicInteger()
            val endpoint = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(WebSockets)
                routing {
                    get("/api/panel_assistant/instance") {
                        call.respondText(JSONObject().put("instance_id", instance).toString())
                    }
                    get("/api/") {
                        assertEquals("Bearer working-static", call.request.headers["Authorization"])
                        restCalls.incrementAndGet()
                        call.respond(HttpStatusCode.Forbidden)
                    }
                    post("/auth/token") {
                        call.respond(HttpStatusCode.BadRequest)
                    }
                    webSocket("/api/websocket") {
                        send(Frame.Text(JSONObject().put("type", "auth_required").toString()))
                        val auth = JSONObject((incoming.receive() as Frame.Text).readText())
                        if (auth.getString("access_token") != "working-static") {
                            send(Frame.Text(JSONObject().put("type", "auth_invalid").toString()))
                            return@webSocket
                        }
                        send(Frame.Text(JSONObject().put("type", "auth_ok").toString()))
                        val command = JSONObject((incoming.receive() as Frame.Text).readText())
                        assertEquals("auth/current_user", command.getString("type"))
                        send(Frame.Text(JSONObject().put("id", 1).put("type", "result").put("success", true)
                            .put("result", JSONObject().put("id", user)).toString()))
                    }
                }
            }.start(wait = false)
            try {
                val port = runBlocking { endpoint.engine.resolvedConnectors().single().port }
                val origin = "http://127.0.0.1:$port"
                config.setRaw(requireNotNull(SettingsRegistry.spec("ha_url")), origin)
                signIn(config, "working-static", "", 0, "")
                assertTrue(HaConnectionRoutes.learn(
                    config, HaConnectionRoutes.current(config), HaConnectionAdvertisement(instance, user, listOf(origin)),
                ))
                val before = config.haAuthSnapshot()
                val rest = URL("$origin/api/").openConnection() as HttpURLConnection
                try {
                    rest.setRequestProperty("Authorization", "Bearer ${before.accessToken}")
                    assertEquals(403, rest.responseCode)
                } finally {
                    rest.disconnect()
                }
                applyRestore(fixture, archivedSignIn(expiry = now() - 60) + mapOf("friendly_name" to "Restored", "ha_url" to origin))
                assertEquals("Restored", config.friendlyName)
                assertEquals(before, config.haAuthSnapshot())
                assertEquals(user, runBlocking {
                    KtorHaCurrentUserTransport(includeLanguage = false)
                        .read(origin, config.haAuthSnapshot().accessToken).user.getString("id")
                })
                assertEquals(1, restCalls.get())
            } finally {
                endpoint.stop(50, 1_000)
            }
        }

    private fun applyRestore(fixture: PaneldServerHttpFixture, values: Map<String, String>) {
        val reply = restore(fixture, backup(*values.toList().toTypedArray()), dryRun = "0")
        assertEquals(reply.toString(), "applied", reply.outcome)
        assertRestoreCompleted()
    }

    private fun assertRestoreCompleted() {
        assertTrue(awaitCondition { !InstallProgress.running })
        val result = JSONObject(InstallProgress.json()).getJSONObject("result")
        assertTrue(result.toString(), result.optString("status") in setOf("succeeded", "partial"))
    }

    private fun signIn(config: Config, access: String, refresh: String, expiry: Long, client: String) {
        for ((key, value) in listOf("ha_token" to access, "ha_refresh_token" to refresh, "ha_token_expiry" to expiry.toString(), "ha_client_id" to client)) {
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), value)
        }
    }

    private companion object {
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
