package io.panelassistant.android.http

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageTable
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.util.InstallProgress
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * APK upload and commit, and the backup download, as named operations (protocol section 20.6): the production
 * control-plane routes under the production root, reached over HTTP, over the `/ui` socket with bodies as blobs,
 * and through the managed door with the caller's own origin.
 */
class ControlPlaneDoorTest {
    @get:Rule val temporary = TemporaryFolder()

    private val table = ManageTable()
    private val operations = ManageOperations(table)
    private val door = object : ManageDoor {
        override fun manage(
            commandId: String, op: String, args: JSONObject, origin: CommandOrigin,
            blobs: ManageBlobs?, done: (ManageReply) -> Unit,
        ) = operations.manage(commandId, op, args, origin, blobs, done)
        override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) =
            done(PanelAssistantCommandResult.Failed("failed"))
        override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink) = operations.subscribe(family, origin, args, sink)
        override fun closeOrigin(origin: CommandOrigin) = operations.closeOrigin(origin)
        override fun onStopped(action: () -> Unit): AutoCloseable = operations.onStopped(action)
    }
    private val pending = PendingUploadStore { "apk-token" }.apply { open() }
    private val installed = LinkedBlockingQueue<ByteArray>()
    private val inspections = AtomicInteger()
    private var installTicket: InstallProgress.Ticket? = null
    private val canonicalUuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

    private fun upload(maxBytes: Long, beforeInspection: suspend () -> Unit, finishInstall: Boolean) = ApkUploadRouteDependencies(
        enabled = { true },
        rootAvailable = { true },
        pending = pending,
        createStagingFile = { File.createTempFile("upload-", ".apk", temporary.root) },
        inspect = {
            beforeInspection()
            inspections.incrementAndGet()
            UploadedApkIdentity("com.example.panel", "2.4.1", "abcdef0123456789")
        },
        startInstall = { entry, progress ->
            installed.put(entry.file.readBytes())
            installTicket = progress
            if (finishInstall) InstallProgress.finish(progress, "installed")
        },
        maxBytes = maxBytes,
    )

    private fun ApplicationTestBuilder.mount(
        peer: String? = null,
        maxBytes: Long = 1024,
        beforeInspection: suspend () -> Unit = {},
        restOff: () -> Boolean = { false },
        observeRest: ((() -> Unit) -> AutoCloseable)? = null,
        finishInstall: Boolean = true,
    ) {
        val routes = ControlPlaneRouteDependencies(
            playAudio = { _, _ -> true },
            installComponent = { _, _, _, _ -> true },
            installedComponentVersion = { null },
            buildBackup = { _, passphrase ->
                PanelBackup.Artifact(temporary.newFile("built-${System.nanoTime()}.hpb").apply {
                    writeBytes(PanelBackup.seal(BACKUP_PLAINTEXT, passphrase))
                })
            },
            backupFileStem = { "test-panel" },
            apkUpload = upload(maxBytes, beforeInspection, finishInstall),
        )
        application {
            if (peer != null) intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                context.mutableOriginConnectionPoint.remoteAddress = peer
            }
            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                serveOperations(table)
                stubRoutes(
                    { door }, StubBlobs(), health = { "health\n" }, diag = { "diag\n" },
                    restApiOff = restOff,
                    directPeer = { peer ?: "127.0.0.1" },
                    observeRestApi = observeRest ?: { AutoCloseable {} },
                )
                controlPlaneRoutes(routes)
            }
        }
    }

    @Test fun anApkUploadedAsABlobOverTheSocketIsStagedAndCommittedWithItsOwnBytes() = testApplication {
        mount()
        val apk = "the uploaded apk".toByteArray()

        val (staged, committed) = socket {
            val staged = manage("s1", "install.apk", JSONObject().put("blob", upload(client, apk)))
            staged to manage("s2", "install.apk.commit", JSONObject().put("token", resultOf(staged).optString("token")))
        }

        assertEquals(staged.toString(), "applied", staged.optString("outcome"))
        assertEquals("apk-token", resultOf(staged).optString("token"))
        assertEquals(committed.toString(), "applied", committed.optString("outcome"))
        val accepted = resultOf(committed)
        assertEquals("started", accepted.optString("status"))
        val attemptId = accepted.optString("attempt_id")
        assertTrue(accepted.toString(), canonicalUuid.matches(attemptId))
        val status = JSONObject(InstallProgress.json())
        assertFalse(status.getBoolean("running"))
        assertEquals(attemptId, status.optString("attempt_id"))
        val bytes = installed.poll(10, TimeUnit.SECONDS)
        assertNotNull("the committed entry was installed", bytes)
        assertArrayEquals(apk, bytes)
    }

    @Test fun anApkBlobLargerThanTheUploadLimitIsRefusedOverTheSocketBeforeInspection() = testApplication {
        mount(maxBytes = 4)

        val reply = socket { manage("l1", "install.apk", JSONObject().put("blob", upload(client, ByteArray(10)))) }

        assertEquals(reply.toString(), "refused", reply.optString("outcome"))
        assertEquals("upload-too-large", resultOf(reply).optString("error"))
        assertEquals(0, inspections.get())
        assertNull(pending.pendingSummary())
        assertFalse(InstallProgress.running)
    }

    @Test fun revokedVisitDoesNotPublishAnApkAfterInspection() = testApplication {
        val inspecting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val restOff = AtomicBoolean(false)
        val changed = AtomicReference<() -> Unit>()
        mount(
            peer = "192.168.50.20",
            beforeInspection = {
                inspecting.complete(Unit)
                resume.await()
            },
            restOff = restOff::get,
            observeRest = { callback ->
                changed.set(callback)
                AutoCloseable { changed.set(null) }
            },
        )

        val answer = socket {
            val args = JSONObject().put("blob", upload(client, "the uploaded apk".toByteArray()))
            send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "upload")
                .put("op", "install.apk").put("args", args).toString()))
            try {
                withTimeout(5_000) { inspecting.await() }
                restOff.set(true)
                requireNotNull(changed.get()).invoke()
                restOff.set(false)
                requireNotNull(changed.get()).invoke()
            } finally {
                resume.complete(Unit)
            }
            withTimeout(5_000) {
                JSONObject((incoming.receive() as Frame.Text).readText())
            }
        }
        assertEquals("upload", answer.optString("command_id"))
        assertEquals(403, answer.optInt("status"))
        assertEquals("rest_api_off", resultOf(answer).optString("error"))
        assertNull(pending.pendingSummary())
        assertTrue("revoked staging is cleaned up", temporary.root.listFiles()?.isEmpty() == true)
    }

    @Test fun aCommitOverTheManagedDoorFromALanPeerInstallsTheStagedBytes() = testApplication {
        mount()
        startApplication()
        stage()

        val answer = LinkedBlockingQueue<ManageReply>()
        door.manage("c1", "install.apk.commit", JSONObject().put("token", "apk-token"), CommandOrigin.peer("192.0.2.9"), null) {
            answer.put(it)
        }
        val reply = answer.poll(20, TimeUnit.SECONDS)

        assertNotNull("the commit answered", reply)
        assertEquals("applied", reply!!.outcome)
        assertEquals("started", (reply.result as? JSONObject)?.optString("status"))
        assertArrayEquals("apk".toByteArray(), installed.poll(10, TimeUnit.SECONDS))
        assertNull("the commit used the staged token", pending.peek("apk-token"))
        assertFalse(InstallProgress.running)
    }

    @Test fun anHttpCommitIdentifiesOnlyItsOwnRunningAndFinishedStatus() = testApplication {
        mount(finishInstall = false)
        stage()
        val accepted = commitStagedApk()
        try {
            val attemptId = accepted.optString("attempt_id")
            assertTrue(accepted.toString(), canonicalUuid.matches(attemptId))
            val running = JSONObject(InstallProgress.json())
            assertTrue(running.getBoolean("running"))
            assertEquals(attemptId, running.optString("attempt_id"))
        } finally {
            InstallProgress.finish(checkNotNull(installTicket), "installed")
        }

        val finished = JSONObject(InstallProgress.json())
        assertFalse(finished.getBoolean("running"))
        assertEquals(accepted.getString("attempt_id"), finished.optString("attempt_id"))

        stage()
        val later = commitStagedApk()
        try {
            val laterId = later.optString("attempt_id")
            assertTrue(later.toString(), canonicalUuid.matches(laterId))
            assertNotEquals(accepted.getString("attempt_id"), laterId)
            assertEquals(laterId, JSONObject(InstallProgress.json()).optString("attempt_id"))
        } finally {
            InstallProgress.finish(checkNotNull(installTicket), "installed")
        }

        val next = checkNotNull(InstallProgress.start("Companion"))
        try {
            assertFalse(JSONObject(InstallProgress.json()).has("attempt_id"))
        } finally {
            InstallProgress.finish(next, "installed")
        }
        assertFalse(JSONObject(InstallProgress.json()).has("attempt_id"))
    }

    @Test fun aCommitOverHttpFromALanPeerInstallsTheStagedBytes() = testApplication {
        mount(peer = "192.168.50.20")
        stage()

        val response = client.post("/api/v1/install/apk/commit") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("token=apk-token")
        }

        val text = response.bodyAsText()
        assertEquals(text, HttpStatusCode.OK, response.status)
        assertEquals("started", JSONObject(text).optString("status"))
        assertArrayEquals("apk".toByteArray(), installed.poll(10, TimeUnit.SECONDS))
        assertNull("the commit used the staged token", pending.peek("apk-token"))
        assertFalse(InstallProgress.running)
    }

    @Test fun aBackupBlobFromARevokedGrantCannotBeDownloadedAfterRestReturns() = testApplication {
        val restOff = AtomicBoolean(false)
        val changed = AtomicReference<() -> Unit>()
        mount(
            peer = "192.168.50.20",
            restOff = restOff::get,
            observeRest = { callback ->
                changed.set(callback)
                AutoCloseable { changed.set(null) }
            },
        )

        val reply = socket { manage("k1", "backup", JSONObject().put("passphrase", "correct horse").put("include_companion", "0")) }
        val blob = requireNotNull(resultOf(reply).optJSONObject("blob")) { reply.toString() }
        restOff.set(true)
        requireNotNull(changed.get()).invoke()
        restOff.set(false)
        requireNotNull(changed.get()).invoke()

        val read = client.get(blob.optString("url"))
        assertEquals(read.bodyAsText(), HttpStatusCode.Forbidden, read.status)
        assertEquals(RestApiGate.OFF_BODY, read.bodyAsText())
    }

    @Test fun aBackupOverTheSocketAnswersAOneUseBlobHoldingTheSealedArchive() = testApplication {
        mount()

        val reply = socket { manage("k1", "backup", JSONObject().put("passphrase", "correct horse").put("include_companion", "0")) }

        assertEquals(reply.toString(), "applied", reply.optString("outcome"))
        val blob = resultOf(reply).optJSONObject("blob")
        assertNotNull(reply.toString(), blob)
        val read = client.get(blob!!.optString("url"))
        assertEquals(HttpStatusCode.OK, read.status)
        val bytes = read.bodyAsBytes()
        assertEquals(blob.optLong("size"), bytes.size.toLong())
        assertEquals(blob.optString("sha256"), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        assertArrayEquals("the blob is the sealed archive", BACKUP_PLAINTEXT, PanelBackup.open(bytes, "correct horse"))
        assertEquals("a reply blob is read once", HttpStatusCode.NotFound, client.get(blob.optString("url")).status)
        assertFalse(InstallProgress.running)
    }

    private suspend fun ApplicationTestBuilder.commitStagedApk(): JSONObject {
        val response = client.post("/api/v1/install/apk/commit") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("token=apk-token")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return JSONObject(response.bodyAsText()).also { assertEquals("started", it.optString("status")) }
    }

    private fun stage() {
        val lease = (pending.begin() as PendingUploadStore.BeginResult.Granted).lease
        val file = temporary.newFile().apply { writeText("apk") }
        assertNotNull(pending.stage(lease, file, UploadedApkIdentity("com.example.panel", "2.4.1", "abcdef0123456789")))
    }

    private suspend fun <T> ApplicationTestBuilder.socket(block: suspend DefaultClientWebSocketSession.() -> T): T {
        var result: Result<T>? = null
        createClient { install(ClientWebSockets) }.webSocket("/ui") { result = runCatching { block() } }
        return result!!.getOrThrow()
    }

    private suspend fun DefaultClientWebSocketSession.manage(id: String, op: String, args: JSONObject): JSONObject {
        send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id).put("op", op).put("args", args).toString()))
        return withTimeout(20_000) {
            while (true) {
                val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                if (frame.optString("command_id") == id && !frame.optBoolean("interim")) return@withTimeout frame
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }

    /** `blob.upload`, then its PUT: the reference a request names in `args.blob`. */
    private suspend fun DefaultClientWebSocketSession.upload(http: HttpClient, bytes: ByteArray): JSONObject {
        val url = manage("u${System.nanoTime()}", "blob.upload", JSONObject()).getJSONObject("result").getString("url")
        val put = http.put(url) { setBody(bytes) }
        assertEquals(HttpStatusCode.OK, put.status)
        return JSONObject(put.bodyAsText())
    }

    private fun resultOf(reply: JSONObject): JSONObject {
        assertTrue(reply.toString(), reply.opt("result") is JSONObject)
        return reply.getJSONObject("result")
    }

    private companion object {
        val BACKUP_PLAINTEXT = """{"kind":"ha-paneld-backup","schema":15,"config":{}}""".toByteArray()
    }
}
