package io.panelassistant.android.http

import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.util.InstallProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * The update and backup routes Panel Assistant asks for over its session (protocol section 20.3, Epic E
 * slice 5), named by the REST path they mirror. Each runs the same code its HTTP route runs; only the
 * bytes move differently, through Panel Assistant's blob view ([PanelAssistantBlobs]).
 */
internal object ControlPlaneSessionOps {
    private val reclaimPreview = kotlinx.coroutines.sync.Mutex()

    const val BACKUP = "backup"
    const val AUTOMATIC_BACKUP = "backup.automatic"
    const val RESTORE = "restore"
    const val INSTALL_APK = "install.apk"
    const val INSTALL_APK_COMMIT = "install.apk.commit"
    const val INSTALL_APK_DISCARD = "install.apk.discard"
    /** A wake-word model Panel Assistant installs on every panel: the manifest inline, the model as a blob. */
    const val WAKE_WORD_IMPORT = "voice.wake_words.import"
    /** Remove a wake-word model Panel Assistant sent; one the owner added here is kept. */
    const val WAKE_WORD_REMOVE = "voice.wake_words.remove"

    private val requests = AtomicInteger()

    /**
     * Whether an update, backup or restore is part way: a request here still moves its bytes, an app is arriving or
     * awaits its install, or an operation runs. A backup a browser downloads from the panel itself is left out: it
     * needs no session, and nothing limits how long that browser may stall. The order matters: an install starts its
     * operation before it takes the app from [uploads].
     */
    fun operationRunning(uploads: PendingUploadStore): Boolean =
        requests.get() > 0 || uploads.occupied() || InstallProgress.running

    /** Null when [op] is not one of these names. */
    suspend fun request(
        op: String,
        args: JSONObject,
        routes: ControlPlaneRouteDependencies,
        blobs: PanelAssistantBlobs,
    ): PanelAssistantManageReply? {
        requests.incrementAndGet()
        try {
            return serve(op, args, routes, blobs)
        } finally {
            requests.decrementAndGet()
        }
    }

    private suspend fun serve(
        op: String,
        args: JSONObject,
        routes: ControlPlaneRouteDependencies,
        blobs: PanelAssistantBlobs,
    ): PanelAssistantManageReply? = when (op) {
        INSTALL_APK -> reply(stageFromBlob(routes.apkUpload, args, blobs))
        INSTALL_APK_DISCARD -> reply(discardApk(routes.apkUpload, args.optString("token")))
        INSTALL_APK_COMMIT -> reply(commitApk(routes.apkUpload, args.optString("token")))
        BACKUP, AUTOMATIC_BACKUP -> backup(args, routes, blobs, automatic = op == AUTOMATIC_BACKUP)
        "backup_reclaim_preview" -> {
            if (reclaimPreview.tryLock()) {
                try {
                    restore(args, routes, blobs, reclaimPreview = true)
                } finally {
                    reclaimPreview.unlock()
                }
            } else reply(ControlPlaneAnswer(HttpStatusCode.Conflict, """{"status":"busy"}"""))
        }
        RESTORE -> restore(args, routes, blobs)
        WAKE_WORD_IMPORT -> reply(importWakeWord(routes, args, blobs))
        WAKE_WORD_REMOVE -> reply(removeWakeWord(routes, args))
        else -> null
    }

    /**
     * Fetch the model the blob names, which must match its size and SHA-256, and install it as the
     * Configure import does, except that a model the owner imported here under the same id is kept
     * ([io.panelassistant.android.assist.wakeword.WakeWordCatalog.importShared]). Models are untrusted
     * native input and arrive through the authenticated Home Assistant session.
     */
    private suspend fun importWakeWord(routes: ControlPlaneRouteDependencies, args: JSONObject, blobs: PanelAssistantBlobs): ControlPlaneAnswer {
        val catalog = routes.wakeWords()
            ?: return ControlPlaneAnswer(HttpStatusCode.ServiceUnavailable, """{"error":"unavailable"}""")
        val name = args.opt("name") as? String
        val manifest = args.opt("manifest") as? String
        val reference = PanelAssistantBlobs.reference(
            args.optJSONObject("blob"),
            io.panelassistant.android.assist.wakeword.WakeWordCatalog.MAX_MODEL_BYTES.toLong(),
        )
        val replaces = args.optJSONArray("replaces")?.let { list -> (0 until list.length()).mapNotNull { list.opt(it) as? String } }
        if (name == null || manifest == null || reference == null) {
            return ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"error":"invalid-request"}""")
        }
        val model = withContext(Dispatchers.IO) { File.createTempFile("wake-word-", ".tflite") }
        try {
            when (blobs.download(reference, model)) {
                PanelAssistantBlobs.Fetched.WRITTEN -> Unit
                PanelAssistantBlobs.Fetched.MISMATCH ->
                    return ControlPlaneAnswer(HttpStatusCode.UnprocessableEntity, """{"error":"the model does not match its SHA-256"}""")
                PanelAssistantBlobs.Fetched.UNAVAILABLE ->
                    return ControlPlaneAnswer(HttpStatusCode.BadGateway, """{"error":"blob-unavailable"}""")
                PanelAssistantBlobs.Fetched.DISK_FULL ->
                    return ControlPlaneAnswer(HttpStatusCode.InsufficientStorage, """{"error":"insufficient-storage"}""")
            }
            val (status, body) = withContext(Dispatchers.IO) {
                wakeWordInstalled(
                    catalog.importShared(name, manifest.toByteArray(Charsets.UTF_8), model.readBytes(), replaces.orEmpty().toSet()),
                    routes.wakeWordsChanged,
                )
            }
            return ControlPlaneAnswer(status, body)
        } finally {
            model.delete()
        }
    }

    /**
     * `{"id": …}`: delete that model when Panel Assistant sent it ([io.panelassistant.android.assist.wakeword.WakeWordCatalog.removeShared]).
     * Answers `removed` and, when nothing was deleted, why: `not_held` (nothing imported under that id, so the
     * removal already holds) or `kept` (the owner's own model of that id stays).
     */
    private suspend fun removeWakeWord(routes: ControlPlaneRouteDependencies, args: JSONObject): ControlPlaneAnswer {
        val catalog = routes.wakeWords()
            ?: return ControlPlaneAnswer(HttpStatusCode.ServiceUnavailable, """{"error":"unavailable"}""")
        val id = args.opt("id") as? String
        if (id == null || !io.panelassistant.android.assist.wakeword.WakeWordCatalog.ID.matches(id)) {
            return ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"error":"invalid-request"}""")
        }
        val removal = withContext(Dispatchers.IO) { catalog.removeShared(id) }
        val body = JSONObject().put("id", id)
        when (removal) {
            io.panelassistant.android.assist.wakeword.WakeWordCatalog.Removal.REMOVED -> {
                routes.wakeWordsChanged()
                body.put("removed", true)
            }
            io.panelassistant.android.assist.wakeword.WakeWordCatalog.Removal.NOT_HELD -> body.put("removed", false).put("reason", "not_held")
            io.panelassistant.android.assist.wakeword.WakeWordCatalog.Removal.KEPT -> body.put("removed", false).put("reason", "kept")
        }
        return ControlPlaneAnswer(HttpStatusCode.OK, body.toString())
    }

    private suspend fun stageFromBlob(
        dependencies: ApkUploadRouteDependencies,
        args: JSONObject,
        blobs: PanelAssistantBlobs,
    ): ControlPlaneAnswer {
        apkUploadRefusal(dependencies)?.let { return it }
        val reference = PanelAssistantBlobs.reference(args.optJSONObject("blob"), dependencies.maxBytes)
            ?: return ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"ok":false,"error":"invalid-request"}""")
        val lease = when (val admission = dependencies.pending.begin(null)) {
            is PendingUploadStore.BeginResult.Granted -> admission.lease
            PendingUploadStore.BeginResult.Busy ->
                return ControlPlaneAnswer(HttpStatusCode.Conflict, """{"ok":false,"error":"upload-busy"}""")
            PendingUploadStore.BeginResult.Closed ->
                return ControlPlaneAnswer(HttpStatusCode.ServiceUnavailable, """{"ok":false,"error":"stopping"}""")
        }
        // A token that never reaches Panel Assistant expires from the store like any unclaimed upload.
        return stageInspect(dependencies, lease, reference.size) { staged, _ ->
            when (blobs.download(reference, staged)) {
                PanelAssistantBlobs.Fetched.WRITTEN -> StagedBytes.Written
                PanelAssistantBlobs.Fetched.MISMATCH -> StagedBytes.Refused(HttpStatusCode.UnprocessableEntity, "blob-mismatch")
                PanelAssistantBlobs.Fetched.UNAVAILABLE -> StagedBytes.Refused(HttpStatusCode.BadGateway, "blob-unavailable")
                PanelAssistantBlobs.Fetched.DISK_FULL -> StagedBytes.Refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
            }
        }.answer
    }

    /**
     * Panel Assistant's backup.
     * The plaintext, Companion-free archive Panel Assistant asks for is written straight into the upload from
     * memory, with no staging file and no free-space reservation; any other request is staged as the HTTP
     * route's is.
     */
    private suspend fun backup(
        args: JSONObject,
        routes: ControlPlaneRouteDependencies,
        blobs: PanelAssistantBlobs,
        automatic: Boolean,
    ): PanelAssistantManageReply {
        val token = PanelAssistantBlobs.validToken(args.opt("blob_token"))
            ?: return reply(ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"ok":false,"error":"invalid-request"}"""))
        // The HTTP route's form fields, so the same request rules decide what the archive contains.
        val parameters = Parameters.build {
            for (name in listOf("passphrase", "allow_plaintext", "include_companion")) {
                (args.opt(name) as? String)?.let { append(name, it) }
            }
        }
        val request = when (val parsed = backupRequest(parameters)) {
            is BackupRequest.Refused -> return reply(parsed.answer)
            is BackupRequest.Accepted -> parsed
        }
        val streamable = request.passphrase.isEmpty() && request.companion == CompanionBackupRequest.EXCLUDED
        if (automatic && !streamable) {
            return reply(ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"ok":false,"error":"invalid-request"}"""))
        }
        var uploaded: PanelAssistantBlobs.Reference? = null
        var fingerprint: String? = null
        if (streamable) {
            deliverBackupInLane(routes.streamableBackup, { it.stateUnavailable }, requireCompleteRestore = automatic) { backup, release ->
                try {
                    fingerprint = backup.fingerprint
                    uploaded = blobs.uploadStreaming(token, BACKUP_TYPE, MAX_RESTORE_BYTES, backup.writeTo)
                } finally {
                    release()
                }
            }
        } else {
            buildAndDeliverBackup(routes, request) { built, release ->
                try {
                    uploaded = blobs.upload(token, built.file, BACKUP_TYPE)
                } finally {
                    release()
                }
            }
        }?.let { return reply(it) }
        val reference = uploaded
            ?: return reply(ControlPlaneAnswer(HttpStatusCode.BadGateway, """{"ok":false,"error":"blob-unavailable"}"""))
        return PanelAssistantManageReply(
            PanelAssistantTransportProtocol.OUTCOME_APPLIED,
            null,
            JSONObject().put("blob", reference.json()).apply { fingerprint?.let { put("fingerprint", it) } },
        )
    }

    /**
     * Restore the archive the blob names, which must match its size and SHA-256, through the HTTP restore route's
     * own code, which fetches it as its body once admitted ([FetchedRestoreBody]); `dry_run` "1" previews while "0"
     * applies. The route's answer is the result (a preview's summary, or `{"status":"started"}`), and a refusal,
     * busy included, carries its `error` or `status`.
     */
    private suspend fun restore(
        args: JSONObject,
        routes: ControlPlaneRouteDependencies,
        blobs: PanelAssistantBlobs,
        reclaimPreview: Boolean = false,
    ): PanelAssistantManageReply {
        val reference = PanelAssistantBlobs.reference(args.optJSONObject("blob"), MAX_RESTORE_BYTES)
        val dryRun = if (reclaimPreview) "1" else args.opt("dry_run") as? String
        if (reference == null || (dryRun != "0" && dryRun != "1")) {
            return reply(ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"ok":false,"error":"invalid-request"}"""))
        }
        // The managed door the stub's socket already uses for this route, with `args` as its query. The route fetches
        // the archive itself, after it holds the restore admission and has checked the storage left.
        val call = ManageOpCall(
            io.panelassistant.android.ManageRequest(
                RESTORE,
                JSONObject().put("dry_run", dryRun),
                io.panelassistant.android.CommandOrigin.panelAssistant(),
                null,
            ),
            io.ktor.http.HttpMethod.Post,
            "/api/v1/restore",
        )
        routes.restore(call, FetchedRestoreBody(reference.size, reclaimPreview) { file ->
            when (blobs.download(reference, file)) {
                PanelAssistantBlobs.Fetched.WRITTEN -> null
                PanelAssistantBlobs.Fetched.MISMATCH ->
                    ControlPlaneAnswer(HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"blob-mismatch"}""")
                PanelAssistantBlobs.Fetched.UNAVAILABLE ->
                    ControlPlaneAnswer(HttpStatusCode.BadGateway, """{"ok":false,"error":"blob-unavailable"}""")
                PanelAssistantBlobs.Fetched.DISK_FULL ->
                    ControlPlaneAnswer(HttpStatusCode.InsufficientStorage, """{"ok":false,"error":"insufficient-storage"}""")
            }
        })
        val answered = call.reply()
        val body = answered.result as? JSONObject
            ?: return PanelAssistantManageReply(answered.outcome, answered.code, null)
        return reply(ControlPlaneAnswer(HttpStatusCode.fromValue(answered.status), body.toString()))
    }

    /** A route's answer as a session answer: its body is the result either way, and a refusal carries a code. */
    private fun reply(answer: ControlPlaneAnswer): PanelAssistantManageReply {
        val body = JSONObject(answer.body)
        if (answer.status.value in 200..299) {
            return PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, body)
        }
        val code = when (answer.status.value) {
            400, 413, 422 -> PanelAssistantCommandProcessor.CODE_INVALID_VALUE
            403 -> PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE
            503 -> PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE
            else -> PanelAssistantCommandProcessor.CODE_FAILED
        }
        return PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_REFUSED, code, body)
    }

    private const val BACKUP_TYPE = "application/octet-stream"
}
