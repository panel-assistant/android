package io.panelassistant.android.http

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.*
import io.panelassistant.android.panelassistant.*
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.util.AppInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The registered URL source and Cancel, carried by the production sidebar session relay. */
class RegisteredApkFetchCancellationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun registeredCancelStopsItsAdmittedTransfer() = probe(cancel = true)
    @Test fun anUncancelledFetchIsStagedAndItsCommandIsReplayedWithoutRefetching() = probe(cancel = false)

    private fun probe(cancel: Boolean) = testApplication {
        val table = ManageTable()
        val pending = PendingUploadStore().apply { open() }
        val fetches = AtomicInteger()
        val inspections = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val routes = ControlPlaneRouteDependencies(
            playAudio = { _, _ -> error("unused") }, installComponent = { _, _, _, _ -> error("never install") },
            installedComponentVersion = { null }, buildBackup = { _, _ -> error("unused") }, backupFileStem = { "unused" },
            apkUpload = ApkUploadRouteDependencies(
                enabled = { true }, rootAvailable = { true }, pending = pending,
                createStagingFile = { temporary.newFile("fetch-${System.nanoTime()}.apk") },
                inspect = { inspections.incrementAndGet(); UploadedApkIdentity("example.app", "1", null) },
                startInstall = { _, _ -> error("fetch must never install") },
                fetch = { _, file, _, abort ->
                    fetches.incrementAndGet()
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    assertEquals(cancel, abort.isAborted)
                    // A transfer that completes while Cancel arrives cannot publish a token.
                    file.writeText("test APK")
                    AppInstaller.DownloadResult.Succeeded
                },
            ),
        )
        application { routing { serveOperations(table); controlPlaneRoutes(routes) } }
        startApplication()
        assertNotNull(table["install.apk.from_url"])
        assertNotNull(table["install.apk.fetch.cancel"])
        val operations = ManageOperations(table)
        val door = object : ManageDoor {
            override fun manage(commandId: String, op: String, args: JSONObject, origin: CommandOrigin, blobs: ManageBlobs?, done: (ManageReply) -> Unit) =
                operations.manage(commandId, op, args, origin, blobs, done)
            override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) = error("not a channel command")
            override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink) = operations.subscribe(family, origin, args, sink)
            override fun closeOrigin(origin: CommandOrigin) = operations.closeOrigin(origin)
            override fun onStopped(action: () -> Unit) = operations.onStopped(action)
        }
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val requests = PanelAssistantManagementRequests(
            scope,
            PanelAssistantManagement.of({ error("unused") }, { _, _ -> error("unused") }, { door },
                PanelAssistantBlobs(HaApiSessionProvider { HaApiSession("http://127.0.0.1", "test-token") })),
            PanelAssistantSession(5, "test-session", listOf("management", "ui_subscribe", "ui_bundle"), "1.0.0"),
            { System.nanoTime() / 1_000_000 },
        )
        fun send(id: String, op: String, args: JSONObject) {
            val request = JSONObject().put("session", "test-session").put("kind", "manage").put("command_id", id)
                .put("op", op).put("args", args).put("origin", JSONObject().put("user", "administrator").put("connection", "sidebar"))
            val frame = JSONObject().put("id", 1).put("type", "event").put("event", request)
            requests.onRequest(PanelAssistantTransportProtocol.sessionEvent(frame, 1L) as PanelAssistantSessionEvent.Manage)
        }
        val received = mutableListOf<JSONObject>()
        fun answer(id: String): JSONObject {
            val until = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < until) {
                val found = received.indexOfFirst { it.optString("command_id") == id }
                if (found >= 0) return received.removeAt(found)
                requests.next(2L)?.let { received += JSONObject(it) }
                Thread.sleep(2)
            }
            error("no reply for $id; received $received")
        }
        fun cancelRequest(id: String, request: String): JSONObject {
            send(id, "install.apk.fetch.cancel", JSONObject().put("request", request))
            return answer(id).getJSONObject("result")
        }
        fun fetch(id: String, request: String) = send(id, "install.apk.from_url",
            JSONObject().put("url", "https://example.test/app.apk").put("request", request))
        try {
            fetch("fetch", "owned-fetch")
            assertTrue("the fetch was admitted", entered.await(10, TimeUnit.SECONDS))
            assertFalse(cancelRequest("wrong-request", "other-fetch").getBoolean("cancelled"))
            if (cancel) assertTrue(cancelRequest("cancel", "owned-fetch").getBoolean("cancelled"))
            release.countDown()

            val final = answer("fetch")
            val result = final.getJSONObject("result")
            assertEquals("owned-fetch", result.getString("request"))
            assertEquals(1, fetches.get())
            if (cancel) {
                assertEquals(final.toString(), "refused", final.optString("outcome"))
                assertEquals("cancelled", result.getString("error"))
                assertFalse(result.has("token"))
                assertNull(pending.pendingSummary())
            } else {
                assertEquals(final.toString(), "applied", final.optString("outcome"))
                assertNotNull(pending.peek(result.getString("token")))
                fetch("fetch", "owned-fetch")
                assertEquals("applied", answer("fetch").optString("outcome"))
                assertEquals(1, fetches.get())
                assertEquals(1, inspections.get())
            }
        } finally { release.countDown(); requests.close(); scope.cancel(); operations.stop(); pending.close() }
    }
}
