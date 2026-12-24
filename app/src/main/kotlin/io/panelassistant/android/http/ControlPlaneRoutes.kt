package io.panelassistant.android.http

import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.ByteLimitExceeded
import io.panelassistant.android.util.DownloadAbort
import io.panelassistant.android.util.InstallOperationResult
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.Json
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.ReleaseCatalog
import io.panelassistant.android.util.StreamDeadline
import io.panelassistant.android.util.UpdateChecker
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.util.GenericWebViewCandidate
import io.panelassistant.android.util.GenericWebViewDecision
import io.panelassistant.android.util.InstallOutcome
import io.panelassistant.android.util.WebViewObservation
import io.panelassistant.android.util.WebViewUpdate
import io.panelassistant.android.util.isStorageFull
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

internal class CompanionBackupUnavailable(
    val reason: String,
    val presentation: InstallPresentation? = null,
) : Exception(reason)

/**
 * What the caller said about the HA Companion login, kept distinct from what the panel will do about it.
 *
 * The distinction that matters is [OMITTED] versus [REQUIRED]. A caller who never mentioned the Companion
 * asked for "this panel's backup", and a panel without the app installed has one of those; a caller who
 * typed `include_companion=true` asked for the login specifically and has to be told when it cannot be
 * captured. Collapsing the two into one Boolean defaulted to true is what made the simplest possible
 * backup request fail on every panel with no Companion registration.
 */
internal enum class CompanionBackupRequest { OMITTED, EXCLUDED, REQUIRED }

/**
 * `true`/`1` and `false`/`0` are the only values the browser and the documented API send. Anything else is
 * a caller who meant something that cannot be inferred, so this returns null and the route refuses: reading
 * an unrecognised value as "exclude" is how `include_companion=yes` used to hand back a config-only archive
 * while the caller believed the login was inside it.
 */
internal fun parseCompanionBackupRequest(raw: String?): CompanionBackupRequest? = when (raw) {
    null -> CompanionBackupRequest.OMITTED
    "true", "1" -> CompanionBackupRequest.REQUIRED
    "false", "0" -> CompanionBackupRequest.EXCLUDED
    else -> null
}

internal data class ControlPlaneRouteDependencies(
    val playAudio: (String) -> Boolean,
    val installComponent: (String, String, String) -> Boolean,
    val installedComponentVersion: (String) -> String?,
    val buildBackup: suspend (request: CompanionBackupRequest, passphrase: String) -> PanelBackup.Artifact,
    /** Panel Assistant's own backup (plaintext, no Companion), held in memory to be streamed into its upload. */
    val streamableBackup: suspend () -> PanelBackupBuilder.Streamable = {
        throw CompanionBackupUnavailable("A streamed backup is not available")
    },
    val backupFileStem: () -> String,
    /** The HTTP restore route's handler, for Panel Assistant's session `restore`, which fetches its own body. */
    val restore: suspend (OpCall, FetchedRestoreBody) -> Unit = { _, _ -> error("restore is not available here") },
    val apkUpload: ApkUploadRouteDependencies,
    /** The wake-word catalogue Panel Assistant installs a shared model into; null without a microphone. */
    val wakeWords: () -> io.panelassistant.android.assist.wakeword.WakeWordCatalog? = { null },
    /** Rearms the listener and tells Home Assistant after a model is installed. */
    val wakeWordsChanged: () -> Unit = {},
    val supersededBackups: () -> io.panelassistant.android.dashboard.SupersededDatabaseBackups? = { null },
)

internal data class ApkUploadRouteDependencies(
    val enabled: () -> Boolean,
    val rootAvailable: () -> Boolean,
    /** Without root, the running app's own update may still be staged: Android installs it with a tap
     *  on the panel ([io.panelassistant.android.util.ConfirmedSelfInstaller]). Every other package stays root-only. */
    val confirmedSelfUpdate: () -> Boolean = { false },
    val ownPackage: String = "",
    val pending: PendingUploadStore,
    val createStagingFile: () -> File,
    val inspect: suspend (File) -> UploadedApkIdentity?,
    val startInstall: (PendingUploadStore.Entry, InstallProgress.Ticket) -> Unit,
    val directSuAvailable: () -> Boolean = rootAvailable,
    val confirmOtherUpload: () -> Boolean = { false },
    val maxBytes: Long = PaneldServer.MAX_APK_UPLOAD_BYTES,
    val usableSpace: (File) -> Long = { staged -> staged.parentFile?.usableSpace ?: 0L },
    /** What Android may still allocate on that volume, or null when it does not say. */
    val allocatableBytes: (File) -> Long? = { null },
    val receiveBody: (InputStream, OutputStream, Long) -> Long = { input, output, maxBytes ->
        DeadlineBoundedBody.copy(input, output, maxBytes, APK_UPLOAD_RECEIPT_DEADLINE_MS)
    },
    /** Fetch [url] into a staging file. */
    val fetch: (String, File, Long, DownloadAbort) -> AppInstaller.DownloadResult = { url, dest, maxBytes, abort ->
        AppInstaller.download(url, dest, maxBytes, abort)
    },
    /** Active device profile WebView constraints applied when an uploaded/fetched APK targets the WebView provider. */
    val webViewPolicy: () -> WebViewPolicy = { WebViewPolicy.EMPTY },
    /** Cheap lookup of the active WebView provider package name so ordinary APKs avoid provider observation. */
    val currentWebViewPackage: () -> String? = { null },
    /** Full WebView provider observation invoked only when a candidate targets the panel's WebView provider. */
    val observeWebView: () -> WebViewObservation? = { null },
    /**
     * Installed facts of one named WebView package, read only for a provider the profile lists that is not
     * the active one. A null package in the answer means it is not installed; null means it could not be read.
     */
    val observeWebViewPackage: (String) -> WebViewObservation? = { null },
)

/**
 * Accepts the client-minted identifier that owns one fetch, or null to refuse it.
 *
 * Bounded and restricted to characters that cannot disturb a log line or a form round-trip. The value
 * carries no authority of its own: it decides only which in-flight download a cancel may stop.
 */
internal fun validApkFetchRequestId(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.length !in 1..APK_FETCH_REQUEST_ID_MAX_CHARS) return null
    if (!trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
    return trimmed
}

/**
 * Accepts an operator-supplied APK URL, or null to refuse it before any lease or network work happens.
 *
 * HTTPS-only, inherited unchanged from [AppInstaller.download] rather than widened, so there is one
 * scheme rule for every APK the panel fetches. The bound on length keeps an absurd string out of the
 * staging and logging paths.
 *
 * Redirects are followed normally, and there is deliberately **no** outbound host or address filter.
 * That is a documented proportionality decision, recorded here so it reads as a choice rather
 * than an oversight. Reaching this endpoint at all means being a trusted LAN actor, and such an actor
 * can already upload an arbitrary APK for privileged install and scan the network from their own
 * machine — so having the panel issue the request instead grants them a different source address and
 * little else. Filtering destinations would break LAN-hosted mirrors, and could not be made sound
 * without pinning the connection to the vetted address, which is disproportionate for a convenience
 * feature on a home control panel.
 */
internal fun validApkFetchUrl(raw: String, maxChars: Int = APK_FETCH_URL_MAX_CHARS): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > maxChars) return null
    val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
    // An `https` scheme is what makes the reference absolute, so there is no separate absoluteness test.
    if (!parsed.scheme.equals("https", true)) return null
    if (parsed.host.isNullOrBlank()) return null
    return trimmed
}

internal data class UploadedApkIdentity(
    val pkg: String,
    val version: String,
    val signerSha256: String?,
    val signerSha256s: Set<String> = setOfNotNull(signerSha256),
    val versionCode: Long = 0L,
    val minSdk: Int? = null,
    val abis: Set<String> = emptySet(),
)

/** Consumes the ordinary upload claim: installs the staged file, then deletes it. */
internal suspend fun installUploadedApk(
    entry: PendingUploadStore.Entry,
    install: suspend (File) -> InstallOutcome,
): InstallOperationResult = try {
    when (val outcome = install(entry.file)) {
        InstallOutcome.Succeeded -> InstallOperationResult("OK")
        is InstallOutcome.Failure -> InstallOperationResult(
            outcome.message,
            outcome.presentation?.takeIf { "install_reason" in it.params },
        )
    }
} finally {
    entry.file.delete()
}

internal class BodyReceiptTimeout : IOException("request body receipt deadline exceeded")

internal sealed interface BoundedBodyReceipt {
    data class Received(val bytes: ByteArray) : BoundedBodyReceipt
    data object TooLarge : BoundedBodyReceipt
    data object TimedOut : BoundedBodyReceipt
}

/** Applies a whole-body deadline as well as a byte limit. The timer closes a transport that is blocked
 * inside read(), while the wrapper checks elapsed time before and after each successful transport read. */
internal object DeadlineBoundedBody {
    fun copy(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        timeoutMs: Long,
        nanoTime: () -> Long = System::nanoTime,
        deadlineFactory: (Long, () -> Unit) -> AutoCloseable = { timeout, onTimeout ->
            StreamDeadline(timeout, onTimeout)
        },
    ): Long {
        require(timeoutMs in 1..(Long.MAX_VALUE / 1_000_000L))
        val timedOut = AtomicBoolean(false)
        val budget = MonotonicDeadline(timeoutMs, nanoTime)
        val bounded = DeadlineInputStream(input, budget)
        val deadline = deadlineFactory(timeoutMs) {
            timedOut.set(true)
            runCatching { input.close() }
        }
        return try {
            val copied = BoundedStreams.copy(bounded, output, maxBytes)
            if (timedOut.get() || budget.remainingMs() <= 0L) throw BodyReceiptTimeout()
            copied
        } catch (error: ByteLimitExceeded) {
            throw error
        } catch (error: BodyReceiptTimeout) {
            throw error
        } catch (error: Exception) {
            if (timedOut.get() || budget.remainingMs() <= 0L) throw BodyReceiptTimeout()
            throw error
        } finally {
            deadline.close()
        }
    }

    fun readBytes(
        input: InputStream,
        maxBytes: Long,
        timeoutMs: Long,
        nanoTime: () -> Long = System::nanoTime,
        deadlineFactory: (Long, () -> Unit) -> AutoCloseable = { timeout, onTimeout ->
            StreamDeadline(timeout, onTimeout)
        },
    ): ByteArray {
        val output = ByteArrayOutputStream(minOf(maxBytes, DEFAULT_BUFFER_SIZE.toLong()).toInt())
        copy(input, output, maxBytes, timeoutMs, nanoTime, deadlineFactory)
        return output.toByteArray()
    }

    private class DeadlineInputStream(
        source: InputStream,
        private val budget: MonotonicDeadline,
    ) : FilterInputStream(source) {
        override fun read(): Int {
            checkDeadline()
            return super.read().also { checkDeadline() }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            checkDeadline()
            return super.read(buffer, offset, length).also { checkDeadline() }
        }

        private fun checkDeadline() {
            if (budget.remainingMs() <= 0L) throw BodyReceiptTimeout()
        }
    }
}

/** Shared bounded body admission for every materialized request body on the LAN control plane. */
internal suspend fun receiveBoundedBody(
    call: ApplicationCall,
    maxBytes: Long,
    timeoutMs: Long = STANDARD_BODY_RECEIPT_DEADLINE_MS,
    reader: (InputStream, Long, Long) -> ByteArray = DeadlineBoundedBody::readBytes,
): BoundedBodyReceipt = receiveBoundedBody(call.op(), maxBytes, timeoutMs, reader)

internal suspend fun receiveBoundedBody(
    call: OpCall,
    maxBytes: Long,
    timeoutMs: Long = STANDARD_BODY_RECEIPT_DEADLINE_MS,
    reader: (InputStream, Long, Long) -> ByteArray = DeadlineBoundedBody::readBytes,
): BoundedBodyReceipt {
    val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > maxBytes) return BoundedBodyReceipt.TooLarge
    return try {
        val bytes = withContext(Dispatchers.IO) {
            call.receiveStream().use { reader(it, maxBytes, timeoutMs) }
        }
        BoundedBodyReceipt.Received(bytes)
    } catch (_: ByteLimitExceeded) {
        BoundedBodyReceipt.TooLarge
    } catch (_: BodyReceiptTimeout) {
        BoundedBodyReceipt.TimedOut
    }
}

/**
 * Bytes a staged upload may occupy, or 0 to refuse. Admission is the upload's **actual** staging
 * requirement: the body is bounded by whichever of [maxPayloadBytes] and [usableBytes], what the panel can
 * both store and install, is smaller, and nothing beyond it is reserved, because a fixed surplus only ever refused uploads that would have
 * installed. The caller refuses a declared length exceeding this ceiling before writing; a body that
 * outgrows it mid-stream is refused by the stream bound; and space exhausted during the write is
 * reported by the write itself rather than pre-judged here.
 */
internal fun uploadStagingLimit(usableBytes: Long, maxPayloadBytes: Long): Long {
    if (usableBytes <= 0L || maxPayloadBytes <= 0L) return 0L
    return minOf(maxPayloadBytes, usableBytes)
}

/**
 * The largest upload Android could still install once it is staged, or null when Android does not say. The package
 * is not known yet, so this asks for the fewest copies any package could need here and leaves its native libraries
 * out.
 */
private suspend fun installRoom(dependencies: ApkUploadRouteDependencies, staged: File): Long? = withContext(Dispatchers.IO) {
    val allocatable = dependencies.allocatableBytes(staged) ?: return@withContext null
    val onlyHelper = dependencies.rootAvailable() && !dependencies.directSuAvailable() && !dependencies.confirmOtherUpload()
    val route = if (onlyHelper) AppInstaller.InstallRoute.DAEMON else AppInstaller.InstallRoute.SU
    allocatable / (checkNotNull(route.apkCopies) + 1)
}

/** Registers the control routes whose request parsing and admission decisions are independent of Android. */
internal fun Route.controlPlaneRoutes(dependencies: ControlPlaneRouteDependencies) {
    post("/play") { handlePlay(call, dependencies) }
    route("/api/v1") {
        post("/play") { handlePlay(call, dependencies) }
        ops {
        post("/install/component") { handleComponentInstall(call, dependencies) }
        post("/install/apk") { handleApkUpload(call, dependencies) }
        post("/install/apk/from-url") { handleApkFetchFromUrl(call, dependencies) }
        post("/install/apk/fetch/cancel") { handleApkFetchCancel(call, dependencies.apkUpload) }
        post("/install/apk/discard") { handleApkDiscard(call, dependencies.apkUpload) }
        get("/install/apk/pending") { handleApkPending(call, dependencies.apkUpload) }
        post("/install/apk/commit") { handleApkCommit(call, dependencies.apkUpload) }
        post("/backup") { handleBackup(call, dependencies) }
        }
    }
}

private suspend fun handleApkCommit(call: OpCall, dependencies: ApkUploadRouteDependencies) {
    val parameters = receiveBoundedFormParameters(call) ?: return
    call.respond(commitApk(dependencies, parameters["token"].orEmpty(), call.origin.admitsExecution))
}

/**
 * Claim the inspected staged APK only when the install lane is available and the caller's grant ([admit]) still
 * stands: checked under the pending store's lock, immediately before custody transfers.
 */
internal fun commitApk(
    dependencies: ApkUploadRouteDependencies,
    token: String,
    admit: () -> Boolean = { true },
): ControlPlaneAnswer {
    if (!dependencies.enabled()) {
        return ControlPlaneAnswer(HttpStatusCode.Forbidden, """{"status":"disabled"}""")
    }
    if (dependencies.pending.peek(token) == null) {
        return ControlPlaneAnswer(HttpStatusCode.Conflict, """{"status":"stale-or-missing"}""")
    }

    // An install claims the entry only after taking the operation lane, so a busy reply leaves it
    // pending and discardable. No suspension point sits between taking the lane and claiming it.
    val progress = InstallProgress.start(
        "APK",
        InstallPresentation("operation-working", mapOf("owner" to "apk")),
    ) ?: return ControlPlaneAnswer(HttpStatusCode.OK, """{"status":"busy"}""")
    var executionRefused = false
    val claimed = dependencies.pending.claimAfter(token) { admit().also { executionRefused = !it } }
    if (executionRefused) {
        InstallProgress.finish(progress, "cancelled", presentation = InstallPresentation("operation-cancelled"))
        return ControlPlaneAnswer(HttpStatusCode.Forbidden, RestApiGate.OFF_BODY)
    }
    if (claimed == null) {
        // The entry vanished between the initial check and the lane grant (discarded, replaced or
        // expired). Release the lane with an honest status rather than leaving it stranded busy.
        InstallProgress.finish(
            progress,
            "Nothing installed: the pending APK was discarded, replaced or expired.",
            presentation = InstallPresentation("apk-pending-lost"),
        )
        return ControlPlaneAnswer(
            HttpStatusCode.Conflict,
            """{"status":"stale-or-missing"}""",
        )
    }
    val attemptId = InstallProgress.identifyApkAttempt(progress)
    dependencies.startInstall(claimed, progress)
    return ControlPlaneAnswer(HttpStatusCode.OK, """{"status":"started","attempt_id":"$attemptId"}""")
}

/** Whether candidate APK bytes reached the staging file, or the exact wire refusal if they did not.
 *  The refusal is source-specific (an upload that outgrew its ceiling is not worded like a fetch that
 *  did), while everything after the bytes land is identical for both sources. */
internal sealed interface StagedBytes {
    data object Written : StagedBytes
    data class Refused(val status: HttpStatusCode, val error: String) : StagedBytes
}

/** What a control route answers: the HTTP status and JSON body, whichever door the request came through. */
internal class ControlPlaneAnswer(val status: HttpStatusCode, val body: String)

private suspend fun OpCall.respond(answer: ControlPlaneAnswer) =
    respondText(answer.body, ContentType.Application.Json, answer.status)

/** The staging answer, and how to give up a staged candidate whose answer could not be delivered. */
internal class StagedAnswer(val answer: ControlPlaneAnswer, val abandon: () -> Unit)

/**
 * The single staging, inspection and hand-off path shared by every APK source.
 *
 * The upload route, the URL route and the Panel Assistant session all end here, so the security-relevant
 * sequence exists once: allocate staging, bound it to what the panel can actually store, obtain the bytes,
 * inspect the exact staged file, and mint a token bound to it. [writeBytes] is the only difference between
 * sources.
 *
 * The caller has already taken [lease]. Every path that does not answer with a token releases that lease
 * and deletes the staging file in [finally], so an abandoned, refused or unreadable candidate can never
 * outlive the request or be reachable by a later token; a token whose answer cannot be delivered is given
 * up through [StagedAnswer.abandon].
 */
internal suspend fun stageInspect(
    dependencies: ApkUploadRouteDependencies,
    lease: PendingUploadStore.Lease,
    declaredBytes: Long?,
    request: String? = null,
    writeBytes: suspend (File, Long) -> StagedBytes,
): StagedAnswer {
    // Echoed on every answer for a request-owned source, so a client can discard a reply belonging to
    // an action it has already replaced instead of rendering it over the newer one.
    val owner = request?.let(::requestEcho).orEmpty()
    fun refused(status: HttpStatusCode, error: String) =
        StagedAnswer(ControlPlaneAnswer(status, """{"ok":false,"error":${Json.str(error)}$owner}""")) {}
    var tokenAnswered = false
    var stagedFile: File? = null
    try {
        val staged = runCatching { dependencies.createStagingFile() }.getOrElse { error ->
            return if (error.isStorageFull()) refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
            else refused(HttpStatusCode.InternalServerError, "upload-staging-failed")
        }
        stagedFile = staged
        // One ceiling for every source, so a body that declares no length is held to the install's room as well.
        val room = minOf(dependencies.usableSpace(staged), installRoom(dependencies, staged) ?: Long.MAX_VALUE)
        val stagingLimit = uploadStagingLimit(room, dependencies.maxBytes)
        if (stagingLimit == 0L || (declaredBytes != null && declaredBytes > stagingLimit)) {
            return refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
        }
        when (val written = writeBytes(staged, stagingLimit)) {
            is StagedBytes.Refused -> return refused(written.status, written.error)
            StagedBytes.Written -> Unit
        }
        val identity = dependencies.inspect(staged) ?: return refused(HttpStatusCode.BadRequest, "not-an-apk")
        if (identity.pkg != dependencies.ownPackage) {
            if (!dependencies.rootAvailable()) return refused(HttpStatusCode.ServiceUnavailable, "no-root")
            val route = AppInstaller.reviewedUploadRoute(
                identity.pkg, identity.signerSha256s, dependencies.ownPackage,
                dependencies.directSuAvailable(), hasDaemon = true, canConfirm = dependencies.confirmOtherUpload,
            )
            if (route == AppInstaller.InstallRoute.NONE) {
                return refused(HttpStatusCode.ServiceUnavailable, "panel-confirmation-unavailable")
            }
        }
        val webViewDecision = WebViewUpdate.evaluateGenericCandidate(
            GenericWebViewCandidate(
                identity.pkg, identity.version, identity.versionCode,
                identity.signerSha256s, identity.minSdk, identity.abis,
            ),
            dependencies.webViewPolicy(),
            dependencies.currentWebViewPackage,
            dependencies.observeWebView,
            dependencies.observeWebViewPackage,
        )
        if (webViewDecision is GenericWebViewDecision.Refused) {
            return refused(HttpStatusCode.UnprocessableEntity, webViewDecision.refusal.httpError)
        }
        val entry = dependencies.pending.stage(lease, staged, identity)
        if (entry == null) {
            // A transfer that finished while the operator was cancelling must be reported as cancelled,
            // not as a shutdown, and above all must not have produced a token.
            return if (dependencies.pending.isCancelled(lease)) refused(CLIENT_CLOSED_REQUEST, "cancelled")
            else refused(HttpStatusCode.ServiceUnavailable, "stopping")
        }
        tokenAnswered = true
        return StagedAnswer(
            ControlPlaneAnswer(
                HttpStatusCode.OK,
                """{"ok":true,"token":${Json.str(entry.token)},"package":${Json.str(identity.pkg)},"version":${Json.str(identity.version)},"signer":${Json.str(identity.signerSha256 ?: "unsigned")}$owner}""",
            ),
        ) {
            dependencies.pending.abort(lease)
            staged.delete()
        }
    } finally {
        if (!tokenAnswered) {
            dependencies.pending.abort(lease)
            stagedFile?.delete()
        }
    }
}

private suspend fun stageInspectAndRespond(
    call: OpCall,
    dependencies: ApkUploadRouteDependencies,
    lease: PendingUploadStore.Lease,
    declaredBytes: Long?,
    request: String? = null,
    writeBytes: suspend (File, Long) -> StagedBytes,
) {
    val staged = stageInspect(dependencies, lease, declaredBytes, request, writeBytes)
    try {
        call.respond(staged.answer)
    } catch (error: Throwable) {
        staged.abandon()
        throw error
    }
}

/** Reserves the single staging slot, or answers the caller and returns null when it is unavailable.
 *  [owner] is the pre-rendered request echo, so a request-owned source answers uniformly here too. */
private suspend fun beginApkStaging(
    call: OpCall,
    dependencies: ApkUploadRouteDependencies,
    echo: String = "",
    owner: String? = null,
): PendingUploadStore.BeginResult.Granted? = when (val admission = dependencies.pending.begin(owner)) {
    is PendingUploadStore.BeginResult.Granted -> admission
    PendingUploadStore.BeginResult.Busy -> {
        call.respondText(
            """{"ok":false,"error":"upload-busy"$echo}""",
            ContentType.Application.Json,
            HttpStatusCode.Conflict,
        )
        null
    }
    PendingUploadStore.BeginResult.Closed -> {
        call.respondText(
            """{"ok":false,"error":"stopping"$echo}""",
            ContentType.Application.Json,
            HttpStatusCode.ServiceUnavailable,
        )
        null
    }
}

/** The request echo appended to every answer for a request-owned source. */
private fun requestEcho(request: String): String = ""","request":${Json.str(request)}"""

/**
 * Fetches an operator-named APK into the same review flow as an upload. The one-shot staging token
 * is required to commit those bytes. [AppInstaller.download] bounds HTTPS hops, redirects, time and bytes.
 *
 * The download is owned by the client-minted request identifier, so a cancel stops this fetch and only
 * this fetch, and releases the staging slot immediately rather than leaving it held until a timeout.
 */
private suspend fun handleApkFetchFromUrl(call: OpCall, routes: ControlPlaneRouteDependencies) {
    val dependencies = routes.apkUpload
    if (!dependencies.enabled()) {
        call.respondText(
            """{"ok":false,"error":"disabled"}""",
            ContentType.Application.Json,
            HttpStatusCode.Forbidden,
        )
        return
    }
    if (!dependencies.rootAvailable()) {
        call.respondText(
            """{"ok":false,"error":"no-root"}""",
            ContentType.Application.Json,
            HttpStatusCode.ServiceUnavailable,
        )
        return
    }
    val parameters = receiveBoundedFormParameters(call) ?: return
    val url = validApkFetchUrl(parameters["url"].orEmpty())
    if (url == null) {
        call.respondText(
            """{"ok":false,"error":"invalid-url"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        return
    }
    val request = validApkFetchRequestId(parameters["request"].orEmpty())
    if (request == null) {
        call.respondText(
            """{"ok":false,"error":"invalid-request"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        return
    }
    val echo = requestEcho(request)
    // An ended managed origin cannot admit a new transfer.
    if ((call as? ManageOpCall)?.managed?.lifetime?.admit() == false) {
        call.respondText("""{"ok":false,"error":"cancelled"$echo}""", ContentType.Application.Json, CLIENT_CLOSED_REQUEST)
        return
    }
    // Reserving supersedes any panel-side work the operator has just replaced, so the previous fetch
    // is stopped and its staged token retired rather than stranding this request behind them.
    val admitted = beginApkStaging(call, dependencies, echo, owner = request) ?: return
    val lease = admitted.lease
    val abort = admitted.abort ?: DownloadAbort()
    stageInspectAndRespond(call, dependencies, lease, declaredBytes = null, request = request) { staged, stagingLimit ->
        when (withContext(Dispatchers.IO) { dependencies.fetch(url, staged, stagingLimit, abort) }) {
            AppInstaller.DownloadResult.Succeeded -> StagedBytes.Written
            // A ceiling the panel's own free space imposed is reported as storage, not as the operator
            // having named something too large, because those need different corrective action.
            AppInstaller.DownloadResult.TooLarge -> if (stagingLimit < dependencies.maxBytes) {
                StagedBytes.Refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
            } else {
                StagedBytes.Refused(HttpStatusCode.PayloadTooLarge, "fetch-too-large")
            }
            AppInstaller.DownloadResult.TimedOut ->
                StagedBytes.Refused(HttpStatusCode.RequestTimeout, "fetch-timeout")
            AppInstaller.DownloadResult.Aborted ->
                StagedBytes.Refused(CLIENT_CLOSED_REQUEST, "cancelled")
            AppInstaller.DownloadResult.DiskFull ->
                StagedBytes.Refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
            AppInstaller.DownloadResult.Failed ->
                StagedBytes.Refused(HttpStatusCode.BadGateway, "fetch-failed")
        }
    }
}

/** Stops one in-flight fetch, and only for the request that started it. */
private suspend fun handleApkFetchCancel(call: OpCall, dependencies: ApkUploadRouteDependencies) {
    val parameters = receiveBoundedFormParameters(call) ?: return
    val request = validApkFetchRequestId(parameters["request"].orEmpty())
    if (request == null) {
        call.respondText(
            """{"ok":false,"error":"invalid-request"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        return
    }
    val cancelled = dependencies.pending.cancelPanelWork(request)
    call.respondText("""{"ok":true,"cancelled":$cancelled}""", ContentType.Application.Json)
}

/**
 * Retires the inspected-but-uncommitted upload named by `token`, deleting its staged bytes. (Issue #96)
 *
 * `token` is either the preview's commit token or the discard reference handed out by the pending
 * probe, so every discard is scoped to the exact entry its caller saw: a stale recovery card cannot
 * delete a replacement upload staged after its probe — it gets `different-pending` and must re-probe.
 * A committed entry is claimed only once its install genuinely starts (the commit route takes the
 * operation lane first), so "nothing pending" is always durable truth. Deliberately ungated, like the
 * fetch cancel above: it must keep working while the enable/root state changes around it, it removes
 * uncommitted bytes rather than installing anything, and it grants nothing a LAN client does not
 * already have, because a new upload already supersedes a staged entry.
 */
private suspend fun handleApkDiscard(call: OpCall, dependencies: ApkUploadRouteDependencies) {
    val parameters = receiveBoundedFormParameters(call) ?: return
    call.respond(discardApk(dependencies, parameters["token"].orEmpty()))
}

internal fun discardApk(dependencies: ApkUploadRouteDependencies, ref: String): ControlPlaneAnswer {
    if (ref.isEmpty()) {
        return ControlPlaneAnswer(HttpStatusCode.BadRequest, """{"ok":false,"error":"invalid-request"}""")
    }
    return when (dependencies.pending.discard(ref)) {
        PendingUploadStore.DiscardResult.DISCARDED -> ControlPlaneAnswer(HttpStatusCode.OK, """{"ok":true,"discarded":true}""")
        PendingUploadStore.DiscardResult.NOTHING_PENDING -> ControlPlaneAnswer(HttpStatusCode.OK, """{"ok":true,"discarded":false}""")
        PendingUploadStore.DiscardResult.DIFFERENT_PENDING ->
            ControlPlaneAnswer(HttpStatusCode.Conflict, """{"ok":false,"error":"different-pending"}""")
    }
}

/** Answers whether an inspected-but-uncommitted APK is holding staged bytes, and what it is — never
 *  its token, which is the commit authority and must reach only the client that staged the upload.
 *  The `discard` field is the entry's discard reference: it scopes a recovery discard to exactly this
 *  entry and carries no install authority (it cannot peek, claim or commit). Ungated like the status
 *  poll: a probe answering "disabled" would hide exactly the state the recovery UI needs, and when
 *  the capability is off there is never anything pending to reveal. */
private suspend fun handleApkPending(call: OpCall, dependencies: ApkUploadRouteDependencies) {
    val summary = dependencies.pending.pendingSummary()
    if (summary == null) {
        call.respondText("""{"pending":false}""", ContentType.Application.Json)
        return
    }
    val identity = summary.identity
    call.respondText(
        """{"pending":true,"discard":${Json.str(summary.discardId)},"package":${Json.str(identity?.pkg ?: "")},"version":${Json.str(identity?.version ?: "")},"signer":${Json.str(identity?.signerSha256 ?: "unsigned")}}""",
        ContentType.Application.Json,
    )
}

/** Why this panel takes no APK upload at all, from any door, or null when it may. */
internal fun apkUploadRefusal(dependencies: ApkUploadRouteDependencies): ControlPlaneAnswer? = when {
    !dependencies.enabled() -> ControlPlaneAnswer(HttpStatusCode.Forbidden, """{"ok":false,"error":"disabled"}""")
    !dependencies.rootAvailable() && !dependencies.confirmedSelfUpdate() ->
        ControlPlaneAnswer(HttpStatusCode.ServiceUnavailable, """{"ok":false,"error":"no-root"}""")
    else -> null
}

/** Stages an arbitrary user-supplied APK on the unauthenticated LAN-trust surface, so the production source, origin, host, explicit-enable and root-capability gates must remain in force around this route. */
private suspend fun handleApkUpload(call: OpCall, routes: ControlPlaneRouteDependencies) {
    val dependencies = routes.apkUpload
    apkUploadRefusal(dependencies)?.let { return call.respond(it) }
    val declaredHeader = call.request.headers[HttpHeaders.ContentLength]
    val declaredBytes = declaredHeader?.toLongOrNull()
    if (declaredHeader != null && (declaredBytes == null || declaredBytes < 0L)) {
        call.respondText(
            """{"ok":false,"error":"invalid-content-length"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        return
    }
    if (declaredBytes != null && declaredBytes > dependencies.maxBytes) {
        call.respondText(
            """{"ok":false,"error":"upload-too-large"}""",
            ContentType.Application.Json,
            HttpStatusCode.PayloadTooLarge,
        )
        return
    }
    val lease = (beginApkStaging(call, dependencies) ?: return).lease
    stageInspectAndRespond(call, dependencies, lease, declaredBytes) { staged, stagingLimit ->
        try {
            val received = withContext(Dispatchers.IO) {
                call.receiveStream().use { input ->
                    staged.outputStream().use { output ->
                        dependencies.receiveBody(input, output, stagingLimit)
                    }
                } > 0L
            }
            if (received) StagedBytes.Written
            else StagedBytes.Refused(HttpStatusCode.BadRequest, "upload-failed")
        } catch (_: ByteLimitExceeded) {
            if (stagingLimit < dependencies.maxBytes) {
                StagedBytes.Refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
            } else {
                StagedBytes.Refused(HttpStatusCode.PayloadTooLarge, "upload-too-large")
            }
        } catch (_: BodyReceiptTimeout) {
            StagedBytes.Refused(HttpStatusCode.RequestTimeout, "upload-timeout")
        } catch (error: Exception) {
            if (error.isStorageFull()) StagedBytes.Refused(HttpStatusCode.InsufficientStorage, "insufficient-storage")
            else StagedBytes.Refused(HttpStatusCode.BadRequest, "upload-failed")
        }
    }
}

private suspend fun handlePlay(call: ApplicationCall, dependencies: ControlPlaneRouteDependencies) {
    val body = when (val receipt = receiveBoundedBody(call, PaneldServer.MAX_PLAY_BODY_BYTES)) {
        is BoundedBodyReceipt.Received -> String(receipt.bytes, Charsets.UTF_8)
        BoundedBodyReceipt.TooLarge -> {
            call.respondText("body-too-large\n", status = HttpStatusCode.PayloadTooLarge)
            return
        }
        BoundedBodyReceipt.TimedOut -> {
            call.respondText("body-timeout\n", status = HttpStatusCode.RequestTimeout)
            return
        }
    }
    val url = PLAY_URL.find(body)?.value
    if (url == null) {
        call.respondText("no-url\n", status = HttpStatusCode.BadRequest)
        return
    }
    if (!dependencies.playAudio(url)) {
        call.respondText("stopping\n", status = HttpStatusCode.ServiceUnavailable)
        return
    }
    call.respondText("playing\n")
}

private suspend fun handleComponentInstall(
    call: OpCall,
    dependencies: ControlPlaneRouteDependencies,
) {
    val parameters = receiveBoundedFormParameters(call) ?: return
    val name = parameters["name"]?.trim().orEmpty()
    val action = parameters["action"]?.trim()?.ifEmpty { "update" } ?: "update"
    val version = parameters["version"]?.trim().orEmpty()
    val allowDowngrade = parameters["allow_downgrade"]?.let { it == "true" || it == "1" } ?: false
    val installedVersion = if (version.isEmpty() || name !in COMPONENT_NAMES || !ReleaseCatalog.validTag(version)) {
        null
    } else {
        dependencies.installedComponentVersion(name)?.takeIf { it.isNotBlank() }
    }
    val versionComparison = installedVersion?.let { current ->
        UpdateChecker.compareCompanionVersions(
            UpdateChecker.stripVariant(version),
            UpdateChecker.stripVariant(current),
        )
    }
    when {
        name !in COMPONENT_NAMES -> call.respondText(
            """{"status":"bad-component"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        action !in COMPONENT_ACTIONS -> call.respondText(
            """{"status":"bad-action"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        version.isNotEmpty() && !ReleaseCatalog.validTag(version) -> call.respondText(
            """{"status":"bad-version"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        installedVersion != null && versionComparison == null -> call.respondText(
            """{"status":"uncomparable-version"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        installedVersion != null && !allowDowngrade && versionComparison!! < 0 -> call.respondText(
            """{"status":"downgrade-refused"}""",
            ContentType.Application.Json,
            HttpStatusCode.Conflict,
        )
        else -> {
            val status = if (dependencies.installComponent(name, action, version)) "started" else "busy"
            call.respondText("""{"status":"$status"}""", ContentType.Application.Json)
        }
    }
}

private suspend fun handleBackup(call: OpCall, dependencies: ControlPlaneRouteDependencies) {
    val parameters = receiveBoundedFormParameters(call) ?: return
    val request = when (val parsed = backupRequest(parameters)) {
        is BackupRequest.Refused -> return call.respond(parsed.answer)
        is BackupRequest.Accepted -> parsed
    }
    val refusal = buildAndDeliverBackup(dependencies, request) { built, release ->
        call.response.headers.append(
            "Content-Disposition",
            "attachment; filename=\"${dependencies.backupFileStem()}-backup.${built.extension}\"",
        )
        call.respondOutputStream(ContentType.Application.OctetStream) {
            try {
                built.file.inputStream().use { input -> input.copyTo(this) }
            } finally {
                release()
            }
        }
    }
    if (refusal != null) call.respond(refusal)
}

/** A backup request's parameters, or the answer refusing them, the same for every door. */
internal sealed interface BackupRequest {
    class Refused(val answer: ControlPlaneAnswer) : BackupRequest
    class Accepted(val companion: CompanionBackupRequest, val passphrase: String) : BackupRequest
}

internal fun backupRequest(parameters: Parameters): BackupRequest {
    val passphrase = parameters["passphrase"].orEmpty()
    val allowPlaintext = parameters["allow_plaintext"]?.let { it == "true" || it == "1" } ?: false
    // Refuse an uninterpretable request before the policy checks below: those answer a request that was
    // understood, and this one was not. `allow_plaintext` above stays lenient on purpose — an unrecognised
    // value there falls to the safe side and only costs the caller an extra explicit acknowledgement,
    // whereas falling to a side here would quietly decide what the backup contains.
    val companionRequest = parseCompanionBackupRequest(parameters["include_companion"])
        ?: return BackupRequest.Refused(
            ControlPlaneAnswer(
                HttpStatusCode.BadRequest,
                """{"ok":false,"error":"invalid-include-companion","message":"include_companion must be true, 1, false or 0. Omit it to include the HA Companion login only when it is installed."}""",
            ),
        )
    if (passphrase.isEmpty() && !allowPlaintext) {
        return BackupRequest.Refused(
            ControlPlaneAnswer(
                HttpStatusCode.BadRequest,
                """{"ok":false,"error":"passphrase-required","message":"A backup contains credentials. Supply a passphrase, or explicitly acknowledge plaintext export with allow_plaintext=1."}""",
            ),
        )
    }
    return BackupRequest.Accepted(companionRequest, passphrase)
}

/**
 * Build one backup in the operation lane and hand it to [deliver], which must call its `release`
 * once it no longer reads the file. Null once delivered, else the answer refusing it; a [deliver] that
 * throws has the artifact released here.
 */
internal suspend fun buildAndDeliverBackup(
    dependencies: ControlPlaneRouteDependencies,
    request: BackupRequest.Accepted,
    deliver: suspend (PanelBackup.Artifact, release: () -> Unit) -> Unit,
): ControlPlaneAnswer? = deliverBackupInLane(
    build = { dependencies.buildBackup(request.companion, request.passphrase) },
    stateUnavailable = { it.stateUnavailable },
    deliver = deliver,
)

/** [buildAndDeliverBackup] for any backup [build] produces: the same lane, progress and refusals. */
internal suspend fun <T : java.io.Closeable> deliverBackupInLane(
    build: suspend () -> T,
    stateUnavailable: (T) -> Boolean,
    requireCompleteRestore: Boolean = false,
    deliver: suspend (T, release: () -> Unit) -> Unit,
): ControlPlaneAnswer? {
    val delivery = BackupDeliveryGate.acquire()
        ?: return ControlPlaneAnswer(HttpStatusCode.Conflict, """{"ok":false,"error":"busy"}""")
    // Every backup owns the destructive/expensive operation lane. Even config-only encrypted bundles
    // run PBKDF2 + AES and must not be multiplied by concurrent unauthenticated LAN requests.
    val progress = InstallProgress.start(
        "Backup",
        InstallPresentation("operation-working", mapOf("owner" to "backup")),
    )
    if (progress == null) {
        delivery.close()
        return ControlPlaneAnswer(HttpStatusCode.Conflict, """{"ok":false,"error":"busy"}""")
    }
    var progressResult = "backup cancelled"
    var progressPresentation: InstallPresentation? = InstallPresentation("backup-cancelled")
    var progressFinished = false
    var deliveryHandedOff = false
    var artifact: T? = null
    val deliveryCleaned = AtomicBoolean(false)
    fun cleanDelivery() {
        if (deliveryCleaned.compareAndSet(false, true)) {
            artifact?.close()
            delivery.close()
        }
    }
    try {
        // The operation ticket protects the interruption check and the capture from concurrent restores.
        if (requireCompleteRestore && InstallProgress.hasInterruptedRestore()) {
            return ControlPlaneAnswer(HttpStatusCode.Conflict, """{"ok":false,"error":"restore-interrupted"}""")
        }
        if (requireCompleteRestore && InstallProgress.isRestoreJournalUnavailable()) {
            return ControlPlaneAnswer(HttpStatusCode.Conflict, """{"ok":false,"error":"restore-custody-unavailable"}""")
        }
        // Own the artifact before anything can cancel the hand-off back from its IO build, so a cancelled
        // request still deletes the sensitive file and releases the lane in `finally`.
        val built = withContext(NonCancellable) { build().also { artifact = it } }
        // The archive records its own incompleteness, but the owner is standing here now: a bundle whose
        // panel state could not be read must not report the same "backup ready" as a whole one, or the
        // silence simply moves from the manifest to the progress line.
        val incomplete = stateUnavailable(built)
        progressResult = if (incomplete) "backup ready without panel state" else "backup ready"
        progressPresentation = InstallPresentation(
            if (incomplete) "backup-ready-state-unavailable" else "backup-ready",
        )
        InstallProgress.finish(progress, progressResult, presentation = progressPresentation)
        progressFinished = true
        deliveryHandedOff = true
        try {
            deliver(built, ::cleanDelivery)
        } catch (error: Throwable) {
            deliveryHandedOff = false
            throw error
        }
        return null
    } catch (_: ByteLimitExceeded) {
        progressResult = "Companion backup is too large"
        val presentation = InstallPresentation("backup-companion-too-large")
        progressPresentation = presentation
        return ControlPlaneAnswer(
            HttpStatusCode.PayloadTooLarge,
            withInstallPresentation("""{"ok":false,"error":"companion-backup-too-large"}""", presentation),
        )
    } catch (error: CompanionBackupUnavailable) {
        progressResult = error.reason
        progressPresentation = error.presentation
        return ControlPlaneAnswer(
            HttpStatusCode.UnprocessableEntity,
            withInstallPresentation("""{"ok":false,"error":${Json.str(error.reason)}}""", error.presentation),
        )
    } catch (_: BackupStagingRetainedException) {
        progressResult = "Sensitive backup staging file retained"
        val presentation = InstallPresentation("backup-staging-retained")
        progressPresentation = presentation
        return ControlPlaneAnswer(
            HttpStatusCode.InsufficientStorage,
            withInstallPresentation(
                """{"ok":false,"error":"backup-staging-retained","message":"Sensitive temporary backup data could not be removed. Check panel storage, then retry; no backup was downloaded."}""",
                presentation,
            ),
        )
    } finally {
        if (!deliveryHandedOff) {
            cleanDelivery()
        }
        if (!progressFinished) {
            InstallProgress.finish(progress, progressResult, presentation = progressPresentation)
        }
    }
}

/** Append optional presentation metadata without rewriting any existing compatibility field. */
private fun withInstallPresentation(legacyJson: String, presentation: InstallPresentation?): String {
    if (presentation == null) return legacyJson
    require(legacyJson.endsWith('}'))
    return legacyJson.dropLast(1) + ",\"presentation\":" + presentation.json() + "}"
}

private val PLAY_URL = Regex("""https?://[^\s"']+""")
private val COMPONENT_NAMES = setOf("companion")
private val COMPONENT_ACTIONS = setOf("update", "reinstall")
internal const val RESTORE_BODY_RECEIPT_DEADLINE_MS = 120_000L
internal const val STANDARD_BODY_RECEIPT_DEADLINE_MS = 30_000L
private const val APK_UPLOAD_RECEIPT_DEADLINE_MS = 600_000L
internal const val APK_FETCH_URL_MAX_CHARS = 2048
internal const val APK_FETCH_REQUEST_ID_MAX_CHARS = 64

/** No standard status says "the operator stopped this"; 499 is the established convention for it. */
private val CLIENT_CLOSED_REQUEST = HttpStatusCode(499, "Client Closed Request")
