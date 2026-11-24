package io.panelassistant.android.http

import io.panelassistant.android.*
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.InstallProgress
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import io.panelassistant.android.panelassistant.*
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RegisteredInstallLifetimeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun liveRelayStartsTheRegisteredCommitOnce() = probe(closeDuringInstall = false)
    @Test fun anAdmittedInstallCompletesAfterItsManagementSessionEnds() = probe(closeDuringInstall = true)

    @Test fun aDirectVisitDoesNotStartAnApkTransferAfterRestIsTurnedOff() =
        probeRestRevocationBeforeApkAdmission(commit = false)

    @Test fun aDirectVisitLeavesTheApkPendingIfRestIsTurnedOffBeforeClaim() =
        probeRestRevocationBeforeApkAdmission(commit = true)

    @Test fun aDisconnectedDirectVisitCannotPublishAnApkAfterRestIsTurnedOffAndBackOn() =
        probeDirectFetchAfterDisconnect(revokeRest = true)

    @Test fun anAuthorizedDirectApkFetchIsStagedAndReplayedAfterDisconnect() =
        probeDirectFetchAfterDisconnect(revokeRest = false)

    private fun probeDirectFetchAfterDisconnect(revokeRest: Boolean) = testApplication {
        val table = ManageTable()
        val operations = ManageOperations(table)
        val inspectionStarted = CompletableDeferred<Unit>()
        val releaseInspection = CompletableDeferred<Unit>()
        val socketClosed = CompletableDeferred<Unit>()
        val firstReply = CompletableDeferred<Unit>()
        val fetches = AtomicInteger()
        val restOff = AtomicBoolean(false)
        val restChanged = AtomicReference<() -> Unit>()
        val stage = temporary.newFile("download.apk")
        val pending = PendingUploadStore(monotonicMs = { 0 }, newToken = { "staged" }).apply { open() }
        val routes = ControlPlaneRouteDependencies(
            playAudio = { _, _ -> true }, installComponent = { _, _, _, _ -> false },
            installedComponentVersion = { null }, buildBackup = { _, _ -> error("unused") },
            backupFileStem = { "unused" },
            apkUpload = ApkUploadRouteDependencies(
                enabled = { true }, rootAvailable = { true }, ownPackage = "example.panel", pending = pending,
                createStagingFile = { stage },
                inspect = {
                    inspectionStarted.complete(Unit)
                    releaseInspection.await()
                    UploadedApkIdentity("example.panel", "1.2.3", null)
                },
                startInstall = { _, _ -> error("no install requested") },
                fetch = { _, target, _, _ ->
                    fetches.incrementAndGet()
                    target.writeText("downloaded APK bytes")
                    AppInstaller.DownloadResult.Succeeded
                },
            ),
        )
        val dispatcher = operations.managementDoor()
        val door = object : ManageDoor by dispatcher {
            override fun manage(
                commandId: String, op: String, args: JSONObject, origin: CommandOrigin,
                blobs: ManageBlobs?, done: (ManageReply) -> Unit,
            ) = dispatcher.manage(commandId, op, args, origin, blobs) { reply ->
                done(reply)
                firstReply.complete(Unit)
            }

            override fun closeOrigin(origin: CommandOrigin) {
                dispatcher.closeOrigin(origin)
                socketClosed.complete(Unit)
            }
        }
        application {
            routing {
                serveOperations(table)
                controlPlaneRoutes(routes)
                stubRoutes(
                    door = { door }, blobs = StubBlobs(), health = { "ok" }, diag = { "" },
                    restApiOff = restOff::get, directPeer = { "192.168.50.20" },
                    observeRestApi = { changed ->
                        restChanged.set(changed)
                        AutoCloseable { restChanged.set(null) }
                    },
                )
            }
        }
        val browser = createClient { install(WebSockets) }
        val args = JSONObject().put("url", "https://example.invalid/panel.apk").put("request", "receipt")
        val request = JSONObject().put("kind", "manage").put("command_id", "apk")
            .put("op", "install.apk.from_url").put("args", args).toString()
        try {
            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                send(Frame.Text(request))
                withTimeout(5_000) { inspectionStarted.await() }
                assertNotNull("the route observed REST changes while the socket was open", restChanged.get())
            }
            withTimeout(5_000) { socketClosed.await() }
            if (revokeRest) {
                restOff.set(true)
                restChanged.get()?.invoke()
                restOff.set(false)
                restChanged.get()?.invoke()
            }
            releaseInspection.complete(Unit)
            withTimeout(5_000) { firstReply.await() }

            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                send(Frame.Text(request))
                val replay = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals("apk", replay.getString("command_id"))
                val result = replay.getJSONObject("result")
                assertEquals(1, fetches.get())
                if (revokeRest) {
                    assertNull("the revoked fetch leaves no pending APK", pending.pendingSummary())
                    assertFalse("the revoked fetch removes its stage", stage.exists())
                    assertFalse("a new socket cannot replay an APK token", result.has("token"))
                    assertEquals(403, replay.getInt("status"))
                    assertEquals("rest_api_off", result.getString("error"))
                } else {
                    assertEquals("staged", result.getString("token"))
                    assertEquals("downloaded APK bytes", pending.peek("staged")?.file?.readText())
                }
            }
        } finally {
            releaseInspection.complete(Unit)
            operations.stop()
            pending.close()
        }
    }

    private fun probeRestRevocationBeforeApkAdmission(commit: Boolean) = testApplication {
        val table = ManageTable()
        val operations = ManageOperations(table)
        val door = operations.managementDoor()
        val restOff = AtomicBoolean(false)
        val restChanged = AtomicReference<() -> Unit>()
        val checkingAvailability = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stagingFiles = AtomicInteger()
        val installs = AtomicInteger()
        val pending = PendingUploadStore(monotonicMs = { 0 }, newToken = { "staged" }).apply { open() }
        if (commit) {
            val lease = (pending.begin() as PendingUploadStore.BeginResult.Granted).lease
            val file = temporary.newFile("staged.apk").apply { writeText("test APK bytes") }
            assertNotNull(pending.stage(lease, file, UploadedApkIdentity("example.panel", "1.2.3", null)))
        }
        fun waitForAvailability(): Boolean {
            checkingAvailability.countDown()
            return release.await(5, TimeUnit.SECONDS)
        }
        val routes = ControlPlaneRouteDependencies(
            playAudio = { _, _ -> true }, installComponent = { _, _, _, _ -> false },
            installedComponentVersion = { null }, buildBackup = { _, _ -> error("unused") },
            backupFileStem = { "unused" },
            apkUpload = ApkUploadRouteDependencies(
                enabled = { !commit || waitForAvailability() },
                rootAvailable = { commit || waitForAvailability() },
                pending = pending,
                createStagingFile = { stagingFiles.incrementAndGet(); temporary.newFile() },
                inspect = { error("no receipt before staging") },
                startInstall = { entry, ticket ->
                    installs.incrementAndGet()
                    InstallProgress.finish(ticket, "test install")
                    entry.file.delete()
                },
                fetch = { _, _, _, _ -> AppInstaller.DownloadResult.Failed },
            ),
        )
        application {
            routing {
                serveOperations(table)
                controlPlaneRoutes(routes)
                stubRoutes(
                    door = { door }, blobs = StubBlobs(), health = { "ok" }, diag = { "" },
                    restApiOff = restOff::get, directPeer = { "192.168.50.20" },
                    observeRestApi = { changed ->
                        restChanged.set(changed)
                        AutoCloseable { restChanged.set(null) }
                    },
                )
            }
        }
        try {
            val browser = createClient { install(WebSockets) }
            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                val operation = if (commit) "install.apk.commit" else "install.apk.from_url"
                val args = if (commit) JSONObject().put("token", "staged")
                else JSONObject().put("url", "https://example.invalid/panel.apk").put("request", "receipt")
                val request = JSONObject().put("kind", "manage").put("command_id", "apk")
                    .put("op", operation).put("args", args)
                send(Frame.Text(request.toString()))
                assertTrue("the registered route began while REST was enabled", checkingAvailability.await(5, TimeUnit.SECONDS))
                restOff.set(true)
                requireNotNull(restChanged.get()).invoke()
                release.countDown()

                val refused = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                assertEquals("apk", refused.getString("command_id"))
                assertEquals("refused", refused.getString("outcome"))
                assertEquals(if (commit) 403 else 499, refused.getInt("status"))
                assertEquals(if (commit) "rest_api_off" else "cancelled", refused.getJSONObject("result").getString("error"))
                assertEquals(0, stagingFiles.get())
                assertEquals(0, installs.get())
                if (commit) assertNotNull("the same staged token remains discardable", pending.peek("staged"))
            }
        } finally {
            release.countDown()
            operations.stop()
            pending.close()
        }
    }

    private fun ManageOperations.managementDoor(): ManageDoor = object : ManageDoor {
        override fun manage(commandId: String, op: String, args: JSONObject, origin: CommandOrigin, blobs: ManageBlobs?, done: (ManageReply) -> Unit) =
            this@managementDoor.manage(commandId, op, args, origin, blobs, done)
        override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) = error("not a channel command")
        override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink) =
            this@managementDoor.subscribe(family, origin, args, sink)
        override fun closeOrigin(origin: CommandOrigin) = this@managementDoor.closeOrigin(origin)
        override fun onStopped(action: () -> Unit) = this@managementDoor.onStopped(action)
    }

    private fun probe(closeDuringInstall: Boolean) = testApplication {
        val table = ManageTable()
        val effects = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val pending = PendingUploadStore(newToken = { "stage-token" }).apply { open() }
        val lease = (pending.begin() as PendingUploadStore.BeginResult.Granted).lease
        val file = temporary.newFile("staged.apk").apply { writeText("probe bytes, never installed") }
        assertNotNull(pending.stage(lease, file, UploadedApkIdentity("example.panel", "1.2.3", null)))
        val routes = ControlPlaneRouteDependencies(
            playAudio = { _, _ -> true }, installComponent = { _, _, _, _ -> false },
            installedComponentVersion = { null }, buildBackup = { _, _ -> error("unused") },
            backupFileStem = { "unused" },
            apkUpload = ApkUploadRouteDependencies(
                enabled = { true }, rootAvailable = { true }, pending = pending,
                createStagingFile = { error("already staged") }, inspect = { error("already inspected") },
                startInstall = { entry, ticket ->
                    assertEquals("stage-token", entry.token)
                    effects.incrementAndGet()
                    entered.countDown()
                    if (closeDuringInstall) check(release.await(5, TimeUnit.SECONDS))
                    InstallProgress.finish(ticket, "probe effect, no installation")
                    finished.countDown()
                },
            ),
        )
        application { routing { serveOperations(table); controlPlaneRoutes(routes) } }
        startApplication()
        assertNotNull(table["install.apk.commit"])
        val operations = ManageOperations(table)
        val door = operations.managementDoor()
        val relayScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val sent = LinkedBlockingQueue<JSONObject>()
        val frames = UiFrames(door, CommandOrigin.user("administrator").withConnection("relay-1"), relayScope) { frame, delivered ->
            sent.put(frame); delivered()
        }
        val requests = PanelAssistantManagementRequests(
            relayScope,
            PanelAssistantManagement.of({ error("unused") }, { _, _ -> error("unused") }, { door },
                PanelAssistantBlobs(HaApiSessionProvider { HaApiSession("http://127.0.0.1", "test-token") })),
            PanelAssistantSession(5, "test-session", listOf("management", "ui_subscribe", "ui_bundle"), "1.0.0"),
            { System.nanoTime() / 1_000_000 },
        )
        try {
            val request = JSONObject().put("kind", "manage").put("command_id", "commit-1")
                .put("op", "install.apk.commit").put("args", JSONObject().put("token", "stage-token"))
            if (closeDuringInstall) {
                request.put("session", "test-session").put("origin", JSONObject().put("user", "administrator").put("connection", "relay-1"))
                val frame = JSONObject().put("id", 1).put("type", "event").put("event", request)
                requests.onRequest(PanelAssistantTransportProtocol.sessionEvent(frame, 1L) as PanelAssistantSessionEvent.Manage)
            } else frames.handle(request, null)
            if (closeDuringInstall) {
                assertTrue("install began", entered.await(5, TimeUnit.SECONDS))
                requests.close()
                release.countDown()
                assertTrue("admitted install finished", finished.await(5, TimeUnit.SECONDS))
            } else {
                assertEquals("applied", sent.poll(5, TimeUnit.SECONDS)?.optString("outcome"))
                frames.handle(request, null)
                assertEquals("applied", sent.poll(5, TimeUnit.SECONDS)?.optString("outcome"))
            }
            assertEquals(1, effects.get())
            assertNull(pending.peek("stage-token"))
        } finally { release.countDown(); requests.close(); frames.close(); relayScope.cancel(); operations.stop(); pending.close() }
    }
}
