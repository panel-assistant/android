package io.panelassistant.android.util

import io.panelassistant.android.DashboardEngine
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Package facts and the engine bound to this process are separate observations. */
internal data class WebViewObservation(
    val profileId: String,
    val sdk: Int,
    val abis: Set<String>,
    val processId: String,
    val pid: Int,
    val processStartedMs: Long,
    val providerPackage: String?,
    val versionName: String?,
    val versionCode: Long?,
    val signers: Set<String>,
    val installerPackage: String?,
    val playManaged: Boolean?,
    val engineVersion: String?,
    val route: String,
    val boundPackage: String? = null,
    val boundVersionName: String? = null,
    val boundVersionCode: Long? = null,
    /** The app data filesystem's free and total bytes; null when unreadable. */
    val dataAvailableBytes: Long? = null,
    val dataTotalBytes: Long? = null,
    val providerLastUpdateMs: Long? = null,
    val providerSourcePath: String? = null,
)

internal data class WebViewApk(
    val pkg: String,
    val versionName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val minSdk: Int,
    val abis: Set<String>,
)

/** Inspected generic APK metadata checked against the panel's installed WebView safety bounds. */
internal data class GenericWebViewCandidate(
    val pkg: String,
    val versionName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val minSdk: Int?,
    val abis: Set<String>,
)

/** Refusal emitted when a generic APK candidate targets the WebView provider and violates its safety bounds. */
internal data class WebViewSafetyRefusal(
    val reason: String,
    val detail: String,
) {
    val httpError: String get() = "webview-${reason.replace('_', '-')}"
}

/** Single-source generic APK admission outcome, carrying provider classification into submission. */
internal sealed class GenericWebViewDecision {
    object NotWebView : GenericWebViewDecision()
    object AdmittedUpgrade : GenericWebViewDecision()
    data class Refused(val refusal: WebViewSafetyRefusal) : GenericWebViewDecision()
}

internal enum class InstalledApkReadback { EXACT, DIFFERENT, UNAVAILABLE }

/** Production IO is injected into the same owner the HTTP and native requests call. */
internal interface WebViewUpdateIo {
    val directory: File
    fun observe(): WebViewObservation
    fun inspect(file: File): WebViewApk?
    fun readReceipt(): JSONObject?
    fun writeReceipt(receipt: JSONObject)
    fun deleteReceipt()
    /** Null when [destination] holds the response; otherwise why not (`transaction.cause`). */
    fun download(spec: WebViewSpec, destination: File): String?
    fun installedReadback(spec: WebViewSpec): InstalledApkReadback
    suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome
    fun readOwnership(): JSONObject?
    fun writeOwnership(record: JSONObject)
    fun currentBinding(): WebViewOwnershipBinding?
    fun captureOwnershipPreSubmit(pkg: String): WebViewPreSubmitCapture?
    fun readInstalledPackageSnapshot(pkg: String): WebViewInstalledSnapshot?
    fun readCompletionWitness(): JSONObject? = null
    fun clearCompletionWitness(): Boolean = true
}

/** One owner-started, pinned, ordinary package replacement. Observing never submits an install. */
internal class WebViewUpdate(
    private val scope: CoroutineScope,
    private val candidate: () -> Pair<String, WebViewSpec>?,
    private val io: WebViewUpdateIo,
    private val requestRebind: () -> Boolean = { false },
    private val policy: () -> WebViewPolicy = { WebViewPolicy.EMPTY },
) {
    private data class VerifiedProvider(val spec: WebViewSpec, val updated: Long, val source: String)
    private var verifiedArchive: VerifiedProvider? = null
    private var verifiedOwnership: VerifiedOwnership? = null

    private fun archiveMatches(spec: WebViewSpec, observed: WebViewObservation, requireReadback: Boolean): Boolean {
        // A replacement can keep its version and signer. PackageManager also identifies its install time and APK path.
        val identity = if (observed.providerPackage == spec.packageName &&
            observed.versionCode == spec.versionCode && observed.versionName == spec.version &&
            observed.signers == setOf(spec.certSha256) && observed.providerLastUpdateMs != null && observed.providerSourcePath != null
        ) VerifiedProvider(spec, observed.providerLastUpdateMs, observed.providerSourcePath) else null
        if (!requireReadback && identity != null && identity == verifiedArchive) return true
        verifiedArchive = null
        return (io.installedReadback(spec) == InstalledApkReadback.EXACT).also { if (it) verifiedArchive = identity }
    }

    private val leases = WebViewStageLeases(io.directory)
    private var retained = emptyList<JSONObject>()
    private var selectedLease: JSONObject? = null
    private var loaded = false
    private var unreadable = false
    private var receipt: JSONObject? = null
    private var ownershipLoaded = false
    private var ownershipUnreadable = false
    private var ownershipReadbackUnavailable = false
    private var ownership: JSONObject? = null
    private var pendingOwnershipTransition: JSONObject? = null
    private var active: InstallProgress.Ticket? = null
    private var rebindRequested = false

    data class Reply(val status: Int, val body: JSONObject)

    /**
     * Home Assistant's copy of the pinned APK, offered over the Panel Assistant session for a panel that
     * cannot reach the download host: its declared hash and size, and a one-use fetch into a file (null
     * when the reference is unusable). It only carries the pinned bytes; the stage is admitted as any other.
     */
    class Blob(val sha256: String, val size: Long?, val fetch: (suspend (File) -> PanelAssistantBlobs.Fetched)?)

    fun observe(): JSONObject = synchronized(lock) {
        val observation = io.observe()
        val selected = candidate()
        val pendingReadback = loadAndReconcile(observation, selected?.second)
        maybeRebind(observation)
        snapshot(observation, selected, pendingReadback)
    }

    fun acknowledgeMirror(revision: Int?, panelId: String?): Reply = synchronized(lock) {
        val observation = io.observe()
        val selected = candidate()
        val pendingReadback = loadAndReconcile(observation, selected?.second)
        fun answer(status: Int, accepted: Boolean, reason: String? = null) =
            Reply(status, snapshot(observation, selected, pendingReadback)
                .put("accepted", accepted)
                .also { if (reason != null) it.put("reason", reason) })
        val binding = runCatching { io.currentBinding() }.getOrNull()
        val current = ownership
        if (revision == null || revision < 1 || panelId == null || binding == null || panelId != binding.panelId) {
            return@synchronized answer(400, false, "invalid_request")
        }
        if (ownershipUnreadable) return@synchronized answer(503, false, "ownership_unreadable")
        if (pendingOwnershipTransition != null) return@synchronized answer(503, false, "ownership_unavailable")
        if (current == null || current.optString("panel_id") != binding.panelId) {
            return@synchronized answer(409, false, "no_record")
        }
        val currentRevision = current.optInt("revision", 0)
        if (revision > currentRevision) return@synchronized answer(409, false, "revision_mismatch")
        val currentAcked = current.optInt("mirror_acked_revision", 0)
        if (revision > currentAcked) {
            val updated = JSONObject(current.toString()).put("mirror_acked_revision", revision)
            try {
                saveOwnership(updated, clearReadbackUnavailable = false)
            } catch (_: Exception) {
                return@synchronized answer(503, false, "ownership_unavailable")
            }
        }
        answer(200, true)
    }

    fun install(
        requestId: String?,
        artifactSha256: String?,
        blob: Blob? = null,
        /** The caller's grant, checked once more immediately before the package is installed. */
        admit: () -> Boolean = { true },
    ): Reply = synchronized(lock) {
        val observation = io.observe()
        val selected = candidate()
        val pendingReadback = loadAndReconcile(observation, selected?.second)
        fun answer(
            status: Int, accepted: Boolean, reason: String? = null,
            displayed: JSONObject? = selectedReceipt(selected?.second),
        ) =
            Reply(status, snapshot(observation, selected, pendingReadback, displayed).put("accepted", accepted)
                .also { if (reason != null) it.put("reason", reason) })
        if (requestId == null || !REQUEST_ID.matches(requestId) || artifactSha256 == null || !SHA256.matches(artifactSha256) ||
            (blob != null && blob.sha256 != artifactSha256)
        ) {
            return@synchronized answer(400, false, "invalid_request")
        }
        maybeRebind(observation)
        (listOfNotNull(receipt) + retained).firstOrNull {
            it.optString("request_id") == requestId || requestId in priorRequestIds(it)
        }?.let {
            return@synchronized if (it.optString("artifact_sha256") == artifactSha256) answer(200, true, displayed = it)
            else answer(409, false, "request_conflict")
        }
        if (active != null || (InstallProgress.running && InstallProgress.component == "WebView")) {
            return@synchronized answer(409, false, "busy")
        }
        if (!scope.isActive) return@synchronized answer(503, false, "service_stopping")
        val activePolicy = policy()
        val reason = refusal(observation, selected?.second, artifactSha256, pendingReadback, activePolicy)
        if (reason != null) return@synchronized answer(200, false, reason)
        val spec = requireNotNull(selected).second
        if (artifactSha256 != spec.apkSha256) return@synchronized answer(409, false, "candidate_changed")
        // Keep the installed transaction visible until this process binds the replacement provider.
        if (awaitsRebind(observation, spec)) return@synchronized answer(200, false)
        val unresolved = receipt?.takeIf {
            pendingReadback == InstalledApkReadback.DIFFERENT && it.optString("artifact_sha256") == spec.apkSha256
        }
        val ticket = InstallProgress.start("WebView") ?: return@synchronized answer(409, false, "busy")
        try {
            // Publish custody before switching receipts. Recovery ignores a duplicate of the current digest.
            receipt?.takeIf { it.getString("artifact_sha256") != artifactSha256 }?.let(leases::write)
            save(transaction(requestId, spec, observation.processId, "downloading").carryRetry(unresolved, true))
            selectedLease = null
        } catch (_: Exception) {
            InstallProgress.finish(ticket, "WebView receipt could not be saved")
            return@synchronized answer(503, false, "receipt_unavailable")
        }
        runCatching { retained = leases.reconcile(artifactSha256, artifactSha256) }
        active = ticket
        val job = scope.launch(Dispatchers.IO) { runInstall(requestId, spec, ticket, blob, unresolved, admit) }
        // Completion also runs when a cancelled parent prevents the coroutine body from starting.
        job.invokeOnCompletion {
            synchronized(lock) {
                if (active === ticket) {
                    val pending = receipt
                    if (pending?.optString("request_id") == requestId && pending.optString("state") in setOf("downloading", "verified")) {
                        runCatching {
                            save(JSONObject(pending.toString()).put("state", "deferred").put("reason", "interrupted"))
                        }
                    }
                    active = null
                }
            }
        }
        InstallProgress.finishOnFailure(ticket, job)
        answer(202, true)
    }

    /**
     * Deletes a staged APK that no install reads or will use again; null keeps it. An install still running, or one
     * that may have been submitted and is not settled, keeps its stage, and so does the update this panel can still
     * make. A partial download is never resumed. [stillEligible] repeats the clean-up's own proof under this lock.
     */
    fun deleteUnusedStage(stage: File, stillEligible: () -> Boolean): Boolean? = synchronized(lock) {
        val observation = io.observe()
        val spec = candidate()?.second
        val pendingReadback = loadAndReconcile(observation, spec)
        val running = active != null || (InstallProgress.running && InstallProgress.component == "WebView")
        val unsettled = (listOfNotNull(receipt) + retained).any {
            stage.name.startsWith(it.optString("artifact_sha256")) && needsReadback(it)
        }
        val wanted = spec != null && stage.name == stage(spec).name &&
            refusal(observation, spec, pendingReadback = pendingReadback) != "current"
        if (unreadable || running || unsettled || wanted || !stillEligible()) null else stage.delete()
    }

    private fun loadAndReconcile(observation: WebViewObservation, spec: WebViewSpec?): InstalledApkReadback? {
        // A replacement HTTP owner in the same process must see the running owner's final receipt.
        if (!loaded || active == null) {
            loaded = true
            try {
                receipt = io.readReceipt()
                receipt?.let {
                    require(validReceipt(it))
                }
                unreadable = false
            } catch (_: Exception) {
                unreadable = true
                receipt = null
            }
        }
        if (!ownershipLoaded || active == null) {
            ownershipLoaded = true
            try {
                val read = io.readOwnership()
                if (read != null) require(WebViewOwnership.validRecord(read))
                ownership = read
                ownershipUnreadable = false
            } catch (_: Exception) {
                ownershipUnreadable = true
                ownership = null
                verifiedOwnership = null
            }
        }
        val previous = receipt
        val candidateSpec = spec?.takeIf { it.apkSha256 == previous?.optString("artifact_sha256") }
        if (active != null || (InstallProgress.running && InstallProgress.component == "WebView")) {
            return InstalledApkReadback.UNAVAILABLE.takeIf { candidateSpec != null && previous != null && needsReadback(previous) }
        }
        reconcileOwnership(observation)
        selectedLease = null
        retained = emptyList()
        if (unreadable) return null
        try {
            retained = leases.reconcile(previous?.getString("artifact_sha256"), spec?.apkSha256)
            if (spec != null) {
                val archived = retained.firstOrNull { it.getString("artifact_sha256") == spec.apkSha256 }
                selectedLease = when {
                    archived == null -> null
                    (needsReadback(archived) || isPackageManagerRejection(archived)) &&
                        archiveMatches(spec, observation, requireReadback = true) -> {
                        val installed = reconcileReceipt(archived, "installed", null)
                        leases.write(installed)
                        retained = retained.map { if (it === archived) installed else it }
                        leases.retire(spec.apkSha256)
                        installed
                    }
                    archived.getString("state") == "installed" &&
                        !archiveMatches(spec, observation, requireReadback = false) -> null
                    else -> archived
                }
            }
        } catch (_: Exception) {
            unreadable = true
            return null
        }
        if (previous == null) return null
        val state = previous.optString("state")
        if (candidateSpec != null && state in setOf("installed", "rejected") && !needsReadback(previous)) {
            leases.retire(candidateSpec.apkSha256)
        }
        val legacyRefusal = state == "rejected" && previous.optString("reason") == "install_refused"
        // The package readback must agree before durable state goes; it stops at the version on a rolled-back panel.
        if (state == "installed" && candidateSpec != null && providerOlder(observation, candidateSpec) &&
            io.installedReadback(candidateSpec) == InstalledApkReadback.DIFFERENT
        ) {
            if (leases.retire(candidateSpec.apkSha256)) runCatching { io.deleteReceipt() }.onSuccess { receipt = null }
            return null
        }
        // Old receipts applied the same label to transient failures and actual package rejections.
        val readback = candidateSpec?.takeIf {
            legacyRefusal || needsReadback(previous) || isPackageManagerRejection(previous)
        }?.let(io::installedReadback)
        val pendingReadback = readback.takeIf { needsReadback(previous) }
        val (next, reason) = when {
            readback == InstalledApkReadback.EXACT -> "installed" to null
            legacyRefusal -> "deferred" to "install_unavailable"
            state == "downloading" || state == "verified" -> "deferred" to "interrupted"
            else -> return pendingReadback
        }
        runCatching { save(reconcileReceipt(previous, next, reason)) }
            .onSuccess { if (next == "installed" && candidateSpec != null) leases.retire(candidateSpec.apkSha256) }
        if (receipt === previous) return pendingReadback
        return pendingReadback.takeUnless { next == "installed" }
    }

    private fun reconcileReceipt(previous: JSONObject, state: String, reason: String?): JSONObject =
        JSONObject(previous.toString()).put("state", state).put("reason", reason ?: JSONObject.NULL).also {
            if (state == "installed") {
                it.remove("cause")
                it.remove(AWAITING_READBACK)
                if (previous.has(READBACK_PROCESS_ID)) it.put("process_id", previous.getString(READBACK_PROCESS_ID))
                it.remove(READBACK_PROCESS_ID)
            }
        }

    private suspend fun runInstall(
        requestId: String, spec: WebViewSpec, ticket: InstallProgress.Ticket, blob: Blob?, unresolved: JSONObject?,
        admit: () -> Boolean,
    ) {
        val completed = stage(spec)
        val partial = File(completed.path + ".part")
        var result = "deferred"
        var reason: String? = "interrupted"
        var cause: String? = null
        var supplied: String? = null
        var admissionRefusal: String? = null
        var preparedPlan: WebViewOwnership.PreparedPlan? = null
        var preparedRecord: JSONObject? = null
        fun hasMatchingWitness(prep: JSONObject): Boolean =
            WebViewOwnership.witnessMatchesPrepared(runCatching { io.readCompletionWitness() }.getOrNull(), prep)
        fun settlePrepared(mayHaveCommitted: Boolean) {
            val prep = preparedRecord ?: return
            val plan = preparedPlan ?: return
            if (mayHaveCommitted && hasMatchingWitness(prep)) {
                synchronized(lock) {
                    if (preparedRecord !== prep) return
                    preparedRecord = null
                    preparedPlan = null
                    reconcileOwnership(io.observe())
                }
                return
            }
            val live = if (mayHaveCommitted) null else runCatching { io.readInstalledPackageSnapshot(spec.packageName) }.getOrNull()
            synchronized(lock) {
                if (preparedRecord !== prep) return
                val settled = WebViewOwnership.abortPrepared(prep, plan, mayHaveCommitted, live)
                if (settled != null) {
                    val saved = persistOwnershipOrHold(settled)
                    if (saved) runCatching { io.clearCompletionWitness() }
                    verifiedOwnership = if (saved && settled.optString("state") == WebViewOwnership.STATE_COMMITTED &&
                        live != null && live.lastUpdateMs != null
                    ) {
                        VerifiedOwnership(live.pkg, live.versionCode, live.versionName, live.signers, live.lastUpdateMs, live.sourcePath, live.apkSha256)
                    } else null
                } else {
                    verifiedOwnership = null
                }
                preparedRecord = null
                preparedPlan = null
            }
        }
        try {
            io.directory.mkdirs()
            partial.delete()
            val initialObservation = io.observe()
            val initialPolicy = policy()
            // A resumed complete stage is never trusted by presence, filename, or an old receipt.
            if (!validStage(completed, spec, initialObservation, initialPolicy)) {
                completed.delete()
                // Home Assistant's copy goes first: its one-use reference expires minutes after the request.
                supplied = blob?.let { offered ->
                    val fetched = offered.fetch?.takeIf { offered.size == spec.size }?.let { fetchBlob(it, partial) }
                    when {
                        fetched == null -> "mismatch"
                        fetched == PanelAssistantBlobs.Fetched.WRITTEN && validStage(partial, spec, initialObservation, initialPolicy) -> "fetched"
                        fetched == PanelAssistantBlobs.Fetched.UNAVAILABLE || fetched == PanelAssistantBlobs.Fetched.DISK_FULL -> "unavailable"
                        else -> "mismatch"
                    }
                }
                if (supplied != "fetched") {
                    // An unusable blob's bytes go first: left in place they count against the free space the
                    // download checks before it starts, and a disk with room for one copy reports no_space.
                    partial.delete()
                    io.download(spec, partial)?.let { reason = "download_failed"; cause = it; return }
                    if (!validStage(partial, spec, initialObservation, initialPolicy)) { result = "rejected"; reason = "artifact_mismatch"; return }
                }
                if (!partial.renameTo(completed)) { reason = "staging_failed"; return }
            }
            synchronized(lock) {
                save(transaction(requestId, spec, io.observe().processId, "verified", supplied = supplied).carryRetry(unresolved, true))
            }
            val outcome = io.install(completed) {
                synchronized(lock) {
                    val latest = io.observe()
                    val latestPolicy = policy()
                    val refusal = if (candidate()?.second != spec) "candidate_changed"
                    else refusal(latest, spec, pendingReadback = unresolved?.let { io.installedReadback(spec) }, activePolicy = latestPolicy)
                    val blocked = refusal ?: "artifact_mismatch".takeUnless { validStage(completed, spec, latest, latestPolicy) }
                        ?: "rest_api_off".takeUnless { admit() }
                    admissionRefusal = blocked
                    if (blocked != null) InstallOutcome.Retryable(blocked)
                    else {
                        val capture = runCatching { io.captureOwnershipPreSubmit(spec.packageName) }.getOrNull()
                        val ownershipBlocked = WebViewOwnership.preSubmitRefusal(capture)
                        if (ownershipBlocked != null) {
                            admissionRefusal = ownershipBlocked
                            return@install InstallOutcome.Retryable(ownershipBlocked)
                        }
                        val plan = try {
                            WebViewOwnership.prepare(ownership, requireNotNull(capture), requestId, spec)
                        } catch (_: Exception) {
                            admissionRefusal = "ownership_unavailable"
                            return@install InstallOutcome.Retryable("ownership_unavailable")
                        }
                        if (!runCatching { io.clearCompletionWitness() }.getOrDefault(false)) {
                            admissionRefusal = "ownership_unavailable"
                            return@install InstallOutcome.Retryable("ownership_unavailable")
                        }
                        try {
                            saveOwnership(plan.record)
                            verifiedOwnership = null
                            preparedPlan = plan
                            preparedRecord = plan.record
                        } catch (_: Exception) {
                            admissionRefusal = "ownership_unavailable"
                            return@install InstallOutcome.Retryable("ownership_unavailable")
                        }
                        try {
                            // Durable before any submission: process/socket loss can never authorize replay.
                            save(transaction(requestId, spec, latest.processId, "submitted_unknown", supplied = supplied).carryRetry(unresolved, false))
                            null
                        } catch (_: Exception) {
                            val live = runCatching { io.readInstalledPackageSnapshot(spec.packageName) }.getOrNull()
                            WebViewOwnership.abortPrepared(plan.record, plan, false, live)?.let(::persistOwnershipOrHold)
                            preparedPlan = null
                            preparedRecord = null
                            InstallOutcome.Retryable("receipt_unavailable")
                        }
                    }
                }
            }
            when (outcome) {
                InstallOutcome.Succeeded -> {
                    result = if (io.installedReadback(spec) == InstalledApkReadback.EXACT) "installed" else "submitted_unknown"
                    reason = if (result == "installed") null else "readback_unavailable"
                    val hasWitness = synchronized(lock) { preparedRecord?.let(::hasMatchingWitness) == true }
                    val snap = if (!hasWitness && result == "installed") {
                        runCatching { io.readInstalledPackageSnapshot(spec.packageName) }.getOrNull()
                    } else null
                    synchronized(lock) {
                        val prep = preparedRecord
                        val plan = preparedPlan
                        if (prep != null && plan != null) {
                            preparedRecord = null
                            preparedPlan = null
                            if (prep.optString("state") != WebViewOwnership.STATE_PREPARED) {
                                verifiedOwnership = null
                            } else if (hasWitness) {
                                reconcileOwnership(io.observe())
                            } else {
                                val settled = WebViewOwnership.commit(prep, plan, requestId, spec, snap)
                                val saved = persistOwnershipOrHold(settled)
                                if (saved) runCatching { io.clearCompletionWitness() }
                                verifiedOwnership = if (saved && settled.optString("state") == WebViewOwnership.STATE_COMMITTED &&
                                    snap != null && snap.lastUpdateMs != null
                                ) {
                                    VerifiedOwnership(snap.pkg, snap.versionCode, snap.versionName, snap.signers, snap.lastUpdateMs, snap.sourcePath, snap.apkSha256)
                                } else null
                            }
                        }
                    }
                }
                is InstallOutcome.Rejected -> {
                    result = "rejected"
                    reason = PACKAGE_MANAGER_REJECTED
                    cause = outcome.presentation?.params?.get("install_reason")
                    settlePrepared(mayHaveCommitted = false)
                }
                is InstallOutcome.Retryable -> {
                    result = if (outcome.mayHaveCommitted) "submitted_unknown" else "deferred"
                    reason = when {
                        outcome.mayHaveCommitted -> "reply_lost"
                        admissionRefusal in OWNERSHIP_ADMISSION_REFUSALS -> admissionRefusal
                        admissionRefusal == "readback_unavailable" -> "readback_unavailable"
                        admissionRefusal == "rest_api_off" -> "rest_api_off"
                        unresolved != null && admissionRefusal == "artifact_mismatch" -> "artifact_mismatch"
                        else -> "install_unavailable"
                    }
                    cause = outcome.presentation?.params?.get("install_reason")
                    settlePrepared(mayHaveCommitted = outcome.mayHaveCommitted)
                }
            }
        } catch (_: Exception) {
            synchronized(lock) {
                if (receipt?.optString("request_id") == requestId && receipt?.optString("state") == "submitted_unknown") {
                    result = "submitted_unknown"; reason = "reply_lost"
                }
                else reason = "operation_failed"
            }
            settlePrepared(mayHaveCommitted = result == "submitted_unknown")
        } finally {
            val submitted = synchronized(lock) {
                result == "submitted_unknown" ||
                    (receipt?.optString("request_id") == requestId && receipt?.optString("state") == "submitted_unknown")
            }
            settlePrepared(mayHaveCommitted = submitted)
            partial.delete()
            synchronized(lock) {
                runCatching {
                    val next = transaction(requestId, spec, io.observe().processId, result, reason, cause, supplied)
                    // A failed retry still consumes its ID and cannot settle a possible earlier commit.
                    save(next.carryRetry(unresolved, result == "deferred" || reason == "artifact_mismatch"))
                }.onSuccess {
                    if ((result == "installed" || result == "rejected") && !needsReadback(checkNotNull(receipt))) {
                        leases.retire(spec.apkSha256)
                    }
                }
                active = null
                InstallProgress.finish(ticket, if (result == "installed") "WebView installed" else "WebView update deferred: ${reason ?: result}")
                maybeRebind(io.observe())
            }
        }
    }

    private suspend fun fetchBlob(fetch: suspend (File) -> PanelAssistantBlobs.Fetched, partial: File) = try {
        fetch(partial)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        PanelAssistantBlobs.Fetched.UNAVAILABLE
    }

    /** Only a durably verified package replacement can request the existing deferred process boundary. */
    private fun maybeRebind(observed: WebViewObservation) {
        if (active != null || InstallProgress.running || rebindRequested) return
        val spec = candidate()?.second ?: return
        if (awaitsRebind(observed, spec)) rebindRequested = requestRebind()
    }

    /**
     * The installed package carries the candidate but this process still runs the engine it started with.
     * Only the process that recorded the install waits for the restart: a later process bound whatever was
     * installed when it started, so a restart there cannot change the engine and would only repeat.
     */
    private fun selectedReceipt(spec: WebViewSpec?): JSONObject? =
        selectedLease?.takeIf { it.optString("artifact_sha256") == spec?.apkSha256 } ?: receipt

    private fun awaitsRebind(
        observed: WebViewObservation, spec: WebViewSpec, transaction: JSONObject? = selectedReceipt(spec),
    ): Boolean {
        val installed = transaction ?: return false
        return installed.optString("state") == "installed" && installed.optString("artifact_sha256") == spec.apkSha256 &&
            installed.optString("process_id") == observed.processId &&
            observed.providerPackage == spec.packageName && observed.versionCode != null &&
            observed.versionCode >= spec.versionCode && boundOld(observed, spec)
    }

    /** The provider package is positively older than the candidate; an unread version never counts. */
    private fun providerOlder(observed: WebViewObservation, spec: WebViewSpec): Boolean =
        observed.providerPackage == spec.packageName && observed.versionCode != null && observed.versionCode < spec.versionCode

    private fun boundOld(observed: WebViewObservation, spec: WebViewSpec): Boolean =
        observed.boundPackage == spec.packageName &&
            ((observed.boundVersionCode != null && observed.boundVersionCode < spec.versionCode) ||
                (observed.engineVersion?.let { compareEngine(it, spec.version) }?.let { it < 0 } == true))

    private fun stage(spec: WebViewSpec) = File(io.directory, "${spec.apkSha256}.apk")

    private fun validStage(
        file: File,
        spec: WebViewSpec,
        observed: WebViewObservation,
        activePolicy: WebViewPolicy,
    ): Boolean = runCatching {
        if (!file.isFile || file.length() != spec.size || AppInstaller.sha256(file) != spec.apkSha256) return@runCatching false
        val apk = io.inspect(file) ?: return@runCatching false
        val apkMajor = apk.versionName.substringBefore('.').toIntOrNull() ?: 0
        apk.pkg == spec.packageName && activePolicy.admitsPackage(apk.pkg) &&
            apk.versionName == spec.version && activePolicy.admitsMajor(apkMajor) &&
            apk.versionCode == spec.versionCode &&
            apk.signers == setOf(spec.certSha256) &&
            apk.minSdk == spec.minSdk && observed.sdk >= apk.minSdk &&
            apk.abis == spec.abis && abisCompatible(observed.abis, apk.abis, activePolicy)
    }.getOrDefault(false)

    private fun save(value: JSONObject) { io.writeReceipt(value); receipt = value }

    private fun saveOwnership(value: JSONObject, clearReadbackUnavailable: Boolean = true) {
        require(WebViewOwnership.validRecord(value)) { "invalid WebView ownership record" }
        io.writeOwnership(value)
        ownership = JSONObject(value.toString())
        ownershipUnreadable = false
        if (clearReadbackUnavailable) ownershipReadbackUnavailable = false
        pendingOwnershipTransition = null
    }

    private fun persistOwnershipOrHold(value: JSONObject): Boolean =
        runCatching { saveOwnership(value) }.onFailure {
            verifiedOwnership = null
            pendingOwnershipTransition = JSONObject(value.toString())
        }.isSuccess

    private fun reconcileOwnership(observation: WebViewObservation) {
        pendingOwnershipTransition?.let { pending ->
            if (!persistOwnershipOrHold(pending)) return
            if (ownership?.optString("state") != WebViewOwnership.STATE_PREPARED) {
                runCatching { io.clearCompletionWitness() }
            }
        }
        val result = WebViewOwnership.reconcile(
            ownership, ownershipUnreadable, runCatching { io.currentBinding() }.getOrNull(),
            observation, verifiedOwnership, io::readInstalledPackageSnapshot, io::readCompletionWitness,
        )
        verifiedOwnership = result.verifiedCache
        ownershipReadbackUnavailable = result.readbackUnavailable
        val saved = result.updatedRecord?.let { persistOwnershipOrHold(it) } ?: true
        if (saved && result.clearWitness) {
            runCatching { io.clearCompletionWitness() }
        }
    }

    private fun ownershipProjection(observed: WebViewObservation): JSONObject = WebViewOwnership.project(
        ownership, ownershipUnreadable, ownershipReadbackUnavailable,
        runCatching { io.currentBinding() }.getOrNull(), observed,
        persistFailed = pendingOwnershipTransition != null,
    )

    private fun priorRequestIds(value: JSONObject): List<String> =
        value.optJSONArray(PRIOR_REQUEST_IDS)?.let { ids -> List(ids.length()) { ids.optString(it) } }.orEmpty()

    private fun JSONObject.carryRetry(previous: JSONObject?, awaitingReadback: Boolean): JSONObject {
        if (previous == null) return this
        val prior = priorRequestIds(previous) + previous.getString("request_id")
        put(PRIOR_REQUEST_IDS, JSONArray(prior.take(1) + prior.drop(1).takeLast(PRIOR_REQUEST_LIMIT - 1)))
        if (awaitingReadback) {
            put(AWAITING_READBACK, true)
            put(READBACK_PROCESS_ID, previous.optString(READBACK_PROCESS_ID, previous.optString("process_id")))
        }
        return this
    }

    private fun holdsArtifact(sha256: String) = (listOfNotNull(receipt) + retained).any {
        it.optString("artifact_sha256") == sha256 && isPackageManagerRejection(it)
    }

    private fun currentDespiteUnknown(observed: WebViewObservation, spec: WebViewSpec): Boolean =
        observed.providerPackage == spec.packageName && observed.signers == setOf(spec.certSha256) &&
            observed.boundPackage == observed.providerPackage &&
            observed.versionCode != null && observed.versionCode >= spec.versionCode &&
            observed.boundVersionCode != null && observed.boundVersionCode >= spec.versionCode &&
            observed.engineVersion?.let { compareEngine(it, spec.version) }?.let { it >= 0 } == true

    private fun refusal(
        observed: WebViewObservation,
        spec: WebViewSpec?,
        requestedSha256: String? = spec?.apkSha256,
        pendingReadback: InstalledApkReadback? = null,
        activePolicy: WebViewPolicy = policy(),
    ): String? = when {
        unreadable -> "receipt_unreadable"
        ownershipUnreadable -> "ownership_unreadable"
        pendingOwnershipTransition != null -> "ownership_unavailable"
        spec == null -> "no_candidate"
        selectedLease?.let { it.optString("artifact_sha256") == spec.apkSha256 && needsReadback(it) } == true ->
            if (currentDespiteUnknown(observed, spec)) "current" else "submitted_unknown"
        spec.installClass != "same_package_same_signer" -> "unsupported_install_class"
        observed.sdk < spec.minSdk || (spec.maxSdk != null && observed.sdk > spec.maxSdk) || !activePolicy.admitsMajor(spec.major) -> "unsupported_sdk"
        !abisCompatible(observed.abis, spec.abis, activePolicy) -> "unsupported_abi"
        !activePolicy.admitsPackage(spec.packageName) || observed.providerPackage != spec.packageName -> "different_provider"
        observed.playManaged == true -> "play_managed"
        observed.playManaged == null -> "installer_unknown"
        observed.signers != setOf(spec.certSha256) -> "signer_mismatch"
        observed.versionCode == null || observed.engineVersion == null -> "version_unknown"
        observed.versionCode > spec.versionCode -> "current"
        compareEngine(observed.engineVersion, spec.version) == null -> "version_unknown"
        compareEngine(observed.engineVersion, spec.version)!! > 0 -> "current"
        // An equal version can carry different bytes. Exact APK readback clears a durable rejection in reconciliation.
        requestedSha256 == spec.apkSha256 && holdsArtifact(spec.apkSha256) -> PACKAGE_MANAGER_REJECTED
        pendingReadback != null && pendingReadback != InstalledApkReadback.DIFFERENT -> "readback_unavailable"
        pendingReadback == null && observed.versionCode == spec.versionCode &&
            compareEngine(observed.engineVersion, spec.version) == 0 -> "current"
        !storageAdmits(observed, spec) -> "insufficient_storage"
        observed.route == "none" -> "no_install_route"
        else -> null
    }

    /**
     * PackageManager needs the stage, its own session copy, and the installed APK plus its stored native
     * libraries (about one more APK size) to coexist above Android's low-storage reserve (10% of /data, at
     * most 500 MiB); Android 8.1 refused a 245 MB provider at 1 GB free. An unreadable filesystem never refuses.
     */
    private fun storageAdmits(observed: WebViewObservation, spec: WebViewSpec): Boolean {
        val available = observed.dataAvailableBytes ?: return true
        val total = observed.dataTotalBytes ?: return true
        val staged = stage(spec).let { it.isFile && it.length() == spec.size }
        val required = minOf(total / 10, LOW_STORAGE_RESERVE_MAX) + (if (staged) 0L else spec.size) + 3 * spec.size
        return available >= required
    }

    private fun snapshot(
        observed: WebViewObservation, selected: Pair<String, WebViewSpec>?, pendingReadback: InstalledApkReadback?,
        displayed: JSONObject? = selectedReceipt(selected?.second),
    ): JSONObject {
        val spec = selected?.second
        val reason = refusal(observed, spec, pendingReadback = pendingReadback)
        val transaction = displayed?.let { JSONObject(it.toString()) }
        val progress = InstallProgress.presentationSnapshot()
        // Disk stays uncertain before submission. Only the live shared owner can say it is still working.
        if (transaction?.optString("state") == "submitted_unknown" && displayed === receipt && progress.running && progress.component == "WebView") {
            transaction.put("state", "installing")
        } else if (transaction != null && transaction.optString("state") in setOf("deferred", "rejected") &&
            transaction.optBoolean(AWAITING_READBACK) && reason != "current"
        ) {
            val archived = displayed === selectedLease && reason == "submitted_unknown"
            val blocked = reason != null && reason != "readback_unavailable"
            val unpublished = transaction.optString("reason") == "download_failed" && transaction.optString("cause") == "not_found"
            // A live refusal or a missing download cannot settle earlier PackageManager uncertainty.
            if (archived || (displayed === receipt && pendingReadback != null && (blocked || unpublished))) {
                transaction.put("state", "submitted_unknown")
            }
        }
        transaction?.remove(AWAITING_READBACK)
        transaction?.remove(READBACK_PROCESS_ID)
        transaction?.remove(PRIOR_REQUEST_IDS)
        // Package readback finishes before a deferred process boundary can bind the new engine.
        if (transaction != null && spec != null && awaitsRebind(observed, spec, displayed)) {
            transaction.put("state", "installing")
        }
        return JSONObject().put("schema", 1).put("supported", true).put("accepts_blob", true).put("eligible", reason == null)
            .put("reason", reason ?: JSONObject.NULL).put("profile_id", observed.profileId)
            .put("android_sdk", observed.sdk).put("supported_abis", JSONArray(observed.abis.toList()))
            .put("process", JSONObject().put("id", observed.processId).put("pid", observed.pid).put("started_elapsed_ms", observed.processStartedMs))
            .put("provider", JSONObject().put("package", observed.providerPackage ?: JSONObject.NULL)
                .put("version_name", observed.versionName ?: JSONObject.NULL).put("version_code", observed.versionCode ?: JSONObject.NULL)
                .put("signer_sha256", JSONArray(observed.signers.toList())).put("installer_package", observed.installerPackage ?: JSONObject.NULL)
                .put("play_managed", observed.playManaged ?: JSONObject.NULL).put("engine_version", observed.engineVersion ?: JSONObject.NULL))
            // The engine that draws the dashboard when this build bundles one; null while the provider above does.
            .put("renderer", DashboardEngine.bundled?.let { JSONObject().put("engine", it.engine).put("version", it.version) } ?: JSONObject.NULL)
            .put("process_provider", JSONObject().put("package", observed.boundPackage ?: JSONObject.NULL)
                .put("version_name", observed.boundVersionName ?: JSONObject.NULL).put("version_code", observed.boundVersionCode ?: JSONObject.NULL)
                .put("source", "process_default_user_agent"))
            .put("candidate", if (spec == null) JSONObject.NULL else JSONObject()
                .put("artifact_id", selected.first).put("package", spec.packageName).put("version_name", spec.version)
                .put("version_code", spec.versionCode).put("engine_version", spec.version).put("sha256", spec.apkSha256)
                .put("signer_sha256", JSONArray(listOf(spec.certSha256))).put("abis", JSONArray(spec.abis.toList()))
                .put("min_sdk", spec.minSdk).put("max_sdk", spec.maxSdk ?: JSONObject.NULL).put("size", spec.size).put("install_class", spec.installClass))
            .put("transaction", transaction ?: JSONObject.NULL)
            .put("ownership", ownershipProjection(observed))
    }

    private fun transaction(
        id: String, spec: WebViewSpec, process: String, state: String, reason: String? = null, cause: String? = null, supplied: String? = null,
    ) = JSONObject()
        .put("schema", 1).put("request_id", id).put("artifact_sha256", spec.apkSha256).put("state", state)
        .put("reason", reason ?: JSONObject.NULL).put("process_id", process)
        .also { if (cause != null) it.put("cause", cause) }.also { if (supplied != null) it.put("supplied", supplied) }

    companion object {
        // Replacement server owners share the receipt and digest paths in this process.
        private val lock = Any()
        private val REQUEST_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
        private val SHA256 = Regex("^[0-9a-f]{64}$")
        private const val AWAITING_READBACK = "awaiting_readback"
        private const val READBACK_PROCESS_ID = "readback_process_id"
        private const val PRIOR_REQUEST_IDS = "prior_request_ids"
        // Keep the original and recent IDs within the 4 KiB atomic receipt limit (80-byte request IDs).
        private const val PRIOR_REQUEST_LIMIT = 32
        private const val PACKAGE_MANAGER_REJECTED = "package_manager_rejected"
        private val OWNERSHIP_ADMISSION_REFUSALS = setOf(
            "baseline_unavailable",
            "fallback_unverified",
            "ownership_unavailable",
            "multi_user_ambiguous",
        )
        private const val LOW_STORAGE_RESERVE_MAX = 500L * 1024 * 1024
        internal fun validReceipt(value: JSONObject): Boolean =
            value.optInt("schema") == 1 && REQUEST_ID.matches(value.getString("request_id")) &&
                SHA256.matches(value.getString("artifact_sha256")) && value.getString("state") in STATES
        // The su route can prove a package rejection without a structured cause. Opaque legacy refusals and
        // mismatched downloads use other receipt reasons and must leave a fresh request available.
        internal fun isPackageManagerRejection(value: JSONObject) =
            value.optString("state") == "rejected" && value.optString("reason") == PACKAGE_MANAGER_REJECTED

        internal fun needsReadback(value: JSONObject) =
            value.optString("state") == "submitted_unknown" || value.optBoolean(AWAITING_READBACK)

        internal fun abisCompatible(
            observedAbis: Set<String>,
            apkAbis: Set<String>,
            activePolicy: WebViewPolicy = WebViewPolicy.EMPTY,
        ): Boolean = apkAbis.isNotEmpty() &&
            observedAbis.intersect(apkAbis).isNotEmpty() &&
            ("arm64-v8a" !in observedAbis || "arm64-v8a" in apkAbis) &&
            activePolicy.admitsAbis(apkAbis)

        private val KNOWN_WEBVIEW_PACKAGES = setOf(
            AppInstaller.WEBVIEW_PKG,
            WebViewPolicy.GOOGLE_WEBVIEW_PACKAGE,
            "com.facebook.portal.webview",
            "com.amazon.webview.chromium",
        )

        internal fun targetsProvider(
            pkg: String,
            currentProviderPackage: String?,
            activePolicy: WebViewPolicy = WebViewPolicy.EMPTY,
        ): Boolean = pkg in KNOWN_WEBVIEW_PACKAGES ||
            pkg in activePolicy.providers ||
            (currentProviderPackage != null && pkg == currentProviderPackage)

        /** Cheaply skips non-WebView APKs; observes live provider state only when [candidate] targets it. */
        internal fun evaluateGenericCandidate(
            candidate: GenericWebViewCandidate,
            activePolicy: WebViewPolicy = WebViewPolicy.EMPTY,
            currentProviderPackage: () -> String? = { null },
            observe: () -> WebViewObservation? = { null },
            observePackage: (String) -> WebViewObservation? = { null },
        ): GenericWebViewDecision {
            val activeProvider = runCatching { currentProviderPackage() }.getOrNull()
            if (!targetsProvider(candidate.pkg, activeProvider, activePolicy)) {
                return GenericWebViewDecision.NotWebView
            }
            val observed = runCatching { observe() }.getOrNull()
            val refusal = genericCandidateRefusal(candidate, observed, activePolicy, activeProvider, observePackage)
            return if (refusal != null) GenericWebViewDecision.Refused(refusal)
            else GenericWebViewDecision.AdmittedUpgrade
        }

        /**
         * One shared definition of the managed WebView safety bounds for generic APK installs
         * (Install-tab upload, URL fetch, session blob, and local commit) after [evaluateGenericCandidate]
         * has established that [candidate] targets the WebView provider.
         */
        private fun genericCandidateRefusal(
            candidate: GenericWebViewCandidate,
            active: WebViewObservation?,
            activePolicy: WebViewPolicy,
            activeProvider: String?,
            observePackage: (String) -> WebViewObservation?,
        ): WebViewSafetyRefusal? {
            if (active == null) {
                return WebViewSafetyRefusal("provider_unknown", "installed WebView provider could not be observed")
            }
            if (activeProvider != null && active.providerPackage != activeProvider) {
                return WebViewSafetyRefusal(
                    "different_provider",
                    "installed WebView provider changed from $activeProvider to ${active.providerPackage ?: "unknown"}",
                )
            }
            // A provider the profile names may be installed beside the active one. Its signer, Play ownership and
            // version bounds are then that package's own installed facts, or none on a first install.
            val listedInactive = active.providerPackage != null && active.providerPackage != candidate.pkg &&
                candidate.pkg in activePolicy.providers
            if (!listedInactive && (!activePolicy.admitsPackage(candidate.pkg) || active.providerPackage != candidate.pkg)) {
                return WebViewSafetyRefusal(
                    "different_provider",
                    "WebView candidate ${candidate.pkg} does not match the panel's allowed installed provider",
                )
            }
            val observed = if (!listedInactive) active else runCatching { observePackage(candidate.pkg) }.getOrNull()
                ?: return WebViewSafetyRefusal("provider_unknown", "installed WebView package ${candidate.pkg} could not be observed")
            val firstInstall = observed.providerPackage == null
            if (!firstInstall) {
                if (observed.playManaged == true) {
                    return WebViewSafetyRefusal("play_managed", "installed WebView provider is managed by Google Play")
                }
                if (observed.playManaged == null) {
                    return WebViewSafetyRefusal("installer_unknown", "installed WebView installer ownership could not be verified")
                }
                val observedSigners = observed.signers.mapTo(hashSetOf()) { it.lowercase() }
                val candidateSigners = candidate.signers.mapTo(hashSetOf()) { it.lowercase() }
                if (observedSigners.isEmpty() || candidateSigners.isEmpty() || candidateSigners != observedSigners) {
                    return WebViewSafetyRefusal("signer_mismatch", "WebView candidate signer does not match the installed provider")
                }
            }
            if (candidate.minSdk == null || observed.sdk < candidate.minSdk) {
                return WebViewSafetyRefusal(
                    "unsupported_sdk",
                    "WebView candidate requires Android SDK ${candidate.minSdk ?: "unknown"} on SDK ${observed.sdk}",
                )
            }
            val candidateMajor = candidate.versionName.substringBefore('.').toIntOrNull()?.takeIf { it > 0 }
                ?: return WebViewSafetyRefusal(
                    "version_unknown",
                    "WebView candidate version ${candidate.versionName} is not a valid Chromium version",
                )
            if (!activePolicy.admitsMajor(candidateMajor)) {
                return WebViewSafetyRefusal(
                    "unsupported_sdk",
                    "WebView Chromium major $candidateMajor exceeds panel limit ${activePolicy.maxMajor}",
                )
            }
            if (!abisCompatible(observed.abis, candidate.abis, activePolicy)) {
                return WebViewSafetyRefusal(
                    "unsupported_abi",
                    "WebView candidate ABIs do not cover the panel's required ABIs",
                )
            }
            if (firstInstall) return null
            if (observed.versionCode == null || candidate.versionCode <= 0L || observed.engineVersion == null) {
                return WebViewSafetyRefusal("version_unknown", "WebView candidate or installed version could not be proven")
            }
            val engineCmp = compareEngine(observed.engineVersion, candidate.versionName)
                ?: return WebViewSafetyRefusal(
                    "version_unknown",
                    "WebView candidate version ${candidate.versionName} cannot be compared with installed engine ${observed.engineVersion}",
                )
            val packageVersionNotUpgrade = observed.versionName
                ?.let { compareEngine(it, candidate.versionName) }
                ?.let { it >= 0 } == true
            if (candidate.versionCode <= observed.versionCode || engineCmp >= 0 || packageVersionNotUpgrade) {
                return WebViewSafetyRefusal(
                    "downgrade",
                    "WebView candidate must be a strictly newer version than the installed provider",
                )
            }
            return null
        }

        private val STATES = setOf("downloading", "verified", "submitted_unknown", "installed", "deferred", "rejected")
        internal fun compareEngine(left: String, right: String): Int? {
            fun parts(raw: String): List<Long>? = raw.split('.').takeIf { it.size == 4 }?.map { it.toLongOrNull()?.takeIf { n -> n >= 0L } ?: return null }
            val a = parts(left) ?: return null
            val b = parts(right) ?: return null
            for (i in a.indices) if (a[i] != b[i]) return a[i].compareTo(b[i])
            return 0
        }
    }
}
