package io.panelassistant.android.http

import io.panelassistant.android.panelassistant.PanelAssistantManagement
import io.panelassistant.android.panelassistant.PanelAssistantManagementRequests
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.util.InstallProgress
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Panel Assistant reads the panel over its session first and over HTTP only when the session cannot carry the
 * read. These are the reads it sends, under the names it sends them (its wire contract, so written out), through
 * the session parser and the dispatcher's table with Panel Assistant's origin: each is served, and answers the
 * body its HTTP route answers, in the shape Panel Assistant parses.
 */
class PanelAssistantSessionReadsTest {
    @Test fun `the reads Panel Assistant sends over its session are served with their HTTP bodies`() {
        PaneldServerHttpFixture().use { fixture ->
            initializeHealth(fixture)
            val report = "Panel diagnostics\nroot: unavailable\n"
            fixture.useManagementStatus(diagnostics = report) {
                error("A passive status read cannot refresh database health")
            }
            fixture.useStorageUsage()
            fixture.directory.resolve("ha-paneld.db").writeBytes(ByteArray(31))
            fixture.directory.resolve("ha-paneld.db-wal").writeBytes(ByteArray(19))
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                val auth = HaApiSessionProvider { error("These reads move no blobs") }
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val requests = PanelAssistantManagementRequests(
                    scope,
                    PanelAssistantManagement.of(
                        { error("no snapshot") }, { _, _ -> error("no settings") }, { fixture.door },
                        serve = { op, args, onPending -> fixture.server.managementRequest(op, args, onPending, auth) },
                    ),
                    PanelAssistantSession(5, SESSION, listOf("management"), "1.0.0"),
                    { System.nanoTime() / 1_000_000 },
                )
                var messageId = 2L
                suspend fun read(commandId: String, op: String): JSONObject {
                    val frame = JSONObject().put("id", 1).put("type", "event").put(
                        "event",
                        JSONObject().put("kind", "manage").put("command_id", commandId).put("session", SESSION)
                            .put("op", op).put("args", JSONObject()).put("deadline_ms", 10_000),
                    )
                    requests.onRequest(PanelAssistantTransportProtocol.sessionEvent(frame, 1L) as PanelAssistantSessionEvent.Manage)
                    val until = System.nanoTime() + 15_000_000_000L
                    while (System.nanoTime() < until) {
                        while (true) {
                            val sent = JSONObject(requests.next(messageId++) ?: break)
                            if (sent.optString("command_id") == commandId) return sent
                        }
                        delay(10)
                    }
                    throw AssertionError("no answer to $op")
                }
                try {
                    val health = read("r1", "health")
                    assertEquals("applied", health.optString("outcome"), health.toString())
                    // The health line, as GET /health serves it.
                    assertTrue((health.opt("result") as? String)?.startsWith("ha-paneld ") == true, health.toString())

                    val install = read("r2", "install.status")
                    assertEquals("applied", install.optString("outcome"), install.toString())
                    val progress = install.getJSONObject("result")
                    assertTrue(progress.has("running") && progress.has("component"), progress.toString())
                    assertEquals(false, progress.opt("restore_interrupted"), progress.toString())
                    // Panel Assistant bounds this body as HTTP does, at 1,024 bytes.
                    assertTrue(progress.toString().toByteArray().size <= 1024, progress.toString())

                    val journalDirectory = fixture.directory.resolve("restore-journal").apply { check(mkdir()) }
                    val journal = RestoreJournal { journalDirectory }
                    try {
                        val unavailableDirectory = fixture.directory.resolve("not-a-directory").apply { writeText("") }
                        assertFalse(RestoreJournal { unavailableDirectory }.reportInterrupted())
                        val unavailable = read("r6", "install.status")
                        assertEquals("applied", unavailable.optString("outcome"), unavailable.toString())
                        assertTrue(unavailable.getJSONObject("result").opt("restore_interrupted") === JSONObject.NULL)

                        assertFalse(journal.reportInterrupted())
                        val recovered = read("r7", "install.status").getJSONObject("result")
                        assertEquals(false, recovered.opt("restore_interrupted"), recovered.toString())

                        journal.begin()
                        journal.configSaved()
                        // An existing marker whose stage cannot be read still proves an interruption.
                        val marker = journalDirectory.listFiles()!!.single()
                        check(marker.delete() && marker.mkdir())
                        assertTrue(journal.reportInterrupted())
                        val interrupted = read("r8", "install.status")
                        assertEquals("applied", interrupted.optString("outcome"), interrupted.toString())
                        val interruptedProgress = interrupted.getJSONObject("result")
                        assertEquals(true, interruptedProgress.opt("restore_interrupted"), interruptedProgress.toString())
                    } finally {
                        journal.end()
                        InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
                    }

                    val diag = read("r3", "diag")
                    assertEquals("applied", diag.optString("outcome"), diag.toString())
                    // The same text GET /api/v1/diag serves.
                    assertEquals(client.get("/api/v1/diag").bodyAsText(), diag.opt("result") as? String)

                    var nativeStatus: JSONObject? = null
                    kotlinx.coroutines.withTimeout(5_000) {
                        var id = 0
                        while (nativeStatus == null) {
                            val result = read("status-" + id++, "status")
                            assertEquals("applied", result.getString("outcome"), result.toString())
                            val status = result.getJSONObject("result")
                            assertTrue(status.has("storage_health") && status.has("warnings") && status.has("permissions"))
                            if (status.has("storage_usage")) nativeStatus = status else delay(10)
                        }
                    }
                    val usage = checkNotNull(nativeStatus).getJSONObject("storage_usage")
                    assertEquals(1_900_000_000_000L, usage.getLong("measured_at_ms"))
                    assertEquals(200L, usage.getLong("available_bytes"))
                    assertEquals(1_000L, usage.getLong("total_bytes"))
                    val categories = usage.getJSONObject("categories")
                    assertEquals(31L, categories.getLong("sqlite_main"))
                    assertEquals(19L, categories.getLong("sqlite_wal"))
                    assertTrue(categories.has("compiled_code") && categories.isNull("compiled_code"))
                    val statusHttp = JSONObject(client.get("/api/v1/status").bodyAsText())
                    assertEquals(usage.toString(), statusHttp.getJSONObject("storage_usage").toString())
                    val handshakeStatus = JSONObject(fixture.server.managementSnapshot().status)
                    assertEquals(usage.toString(), handshakeStatus.getJSONObject("storage_usage").toString())

                    // The dashboard hydration read Panel Assistant asks an app without the typed install field. This
                    // fixture has no dashboard to render, so GET /api/v1/info fails here; the session's read reaches
                    // the same handler and fails alike, which shows the name is served, never unknown.
                    // The app's own boot, uptime and HOME for Panel Assistant's watches: no HTTP route, no ADB.
                    val observed = read("r5", PanelAssistantTransportProtocol.MANAGE_RECOVERY_OBSERVE)
                    assertEquals("applied", observed.optString("outcome"), observed.toString())
                    val facts = observed.getJSONObject("result")
                    assertEquals(setOf("boot_id", "uptime", "home"), facts.keys().asSequence().toSet())
                    assertEquals(java.io.File("/proc/sys/kernel/random/boot_id").readText().trim(), facts.getString("boot_id"))
                    assertTrue(Regex("\\d+\\.\\d{2}").matches(facts.getString("uptime")), facts.toString())

                    val http = client.get("/api/v1/info")
                    val info = read("r4", "info")
                    assertEquals(io.ktor.http.HttpStatusCode.InternalServerError, http.status)
                    assertEquals(listOf("failed", "failed"), listOf(info.optString("outcome"), info.optString("code")), info.toString())
                } finally {
                    requests.close()
                    scope.cancel()
                }
            }
        }
    }

    /** The collaborators the health line reads, filled as [HealthRoutesHttpTest] fills them for HTTP. */
    private fun initializeHealth(fixture: PaneldServerHttpFixture) {
        fixture.config.setRaw(requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec("friendly_name")), "Contract panel")
        PaneldServer::class.java.getDeclaredField("configLiveValues").apply {
            isAccessible = true
        }.set(fixture.server, { emptyMap<String, String>() })
        PaneldServer::class.java.getDeclaredField("panelAssistantTransport").apply {
            isAccessible = true
        }.set(fixture.server, TestTransportOwners.idle())
    }

    private companion object {
        const val SESSION = "session-token-0123456789abcdef"
    }
}
