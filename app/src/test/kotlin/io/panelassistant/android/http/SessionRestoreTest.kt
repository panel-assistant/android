package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.InstallProgress
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest

/**
 * Panel Assistant's session `restore`, driven through the panel's session entry against a stand-in for Panel
 * Assistant's blob view, and the sign-in rule every restore applies.
 */
internal class SessionRestoreTest : PanelRuntimeRig() {
    private lateinit var homeAssistant: HttpServer
    private val served = mutableMapOf<String, ByteArray>()

    @Before fun startHomeAssistant() {
        homeAssistant = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH) { exchange ->
                val bytes = served.remove(exchange.requestURI.path.removePrefix(PanelAssistantBlobs.PATH))
                if (bytes == null) exchange.sendResponseHeaders(404, -1)
                else {
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
                exchange.close()
            }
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

    private fun stagedRestoreFiles() =
        File(System.getProperty("java.io.tmpdir")).listFiles { file -> file.name.startsWith("panel-restore-") }.orEmpty().toSet()

    @Test fun aDryRunReportsWhatWouldChangeAndWritesNothing() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val staged = stagedRestoreFiles()
        val reply = restore(fixture, backup("friendly_name" to "After"), dryRun = "1")
        assertEquals(reply.toString(), "applied", reply.outcome)
        val result = reply.result as JSONObject
        assertTrue(result.toString(), result.optBoolean("dry_run"))
        assertEquals(1, result.optInt("config_keys"))
        assertEquals("Before", config.friendlyName)
        assertFalse(InstallProgress.running)
        assertEquals("the fetched archive was deleted", staged, stagedRestoreFiles())
    }

    @Test fun anApplyRestoresAChangedSetting() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val staged = stagedRestoreFiles()
        val reply = restore(fixture, backup("friendly_name" to "After"), dryRun = "0")
        assertEquals(reply.toString(), "applied", reply.outcome)
        assertEquals("started", (reply.result as? JSONObject)?.optString("status"))
        assertTrue(awaitCondition { !InstallProgress.running })
        assertEquals("After", config.friendlyName)
        assertEquals("the fetched archive was deleted", staged, stagedRestoreFiles())
    }

    @Test fun anArchiveThatDoesNotMatchItsDigestIsRefusedAndWritesNothing() = withFullReadServer { config, fixture ->
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val staged = stagedRestoreFiles()
        val backup = backup("friendly_name" to "After")
        val reply = restore(fixture, backup, dryRun = "0", served = backup("friendly_name" to "Other"))
        assertEquals(listOf("refused", "invalid_value", "blob-mismatch"), listOf(reply.outcome, reply.code, (reply.result as JSONObject).optString("error")))
        assertFalse(InstallProgress.running)
        assertEquals("Before", config.friendlyName)
        assertEquals("the fetched archive was deleted", staged, stagedRestoreFiles())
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

    // ---- the sign-in a restore keeps (maintainer, 2026-11-18) ----

    @Test fun anExpiredArchivedSignInKeepsThePanelsCurrentOneWhole() = withFullReadServer { config, fixture ->
        signIn(config, "current-access", "current-refresh", expiry = now() + 1_800, client = "current-client")
        val before = config.haAuthSnapshot()
        applyRestore(fixture, archivedSignIn(expiry = now() - 60) + ("friendly_name" to "After"))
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

    private fun applyRestore(fixture: PaneldServerHttpFixture, values: Map<String, String>) {
        val reply = restore(fixture, backup(*values.toList().toTypedArray()), dryRun = "0")
        assertEquals(reply.toString(), "applied", reply.outcome)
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
