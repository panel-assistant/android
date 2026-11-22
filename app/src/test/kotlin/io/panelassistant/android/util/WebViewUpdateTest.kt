package io.panelassistant.android.util

import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.webViewRebindRestartCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WebViewUpdateTest {
    @get:Rule val temporary = TemporaryFolder()
    private val signer = "a".repeat(64)

    internal inner class Fixture : WebViewUpdateIo {
        override val directory = temporary.newFolder()
        var bytes = byteArrayOf(1, 2, 3, 4)
        val seed = File(directory, "source").apply { writeBytes(bytes) }
        var spec = WebViewSpec("https://example.invalid/pin.apk", "138.0.7204.63", signer, AppInstaller.sha256(seed),
            720406301, 4, setOf("arm64-v8a"), 26, 28)
        var observed = WebViewObservation("nspanel-pro", 27, setOf("arm64-v8a"), "process-1", 10, 100,
            "com.android.webview", "107.0.5304.105", 530410501, setOf(signer), null, false, "107.0.5304.105", "su")
        var identity = WebViewApk("com.android.webview", spec.version, spec.versionCode, setOf(signer), 26, spec.abis)
        @Volatile var durable: JSONObject? = null
        var downloads = 0
        var downloadCause: String? = null
        var submissions = 0
        var installed: Boolean? = false
        var reply: InstallOutcome = InstallOutcome.Succeeded
        var beforeDownload: () -> Unit = {}
        var beforeInstall: () -> Unit = {}
        var afterInstall: () -> Unit = {}
        var failReceipt = false
        override fun observe() = observed
        override fun inspect(file: File) = identity
        override fun readReceipt() = durable?.let { JSONObject(it.toString()) }
        override fun writeReceipt(receipt: JSONObject) {
            if (failReceipt) error("disk full")
            durable = JSONObject(receipt.toString())
        }
        override fun deleteReceipt() { durable = null }
        override fun download(spec: WebViewSpec, destination: File): String? {
            downloads++
            beforeDownload()
            downloadCause?.let { return it }
            destination.writeBytes(bytes)
            return null
        }
        override fun installedReadback(spec: WebViewSpec) = when (installed) {
            true -> InstalledApkReadback.EXACT
            false -> InstalledApkReadback.DIFFERENT
            null -> InstalledApkReadback.UNAVAILABLE
        }
        override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome {
            beforeInstall()
            beforeSubmit()?.let { return it }
            // A durable unknown state must already exist when the package manager can receive bytes.
            assertEquals("submitted_unknown", durable!!.getString("state"))
            submissions++
            installed = reply == InstallOutcome.Succeeded
            afterInstall()
            return reply
        }
        fun owner(scope: CoroutineScope, rebind: () -> Boolean = { false }) = WebViewUpdate(scope, { "pin" to spec }, this, rebind)
    }

    private suspend fun CoroutineScope.finishWork() { coroutineContext[Job]!!.children.toList().joinAll() }

    @Test fun `owner request verifies and installs a compatible provider then repeated request is a no-op`() = runBlocking {
        val fixture = Fixture()
        val owner = fixture.owner(this)
        assertTrue(owner.observe().getBoolean("eligible"))
        assertEquals(202, owner.install("owner-1", fixture.spec.apkSha256).status)
        finishWork()
        assertEquals("installed", owner.observe().optJSONObject("transaction")?.optString("state"))
        assertEquals(1, fixture.submissions)
        assertEquals(200, owner.install("owner-1", fixture.spec.apkSha256).status)
        assertEquals(1, fixture.submissions)
        assertEquals(409, owner.install("owner-1", "b".repeat(64)).status)
        assertFalse(File(fixture.directory, fixture.spec.apkSha256 + ".apk").exists())
    }

    @Test fun `provider and platform admission prevent download or mutation`() = runBlocking {
        val changes: List<Pair<String, (WebViewObservation) -> WebViewObservation>> = listOf(
            "play_managed" to { it.copy(playManaged = true) },
            "installer_unknown" to { it.copy(playManaged = null) },
            "different_provider" to { it.copy(providerPackage = "com.google.android.webview") },
            "signer_mismatch" to { it.copy(signers = setOf("b".repeat(64))) },
            "unsupported_sdk" to { it.copy(sdk = 29) },
            "unsupported_abi" to { it.copy(abis = setOf("armeabi-v7a")) },
            "current" to { it.copy(versionCode = 900000000) },
            "current" to { it.copy(engineVersion = "139.0.0.0") },
            "version_unknown" to { it.copy(engineVersion = null) },
            "no_install_route" to { it.copy(route = "none") },
        )
        for ((reason, change) in changes) {
            val fixture = Fixture()
            fixture.observed = change(fixture.observed)
            val owner = fixture.owner(this)
            assertEquals(reason, owner.install("owner", fixture.spec.apkSha256).body.optString("reason"))
            assertEquals(0, fixture.downloads)
            assertEquals(0, fixture.submissions)
        }
    }

    @Test fun `too little free storage for the stage session copy and installed provider refuses before download`() = runBlocking {
        // A 4-byte pin on a 1000-byte filesystem: reserve 100, stage 4, session copy plus installed APK and libraries 12.
        fun reason(available: Long?, total: Long? = 1000L, stage: Int? = null, change: (WebViewObservation) -> WebViewObservation = { it }): Any? {
            val fixture = Fixture()
            fixture.observed = change(fixture.observed.copy(dataAvailableBytes = available, dataTotalBytes = total))
            stage?.let { File(fixture.directory, fixture.spec.apkSha256 + ".apk").writeBytes(ByteArray(it)) }
            val owner = fixture.owner(this)
            val answer = owner.install("owner", "b".repeat(64)).body
            assertEquals(0, fixture.downloads)
            // Observation reports the same admission; an admitted panel only fails the mismatched hash here.
            val admitted = answer.get("reason") == "candidate_changed"
            assertEquals(if (admitted) JSONObject.NULL else answer.get("reason"), owner.observe().get("reason"))
            return answer.get("reason")
        }
        assertEquals("insufficient_storage", reason(115))
        assertEquals("candidate_changed", reason(116))
        assertEquals("insufficient_storage", reason(111, stage = 4))
        assertEquals("candidate_changed", reason(112, stage = 4))
        assertEquals("A stage of another size still has to be written", "insufficient_storage", reason(112, stage = 3))
        val cap = 500L * 1024 * 1024
        assertEquals("insufficient_storage", reason(cap + 15, total = 100L * cap))
        assertEquals("candidate_changed", reason(cap + 16, total = 100L * cap))
        assertEquals("candidate_changed", reason(null))
        assertEquals("candidate_changed", reason(0L, total = null))
        assertEquals("current", reason(0L) { it.copy(versionCode = 900000000) })
        assertEquals("no_install_route", reason(116) { it.copy(route = "none") })
    }

    @Test fun `actual staged APK package signer SDK ABI and version must match the pin`() = runBlocking {
        val changes: List<(WebViewApk) -> WebViewApk> = listOf(
            { it.copy(pkg = "other.package") }, { it.copy(signers = setOf("b".repeat(64))) },
            { it.copy(signers = setOf(signer, "b".repeat(64))) }, { it.copy(minSdk = 29) },
            { it.copy(abis = setOf("armeabi-v7a")) }, { it.copy(versionCode = 1) }, { it.copy(versionName = "139.0.0.0") },
        )
        for (change in changes) {
            val fixture = Fixture()
            fixture.identity = change(fixture.identity)
            val owner = fixture.owner(this)
            owner.install("owner", fixture.spec.apkSha256)
            finishWork()
            assertEquals("artifact_mismatch", owner.observe().getJSONObject("transaction").optString("reason"))
            assertEquals(0, fixture.submissions)
        }
    }

    @Test fun `completed verified stage resumes while partial bytes are discarded`() = runBlocking {
        val fixture = Fixture()
        File(fixture.directory, fixture.spec.apkSha256 + ".apk").writeBytes(fixture.bytes)
        File(fixture.directory, fixture.spec.apkSha256 + ".apk.part").writeText("partial")
        val owner = fixture.owner(this)
        owner.install("owner", fixture.spec.apkSha256)
        finishWork()
        assertEquals(0, fixture.downloads)
        assertEquals(1, fixture.submissions)
        assertFalse(File(fixture.directory, fixture.spec.apkSha256 + ".apk.part").exists())
    }

    @Test fun `completed stage filename does not authenticate its bytes`() = runBlocking {
        val fixture = Fixture()
        File(fixture.directory, fixture.spec.apkSha256 + ".apk").writeBytes(byteArrayOf(4, 3, 2, 1))
        val owner = fixture.owner(this)
        owner.install("owner", fixture.spec.apkSha256)
        finishWork()
        assertEquals(1, fixture.downloads)
        assertEquals(1, fixture.submissions)
    }

    @Test fun `new Play ownership during download prevents submission`() = runBlocking {
        val fixture = Fixture()
        fixture.beforeDownload = { fixture.observed = fixture.observed.copy(playManaged = true) }
        val owner = fixture.owner(this)
        owner.install("owner", fixture.spec.apkSha256)
        finishWork()
        assertEquals("deferred", owner.observe().optJSONObject("transaction")?.optString("state"))
        assertEquals(0, fixture.submissions)
    }

    @Test fun `receipt failure never submits and releases shared operation ownership`() = runBlocking {
        val fixture = Fixture()
        fixture.failReceipt = true
        assertEquals(503, fixture.owner(this).install("owner", fixture.spec.apkSha256).status)
        assertEquals(0, fixture.submissions)
        assertFalse(InstallProgress.running)
    }

    @Test fun `receipt failure at package boundary prevents submission`() = runBlocking {
        val fixture = Fixture()
        fixture.beforeInstall = { fixture.failReceipt = true }
        fixture.owner(this).install("owner", fixture.spec.apkSha256)
        finishWork()
        assertEquals(0, fixture.submissions)
        assertFalse(InstallProgress.running)
    }

    @Test fun `lost reply survives process loss and observation never replays installation`() = runBlocking {
        val fixture = Fixture()
        fixture.reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
        val first = fixture.owner(this)
        first.install("owner", fixture.spec.apkSha256)
        finishWork()
        val resumed = fixture.owner(this)
        assertEquals("submitted_unknown", resumed.observe().getJSONObject("transaction").getString("state"))
        resumed.observe()
        resumed.install("owner", fixture.spec.apkSha256)
        assertEquals(1, fixture.submissions)
        fixture.installed = true
        assertEquals("installed", resumed.observe().getJSONObject("transaction").getString("state"))
        assertEquals(1, fixture.submissions)
    }

    @Test fun legacyErrReconcilesExactInstalledApkBeforeFreshRequest() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        var rebinds = 0
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = true) { rebinds++; true }
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        // A fresh request can arrive before anyone polls status or the old renderer rebinds.
        val retry = owner.install("fresh-retry", sha)
        finishWork()
        assertEquals("Exact installed bytes must prevent a second upload", 1, uploads.size)
        assertArrayEquals(fixture.bytes, uploads.single())
        assertEquals(200, retry.status)
        assertFalse(retry.body.getBoolean("accepted"))
        assertEquals("installing", retry.body.getJSONObject("transaction").getString("state"))
        assertTrue(retry.body.isNull("reason"))
        assertEquals("first-request", fixture.durable?.getString("request_id"))
        assertEquals("installed", fixture.durable?.getString("state"))
        assertEquals(1, rebinds)
        assertTrue(owner.observe().isNull("reason"))
    }

    @Test fun legacyErrAllowsExplicitRetryAfterNegativeReadback() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        val status = owner.observe()
        assertEquals("An equal package version alone cannot settle the attempt", "submitted_unknown",
            status.getJSONObject("transaction").getString("state"))
        assertEquals("unknown_reply", status.getJSONObject("transaction").getString("cause"))
        assertTrue(status.getBoolean("eligible"))
        assertEquals(200, owner.install("first-request", sha).status)
        assertEquals(1, uploads.size)

        assertEquals(202, owner.install("fresh-retry", sha).status)
        finishWork()
        assertEquals(2, uploads.size)
        uploads.forEach { assertArrayEquals(fixture.bytes, it) }
        assertEquals("installed", fixture.durable?.getString("state"))
    }

    @Test fun legacyErrWithEqualVersionsWaitsForExactApkReadback() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        fixture.observed = fixture.observed.copy(processId = "next-process", engineVersion = fixture.spec.version,
            boundVersionCode = fixture.spec.versionCode)
        val restarted = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val different = restarted.observe()
        assertEquals("Matching versions of different bytes must leave Repair actionable", true, different.getBoolean("eligible"))
        assertTrue(different.isNull("reason"))
        assertEquals("first-request", different.getJSONObject("transaction").getString("request_id"))
        assertEquals("submitted_unknown", different.getJSONObject("transaction").getString("state"))

        fixture.installed = null
        val unavailable = restarted.observe()
        assertFalse(unavailable.getBoolean("eligible"))
        assertEquals("readback_unavailable", unavailable.getString("reason"))
        assertEquals("submitted_unknown", unavailable.getJSONObject("transaction").getString("state"))
        assertFalse(restarted.install("blocked-retry", sha).body.getBoolean("accepted"))
        finishWork()
        assertEquals(1, uploads.size)

        fixture.installed = false
        assertEquals(202, restarted.install("explicit-retry", sha).status)
        finishWork()
        assertEquals(2, uploads.size)
        uploads.forEach { assertArrayEquals(fixture.bytes, it) }
        val current = restarted.observe()
        assertEquals("current", current.getString("reason"))
        assertEquals("installed", current.getJSONObject("transaction").getString("state"))
    }

    @Test fun legacyErrWithOldRendererDoesNotRetryWithoutReadback() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        var rebinds = 0
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = null) { rebinds++; true }
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        val refused = owner.install("fresh-retry", sha)
        finishWork()
        assertEquals("Uncertain installed bytes must prevent a second upload", 1, uploads.size)
        assertEquals(200, refused.status)
        assertFalse(refused.body.getBoolean("accepted"))
        assertEquals("readback_unavailable", refused.body.getString("reason"))
        assertEquals("submitted_unknown", refused.body.getJSONObject("transaction").getString("state"))
        assertEquals("first-request", fixture.durable?.getString("request_id"))
        assertEquals(0, rebinds)

        fixture.installed = true
        val pendingRebind = owner.observe()
        assertTrue(pendingRebind.isNull("reason"))
        assertEquals("installing", pendingRebind.getJSONObject("transaction").getString("state"))
        assertEquals(1, rebinds)
        fixture.observed = fixture.observed.copy(processId = "next-process", engineVersion = fixture.spec.version,
            boundVersionCode = fixture.spec.versionCode)
        val rebound = owner.observe()
        assertEquals("current", rebound.getString("reason"))
        assertEquals("installed", rebound.getJSONObject("transaction").getString("state"))
        assertEquals(1, uploads.size)
    }

    @Test fun acceptedSamePinRetryWithFailedDownloadCannotReplayAfterRestart() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        fixture.downloadCause = "not_found"
        val accepted = owner.install("accepted-retry", sha)
        assertEquals(202, accepted.status)
        finishWork()
        assertEquals(2, fixture.downloads)
        assertEquals(1, uploads.size)

        fixture.downloadCause = null
        fixture.observed = fixture.observed.copy(processId = "next-process", engineVersion = fixture.spec.version)
        val restarted = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val afterFailure = restarted.observe()
        val replay = restarted.install("accepted-retry", sha)
        finishWork()
        assertEquals("The accepted ID must not download again", 2, fixture.downloads)
        assertEquals("The accepted ID must not submit again", 1, uploads.size)
        assertEquals(200, replay.status)
        assertTrue(replay.body.getBoolean("accepted"))
        val failed = afterFailure.getJSONObject("transaction")
        assertEquals("accepted-retry", failed.getString("request_id"))
        assertEquals("submitted_unknown", failed.getString("state"))
        assertEquals("download_failed", failed.getString("reason"))
        assertEquals("not_found", failed.getString("cause"))

        fixture.installed = null
        val blocked = restarted.install("fresh-retry", sha)
        assertFalse(blocked.body.getBoolean("accepted"))
        assertEquals("readback_unavailable", blocked.body.getString("reason"))
        assertEquals(2, fixture.downloads)

        fixture.installed = false
        fixture.downloadCause = "timed_out"
        val fresh = restarted.install("fresh-retry", sha)
        assertEquals(202, fresh.status)
        finishWork()
        assertEquals(3, fixture.downloads)
        assertEquals(1, uploads.size)

        fixture.downloadCause = null
        val laterReplay = restarted.install("accepted-retry", sha)
        assertEquals(200, laterReplay.status)
        assertEquals("fresh-retry", laterReplay.body.getJSONObject("transaction").getString("request_id"))
        finishWork()
        assertEquals(3, fixture.downloads)
        assertEquals(1, uploads.size)
        assertEquals(202, restarted.install("last-retry", sha).status)
        finishWork()
        assertEquals(4, fixture.downloads)
        assertEquals(2, uploads.size)
        uploads.forEach { assertArrayEquals(fixture.bytes, it) }
        val recovered = restarted.observe()
        assertEquals("current", recovered.getString("reason"))
        assertEquals("installed", recovered.getJSONObject("transaction").getString("state"))
    }

    @Test fun acceptedSamePinRetryWithInvalidStageCannotReplay() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        val correctBytes = fixture.bytes
        fixture.bytes = byteArrayOf(5, 6, 7, 8)
        assertEquals(202, owner.install("accepted-retry", sha).status)
        finishWork()
        fixture.bytes = correctBytes
        val retry = owner.install("accepted-retry", sha)
        finishWork()
        assertEquals("A malformed stage must not authorize replay of an accepted ID", 2, fixture.downloads)
        assertEquals(1, uploads.size)
        assertEquals(200, retry.status)
        val result = retry.body.getJSONObject("transaction")
        assertEquals("accepted-retry", result.getString("request_id"))
        assertEquals("artifact_mismatch", result.getString("reason"))
        fixture.installed = null
        assertFalse(owner.install("different-id", sha).body.getBoolean("accepted"))

        fixture.installed = false
        fixture.beforeInstall = { File(fixture.directory, "$sha.apk").writeBytes(byteArrayOf(5, 6, 7, 8)) }
        assertEquals(202, owner.install("late-stage-retry", sha).status)
        finishWork()
        val lateFailure = owner.observe().getJSONObject("transaction")
        assertEquals("late-stage-retry", lateFailure.getString("request_id"))
        assertEquals("artifact_mismatch", lateFailure.getString("reason"))
        assertEquals(1, uploads.size)
    }

    @Test fun interruptedSamePinRetryBeforeSubmissionCannotReplay() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()
        fixture.observed = fixture.observed.copy(engineVersion = fixture.spec.version)

        val beforeSubmission = mutableListOf<JSONObject>()
        fixture.beforeDownload = { beforeSubmission += fixture.readReceipt()!! }
        fixture.beforeInstall = {
            beforeSubmission += fixture.readReceipt()!!
            fixture.installed = null
        }
        assertEquals(202, owner.install("interrupted-retry", sha).status)
        finishWork()
        assertEquals(listOf("downloading", "verified"), beforeSubmission.map { it.getString("state") })
        assertEquals(1, uploads.size)

        fixture.beforeDownload = {}
        fixture.beforeInstall = {}
        fixture.observed = fixture.observed.copy(processId = "next-process")
        for (interrupted in beforeSubmission) {
            fixture.durable = interrupted
            fixture.installed = null
            val restarted = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
            val status = restarted.observe()
            assertEquals("readback_unavailable", status.getString("reason"))
            val receipt = status.getJSONObject("transaction")
            assertEquals("interrupted-retry", receipt.getString("request_id"))
            assertEquals("deferred", receipt.getString("state"))
            assertEquals("interrupted", receipt.getString("reason"))
            assertFalse(restarted.install("new-retry", sha).body.getBoolean("accepted"))
            fixture.installed = false
            assertTrue(restarted.observe().getBoolean("eligible"))
            val replay = restarted.install("interrupted-retry", sha)
            assertEquals(200, replay.status)
            assertTrue(replay.body.getBoolean("accepted"))
            finishWork()
        }
        assertEquals(1, uploads.size)
        assertEquals(2, fixture.downloads)
    }

    @Test fun samePinRetryHistoryKeepsOriginalAndRecentMaximumLengthIdsWithinReceiptLimit() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        val sha = fixture.spec.apkSha256
        val ids = (0..35).map { "request-${it}".padEnd(80, 'x') }
        assertEquals(202, owner.install(ids.first(), sha).status)
        finishWork()
        fixture.downloadCause = "not_found"
        for (id in ids.drop(1)) {
            assertEquals(202, owner.install(id, sha).status)
            finishWork()
        }
        assertTrue(fixture.durable.toString().toByteArray().size <= 4096)
        assertEquals(ids.size, fixture.downloads)

        val reopened = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
        for (id in listOf(ids.first(), ids[5], ids.last())) {
            assertEquals(200, reopened.install(id, sha).status)
        }
        finishWork()
        assertEquals(ids.size, fixture.downloads)
        assertEquals(202, reopened.install(ids[1], sha).status)
        finishWork()
        assertEquals(ids.size + 1, fixture.downloads)
        assertEquals(1, uploads.size)
    }

    @Test fun samePinRetryRecordsBlockedAttemptIfReadbackDisappearsBeforePackageSubmission() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        var rebinds = 0
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false) { rebinds++; true }
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()
        fixture.observed = fixture.observed.copy(processId = "next-process")
        fixture.beforeInstall = { fixture.installed = null }
        assertEquals(202, owner.install("accepted-retry", sha).status)
        finishWork()
        assertEquals(1, uploads.size)
        val unavailable = owner.observe()
        assertEquals("readback_unavailable", unavailable.getString("reason"))
        val blocked = unavailable.getJSONObject("transaction")
        assertEquals("accepted-retry", blocked.getString("request_id"))
        assertEquals("deferred", blocked.getString("state"))
        assertEquals("readback_unavailable", blocked.getString("reason"))

        fixture.beforeInstall = {}
        fixture.installed = false
        assertEquals(200, owner.install("accepted-retry", sha).status)
        assertEquals(200, owner.install("first-request", sha).status)
        finishWork()
        assertEquals(1, uploads.size)
        assertEquals(2, fixture.downloads)

        fixture.installed = true
        val reconciled = owner.observe().getJSONObject("transaction")
        assertEquals("accepted-retry", reconciled.getString("request_id"))
        assertEquals("installed", reconciled.getString("state"))
        assertEquals("process-1", reconciled.getString("process_id"))
        assertEquals(0, rebinds)
    }

    @Test fun samePinRetryKeepsTypedNoSpaceDiagnosisWithoutSettlingReadback() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false, retryReply = "FAIL NO_SPACE")
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()
        fixture.observed = fixture.observed.copy(engineVersion = fixture.spec.version, boundVersionCode = fixture.spec.versionCode)

        assertEquals(202, owner.install("no-space-retry", sha).status)
        finishWork()
        val status = owner.observe()
        val transaction = status.getJSONObject("transaction")
        assertTrue(status.isNull("reason"))
        assertEquals("no-space-retry", transaction.getString("request_id"))
        assertEquals("deferred", transaction.getString("state"))
        assertEquals("install_unavailable", transaction.getString("reason"))
        assertEquals("no_space", transaction.getString("cause"))
        assertEquals(2, uploads.size)
        assertEquals(200, owner.install("no-space-retry", sha).status)
        assertEquals(2, uploads.size)

        val reopened = fixture.legacyHelperOwner(this, uploads, exactReadback = false, retryReply = "FAIL NO_SPACE")
        assertTrue(reopened.observe().isNull("reason"))
        fixture.observed = fixture.observed.copy(route = "none")
        val noRoute = reopened.observe()
        assertEquals("no_install_route", noRoute.getString("reason"))
        assertEquals("submitted_unknown", noRoute.getJSONObject("transaction").getString("state"))
        assertEquals("no_space", noRoute.getJSONObject("transaction").getString("cause"))
        assertFalse(reopened.install("no-route-retry", sha).body.getBoolean("accepted"))
        fixture.observed = fixture.observed.copy(route = "helper")
        fixture.installed = null
        val unavailable = reopened.observe()
        assertEquals("readback_unavailable", unavailable.getString("reason"))
        assertEquals("no_space", unavailable.getJSONObject("transaction").getString("cause"))
        assertFalse(reopened.install("still-blocked", sha).body.getBoolean("accepted"))
        assertEquals(2, uploads.size)
        fixture.installed = true
        val verified = reopened.observe()
        assertEquals("current", verified.getString("reason"))
        assertEquals("installed", verified.getJSONObject("transaction").getString("state"))
        assertFalse(verified.getJSONObject("transaction").has("cause"))
    }

    @Test fun unresolvedReadbackDoesNotHideNewerVersionsOrClaimAnUnrelatedPin() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = null)
        val sha = fixture.spec.apkSha256
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()
        val equal = fixture.observed.copy(engineVersion = fixture.spec.version, boundVersionCode = fixture.spec.versionCode)
        for (newer in listOf(
            equal.copy(versionCode = fixture.spec.versionCode + 1),
            equal.copy(engineVersion = "139.0.0.0"),
        )) {
            fixture.observed = newer
            val current = owner.observe()
            assertEquals("current", current.getString("reason"))
            assertEquals("submitted_unknown", current.getJSONObject("transaction").getString("state"))
            assertFalse(owner.install("newer-provider", sha).body.getBoolean("accepted"))
        }

        fixture.observed = equal
        fixture.spec = fixture.spec.copy(apkSha256 = "f".repeat(64))
        val unrelated = owner.observe()
        assertEquals("current", unrelated.getString("reason"))
        assertEquals(sha, unrelated.getJSONObject("transaction").getString("artifact_sha256"))
        fixture.durable = null
        val noReceipt = owner.observe()
        assertEquals("current", noReceipt.getString("reason"))
        assertTrue(noReceipt.isNull("transaction"))
        assertEquals(1, uploads.size)
    }

    private fun Fixture.legacyHelperOwner(
        scope: CoroutineScope,
        uploads: MutableList<ByteArray>,
        exactReadback: Boolean?,
        retryReply: String = "OK",
        rebind: () -> Boolean = { false },
    ): WebViewUpdate {
        observed = observed.copy(route = "helper", boundPackage = observed.providerPackage, boundVersionCode = observed.versionCode)
        val helper = object : Daemon by FakeDaemon() {
            override fun sendFile(
                cmd: String, source: File, timeoutMs: Long, beforeSubmit: () -> Boolean,
            ): DaemonStreamResult {
                if (!beforeSubmit()) return DaemonStreamResult.NotSubmitted
                val size = source.length()
                val output = ByteArrayOutputStream()
                val reply = when (cmd) {
                    "INSTALLSTREAMUPGRADE2 $size" ->
                        if (uploads.isEmpty() || retryReply == "OK") "ERR\n" else "READY\n$retryReply\n"
                    "INSTALLSTREAMUPGRADE $size" -> if (uploads.isEmpty()) "READY\nERR\n" else "READY\nOK\n"
                    else -> throw AssertionError("Unexpected helper command: $cmd")
                }
                val result = HelperSocketProtocol.sendFile(
                    cmd, source::inputStream, size, ByteArrayInputStream(reply.toByteArray()), output,
                    shutdownOutput = {
                        uploads += output.toByteArray().copyOfRange(cmd.length + 1, output.size())
                        observed = observed.copy(versionName = spec.version, versionCode = spec.versionCode)
                        installed = if (uploads.size > 1) retryReply == "OK" else exactReadback
                    },
                )
                if (result == DaemonStreamResult.Unsupported) assertArrayEquals((cmd + "\n").toByteArray(), output.toByteArray())
                return result
            }

            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
                throw AssertionError("Legacy WebView must stay on the upgrade-only stream: $cmd")
        }
        val adapter = object : WebViewUpdateIo by this {
            override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome {
                beforeInstall()
                return HelperInstallTransaction(helper).install(file, directory, strictUpgrade = true, beforeSubmit = beforeSubmit)
            }
        }
        return WebViewUpdate(scope, { "pin" to spec }, adapter, rebind)
    }

    @Test fun `interrupted download becomes deferred without installing until a new owner request`() = runBlocking {
        val fixture = Fixture()
        fixture.durable = JSONObject().put("schema", 1).put("request_id", "old").put("artifact_sha256", fixture.spec.apkSha256)
            .put("state", "verified").put("process_id", "old-process")
        val owner = fixture.owner(this)
        assertEquals("deferred", owner.observe().getJSONObject("transaction").getString("state"))
        owner.install("old", fixture.spec.apkSha256)
        assertEquals(0, fixture.submissions)
        owner.install("explicit-retry", fixture.spec.apkSha256)
        finishWork()
        assertEquals(1, fixture.submissions)
    }

    @Test fun legacyOpaqueRejectionIsReconciledBeforeAnExplicitRetry() = runBlocking {
        val fixture = Fixture()
        fixture.durable = JSONObject().put("schema", 1).put("request_id", "old").put("artifact_sha256", fixture.spec.apkSha256)
            .put("state", "rejected").put("reason", "install_refused").put("process_id", "old-process")
        val owner = fixture.owner(this)

        val reconciled = owner.observe().optJSONObject("transaction")
        assertEquals("deferred", reconciled?.optString("state"))
        assertEquals("install_unavailable", reconciled?.optString("reason"))
        assertEquals("deferred", fixture.durable?.optString("state"))
        assertEquals(200, owner.install("old", fixture.spec.apkSha256).status)
        assertEquals(0, fixture.submissions)
        assertEquals(202, owner.install("explicit-retry", fixture.spec.apkSha256).status)
        finishWork()
        assertEquals("installed", owner.observe().optJSONObject("transaction")?.optString("state"))
        assertEquals(1, fixture.submissions)
    }

    @Test fun legacyOpaqueRejectionRecognizesAnAlreadyInstalledProvider() = runBlocking {
        val fixture = Fixture()
        fixture.durable = JSONObject().put("schema", 1).put("request_id", "old").put("artifact_sha256", fixture.spec.apkSha256)
            .put("state", "rejected").put("reason", "install_refused").put("process_id", "old-process")
        fixture.installed = true
        val owner = fixture.owner(this)

        assertEquals("installed", owner.observe().optJSONObject("transaction")?.optString("state"))
        assertEquals("installed", fixture.durable?.optString("state"))
        assertEquals(0, fixture.submissions)
    }

    @Test fun transientPackageFailureAllowsFreshRetryOfTheSameApk() = runBlocking {
        val fixture = Fixture().apply {
            reply = InstallOutcome.Retryable(
                "install failed: insufficient free storage on the panel",
                InstallPresentation("install-retryable-failure", mapOf("component" to "webview", "install_reason" to "no_space")),
            )
        }
        val sha = fixture.spec.apkSha256
        assertEquals(202, fixture.owner(this).install("first-request", sha).status)
        finishWork()
        val replacement = fixture.owner(this)
        val status = replacement.observe()
        val receipt = status.getJSONObject("transaction")
        assertTrue(status.getBoolean("eligible"))
        assertEquals("deferred", receipt.getString("state"))
        assertEquals("install_unavailable", receipt.getString("reason"))
        assertEquals("no_space", receipt.getString("cause"))
        assertEquals(1, fixture.submissions)

        fixture.reply = InstallOutcome.Succeeded
        assertEquals(202, replacement.install("fresh-retry", sha).status)
        finishWork()
        assertEquals("installed", replacement.observe().getJSONObject("transaction").getString("state"))
        assertEquals(2, fixture.submissions)
    }

    @Test fun durablePackageRejectionsHoldTheSameApkAcrossFreshRequests() = runBlocking {
        for (cause in listOf("signature_mismatch", "invalid_apk", null)) {
            val fixture = Fixture().apply {
                reply = if (cause == null) AppInstaller.classifyPmInstallReply("Failure [INSTALL_FAILED_INVALID_APK]")
                else InstallOutcome.Rejected(
                    "install failed: Android rejected the APK",
                    InstallPresentation("install-durable-rejection", mapOf("component" to "webview", "install_reason" to cause)),
                )
            }
            val sha = fixture.spec.apkSha256
            val first = fixture.owner(this)
            assertEquals(202, first.install("first-request", sha).status)
            finishWork()
            val receipt = first.observe().getJSONObject("transaction")
            assertEquals("rejected", receipt.getString("state"))
            assertEquals("package_manager_rejected", receipt.getString("reason"))
            if (cause != null) assertEquals(cause, receipt.getString("cause"))
            assertEquals(1, fixture.submissions)

            fixture.reply = InstallOutcome.Succeeded
            fixture.observed = fixture.observed.copy(processId = "new-process")
            val replacement = fixture.owner(this)
            val retry = replacement.install("fresh-retry", sha)
            finishWork()
            assertEquals(200, retry.status)
            assertFalse(retry.body.getBoolean("accepted"))
            assertFalse(replacement.observe().getBoolean("eligible"))
            assertEquals("package_manager_rejected", retry.body.getString("reason"))
            assertEquals("first-request", retry.body.getJSONObject("transaction").getString("request_id"))
            assertEquals("rejected", replacement.observe().getJSONObject("transaction").getString("state"))
            val wrongArtifact = replacement.install("wrong-artifact", "b".repeat(64))
            assertEquals(409, wrongArtifact.status)
            assertEquals("candidate_changed", wrongArtifact.body.getString("reason"))
            assertEquals(1, fixture.downloads)
            assertEquals(1, fixture.submissions)
        }
    }

    @Test fun durablePackageRejectionDoesNotHoldADifferentApk() = runBlocking {
        val fixture = Fixture().apply { reply = InstallOutcome.Rejected("install failed: invalid APK") }
        val oldSha = fixture.spec.apkSha256
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("first-request", oldSha).status)
        finishWork()
        fixture.bytes = byteArrayOf(4, 3, 2, 1)
        fixture.seed.writeBytes(fixture.bytes)
        fixture.spec = fixture.spec.copy(apkSha256 = AppInstaller.sha256(fixture.seed))
        fixture.reply = InstallOutcome.Succeeded

        assertTrue(owner.observe().getBoolean("eligible"))
        assertEquals(409, owner.install("stale-request", oldSha).status)
        assertEquals(202, owner.install("new-artifact", fixture.spec.apkSha256).status)
        finishWork()
        val receipt = owner.observe().getJSONObject("transaction")
        assertEquals(fixture.spec.apkSha256, receipt.getString("artifact_sha256"))
        assertEquals("installed", receipt.getString("state"))
        assertEquals(2, fixture.downloads)
        assertEquals(2, fixture.submissions)
    }

    @Test fun durablePackageRejectionRemainsVisibleWhenStorageOrRouteChanges() = runBlocking {
        val fixture = Fixture().apply { reply = InstallOutcome.Rejected("install failed: invalid APK") }
        val sha = fixture.spec.apkSha256
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        val observed = fixture.observed
        val temporaryRefusals = listOf(
            "low-storage" to observed.copy(dataAvailableBytes = 0, dataTotalBytes = 1000),
            "no-route" to observed.copy(route = "none"),
        )
        for ((id, changed) in temporaryRefusals) {
            fixture.observed = changed
            val status = owner.observe()
            val retry = owner.install(id, sha)
            assertFalse(status.getBoolean("eligible"))
            assertEquals("package_manager_rejected", status.getString("reason"))
            assertFalse(retry.body.getBoolean("accepted"))
            assertEquals("package_manager_rejected", retry.body.getString("reason"))
            assertEquals("first-request", retry.body.getJSONObject("transaction").getString("request_id"))
        }
        assertEquals(1, fixture.downloads)
        assertEquals(1, fixture.submissions)
    }

    @Test fun durableReceiptYieldsToVerifiedInstalledApk() = runBlocking {
        val fixture = Fixture().apply { reply = InstallOutcome.Rejected("install failed: invalid APK") }
        val sha = fixture.spec.apkSha256
        assertEquals(202, fixture.owner(this).install("first-request", sha).status)
        finishWork()
        fixture.observed = fixture.observed.copy(
            processId = "new-process", versionName = fixture.spec.version,
            versionCode = fixture.spec.versionCode, engineVersion = fixture.spec.version,
        )
        val replacement = fixture.owner(this)
        val equalVersion = replacement.observe()
        assertEquals("package_manager_rejected", equalVersion.getString("reason"))
        assertEquals("rejected", equalVersion.getJSONObject("transaction").getString("state"))
        val heldRetry = replacement.install("equal-version-retry", sha)
        assertFalse(heldRetry.body.getBoolean("accepted"))
        assertEquals("package_manager_rejected", heldRetry.body.getString("reason"))
        fixture.installed = true
        val retry = replacement.install("fresh-retry", sha)
        assertFalse(retry.body.getBoolean("accepted"))
        assertEquals("current", retry.body.getString("reason"))
        assertEquals("installed", retry.body.getJSONObject("transaction").getString("state"))
        assertEquals(1, fixture.submissions)
    }

    @Test fun newerProviderTakesPrecedenceOverDurableReceipt() = runBlocking {
        val fixture = Fixture().apply { reply = InstallOutcome.Rejected("install failed: invalid APK") }
        val sha = fixture.spec.apkSha256
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("first-request", sha).status)
        finishWork()

        val observed = fixture.observed
        val newerProvider = listOf(
            "newer-package" to observed.copy(versionName = "139.0.0.0", versionCode = fixture.spec.versionCode + 1),
            "newer-engine" to observed.copy(engineVersion = "139.0.0.0"),
        )
        for ((id, changed) in newerProvider) {
            fixture.observed = changed
            val current = owner.observe()
            assertEquals("current", current.getString("reason"))
            assertEquals("rejected", current.getJSONObject("transaction").getString("state"))
            val retry = owner.install(id, sha)
            assertFalse(retry.body.getBoolean("accepted"))
            assertEquals("current", retry.body.getString("reason"))
        }
        assertEquals(1, fixture.submissions)
    }

    @Test fun `a cancelled scope cannot strand the shared slot before the worker begins`() = runBlocking {
        val fixture = Fixture()
        val parent = SupervisorJob().apply { cancel() }
        val owner = fixture.owner(CoroutineScope(parent))
        val answer = owner.install("owner", fixture.spec.apkSha256)
        parent.join()
        assertEquals(503, answer.status)
        assertFalse(answer.body.getBoolean("accepted"))
        assertEquals("service_stopping", answer.body.optString("reason"))
        assertTrue(owner.observe().isNull("transaction"))
        assertFalse(InstallProgress.running)
        assertEquals(0, fixture.submissions)
    }

    @Test fun `failed final receipt retains submission uncertainty and never resubmits`() = runBlocking {
        val fixture = Fixture()
        fixture.afterInstall = { fixture.failReceipt = true }
        val owner = fixture.owner(this)
        owner.install("owner", fixture.spec.apkSha256)
        finishWork()
        assertEquals("submitted_unknown", owner.observe().getJSONObject("transaction").getString("state"))
        owner.install("owner", fixture.spec.apkSha256)
        assertEquals(1, fixture.submissions)
        fixture.failReceipt = false
        assertEquals("installed", owner.observe().getJSONObject("transaction").getString("state"))
        assertEquals(1, fixture.submissions)
    }

    @Test fun `replacement server observes the running provider owner then its final durable result`() = runBlocking {
        val fixture = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.beforeDownload = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val first = fixture.owner(this)
        first.install("owner", fixture.spec.apkSha256)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val replacement = fixture.owner(this)
            assertEquals("downloading", replacement.observe().getJSONObject("transaction").getString("state"))
            assertEquals(409, replacement.install("another-owner", fixture.spec.apkSha256).status)
            release.countDown()
            finishWork()
            assertEquals("installed", replacement.observe().optJSONObject("transaction")?.optString("state"))
            assertEquals(1, fixture.submissions)
        } finally { release.countDown() }
    }

    @Test fun `durably installed provider requests the existing restart only after releasing package ownership`() = runBlocking {
        val fixture = Fixture()
        fixture.observed = fixture.observed.copy(boundPackage = "com.android.webview", boundVersionCode = 530410501)
        fixture.afterInstall = {
            fixture.observed = fixture.observed.copy(versionName = fixture.spec.version, versionCode = fixture.spec.versionCode)
        }
        var rebinds = 0
        val owner = fixture.owner(this) {
            assertFalse(InstallProgress.running)
            assertEquals("installed", fixture.durable?.optString("state"))
            rebinds++
            true
        }
        owner.install("owner", fixture.spec.apkSha256)
        finishWork()
        owner.observe()
        owner.observe()
        assertEquals(1, rebinds)
    }

    @Test fun `new process bound to the installed provider needs no second restart`() = runBlocking {
        val fixture = Fixture()
        fixture.durable = JSONObject().put("schema", 1).put("request_id", "owner").put("artifact_sha256", fixture.spec.apkSha256)
            .put("state", "submitted_unknown").put("process_id", "old-process")
        fixture.installed = true
        fixture.observed = fixture.observed.copy(processId = "new-process", versionCode = fixture.spec.versionCode,
            engineVersion = fixture.spec.version, boundPackage = "com.android.webview", boundVersionCode = fixture.spec.versionCode)
        var rebinds = 0
        val owner = fixture.owner(this) { rebinds++; true }
        assertEquals("installed", owner.observe().getJSONObject("transaction").optString("state"))
        assertEquals(0, rebinds)
    }

    @Test fun `live submission projects installing across server owners while disk retains unknown`() = runBlocking {
        val fixture = Fixture()
        fixture.reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.afterInstall = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val owner = fixture.owner(this)
        owner.install("owner", fixture.spec.apkSha256)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals("submitted_unknown", fixture.durable?.optString("state"))
            assertEquals("installing", owner.observe().getJSONObject("transaction").optString("state"))
            val replacement = fixture.owner(this)
            assertEquals("installing", replacement.observe().getJSONObject("transaction").optString("state"))
            assertEquals("submitted_unknown", fixture.durable?.optString("state"))
            release.countDown()
            finishWork()
            assertEquals("submitted_unknown", owner.observe().getJSONObject("transaction").optString("state"))
            assertEquals("submitted_unknown", replacement.observe().getJSONObject("transaction").optString("state"))
            replacement.observe()
            assertEquals(1, fixture.submissions)
        } finally { release.countDown() }
    }

    @Test fun `installed package stays installing through deferred rebind until the new process binds it`() = runBlocking {
        val fixture = Fixture()
        fixture.observed = fixture.observed.copy(boundPackage = "com.android.webview", boundVersionCode = 530410501)
        fixture.afterInstall = {
            fixture.observed = fixture.observed.copy(versionName = fixture.spec.version, versionCode = fixture.spec.versionCode)
        }
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        var setupWalked = true
        var restarts = 0
        val coordinator = webViewRebindRestartCoordinator(
            schedule = { delay, action -> scheduled.addLast(delay to action); true },
            restartProcess = { restarts++ },
            destructiveOperationRunning = { InstallProgress.running },
            guidedSetupBeingWalked = { setupWalked },
            serviceStopping = { false },
        )
        val owner = fixture.owner(this, coordinator::request)
        owner.install("owner", fixture.spec.apkSha256)
        finishWork()
        assertFalse(InstallProgress.running)
        assertEquals("installed", fixture.durable?.optString("state"))
        assertEquals("installing", owner.observe().getJSONObject("transaction").optString("state"))
        val grace = scheduled.removeFirst()
        assertEquals(350L, grace.first)
        grace.second()
        assertEquals(0, restarts)
        assertEquals("installing", owner.observe().getJSONObject("transaction").optString("state"))
        assertEquals(1, scheduled.size)
        setupWalked = false
        scheduled.removeFirst().second()
        assertEquals(1, restarts)
        assertEquals("installing", owner.observe().getJSONObject("transaction").optString("state"))
        fixture.observed = fixture.observed.copy(processId = "new-process", engineVersion = fixture.spec.version,
            boundVersionName = fixture.spec.version, boundVersionCode = fixture.spec.versionCode)
        val fresh = fixture.owner(this, coordinator::request)
        val complete = fresh.observe()
        assertEquals("installed", complete.getJSONObject("transaction").optString("state"))
        assertEquals("current", complete.optString("reason"))
        fresh.install("owner", fixture.spec.apkSha256)
        assertEquals(1, fixture.submissions)
        assertEquals(1, restarts)
        assertTrue(scheduled.isEmpty())
    }

    private fun Fixture.installedBy(process: String) {
        durable = JSONObject().put("schema", 1).put("request_id", "pa-update-old").put("artifact_sha256", spec.apkSha256)
            .put("state", "installed").put("reason", JSONObject.NULL).put("process_id", process)
    }

    @Test fun `a WebView rolled back after its install clears the receipt so the panel offers it again and never restarts`() = runBlocking {
        val fixture = Fixture()
        fixture.installedBy("old-process")
        // pm uninstall com.android.webview: package and this process's engine are the system 107 again.
        fixture.observed = fixture.observed.copy(processId = "new-process", boundPackage = "com.android.webview",
            boundVersionName = "107.0.5304.105", boundVersionCode = 530410501)
        File(fixture.directory, fixture.spec.apkSha256 + ".apk").writeBytes(fixture.bytes)
        var rebinds = 0
        val owner = fixture.owner(this) { rebinds++; true }
        repeat(2) {
            val snapshot = owner.observe()
            assertEquals(JSONObject.NULL, snapshot.get("transaction"))
            assertTrue(snapshot.getBoolean("eligible"))
            assertEquals(JSONObject.NULL, snapshot.get("reason"))
        }
        assertEquals(0, rebinds)
        assertNull(fixture.durable)
        assertFalse(File(fixture.directory, fixture.spec.apkSha256 + ".apk").exists())
        // Every later process reads no receipt, so none of them restarts either.
        assertEquals(JSONObject.NULL, fixture.owner(this) { rebinds++; true }.observe().get("transaction"))
        assertEquals(0, rebinds)
        // The owner's next request installs it again.
        fixture.afterInstall = {
            fixture.observed = fixture.observed.copy(versionName = fixture.spec.version, versionCode = fixture.spec.versionCode)
        }
        assertEquals(202, owner.install("pa-update-new", fixture.spec.apkSha256).status)
        finishWork()
        assertEquals(1, fixture.submissions)
        assertEquals("pa-update-new", fixture.durable?.getString("request_id"))
        assertEquals(1, rebinds)
    }

    @Test fun `an unread provider version never clears an installed receipt`() = runBlocking {
        for (change in listOf<(WebViewObservation) -> WebViewObservation>(
            { it.copy(versionCode = null) }, { it.copy(providerPackage = null) },
        )) {
            val fixture = Fixture()
            fixture.installedBy("old-process")
            fixture.observed = change(fixture.observed.copy(processId = "new-process"))
            val owner = fixture.owner(this)
            assertEquals("installed", owner.observe().optJSONObject("transaction")?.optString("state"))
            assertEquals("installed", fixture.durable?.optString("state"))
        }
    }

    @Test fun `a later process still on the old engine never requests another restart and reports the install`() = runBlocking {
        val fixture = Fixture()
        fixture.installedBy("old-process")
        // The package is the candidate, yet this new process started on the old engine: a restart cannot help.
        fixture.observed = fixture.observed.copy(processId = "new-process", versionName = fixture.spec.version,
            versionCode = fixture.spec.versionCode, boundPackage = "com.android.webview",
            boundVersionName = "107.0.5304.105", boundVersionCode = 530410501)
        var rebinds = 0
        repeat(3) { process ->
            fixture.observed = fixture.observed.copy(processId = "new-process-$process")
            val snapshot = fixture.owner(this) { rebinds++; true }.observe()
            assertEquals("installed", snapshot.getJSONObject("transaction").getString("state"))
        }
        assertEquals(0, rebinds)
        assertEquals("installed", fixture.durable?.getString("state"))
    }
}
