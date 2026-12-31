package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelAssistantTransportDemand
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.withBackupReclaimOwner
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.dashboard.DatabaseFileInspection
import io.panelassistant.android.dashboard.DatabaseRestoreOpenLease
import io.panelassistant.android.dashboard.DatabaseRestoreOpenedReceipt
import io.panelassistant.android.dashboard.DatabaseRestoreTransaction
import io.panelassistant.android.dashboard.EntityCatalogSchema
import io.panelassistant.android.dashboard.SupersededDatabaseBackups
import io.panelassistant.android.dashboard.observeDatabaseCompatibility
import io.panelassistant.android.dashboard.preMigrationBackupFile
import io.panelassistant.android.dashboard.reconcilePreOpen
import io.panelassistant.android.dashboard.supersededFile
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import io.panelassistant.android.panelassistant.PanelAssistantTransportPhase
import io.panelassistant.android.panelassistant.ManageReplyVectors
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.panelassistant.PanelAssistantManagement
import io.panelassistant.android.panelassistant.PanelAssistantManagementRequests
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.storage.DisposableDataClass
import io.panelassistant.android.storage.DisposableFileSweeper
import io.panelassistant.android.storage.appOwnedDisposableFileRules
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.InstallProgress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.sql.DriverManager

/**
 * The update and backup routes Panel Assistant asks for over its session (Epic E slice 5), driven through
 * the session entry the transport calls, against a stand-in for Panel Assistant's blob view on a real
 * loopback socket.
 */
class ControlPlaneSessionTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var homeAssistant: HttpServer
    private val served = mutableMapOf<String, ByteArray>()
    private val received = mutableMapOf<String, ByteArray>()
    private val requests = mutableListOf<String>()
    private var receiptOverride: String? = null
    private var beforeTransfer: () -> Unit = {}

    @Before fun startHomeAssistant() {
        homeAssistant = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH) { exchange ->
                val token = exchange.requestURI.path.removePrefix(PanelAssistantBlobs.PATH)
                synchronized(requests) { requests += "${exchange.requestMethod} $token ${exchange.requestHeaders.getFirst("Authorization")}" }
                if (exchange.requestHeaders.getFirst("Authorization") != "Bearer panel-token") {
                    exchange.sendResponseHeaders(401, -1)
                    exchange.close()
                    return@createContext
                }
                beforeTransfer()
                when (exchange.requestMethod) {
                    "GET" -> {
                        val bytes = served.remove(token)
                        if (bytes == null) exchange.sendResponseHeaders(404, -1)
                        else {
                            exchange.sendResponseHeaders(200, bytes.size.toLong())
                            exchange.responseBody.write(bytes)
                        }
                    }
                    "PUT" -> {
                        val bytes = exchange.requestBody.readBytes()
                        received[token] = bytes
                        val receipt = (receiptOverride ?: """{"size":${bytes.size},"sha256":"${sha256(bytes)}"}""").toByteArray()
                        exchange.sendResponseHeaders(200, receipt.size.toLong())
                        exchange.responseBody.write(receipt)
                    }
                    else -> exchange.sendResponseHeaders(405, -1)
                }
                exchange.close()
            }
            start()
        }
    }

    @After fun stopHomeAssistant() = homeAssistant.stop(0)

    private fun authenticatedHa() = HaApiSession("http://127.0.0.1:${homeAssistant.address.port}", "panel-token")

    private val blobs by lazy { PanelAssistantBlobs({ authenticatedHa() }) }

    private var streamable: suspend () -> PanelBackupBuilder.Streamable = { error("unexpected streamed backup") }
    private var fixture: PaneldServerHttpFixture? = null

    @After fun closeFixture() = fixture?.close() ?: Unit

    private fun fixture() = fixture ?: PaneldServerHttpFixture().also { fixture = it }

    private val installed = mutableListOf<ByteArray>()
    private var uploadClock = 0L
    private val pending = PendingUploadStore(monotonicMs = { uploadClock }) { "upload-token" }.also { it.open() }
    private val apkCache by lazy { temporary.newFolder("apk-cache") }
    private var beforeApkInspection: (File) -> Unit = {}
    private var beforeApkInstall: () -> Unit = {}
    private var runningInstall: InstallProgress.Ticket? = null
    private var installKeepsRunning = false
    private var built: PanelBackup.Artifact? = null
    private val backupRequests = mutableListOf<Pair<CompanionBackupRequest, String>>()

    private val wakeWordDir by lazy { temporary.newFolder("wakeword") }
    private val wakeWordCatalog by lazy {
        io.panelassistant.android.assist.wakeword.WakeWordCatalog(
            bundled = object : io.panelassistant.android.assist.wakeword.WakeWordCatalog.BundledModels {
                override fun ids() = listOf("okay_nabu")
                override fun manifest(id: String) = wakeWordManifest("Okay Nabu", "okay_nabu.tflite")
                override fun model(file: String) = byteArrayOf(1)
            },
            importDir = wakeWordDir,
            accepts = { buffer, _ -> buffer.get(0) != REJECTED_BY_ENGINE },
        )
    }
    private var microphone = true
    private var wakeWordsChanged = 0

    private var supersededBackups: SupersededDatabaseBackups? = null

    private fun routes() = ControlPlaneRouteDependencies(
        playAudio = { true },
        installComponent = { _, _, _ -> true },
        installedComponentVersion = { null },
        buildBackup = { request, passphrase ->
            backupRequests += request to passphrase
            PanelBackup.Artifact(temporary.newFile("panel-backup.zip").apply { writeBytes(BACKUP) }, "zip").also { built = it }
        },
        streamableBackup = { streamable() },
        backupFileStem = { "test-panel" },
        supersededBackups = { supersededBackups },
        apkUpload = ApkUploadRouteDependencies(
            enabled = { true },
            rootAvailable = { false },
            confirmedSelfUpdate = { true },
            ownPackage = "own.panel",
            pending = pending,
            createStagingFile = { ApkUploadStaging.create(apkCache) },
            inspect = { staged ->
                beforeApkInspection(staged)
                UploadedApkIdentity("own.panel", String(staged.readBytes()), null)
            },
            startInstall = { claimed, progress ->
                if (installKeepsRunning) runningInstall = progress else try {
                    beforeApkInstall()
                    installed += claimed.file.readBytes()
                } finally {
                    InstallProgress.finish(progress, "installed")
                }
            },
            maxBytes = 64,
            receiveBody = { input, output, maxBytes -> BoundedStreams.copy(input, output, maxBytes) },
        ),
        wakeWords = { wakeWordCatalog.takeIf { microphone } },
        wakeWordsChanged = { wakeWordsChanged++ },
    )

    /** Ask for [model] as Panel Assistant does; the blob view serves [served] (the announced bytes by default). */
    private fun shareWakeWord(
        model: ByteArray,
        token: String,
        replaces: List<String>? = null,
        served: ByteArray = model,
    ): PanelAssistantManageReply? {
        this.served[token] = served
        return request(
            ControlPlaneSessionOps.WAKE_WORD_IMPORT,
            JSONObject().put("name", "hey_pickle.json").put("manifest", wakeWordManifest("Hey Pickle", "hey_pickle.tflite"))
                .put("blob", JSONObject().put("url", PanelAssistantBlobs.PATH + token).put("size", model.size).put("sha256", sha256(model)).put("type", "application/octet-stream"))
                .apply { replaces?.let { put("replaces", org.json.JSONArray(it)) } },
        )
    }

    private fun request(
        op: String,
        args: JSONObject,
    ): PanelAssistantManageReply? = runBlocking { ControlPlaneSessionOps.request(op, args, routes(), blobs) }

    private fun offer(bytes: ByteArray, token: String = "download-token-0001", sha: String = sha256(bytes), size: Long = bytes.size.toLong()) =
        JSONObject().put(
            "blob",
            JSONObject().put("url", PanelAssistantBlobs.PATH + token).put("size", size).put("sha256", sha)
                .put("type", "application/vnd.android.package-archive"),
        ).also { served[token] = bytes }

    private val boundary = EntityCatalogSchema.DATABASE_COMPATIBILITY

    private fun prepareReclaim(
        guardActive: () -> Boolean = { false },
        inspectRecovery: (File) -> DatabaseFileInspection? = ::inspectRealDatabase,
        syncDirectory: ((File) -> Boolean)? = null,
        directory: File = temporary.root,
        state: (File) -> SupersededDatabaseBackups.FileState? = ::fileState,
        newer: Int = boundary.maximumSchema + 1,
        unlink: (File) -> Int? = {
            Files.delete(it.toPath())
            null
        },
    ): File {
        val database = File(directory, "ha-paneld.db")
        writeDatabase(database, newer)
        writeDatabase(preMigrationBackupFile(database, boundary.maximumSchema), boundary.maximumSchema)
        val observe = { observeDatabaseCompatibility(database, inspectDatabase = ::inspectRealDatabase) }
        val producer = DatabaseRestoreTransaction(database, supersededFileState = ::fileState)
        reconcilePreOpen(database, boundary, observe(), restoreTransaction = producer)
        assertEquals(DatabaseRestoreOpenedReceipt.OrdinaryConsumed, producer.settleRestoredAfterOpen())
        supersededBackups = SupersededDatabaseBackups(
            target = database,
            unlink = unlink,
            syncDirectory = syncDirectory ?: { directory ->
                java.nio.channels.FileChannel.open(directory.toPath(), java.nio.file.StandardOpenOption.READ)
                    .use { it.force(true) }
                true
            },
            fileState = state,
            inspectRecovery = inspectRecovery,
            observe = observe,
            guardActive = guardActive,
            lease = DatabaseRestoreOpenLease(),
        )
        return supersededFile(database, newer)
    }

    private fun fileState(file: File): SupersededDatabaseBackups.FileState? = runCatching {
        val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,nlink,size", LinkOption.NOFOLLOW_LINKS)
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || attrs["nlink"] != 1) return null
        SupersededDatabaseBackups.FileState(
            (attrs.getValue("dev") as Number).toLong(),
            (attrs.getValue("ino") as Number).toLong(),
            file.lastModified(), 0L, file.length(),
        )
    }.getOrNull()

    private fun writeDatabase(file: File, schema: Int) {
        file.delete()
        DriverManager.getConnection("jdbc:sqlite:${file.path}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA user_version=$schema")
                statement.execute("CREATE TABLE app_state(value TEXT)")
                statement.execute("INSERT INTO app_state VALUES ('retained schema $schema')")
            }
        }
    }

    private fun inspectRealDatabase(file: File): DatabaseFileInspection? = runCatching {
        DriverManager.getConnection("jdbc:sqlite:${file.toURI()}?mode=ro&immutable=1").use { connection ->
            connection.createStatement().use { statement ->
                val schema = statement.executeQuery("PRAGMA user_version").use { cursor ->
                    check(cursor.next())
                    cursor.getInt(1)
                }
                val valid = statement.executeQuery("PRAGMA quick_check").use { cursor ->
                    cursor.next() && cursor.getString(1) == "ok" && !cursor.next()
                }
                DatabaseFileInspection(schema, valid)
            }
        }
    }.getOrNull()

    private fun rollbackFile(aside: File, schema: Int = boundary.maximumSchema): File =
        preMigrationBackupFile(aside.parentFile!!.resolve("ha-paneld.db"), schema)

    private fun reclaimRequest(op: String, args: JSONObject = JSONObject()): JSONObject = runBlocking {
        reclaimDatabaseBackup("backup_reclaim_$op", args, routes().supersededBackups(), blobs, authenticatedHa()) { it() }
            .result as JSONObject
    }

    @Test fun reclaimRefusalsUseContractCodesAndCarryTheirReason() = runBlocking {
        suspend fun refusal(op: String, args: JSONObject, backups: SupersededDatabaseBackups? = routes().supersededBackups()) =
            reclaimDatabaseBackup("backup_reclaim_$op", args, backups, blobs, authenticatedHa()) { it() }
        ManageReplyVectors.assertWire("command_result_manage_backup_store_unsupported", refusal("inventory", JSONObject(), backups = null))
        prepareReclaim()
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        ManageReplyVectors.assertWire("command_result_manage_backup_invalid_request", refusal("commit", JSONObject(exact.toString()).put("size", "1")))
        val other = JSONObject(exact.toString()).put("sha256", "0".repeat(64)).put("blob_token", "raw-db-upload-0009")
        ManageReplyVectors.assertWire("command_result_manage_backup_changed", refusal("read", other))
        val closed = reclaimDatabaseBackup("backup_reclaim_inventory", JSONObject(), routes().supersededBackups(), blobs, authenticatedHa()) { "session_closed" }
        ManageReplyVectors.assertWire("command_result_manage_backup_session_closed", closed)
    }

    @Test fun exactSupersededDatabaseCanBeOffloadedAndAnAcknowledgmentRetried() {
        val artifact = prepareReclaim()
        val bytes = artifact.readBytes()
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        val token = "raw-db-upload-0001"
        val receipt = reclaimRequest("read", JSONObject(exact.toString()).put("blob_token", token)).getJSONObject("blob")
        assertArrayEquals(bytes, received[token])
        assertEquals(sha256(bytes), receipt.getString("sha256"))
        assertTrue(artifact.isFile)

        val deleted = reclaimRequest("commit", exact)
        assertEquals("reclaimed", deleted.getString("status"))
        assertEquals(bytes.size.toLong(), deleted.getLong("bytes"))
        assertEquals("absent", reclaimRequest("commit", exact).getString("status"))
        val fallback = rollbackFile(artifact)
        assertTrue(fallback.delete())
        assertEquals("absent", reclaimRequest("commit", exact).getString("status"))
        val empty = reclaimRequest("inventory")
        assertEquals(0, empty.getJSONArray("artifacts").length())
        assertFalse(empty.has("reason"))
    }

    @Test fun reclaimKeepsAnIdenticalReplacementAndAnyArtifactStillRequiredLocally() {
        val artifact = prepareReclaim()
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        val journal = artifact.parentFile!!.resolve(".ha-paneld.db.restore.v1").apply { writeText("pending") }
        assertEquals("busy", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(journal.delete())
        val sidecar = File(artifact.path + "-wal").apply { writeText("retained") }
        assertEquals("ambiguous", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(sidecar.delete())
        val unknown = File(artifact.path + ".unrecognized").apply { writeText("retained") }
        assertEquals("ambiguous", reclaimRequest("inventory").getString("reason"))
        assertEquals("ambiguous", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(unknown.delete())
        val install = requireNotNull(InstallProgress.start("App update"))
        try {
            assertEquals("busy", reclaimRequest("commit", exact).getString("reason"))
        } finally {
            InstallProgress.finish(install, "Completed")
        }
        assertTrue(rollbackFile(artifact).delete())
        assertEquals("local-recovery-required", reclaimRequest("commit", exact).getString("reason"))
        val replacement = temporary.newFile("replacement").apply { writeBytes(artifact.readBytes()) }
        Files.move(replacement.toPath(), artifact.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals("changed", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(artifact.isFile)
    }

    @Test fun reclaimChecksForNewGuardEvidenceAtRemoval() {
        var checksUntilGuard = Int.MAX_VALUE
        val artifact = prepareReclaim(guardActive = { --checksUntilGuard == 0 })
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)

        checksUntilGuard = 2
        val result = reclaimRequest("commit", exact)
        assertTrue("New Guard evidence must preserve the local backup", artifact.isFile)
        assertEquals("busy", result.optString("reason"))
    }

    @Test fun reclaimChecksTheFileGenerationAgainAtRemoval() {
        lateinit var artifact: File
        var checksUntilReplacement = Int.MAX_VALUE
        val replacement = temporary.newFile("replacement-at-removal")
        artifact = prepareReclaim(guardActive = {
            if (--checksUntilReplacement == 0) {
                Files.move(replacement.toPath(), artifact.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            false
        })
        replacement.writeBytes(artifact.readBytes())
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)

        checksUntilReplacement = 2
        val result = reclaimRequest("commit", exact)
        assertTrue("The replacement must survive the stale reclaim request", artifact.isFile)
        assertEquals("changed", result.optString("reason"))
    }

    @Test fun reclaimRequiresTheNewestCompatibleRollbackCopy() {
        val artifact = prepareReclaim()
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        val newest = rollbackFile(artifact)
        val original = newest.readBytes()
        writeDatabase(rollbackFile(artifact, boundary.maximumSchema - 1), boundary.maximumSchema - 1)

        newest.writeText("corrupt")
        val result = reclaimRequest("commit", exact)
        assertTrue("A corrupt newest rollback must preserve the superseded backup", artifact.isFile)
        assertEquals("local-recovery-required", result.optString("reason"))
        assertTrue(newest.delete())
        writeDatabase(newest, boundary.maximumSchema - 1)
        assertEquals("local-recovery-required", reclaimRequest("commit", exact).getString("reason"))

        assertTrue(newest.delete())
        assertTrue(rollbackFile(artifact, boundary.maximumSchema - 1).delete())
        writeDatabase(rollbackFile(artifact, boundary.minimumSchema - 1), boundary.minimumSchema - 1)
        assertEquals("local-recovery-required", reclaimRequest("inventory").getString("reason"))
        assertEquals("local-recovery-required", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(artifact.isFile)
        newest.writeBytes(original)
        assertEquals("reclaimed", reclaimRequest("commit", exact).getString("status"))
    }

    @Test fun reclaimPreservesAnUnstampedOrAmbiguousSupersededImage() {
        val artifact = prepareReclaim()
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        val other = supersededFile(artifact.parentFile!!.resolve("ha-paneld.db"), boundary.maximumSchema + 2)
        writeDatabase(other, boundary.maximumSchema + 2)
        assertEquals("ambiguous", reclaimRequest("inventory").getString("reason"))
        assertEquals("ambiguous", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(other.isFile)
        assertTrue(artifact.isFile)
        assertTrue(other.delete())

        val proof = artifact.parentFile!!.resolve(".ha-paneld.db.superseded-reclaim.v1")
        assertTrue(proof.delete())
        assertEquals("ambiguous", reclaimRequest("inventory").getString("reason"))
        assertEquals("retained", reclaimRequest("commit", exact).getString("status"))
        assertTrue(artifact.isFile)
    }

    @Test fun aRollbackFromAnotherVersionReplacesTheCopyOfferedToHomeAssistant() {
        val first = prepareReclaim()
        val offered = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        assertTrue(first.isFile)

        val second = prepareReclaim(newer = boundary.maximumSchema + 2)
        assertFalse("only the newest copy stays on the panel", first.exists())
        val answer = reclaimRequest("commit", offered)
        assertEquals("the integration settles this and asks again", "retained changed 0",
            "${answer.getString("status")} ${answer.getString("reason")} ${answer.getLong("bytes")}")
        val replacement = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        assertEquals(sha256(second.readBytes()), replacement.getString("sha256"))
        assertEquals("reclaimed", reclaimRequest("commit", replacement).getString("status"))
        assertFalse(second.exists())
    }

    @Test fun reclaimRetriesDirectorySyncBeforeAcknowledgingAbsence() {
        var synced = false
        var syncAttempts = 0
        val artifact = prepareReclaim(syncDirectory = {
            syncAttempts++
            synced
        })
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)

        assertEquals("retained", reclaimRequest("commit", exact).getString("status"))
        assertFalse(artifact.exists())
        assertEquals("retained", reclaimRequest("commit", exact).getString("status"))
        assertEquals(2, syncAttempts)
        synced = true
        assertEquals("absent", reclaimRequest("commit", exact).getString("status"))
        assertEquals(3, syncAttempts)
    }

    @Test fun reclaimSessionCannotRemoveAfterCloseOrExpiry() = runBlocking {
        lateinit var requests: PanelAssistantManagementRequests
        var now = 0L
        var expire = true
        val attempted = kotlinx.coroutines.channels.Channel<Unit>(1)
        val artifact = prepareReclaim(inspectRecovery = { recovery ->
            if (expire) now = 101L else requests.close()
            inspectRealDatabase(recovery)
        })
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        val management = PanelAssistantManagement.of(
            read = { error("unexpected snapshot") },
            write = { _, _ -> error("unexpected settings") },
            reclaim = { op, args, authenticated, admit ->
                try {
                    reclaimDatabaseBackup(op, args, routes().supersededBackups(), blobs, authenticated, admit)
                } finally {
                    attempted.trySend(Unit)
                }
            },
        )
        requests = PanelAssistantManagementRequests(
            this, management, PanelAssistantSession(5, "session", listOf("management"), "1"), { now },
            reclaimSession = authenticatedHa(),
        )
        try {
            requests.onRequest(PanelAssistantSessionEvent.Manage("expired", "session", "backup_reclaim_commit", null, 100L, exact))
            kotlinx.coroutines.withTimeout(5_000L) { attempted.receive() }
            val answer = kotlinx.coroutines.withTimeout(5_000L) {
                while (true) {
                    val next = requests.next(1)
                    if (next != null) return@withTimeout JSONObject(next)
                    requests.wake.receive()
                }
                error("unreachable")
            }
            assertEquals("expired", answer.getJSONObject("result").getString("reason"))
            assertTrue(artifact.isFile)

            expire = false
            requests.onRequest(PanelAssistantSessionEvent.Manage("closed", "session", "backup_reclaim_commit", null, 100L, exact))
            kotlinx.coroutines.withTimeout(5_000L) { attempted.receive() }
            assertNull(requests.next(1))
            assertTrue(artifact.isFile)
        } finally {
            requests.close()
        }
    }

    @Test fun pendingReclaimCannotUnlinkAfterAnyManagingOwnerRetirement() = runBlocking {
        val cases = listOf("live", "unpair", "HA replacement", "owner retirement", "replaceDemand",
            "service stop", "process boundary", "unpair then re-pair")
        for (trigger in cases) {
            var beforeRemoval: () -> Unit = {}
            val artifact = prepareReclaim(
                directory = temporary.newFolder(),
                inspectRecovery = { recovery ->
                    beforeRemoval()
                    inspectRealDatabase(recovery)
                },
            )
            val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
            val original = authenticatedHa()
            val config = reclaimConfig(original)
            val teardown = ServiceTeardownBoundary()
            val initial = requireNotNull(config.panelAssistantTransportDemand(reclaimIdentity))
            val socket = ReclaimSocket()
            val scheduler = TestCoroutineScheduler()
            val completed = CompletableDeferred<PanelAssistantManageReply>()
            val owner = PanelAssistantTransportOwner(
                scope = this,
                auth = { original.copy(owner = initial.credential) },
                connector = { _, _ -> socket },
                management = reclaimManagement(blobs) { completed.complete(it) },
                withReclaimBinding = { demand, action -> config.withBackupReclaimOwner(teardown, demand, action) },
                workerDispatcher = StandardTestDispatcher(scheduler),
                log = {},
                observeForHello = { true },
            )
            val pendingReached = CompletableDeferred<Unit>()
            beforeRemoval = {
                when (trigger) {
                    "unpair" -> check(config.setHaConnection("", ""))
                    "HA replacement" -> check(config.setHaConnection("https://replacement.example", "replacement"))
                    "owner retirement" -> owner.close()
                    "replaceDemand" -> owner.replaceDemand(initial.copy(routeEpoch = initial.routeEpoch + 1))
                    "service stop" -> teardown.markStopping()
                    "process boundary" -> check(teardown.requestExplicitBoundary())
                    "unpair then re-pair" -> {
                        check(config.setHaConnection("", ""))
                        check(config.setHaConnection(original.baseUrl, original.accessToken))
                    }
                }
                pendingReached.complete(Unit)
            }
            try {
                owner.replaceDemand(initial)
                scheduler.runCurrent()
                assertEquals(trigger, PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
                socket.manage("backup_reclaim_commit", exact)
                scheduler.runCurrent()
                val reply = withTimeout(5_000) { completed.await() }.result as JSONObject
                assertTrue("$trigger reached the final rollback inspection", pendingReached.isCompleted)
                assertFalse("$trigger still has its socket awaiting teardown", socket.closed)
                assertEquals("$trigger local SQLite", trigger != "live", artifact.isFile)
                assertEquals(trigger, if (trigger == "live") "reclaimed" else "retained", reply.getString("status"))
                if (trigger != "live") assertEquals(trigger, "session_closed", reply.getString("reason"))
            } finally {
                owner.close()
                scheduler.runCurrent()
            }
        }
    }

    @Test fun rawReclaimReadStaysOnTheAcceptedOwnerAndAbandonsAReadPendingDuringReplacement() = runBlocking {
        val original = authenticatedHa().copy(accessToken = "socket-token")
        val replacement = HaApiSession("http://127.0.0.1:1", "replacement-token")
        val config = reclaimConfig(original, refreshToken = "refresh-token")
        val initial = requireNotNull(config.panelAssistantTransportDemand(reclaimIdentity))
        val serviceBoundary = ServiceTeardownBoundary()
        val socket = ReclaimSocket()
        val scheduler = TestCoroutineScheduler()
        val replies = Channel<PanelAssistantManageReply>(Channel.UNLIMITED)
        var afterOpening = {}
        val artifact = prepareReclaim(state = { file ->
            afterOpening()
            fileState(file)
        })
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        var globalResolutions = 0
        var globalSession = authenticatedHa().copy(owner = initial.credential)
        val destinations = mutableListOf<String>()
        val movingBlobs = PanelAssistantBlobs(
            auth = { globalResolutions++; globalSession },
            openConnection = { url ->
                destinations += url.authority
                url.openConnection() as java.net.HttpURLConnection
            },
        )
        val owner = PanelAssistantTransportOwner(
            scope = this,
            auth = { original.copy(owner = initial.credential) },
            connector = { _, _ -> socket },
            management = reclaimManagement(movingBlobs) { replies.trySend(it).getOrThrow() },
            withReclaimBinding = { demand, action -> config.withBackupReclaimOwner(serviceBoundary, demand, action) },
            workerDispatcher = StandardTestDispatcher(scheduler),
            log = {},
            observeForHello = { true },
        )
        try {
            owner.replaceDemand(initial)
            scheduler.runCurrent()
            val liveToken = "raw-owner-live-0001"
            socket.manage("backup_reclaim_read", JSONObject(exact.toString()).put("blob_token", liveToken))
            scheduler.runCurrent()
            assertEquals("applied", withTimeout(5_000) { replies.receive() }.outcome)
            assertArrayEquals(artifact.readBytes(), received[liveToken])

            globalSession = replacement.copy(owner = initial.credential)
            val wrongRouteToken = "raw-wrong-route-0002"
            socket.manage("backup_reclaim_read", JSONObject(exact.toString()).put("blob_token", wrongRouteToken))
            scheduler.runCurrent()
            ManageReplyVectors.assertWire("command_result_manage_backup_blob_unavailable", withTimeout(5_000) { replies.receive() })
            assertEquals(listOf("127.0.0.1:${homeAssistant.address.port}"), destinations)

            val replacedToken = "raw-owner-late-0003"
            val pendingReached = CompletableDeferred<Unit>()
            afterOpening = {
                if (!pendingReached.isCompleted) {
                    check(config.setHaConnection(replacement.baseUrl, replacement.accessToken))
                    pendingReached.complete(Unit)
                }
            }
            socket.manage("backup_reclaim_read", JSONObject(exact.toString()).put("blob_token", replacedToken))
            scheduler.runCurrent()
            val refused = withTimeout(5_000) { replies.receive() }
            assertTrue(pendingReached.isCompleted)
            assertFalse(socket.closed)
            ManageReplyVectors.assertWire("command_result_manage_backup_session_closed", refused)
            assertEquals("a retired read never resolves a carrier", 2, globalResolutions)
            assertEquals(listOf("127.0.0.1:${homeAssistant.address.port}"), destinations)
            assertNull(received[replacedToken])
            assertTrue(artifact.isFile)
        } finally {
            owner.close()
            scheduler.runCurrent()
        }
    }

    private val reclaimIdentity = PanelAssistantHelloIdentity(
        did = "00000000000000000000000000000001", appVersion = "1.1.0", appVersionCode = 1, httpPort = 8765,
    )

    private fun reclaimConfig(authenticated: HaApiSession, refreshToken: String = "") = Config(fakePreferences(mapOf(
        "ha_url" to authenticated.baseUrl,
        "ha_token" to requireNotNull(authenticated.accessToken),
        "ha_refresh_token" to refreshToken,
    )).instance)

    private fun reclaimManagement(carrier: PanelAssistantBlobs, completed: (PanelAssistantManageReply) -> Unit) =
        PanelAssistantManagement.of(
            read = { error("unexpected snapshot") },
            write = { _, _ -> error("unexpected settings") },
            reclaim = { op, args, authenticated, admit ->
                reclaimDatabaseBackup(op, args, routes().supersededBackups(), carrier, authenticated, admit).also(completed)
            },
        )

    private class ReclaimSocket : PanelAssistantTransportConnection {
        private val inbound = Channel<String>(Channel.UNLIMITED)
        private var command = 0
        var closed = false
            private set
        var pings = 0
            private set

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            val type = frame.getString("type")
            if (type == "ping") pings++
            val response = JSONObject().put("type", "result").put("id", frame.getLong("id")).put("success", true)
            if (type == "panel_assistant/hello") {
                response.put("result", JSONObject()
                    .put("protocol", 5).put("session", "reclaim-session")
                    .put("capabilities", org.json.JSONArray(listOf("management")))
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", org.json.JSONArray())))
            }
            inbound.send(response.toString())
        }

        override suspend fun receive(timeoutMs: Long): String? = inbound.receive()

        override suspend fun close() {
            closed = true
            inbound.close()
        }

        fun manage(op: String, args: JSONObject) {
            val event = JSONObject()
                .put("kind", "manage").put("command_id", "reclaim-${++command}").put("session", "reclaim-session")
                .put("op", op).put("deadline_ms", 10_000).put("args", args)
            inbound.trySend(JSONObject().put("id", 1).put("type", "event").put("event", event).toString()).getOrThrow()
        }
    }

    /** The panel on its second address, with the preferred one answering again at every check. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private inner class ReturnToPreferred(scope: kotlinx.coroutines.CoroutineScope) : AutoCloseable {
        private val scheduler = TestCoroutineScheduler()
        private val demand = requireNotNull(reclaimConfig(authenticatedHa()).panelAssistantTransportDemand(reclaimIdentity))
        private val replies = Channel<PanelAssistantManageReply>(Channel.UNLIMITED)
        private val transferring = java.util.concurrent.Semaphore(0)
        private val transferAllowed = java.util.concurrent.Semaphore(0)
        val socket = ReclaimSocket()
        private var checks = 0
        private var moves = 0
        var addressAnswers: suspend () -> Unit = {}
        private val owner = PanelAssistantTransportOwner(
            scope = scope,
            auth = { authenticatedHa().copy(owner = demand.credential) },
            connector = { _, _ -> if (socket.closed) awaitCancellation() else socket },
            management = PanelAssistantManagement.of(
                read = { error("unexpected snapshot") },
                write = { _, _ -> error("unexpected settings") },
                serve = { op, args -> ControlPlaneSessionOps.request(op, args, routes(), blobs).also { replies.send(checkNotNull(it)) } },
            ),
            monotonicMillis = { scheduler.currentTime },
            workerDispatcher = StandardTestDispatcher(scheduler),
            log = {},
            observeForHello = { true },
            operationRunning = { ControlPlaneSessionOps.operationRunning(pending) },
            checkPreferred = { checks++; addressAnswers(); { moves++; true } },
        )

        init {
            beforeTransfer = {
                transferring.release()
                check(transferAllowed.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)) { "the transfer was never let go" }
            }
            owner.replaceDemand(demand)
            scheduler.runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        }

        fun manage(op: String, args: JSONObject) {
            socket.manage(op, args)
            scheduler.runCurrent()
        }

        /** Until the stand-in Home Assistant holds the request's bytes. */
        suspend fun awaitTransfer() = withTimeout(5_000) { while (!transferring.tryAcquire()) delay(5) }

        suspend fun finishTransfer(): PanelAssistantManageReply {
            transferAllowed.release()
            return reply()
        }

        suspend fun reply(): PanelAssistantManageReply = withTimeout(5_000) { replies.receive() }

        /** The panel's next look at the preferred address, with its ping. */
        fun nextCheck() = pass(30_000)

        fun pass(ms: Long) {
            scheduler.advanceTimeBy(ms)
            scheduler.runCurrent()
        }

        /** Several checks pass, and the session answers pings on its present address. */
        fun assertStays(during: String) {
            val checked = checks
            repeat(3) {
                val pings = socket.pings
                nextCheck()
                assertFalse("$during: the session stays", socket.closed)
                assertEquals("$during: the session is still used", pings + 1, socket.pings)
            }
            assertEquals("$during: the preferred address is not asked", checked, checks)
            assertEquals("$during: no move is recorded", 0, moves)
        }

        fun assertMoves(after: String) {
            nextCheck()
            assertEquals(after, 1, moves)
            assertTrue("$after: the panel moves back", socket.closed)
        }

        override fun close() {
            transferAllowed.release()
            runningInstall?.let { InstallProgress.finish(it, "ended") }
            owner.close()
            scheduler.runCurrent()
        }
    }

    @Test fun theReturnToThePreferredAddressWaitsForABackup() = runBlocking {
        streamable = { PanelBackupBuilder.Streamable("a".repeat(64), false) { out -> out.use { it.write(BACKUP) } } }
        ReturnToPreferred(this).use { panel ->
            panel.manage(
                "backup",
                JSONObject().put("allow_plaintext", "1").put("include_companion", "false").put("blob_token", "upload-token-00001"),
            )
            panel.awaitTransfer()
            panel.assertStays("backup")
            assertEquals("applied", panel.finishTransfer().outcome)
            assertArrayEquals(BACKUP, received.getValue("upload-token-00001"))
            panel.assertMoves("after the backup")
        }
    }

    @Test fun theReturnToThePreferredAddressWaitsForAStagedInstall() = runBlocking {
        installKeepsRunning = true
        ReturnToPreferred(this).use { panel ->
            panel.manage("install.apk", offer("1.0.1".toByteArray()))
            panel.awaitTransfer()
            panel.assertStays("upload arriving")
            assertEquals("applied", panel.finishTransfer().outcome)
            panel.assertStays("upload staged")
            panel.manage("install.apk.commit", JSONObject().put("token", "upload-token"))
            assertEquals("applied", panel.reply().outcome)
            panel.assertStays("install running")
            InstallProgress.finish(requireNotNull(runningInstall), "failed")
            panel.assertMoves("after the install")
        }
    }

    @Test fun thePanelStillReturnsAfterAFailedTransferOrAnInstallNobodyStarts() = runBlocking {
        ReturnToPreferred(this).use { panel ->
            panel.manage("install.apk", offer("1.0.1".toByteArray(), sha = "0".repeat(64)))
            panel.awaitTransfer()
            panel.assertStays("upload arriving")
            assertEquals("blob-mismatch", panel.finishTransfer().body?.getString("error"))
            panel.assertMoves("after the failed upload")
        }
        ReturnToPreferred(this).use { panel ->
            panel.manage("install.apk", offer("1.0.1".toByteArray()))
            panel.awaitTransfer()
            assertEquals("applied", panel.finishTransfer().outcome)
            panel.assertStays("upload staged")
            uploadClock = 10 * 60_000L
            panel.assertMoves("after the staged upload expired")
        }
    }

    @Test fun anUploadThatStartsWhileThePreferredAddressIsAskedKeepsTheSession() = runBlocking {
        ReturnToPreferred(this).use { panel ->
            val answer = CompletableDeferred<Unit>()
            panel.addressAnswers = { answer.await() }
            panel.pass(29_999)
            // Received, not started: its worker has not run yet when the check begins.
            panel.manage("install.apk", offer("1.0.1".toByteArray()))
            panel.pass(1)
            panel.awaitTransfer()
            answer.complete(Unit)
            panel.pass(0)
            panel.assertStays("upload begun during the check")
            assertEquals("applied", panel.finishTransfer().outcome)
            uploadClock = 10 * 60_000L
            panel.assertMoves("after the upload")
        }
    }

    @Test fun theReturnToThePreferredAddressWaitsForAnUploadThroughTheSidebar() = runBlocking {
        ReturnToPreferred(this).use { panel ->
            // The sidebar's own route takes the slot this way, outside Panel Assistant's named requests.
            val arriving = pending.begin() as PendingUploadStore.BeginResult.Granted
            panel.assertStays("sidebar upload arriving")
            pending.abort(arriving.lease)
            panel.assertMoves("after the sidebar upload ended")
        }
    }

    @Test fun aBrowserThatStallsItsBackupDownloadDoesNotKeepThePanelOnItsSecondAddress() = runBlocking {
        ReturnToPreferred(this).use { panel ->
            requireNotNull(BackupDeliveryGate.acquire()).use { panel.assertMoves("beside a browser's download") }
        }
    }

    @Test fun reclaimReportsAReadOnlyFilesystemOnlyForTheExactArtifact() {
        val artifact = prepareReclaim { android.system.OsConstants.EROFS }
        val exact = reclaimRequest("inventory").getJSONArray("artifacts").getJSONObject(0)
        val changed = JSONObject(exact.toString()).put("sha256", "0".repeat(64))
        assertEquals("changed", reclaimRequest("commit", changed).getString("reason"))
        assertEquals("read-only-storage", reclaimRequest("commit", exact).getString("reason"))
        assertTrue(artifact.isFile)
    }

    @Test fun aCommitOverTheAuthenticatedSessionInstallsTheStagedBytes() {
        val apk = "1.0.1".toByteArray()
        val staged = request("install.apk", offer(apk))!!
        assertEquals("applied", staged.outcome)
        // The body the HTTP upload route answers, so Panel Assistant checks the same package, version and signer.
        assertEquals(
            JSONObject("""{"ok":true,"token":"upload-token","package":"own.panel","version":"1.0.1","signer":"unsigned"}""").fields(),
            staged.body!!.fields(),
        )
        assertEquals(listOf("GET download-token-0001 Bearer panel-token"), requests)

        val committed = request("install.apk.commit", JSONObject().put("token", "upload-token"))!!
        val attemptId = JSONObject(InstallProgress.json()).optString("attempt_id")
        assertEquals(
            "applied" to mapOf("status" to "started", "attempt_id" to attemptId),
            committed.outcome to committed.body!!.fields(),
        )
        assertArrayEquals(apk, installed.single())
        assertNull(pending.peek("upload-token"))
    }

    @Test fun sameArtifactRetrySurvivesAClockStepDuringReceiveStageAndInstall() {
        val apk = "1.0.1".toByteArray()
        val installedApk = temporary.newFile("base.apk").apply { writeBytes(apk) }
        val previousUpload = File(apkCache, "apk-upload-0123456789abcdef0123456789abcdef-123.apk").apply {
            writeBytes(apk)
            assertTrue(setLastModified(996_000L))
        }
        val processBoundary = 1_000_000L
        var wallTime = processBoundary
        val rule = appOwnedDisposableFileRules(apkCache, temporary.root, installedApk = installedApk) { true }
            .single { it.dataClass == DisposableDataClass.DOWNLOADS }
        val sweep = DisposableFileSweeper(processBoundary, nowMillis = { wallTime })
        beforeApkInspection = { received ->
            // The sweep sampled its boundary before the upload finished receiving after a clock step.
            wallTime = 997_000L
            assertTrue(received.setLastModified(wallTime))
            sweep.sweep(rule)
            assertFalse(previousUpload.exists())
        }
        beforeApkInstall = {
            wallTime += 7_200_000L
            sweep.sweep(rule)
        }

        val staged = request("install.apk", offer(apk))!!
        assertEquals("applied", staged.outcome)
        sweep.sweep(rule)
        val committed = request("install.apk.commit", JSONObject().put("token", staged.body!!.getString("token")))!!
        val attemptId = JSONObject(InstallProgress.json()).optString("attempt_id")
        assertEquals(
            "applied" to mapOf("status" to "started", "attempt_id" to attemptId),
            committed.outcome to committed.body!!.fields(),
        )
        assertArrayEquals(apk, installed.single())
    }

    @Test fun bytesThatAreNotTheAnnouncedOnesAreRefusedAndStageNothing() {
        val apk = "1.0.1".toByteArray()
        val tampered = request("install.apk", offer(apk, sha = sha256("other".toByteArray())))!!
        assertEquals(listOf("refused", "invalid_value", "blob-mismatch"), listOf(tampered.outcome, tampered.code, tampered.body?.optString("error")))
        val longer = request("install.apk", offer(apk, token = "download-token-0002", size = 3))!!
        assertEquals("blob-mismatch", longer.body?.optString("error"))
        assertNull(pending.pendingSummary())

        // The single staging slot was released: an honest pull still stages.
        assertEquals("applied", request("install.apk", offer(apk, token = "download-token-0003"))!!.outcome)
    }

    @Test fun aDiskThatFillsDuringASessionDownloadIsNotBlamedOnHomeAssistant() {
        fun answered(errno: Int, op: String, args: JSONObject): Pair<String?, String?> {
            val failing = PanelAssistantBlobs({ authenticatedHa() }) { url ->
                object : java.net.HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun usingProxy() = false
                    override fun disconnect() = Unit
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() = object : java.io.InputStream() {
                        override fun read(): Int = throw io.panelassistant.android.util.failedWrite(errno)
                        override fun read(b: ByteArray, off: Int, len: Int): Int = read()
                    }
                }
            }
            val reply = runBlocking { ControlPlaneSessionOps.request(op, args, routes(), failing) }
            return reply?.outcome to reply?.body?.optString("error")
        }
        val apk = offer("1.0.1".toByteArray())
        val model = offer(byteArrayOf(7)).put("name", "hey_pickle").put("manifest", wakeWordManifest("Hey Pickle", "hey_pickle.tflite"))
        for ((op, args) in listOf("install.apk" to apk, ControlPlaneSessionOps.WAKE_WORD_IMPORT to model)) {
            val full = answered(io.panelassistant.android.util.DISK_FULL_ERRNO, op, args)
            assertEquals(op, "insufficient-storage", full.second)
            assertEquals(op, "blob-unavailable", answered(io.panelassistant.android.util.OTHER_ERRNO, op, args).second)
        }
        assertNull(pending.pendingSummary())
    }

    @Test fun aReferenceOutsideThePanelsOwnBlobViewIsRefusedBeforeAnyConnection() {
        for (url in listOf("/api/other/download-token-0001", "http://elsewhere.example/api/panel_assistant/blob/download-token-0001", PanelAssistantBlobs.PATH + "short")) {
            val reply = request(
                "install.apk",
                JSONObject().put("blob", JSONObject().put("url", url).put("size", 5).put("sha256", sha256("1.0.1".toByteArray()))),
            )!!
            assertEquals(listOf("refused", "invalid-request"), listOf(reply.outcome, reply.body?.optString("error")))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun aBackupWithAPassphraseIsBuiltAsTheHttpOneAndUploadedWithItsReference() {
        val reply = request(
            "backup",
            JSONObject().put("passphrase", "pass phrase").put("include_companion", "false").put("blob_token", "upload-token-00001"),
        )!!
        assertEquals("applied", reply.outcome)
        val blob = reply.body!!.getJSONObject("blob")
        assertEquals(
            listOf(PanelAssistantBlobs.PATH + "upload-token-00001", BACKUP.size.toLong(), sha256(BACKUP)),
            listOf(blob.getString("url"), blob.getLong("size"), blob.getString("sha256")),
        )
        assertArrayEquals(BACKUP, received.getValue("upload-token-00001"))
        assertEquals(listOf(CompanionBackupRequest.EXCLUDED to "pass phrase"), backupRequests)
        // The archive was released once uploaded, and the operation lane is free again.
        assertFalse(built!!.file.exists())
        InstallProgress.start("probe")!!.also { InstallProgress.finish(it, "released") }
    }

    @Test fun aSessionBackupKeepsTheInterruptedRestoreReported() {
        val panel = fixture()
        val journal = RestoreJournal { panel.directory }
        journal.begin()
        journal.configSaved()
        assertTrue(journal.reportInterrupted())
        try {
            val reply = request(
                "backup",
                JSONObject().put("passphrase", "pass phrase").put("include_companion", "false").put("blob_token", "upload-token-00001"),
            )!!
            assertEquals("applied", reply.outcome)
            assertArrayEquals(BACKUP, received.getValue("upload-token-00001"))
            testApplication {
                application { panel.mount(this) }
                val status = JSONObject(client.get("/api/v1/install/status").bodyAsText())
                assertFalse(status.getBoolean("running"))
                assertEquals("Backup", status.getString("component"))
                assertTrue(status.toString(), status.optBoolean("restore_interrupted"))
            }
            assertTrue(journal.reportInterrupted())
            val restoredStatus = JSONObject(InstallProgress.json())
            assertEquals("partial", restoredStatus.getJSONObject("result").getString("status"))
            assertTrue(restoredStatus.getJSONObject("result").optBoolean("interrupted"))
        } finally {
            journal.end()
            InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
        }
    }

    @Test fun anAutomaticSessionBackupWaitsForAnInterruptedRestoreToBeCompleted() {
        val directory = fixture().directory
        val journal = RestoreJournal { directory }
        var captures = 0
        streamable = {
            captures++
            PanelBackupBuilder.Streamable("a".repeat(64), false) { out -> out.use { it.write(BACKUP) } }
        }
        val args = JSONObject().put("allow_plaintext", "1").put("include_companion", "false")
            .put("blob_token", "upload-token-00001")
        try {
            val unavailableDirectory = directory.resolve("not-a-directory").apply { writeText("") }
            assertFalse(RestoreJournal { unavailableDirectory }.reportInterrupted())
            val unavailable = request("backup.automatic", args)
            assertEquals("refused", unavailable?.outcome)
            assertEquals("restore-custody-unavailable", unavailable?.body?.optString("error"))
            assertEquals(0, captures)
            assertTrue(requests.isEmpty())

            journal.begin()
            journal.configSaved()
            assertTrue(journal.reportInterrupted())
            val refused = request("backup.automatic", args)
            assertEquals("refused", refused?.outcome)
            assertEquals("restore-interrupted", refused?.body?.optString("error"))
            assertEquals(0, captures)
            assertTrue(requests.isEmpty())

            journal.end()
            InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "completed", clearsInterruptedRestore = true)
            val accepted = request("backup.automatic", args)
            assertEquals("applied", accepted?.outcome)
            assertEquals(1, captures)
            assertArrayEquals(BACKUP, received.getValue("upload-token-00001"))
        } finally {
            journal.end()
            InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
        }
    }

    @Test fun panelAssistantsBackupIsStreamedFromMemoryWithNoStagingFileAndNoSpaceReservation() {
        val fixture = fixture()
        val cache = fixture.directory
        wakeWordCatalog.import("hey_pickle", wakeWordManifest("Hey Pickle", "hey_pickle.tflite").toByteArray(), byteArrayOf(7, 7, 7))
        val rows = listOf(io.panelassistant.android.persistence.ConfigVault.StateRow("controller-state", "volume", "string", "50", 1))
        fixture.values["friendly_name"] = "Kitchen"
        fun builder(cacheDir: java.io.File) = fixture.backupBuilder(
            wakeWordCatalog,
            calibrations = object : io.panelassistant.android.persistence.ProximityCalibrationCustody {
                override fun export() = emptyList<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>()
                override fun restore(rows: List<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>): Nothing =
                    error("Session backup must not restore calibration")
            },
            exportState = { rows },
            cacheDir = cacheDir,
            // The archive carries the live reading; the fingerprint, like the status's, the persisted setting.
            configLiveValues = { mapOf("network_adb" to "true") },
        ) { spec, live ->
            effectiveSettingValue(fixture.config, spec, live)
        }
        val full = object : java.io.File(cache.path) { override fun getUsableSpace() = 0L }
        val starved = builder(full)
        // The staged archive this panel cannot hold room for.
        assertEquals(
            "Insufficient storage to stage a backup safely",
            runCatching { starved.build(CompanionBackupRequest.EXCLUDED, "") }.exceptionOrNull()?.message,
        )
        streamable = { starved.streamable() }
        fun cacheFiles() = cache.walkTopDown().map { it.relativeTo(cache).path }.toSortedSet()
        val before = cacheFiles()

        val reply = request(
            "backup",
            JSONObject().put("allow_plaintext", "1").put("include_companion", "false").put("blob_token", "upload-token-00001"),
        )!!

        assertEquals("applied", reply.outcome)
        assertEquals("no file was staged in the cache", before, cacheFiles())
        assertTrue("the staged builder is not used", backupRequests.isEmpty())
        val bytes = received.getValue("upload-token-00001")
        val blob = reply.body!!.getJSONObject("blob")
        assertEquals(listOf(bytes.size.toLong(), sha256(bytes)), listOf(blob.getLong("size"), blob.getString("sha256")))
        builder(cache).build(CompanionBackupRequest.EXCLUDED, "").use { staged ->
            assertEquals(entries(staged.file.readBytes()), entries(bytes))
        }
        assertEquals("true", JSONObject(entries(bytes).getValue(PanelBackup.MANIFEST_ENTRY)).getJSONObject("config").getString("network_adb"))
        assertEquals(builder(cache).fingerprint(BackupFingerprint.Memo()), reply.body!!.getString("fingerprint"))
        InstallProgress.start("probe")!!.also { InstallProgress.finish(it, "released") }
    }

    @Test fun aStreamedBackupThatFailsPartWayIsAbandonedAndNeverLandsAsWhole() {
        streamable = {
            PanelBackupBuilder.Streamable("0".repeat(64), stateUnavailable = false) { output ->
                output.write(ByteArray(256 * 1024))
                output.flush()
                throw io.panelassistant.android.util.ByteLimitExceeded(MAX_RESTORE_BYTES)
            }
        }
        val reply = request(
            "backup",
            JSONObject().put("allow_plaintext", "1").put("include_companion", "false").put("blob_token", "upload-token-00001"),
        )!!
        assertEquals(listOf("refused", "invalid_value", "companion-backup-too-large"), listOf(reply.outcome, reply.code, reply.body?.optString("error")))
        // Home Assistant saw the upload start, and never received it as complete.
        waitFor { requests.isNotEmpty() }
        Thread.sleep(200)
        assertFalse(received.containsKey("upload-token-00001"))
        InstallProgress.start("probe")!!.also { InstallProgress.finish(it, "released") }
    }

    @Test fun aBackupHomeAssistantDidNotReceiveIntactIsNotReportedAsLanded() {
        receiptOverride = """{"size":1,"sha256":"${sha256(byteArrayOf(9))}"}"""
        val staged = request(
            "backup",
            JSONObject().put("passphrase", "pass phrase").put("include_companion", "false").put("blob_token", "upload-token-00001"),
        )!!
        assertEquals(listOf("refused", "blob-unavailable"), listOf(staged.outcome, staged.body?.optString("error")))
        assertFalse(built!!.file.exists())

        streamable = { PanelBackupBuilder.Streamable("0".repeat(64), stateUnavailable = false) { it.use { out -> out.write(BACKUP) } } }
        val streamed = request(
            "backup",
            JSONObject().put("allow_plaintext", "1").put("include_companion", "false").put("blob_token", "upload-token-00002"),
        )!!
        assertEquals(listOf("refused", "blob-unavailable"), listOf(streamed.outcome, streamed.body?.optString("error")))
    }

    @Test fun aBackupKeepsTheHttpRequestRules() {
        val unacknowledged = request("backup", JSONObject().put("include_companion", "false").put("blob_token", "upload-token-00001"))!!
        assertEquals("passphrase-required", unacknowledged.body?.optString("error"))
        assertTrue(backupRequests.isEmpty())
        assertTrue(received.isEmpty())
    }

    @Test fun aSharedWakeWordIsFetchedCheckedAgainstItsDigestAndBecomesSelectable() {
        val model = byteArrayOf(7, 7, 7)
        // Panel Assistant asks again after a lost answer; the second request converges on the same model.
        repeat(2) { attempt ->
            val reply = shareWakeWord(model, "wake-word-token-0$attempt")!!
            assertEquals("applied", reply.outcome)
            assertEquals("hey_pickle", reply.body!!.getString("id"))
        }
        assertEquals(listOf("okay_nabu", "hey_pickle"), wakeWordCatalog.available().map { it.id })
        assertEquals(sha256(model), wakeWordCatalog.importedSha256("hey_pickle"))
        assertEquals(2, wakeWordsChanged)
        assertEquals(listOf("GET wake-word-token-00 Bearer panel-token", "GET wake-word-token-01 Bearer panel-token"), requests)
    }

    @Test fun aSharedWakeWordWhoseBytesAreNotTheAnnouncedOnesInstallsNothing() {
        val reply = shareWakeWord(byteArrayOf(7, 7, 7), "wake-word-token-01", served = byteArrayOf(9, 9, 9))!!
        assertEquals("refused", reply.outcome)
        assertEquals("invalid_value", reply.code)
        assertEquals(listOf("okay_nabu"), wakeWordCatalog.available().map { it.id })
        assertEquals(0, wakeWordsChanged)
    }

    @Test fun anOwnersOwnModelUnderTheSameNameIsKeptAndOnlyAnEarlierSharedCopyIsReplaced() {
        val owners = byteArrayOf(3, 3, 3)
        wakeWordCatalog.import("hey_pickle", wakeWordManifest("Hey Pickle", "hey_pickle.tflite").toByteArray(), owners)

        val refused = shareWakeWord(byteArrayOf(7, 7, 7), "wake-word-token-01")!!
        assertEquals("refused", refused.outcome)
        assertEquals("invalid_value", refused.code)
        assertEquals(sha256(owners), wakeWordCatalog.importedSha256("hey_pickle"))

        // Naming the owner's bytes as an earlier copy does not make them Panel Assistant's to replace.
        val named = shareWakeWord(byteArrayOf(8, 8, 8), "wake-word-token-02", replaces = listOf(sha256(owners)))!!
        assertEquals("refused", named.outcome)
        assertEquals(sha256(owners), wakeWordCatalog.importedSha256("hey_pickle"))

        // A copy Panel Assistant itself sent is replaced when it names it.
        java.io.File(wakeWordDir, "hey_pickle").deleteRecursively()
        assertEquals("applied", shareWakeWord(byteArrayOf(7, 7, 7), "wake-word-token-03")!!.outcome)
        val replaced = shareWakeWord(byteArrayOf(8, 8, 8), "wake-word-token-04", replaces = listOf(sha256(byteArrayOf(7, 7, 7))))!!
        assertEquals("applied", replaced.outcome)
        assertEquals(sha256(byteArrayOf(8, 8, 8)), wakeWordCatalog.importedSha256("hey_pickle"))
    }

    private fun removeWakeWord(id: String) = request(ControlPlaneSessionOps.WAKE_WORD_REMOVE, JSONObject().put("id", id))!!

    @Test fun panelAssistantRemovesTheModelItSentAndNothingElse() {
        assertEquals("applied", shareWakeWord(byteArrayOf(7, 7, 7), "wake-word-token-01")!!.outcome)
        assertEquals(1, wakeWordsChanged)

        val removed = removeWakeWord("hey_pickle")
        assertEquals("applied", removed.outcome)
        assertEquals(mapOf<String, Any?>("id" to "hey_pickle", "removed" to true), removed.body!!.fields())
        assertEquals(listOf("okay_nabu"), wakeWordCatalog.available().map { it.id })
        assertEquals(2, wakeWordsChanged)

        // Removing it again is already done; a bundled word is never removed.
        assertEquals(mapOf<String, Any?>("id" to "hey_pickle", "removed" to false, "reason" to "not_held"), removeWakeWord("hey_pickle").body!!.fields())
        assertEquals(mapOf<String, Any?>("id" to "okay_nabu", "removed" to false, "reason" to "not_held"), removeWakeWord("okay_nabu").body!!.fields())
        assertEquals(listOf("okay_nabu"), wakeWordCatalog.available().map { it.id })
        assertEquals(2, wakeWordsChanged)

        val invalid = removeWakeWord("../hey_pickle")
        assertEquals("refused", invalid.outcome)
        assertEquals("invalid_value", invalid.code)
    }

    @Test fun anOwnersOwnModelOfTheSameNameIsKeptByARemoval() {
        // The owner's own import, and the owner's import over a copy Panel Assistant sent, are both the owner's.
        wakeWordCatalog.import("hey_pickle", wakeWordManifest("Hey Pickle", "hey_pickle.tflite").toByteArray(), byteArrayOf(3, 3, 3))
        assertEquals(mapOf<String, Any?>("id" to "hey_pickle", "removed" to false, "reason" to "kept"), removeWakeWord("hey_pickle").body!!.fields())
        assertEquals(sha256(byteArrayOf(3, 3, 3)), wakeWordCatalog.importedSha256("hey_pickle"))

        assertEquals("refused", shareWakeWord(byteArrayOf(8, 8, 8), "wake-word-token-02", replaces = listOf(sha256(byteArrayOf(3, 3, 3))))!!.outcome)
        java.io.File(wakeWordDir, "hey_pickle").deleteRecursively()
        assertEquals("applied", shareWakeWord(byteArrayOf(8, 8, 8), "wake-word-token-03")!!.outcome)
        wakeWordCatalog.import("hey_pickle", wakeWordManifest("Hey Pickle", "hey_pickle.tflite").toByteArray(), byteArrayOf(4, 4, 4))
        assertEquals(mapOf<String, Any?>("id" to "hey_pickle", "removed" to false, "reason" to "kept"), removeWakeWord("hey_pickle").body!!.fields())
        assertEquals(sha256(byteArrayOf(4, 4, 4)), wakeWordCatalog.importedSha256("hey_pickle"))
        // The mark is not a model file: a backup carries only the manifest and the model.
        assertEquals(listOf("hey_pickle"), wakeWordCatalog.exportImported().map { it.id })
    }

    @Test fun aSharedWakeWordTheEngineRefusesKeepsTheModelAlreadyHeld() {
        assertEquals("applied", shareWakeWord(byteArrayOf(7, 7, 7), "wake-word-token-01")!!.outcome)
        val refused = shareWakeWord(byteArrayOf(REJECTED_BY_ENGINE, 1), "wake-word-token-02", replaces = listOf(sha256(byteArrayOf(7, 7, 7))))!!
        assertEquals("refused", refused.outcome)
        assertEquals("invalid_value", refused.code)
        assertEquals(sha256(byteArrayOf(7, 7, 7)), wakeWordCatalog.importedSha256("hey_pickle"))
    }

    @Test fun aPanelWithoutAMicrophoneTakesNoSharedWakeWordAndFetchesNothing() {
        microphone = false
        val reply = shareWakeWord(byteArrayOf(7, 7, 7), "wake-word-token-01")!!
        assertEquals("refused", reply.outcome)
        assertEquals("hardware_unavailable", reply.code)
        assertTrue(requests.isEmpty())
    }

    @Test fun aNameThisBuildDoesNotServeIsLeftToTheUnknownCommandAnswer() {
        assertNull(request("install.component", JSONObject()))
    }

    private companion object {
        val BACKUP = "PK-backup-archive".toByteArray()
        const val REJECTED_BY_ENGINE: Byte = 0x55

        fun wakeWordManifest(phrase: String, model: String) =
            """{"type":"micro","wake_word":"$phrase","author":"me","model":"$model","trained_languages":["en"],"version":2,""" +
                """"micro":{"probability_cutoff":0.97,"feature_step_size":10,"sliding_window_size":5,"tensor_arena_size":26080}}"""

        fun JSONObject.fields(): Map<String, Any?> = keys().asSequence().associateWith { opt(it) }

        /** An archive's entries by name; the manifest without its `created` time, which no two archives share. */
        fun entries(zip: ByteArray): Map<String, String> {
            val entries = sortedMapOf<String, String>()
            java.util.zip.ZipInputStream(zip.inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val text = input.readBytes().toString(Charsets.UTF_8)
                    entries[entry.name] = if (entry.name == PanelBackup.MANIFEST_ENTRY) JSONObject(text).apply { remove("created") }.toString() else text
                }
            }
            return entries
        }

        fun waitFor(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < deadline) { "timed out" }
                Thread.sleep(10)
            }
        }

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** These operations answer JSON objects. */
private val io.panelassistant.android.panelassistant.PanelAssistantManageReply.body: org.json.JSONObject?
    get() = result as org.json.JSONObject?
