package io.panelassistant.android.util

import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.device.profile.BundledProfileFixtures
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
        var installedReadbacks = 0
        var installedDigest: String? = null
        private var installedReadbackAvailable = true
        var reply: InstallOutcome = InstallOutcome.Succeeded
        var downloadBytes: ByteArray? = null
        var candidate: WebViewSpec? = null
        var beforeDownload: () -> Unit = {}
        var beforeInstall: () -> Unit = {}
        var afterInstall: () -> Unit = {}
        var failReceipt = false
        var failOwnershipWrite = false
        var captureFailure = false
        var fallbackOverride: WebViewSystemFallback? = null
        var fallbackExplicitlyNull = false
        var singleUser: Boolean? = true
        var panelId = "1".repeat(64)
        var buildFingerprint = "vendor/panel/panel:8.1.0/OPM8.190605.003/100509:userdebug/test-keys"
        var userId = 0
        var baselineSha256 = "0".repeat(64)
        var fallbackSha256 = "0".repeat(64)
        var baselineUpdatedSystemApp = false
        var baselineSystemApp = true
        @Volatile var durableOwnership: JSONObject? = null
        var installedSnapshotOverride: WebViewInstalledSnapshot? = null
        var installedSnapshotUnavailable = false
        override fun observe() = observed
        override fun inspect(file: File) = identity
        override fun readReceipt() = durable?.let { JSONObject(it.toString()) }
        override fun writeReceipt(receipt: JSONObject) {
            if (failReceipt) error("disk full")
            durable = JSONObject(receipt.toString())
        }
        override fun deleteReceipt() { durable = null }
        override fun readOwnership() = durableOwnership?.let { JSONObject(it.toString()) }
        override fun writeOwnership(record: JSONObject) {
            if (failOwnershipWrite) error("ownership disk full")
            durableOwnership = JSONObject(record.toString())
        }
        override fun currentBinding() = WebViewOwnershipBinding(
            panelId = panelId,
            buildFingerprintSha256 = WebViewOwnership.sha256Text(buildFingerprint),
            androidSdk = observed.sdk,
            userId = userId,
            singleUser = singleUser,
        )
        override fun captureOwnershipPreSubmit(pkg: String): WebViewPreSubmitCapture? {
            if (captureFailure) return null
            val activeVersion = observed.versionName ?: return null
            val activeCode = observed.versionCode ?: return null
            val activeSigners = observed.signers.takeIf { it.isNotEmpty() } ?: return null
            val baseline = WebViewPackageBaseline(
                pkg = pkg,
                versionName = activeVersion,
                versionCode = activeCode,
                signers = activeSigners,
                apkSha256 = installedSnapshotOverride?.apkSha256 ?: baselineSha256,
                splitSha256 = emptyList(),
                systemApp = baselineSystemApp,
                updatedSystemApp = installedSnapshotOverride?.updatedSystemApp ?: baselineUpdatedSystemApp,
                installerPackage = observed.installerPackage,
                installerReadable = observed.playManaged != null,
            )
            val fallback = when {
                fallbackExplicitlyNull -> null
                fallbackOverride != null -> fallbackOverride
                else -> WebViewSystemFallback(
                    pkg = pkg,
                    codePath = "/system/app/WebView/WebView.apk",
                    versionName = "107.0.5304.105",
                    versionCode = 530410501L,
                    signers = activeSigners,
                    apkSha256 = fallbackSha256,
                    splitSha256 = emptyList(),
                    enabled = true,
                    installed = true,
                    frameworkValid = true,
                )
            }
            return WebViewPreSubmitCapture(currentBinding(), baseline, fallback)
        }
        override fun readInstalledPackageSnapshot(pkg: String): WebViewInstalledSnapshot? {
            if (installedSnapshotUnavailable) return null
            installedSnapshotOverride?.let { return it }
            val activeSpec = candidate ?: spec
            if (installedDigest == activeSpec.apkSha256) {
                return WebViewInstalledSnapshot(
                    pkg = pkg,
                    versionName = activeSpec.version,
                    versionCode = activeSpec.versionCode,
                    signers = setOf(activeSpec.certSha256),
                    apkSha256 = activeSpec.apkSha256,
                    splitSha256 = emptyList(),
                    sourcePath = "/data/app/$pkg-1/base.apk",
                    lastUpdateMs = observed.providerLastUpdateMs ?: 1000L,
                    systemApp = true,
                    updatedSystemApp = true,
                    installerPackage = null,
                    installerReadable = true,
                    playManaged = false,
                )
            }
            return WebViewInstalledSnapshot(
                pkg = pkg,
                versionName = observed.versionName ?: "107.0.5304.105",
                versionCode = observed.versionCode ?: 530410501L,
                signers = observed.signers.ifEmpty { setOf(signer) },
                apkSha256 = baselineSha256,
                splitSha256 = emptyList(),
                sourcePath = "/system/app/WebView/WebView.apk",
                lastUpdateMs = observed.providerLastUpdateMs ?: 500L,
                systemApp = baselineSystemApp,
                updatedSystemApp = baselineUpdatedSystemApp,
                installerPackage = observed.installerPackage,
                installerReadable = observed.playManaged != null,
                playManaged = observed.playManaged,
            )
        }
        override fun download(spec: WebViewSpec, destination: File): String? {
            downloads++
            beforeDownload()
            downloadCause?.let { return it }
            destination.writeBytes(downloadBytes ?: bytes)
            return null
        }
        override fun installedReadback(spec: WebViewSpec): InstalledApkReadback {
            installedReadbacks++
            return when {
                !installedReadbackAvailable -> InstalledApkReadback.UNAVAILABLE
                installedDigest == spec.apkSha256 -> InstalledApkReadback.EXACT
                else -> InstalledApkReadback.DIFFERENT
            }
        }

        fun setInstalledReadback(matches: Boolean?) {
            installedReadbackAvailable = matches != null
            installedDigest = spec.apkSha256.takeIf { matches == true }
        }
        override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome {
            beforeInstall()
            beforeSubmit()?.let { return it }
            // A durable unknown state must already exist when the package manager can receive bytes.
            assertEquals("submitted_unknown", durable!!.getString("state"))
            submissions++
            installedReadbackAvailable = true
            installedDigest = if (reply == InstallOutcome.Succeeded) AppInstaller.sha256(file) else null
            afterInstall()
            return reply
        }
        var policy: WebViewPolicy = WebViewPolicy.EMPTY
        fun owner(scope: CoroutineScope, rebind: () -> Boolean = { false }) =
            WebViewUpdate(scope, { "pin" to (candidate ?: spec) }, this, rebind, policy = { policy })

        fun selectNextRelease(): WebViewSpec {
            val nextBytes = byteArrayOf(5, 6, 7, 8, 9, 10)
            val source = File(temporary.newFolder(), "source-b").apply { writeBytes(nextBytes) }
            val next = spec.copy(apkSha256 = AppInstaller.sha256(source), size = source.length(),
                version = "138.0.7204.64", versionCode = 720406401)
            downloadBytes = nextBytes
            candidate = next
            identity = identity.copy(versionName = next.version, versionCode = next.versionCode)
            return next
        }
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

    @Test fun `a refused signer is reported with the installed provider's own version and signer`() = runBlocking {
        val fixture = Fixture()
        val installed = "b".repeat(64)
        fixture.observed = fixture.observed.copy(signers = setOf(installed))
        val status = fixture.owner(this).observe()
        assertEquals("signer_mismatch", status.getString("reason"))
        val provider = status.getJSONObject("provider")
        assertEquals("107.0.5304.105", provider.getString("version_name"))
        assertEquals(listOf(installed), provider.getJSONArray("signer_sha256").let { all -> List(all.length(), all::getString) })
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

    @Test fun `next release retires a deferred stage after restart while the same digest can still resume`() = runBlocking {
        val fixture = Fixture()
        val a = fixture.spec
        val aStage = File(fixture.directory, "${a.apkSha256}.apk")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.reply = InstallOutcome.Retryable("package route unavailable", mayHaveCommitted = false)
        fixture.afterInstall = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val first = fixture.owner(this)
        assertEquals(202, first.install("release-a", a.apkSha256).status)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val peer = fixture.owner(this)
            assertEquals("installing", peer.observe().getJSONObject("transaction").getString("state"))
            assertEquals(409, peer.install("competing-owner", a.apkSha256).status)
            assertEquals(a.size, aStage.length())
            assertEquals(a.apkSha256, AppInstaller.sha256(aStage))
        } finally {
            release.countDown()
        }
        finishWork()
        assertEquals("deferred", first.observe().getJSONObject("transaction").getString("state"))

        fixture.afterInstall = {}
        fixture.observed = fixture.observed.copy(processId = "process-2")
        val resumed = fixture.owner(this)
        assertEquals(202, resumed.install("release-a-retry", a.apkSha256).status)
        finishWork()
        assertEquals(1, fixture.downloads)
        assertEquals(2, fixture.submissions)
        assertEquals(a.size, aStage.length())
        assertEquals(a.apkSha256, AppInstaller.sha256(aStage))

        // Partial bytes left by an interrupted transfer belong to the same digest.
        val aPartial = File(aStage.path + ".part").apply { writeBytes(byteArrayOf(1)) }
        val b = fixture.selectNextRelease()
        val bStage = File(fixture.directory, "${b.apkSha256}.apk")
        fixture.reply = InstallOutcome.Succeeded
        fixture.afterInstall = {
            assertEquals(b.size, bStage.length())
            assertEquals(b.apkSha256, AppInstaller.sha256(bStage))
        }
        fixture.observed = fixture.observed.copy(processId = "process-3")
        val nextRelease = fixture.owner(this)
        assertEquals(202, nextRelease.install("release-b", b.apkSha256).status)
        finishWork()
        val transaction = nextRelease.observe().getJSONObject("transaction")
        assertEquals("installed", transaction.getString("state"))
        assertEquals(b.apkSha256, transaction.getString("artifact_sha256"))
        assertEquals(2, fixture.downloads)
        assertEquals(3, fixture.submissions)
        assertFalse(bStage.exists())
        assertFalse(aStage.exists())
        assertFalse(aPartial.exists())
        assertArrayEquals(fixture.bytes, fixture.seed.readBytes())
    }

    @Test fun `failed replacement receipt preserves the earlier deferred stage for retry`() = runBlocking {
        val fixture = Fixture()
        val a = fixture.spec
        val aStage = File(fixture.directory, "${a.apkSha256}.apk")
        val aIdentity = fixture.identity
        fixture.reply = InstallOutcome.Retryable("package route unavailable", mayHaveCommitted = false)
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("release-a", a.apkSha256).status)
        finishWork()

        val b = fixture.selectNextRelease()
        fixture.failReceipt = true
        assertEquals(503, owner.install("release-b", b.apkSha256).status)
        assertTrue(aStage.isFile)
        assertArrayEquals(fixture.bytes, aStage.readBytes())
        assertFalse(InstallProgress.running)

        fixture.failReceipt = false
        fixture.candidate = a
        fixture.identity = aIdentity
        fixture.observed = fixture.observed.copy(processId = "process-2")
        val restarted = fixture.owner(this)
        val retry = restarted.observe().getJSONObject("transaction")
        assertEquals("release-a", retry.getString("request_id"))
        assertEquals("deferred", retry.getString("state"))
        assertEquals(202, restarted.install("release-a-retry", a.apkSha256).status)
        finishWork()
        assertEquals(1, fixture.downloads)
        assertEquals(2, fixture.submissions)
    }

    @Test fun `replacement succeeds while stage cleanup is blocked and restart retries cleanup`() = runBlocking {
        val fixture = Fixture()
        val a = fixture.spec
        val aStage = File(fixture.directory, "${a.apkSha256}.apk")
        fixture.reply = InstallOutcome.Retryable("package route unavailable", mayHaveCommitted = false)
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("release-a", a.apkSha256).status)
        finishWork()

        val aPartial = File(aStage.path + ".part")
        assertTrue(aPartial.mkdir())
        val blocker = File(aPartial, "blocker").apply { writeText("keep") }
        val b = fixture.selectNextRelease()
        fixture.reply = InstallOutcome.Succeeded
        assertEquals(202, owner.install("release-b", b.apkSha256).status)
        finishWork()
        assertEquals("keep", blocker.readText())
        val installed = owner.observe().getJSONObject("transaction")
        assertEquals("installed", installed.getString("state"))
        assertEquals("release-b", installed.getString("request_id"))

        assertTrue(blocker.delete())
        assertTrue(aPartial.delete())
        aPartial.writeBytes(byteArrayOf(1))
        fixture.observed = fixture.observed.copy(processId = "process-2")
        val restarted = fixture.owner(this)
        assertEquals("installed", restarted.observe().getJSONObject("transaction").getString("state"))
        assertFalse(aStage.exists())
        assertFalse(aPartial.exists())
        assertEquals(2, fixture.downloads)
        assertEquals(2, fixture.submissions)
    }

    @Test fun `a superseded unknown submission survives restart and prevents replay without installed readback`() = runBlocking {
        val fixture = Fixture()
        val a = fixture.spec
        val aStage = File(fixture.directory, "${a.apkSha256}.apk")
        fixture.reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
        assertEquals(202, fixture.owner(this).install("release-a", a.apkSha256).status)
        finishWork()

        fixture.observed = fixture.observed.copy(processId = "process-2")
        val restarted = fixture.owner(this)
        assertEquals("submitted_unknown", restarted.observe().getJSONObject("transaction").getString("state"))
        assertEquals(200, restarted.install("release-a", a.apkSha256).status)
        assertEquals(1, fixture.submissions)

        val b = fixture.selectNextRelease()
        fixture.reply = InstallOutcome.Succeeded
        assertEquals(202, fixture.owner(this).install("release-b", b.apkSha256).status)
        finishWork()
        val oldReply = restarted.install("release-a", a.apkSha256)
        assertEquals(200, oldReply.status)
        assertEquals("release-a", oldReply.body.getJSONObject("transaction").getString("request_id"))
        val bTransaction = restarted.observe().getJSONObject("transaction")
        assertEquals("installed", bTransaction.getString("state"))
        assertEquals(b.apkSha256, bTransaction.getString("artifact_sha256"))
        assertEquals(2, fixture.submissions)
        assertEquals(a.size, aStage.length())
        assertEquals(a.apkSha256, AppInstaller.sha256(aStage))

        fixture.candidate = a
        fixture.observed = fixture.observed.copy(processId = "process-3")
        val returnedToA = fixture.owner(this)
        val unresolved = returnedToA.observe()
        assertEquals("submitted_unknown", unresolved.getString("reason"))
        val uncertainty = unresolved.getJSONObject("transaction")
        assertEquals("submitted_unknown", uncertainty.getString("state"))
        assertEquals("release-a", uncertainty.getString("request_id"))
        assertEquals(a.apkSha256, uncertainty.getString("artifact_sha256"))
        val repeated = returnedToA.install("release-a", a.apkSha256)
        assertEquals(200, repeated.status)
        assertTrue(repeated.body.getBoolean("accepted"))
        assertFalse(returnedToA.install("release-a-fresh-id", a.apkSha256).body.getBoolean("accepted"))

        fixture.observed = fixture.observed.copy(
            versionName = b.version, versionCode = b.versionCode,
            boundPackage = "com.android.webview", boundVersionName = fixture.observed.engineVersion,
            boundVersionCode = 530410501,
        )
        assertEquals("submitted_unknown", returnedToA.observe().getString("reason"))

        fixture.observed = fixture.observed.copy(
            engineVersion = b.version, boundVersionName = b.version, boundVersionCode = b.versionCode,
        )
        val current = returnedToA.observe()
        assertEquals("current", current.getString("reason"))
        assertFalse(current.getBoolean("eligible"))
        assertEquals(uncertainty.toString(), current.getJSONObject("transaction").toString())
        val currentReplay = returnedToA.install("release-a", a.apkSha256)
        assertEquals(200, currentReplay.status)
        assertEquals("current", currentReplay.body.getString("reason"))
        assertTrue(currentReplay.body.getBoolean("accepted"))
        assertEquals(uncertainty.toString(), currentReplay.body.getJSONObject("transaction").toString())
        val fresh = returnedToA.install("release-a-fresh-id", a.apkSha256)
        assertEquals(200, fresh.status)
        assertFalse(fresh.body.getBoolean("accepted"))
        finishWork()
        assertEquals(2, fixture.downloads)
        assertEquals(2, fixture.submissions)
        assertArrayEquals(fixture.bytes, aStage.readBytes())

        fixture.installedDigest = a.apkSha256
        fixture.observed = fixture.observed.copy(
            versionName = a.version, versionCode = a.versionCode, engineVersion = a.version,
            boundVersionName = a.version, boundVersionCode = a.versionCode,
            providerLastUpdateMs = 100L, providerSourcePath = "/data/app/webview/base.apk",
        )
        val readbacksBeforeReconciliation = fixture.installedReadbacks
        val reconciled = returnedToA.observe().getJSONObject("transaction")
        assertEquals("installed", reconciled.getString("state"))
        assertEquals("release-a", reconciled.getString("request_id"))
        assertFalse(aStage.exists())
        assertEquals(2, fixture.submissions)
        assertEquals(readbacksBeforeReconciliation + 1, fixture.installedReadbacks)

        val readbacksAfterReconciliation = fixture.installedReadbacks
        repeat(3) {
            assertEquals("release-a", returnedToA.observe().getJSONObject("transaction").getString("request_id"))
        }
        assertEquals("Stable provider status should reuse the exact APK proof", readbacksAfterReconciliation, fixture.installedReadbacks)

        fixture.installedDigest = "0".repeat(64)
        fixture.observed = fixture.observed.copy(providerLastUpdateMs = 101L)
        val replaced = returnedToA.observe()
        assertEquals("current", replaced.getString("reason"))
        assertEquals("release-b", replaced.getJSONObject("transaction").getString("request_id"))
        assertEquals(readbacksAfterReconciliation + 1, fixture.installedReadbacks)

        fixture.installedDigest = null
        fixture.observed = fixture.observed.copy(
            versionName = "107.0.5304.105", versionCode = 530410501, engineVersion = "107.0.5304.105",
            boundVersionName = "107.0.5304.105", boundVersionCode = 530410501,
            providerLastUpdateMs = 102L,
        )
        val rolledBack = returnedToA.observe()
        assertTrue(rolledBack.getBoolean("eligible"))
        assertEquals("release-b", rolledBack.getJSONObject("transaction").getString("request_id"))
        assertEquals(readbacksAfterReconciliation + 2, fixture.installedReadbacks)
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

    @Test fun `a REST opt-out during download prevents submission`() = runBlocking {
        val fixture = Fixture()
        var granted = true
        fixture.beforeDownload = { granted = false }
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("owner", fixture.spec.apkSha256, admit = { granted }).status)
        finishWork()
        val transaction = owner.observe().optJSONObject("transaction")
        assertEquals("deferred", transaction?.optString("state"))
        assertEquals("rest_api_off", transaction?.optString("reason"))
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
        fixture.installedDigest = fixture.spec.apkSha256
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

        fixture.setInstalledReadback(null)
        val unavailable = restarted.observe()
        assertFalse(unavailable.getBoolean("eligible"))
        assertEquals("readback_unavailable", unavailable.getString("reason"))
        assertEquals("submitted_unknown", unavailable.getJSONObject("transaction").getString("state"))
        assertFalse(restarted.install("blocked-retry", sha).body.getBoolean("accepted"))
        finishWork()
        assertEquals(1, uploads.size)

        fixture.setInstalledReadback(false)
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

        fixture.setInstalledReadback(true)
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

        fixture.setInstalledReadback(null)
        val blocked = restarted.install("fresh-retry", sha)
        assertFalse(blocked.body.getBoolean("accepted"))
        assertEquals("readback_unavailable", blocked.body.getString("reason"))
        assertEquals(2, fixture.downloads)

        fixture.setInstalledReadback(false)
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
        fixture.setInstalledReadback(null)
        assertFalse(owner.install("different-id", sha).body.getBoolean("accepted"))

        fixture.setInstalledReadback(false)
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
            fixture.setInstalledReadback(null)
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
            fixture.setInstalledReadback(null)
            val restarted = fixture.legacyHelperOwner(this, uploads, exactReadback = false)
            val status = restarted.observe()
            assertEquals("readback_unavailable", status.getString("reason"))
            val receipt = status.getJSONObject("transaction")
            assertEquals("interrupted-retry", receipt.getString("request_id"))
            assertEquals("deferred", receipt.getString("state"))
            assertEquals("interrupted", receipt.getString("reason"))
            assertFalse(restarted.install("new-retry", sha).body.getBoolean("accepted"))
            fixture.setInstalledReadback(false)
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
        fixture.beforeInstall = { fixture.setInstalledReadback(null) }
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
        fixture.setInstalledReadback(false)
        assertEquals(200, owner.install("accepted-retry", sha).status)
        assertEquals(200, owner.install("first-request", sha).status)
        finishWork()
        assertEquals(1, uploads.size)
        assertEquals(2, fixture.downloads)

        fixture.setInstalledReadback(true)
        val reconciled = owner.observe().getJSONObject("transaction")
        assertEquals("accepted-retry", reconciled.getString("request_id"))
        assertEquals("installed", reconciled.getString("state"))
        assertEquals("process-1", reconciled.getString("process_id"))
        assertEquals(0, rebinds)
    }

    @Test fun deferredRetryAwaitingReadbackSurvivesAnotherDigestAndRestart() = runBlocking {
        val fixture = Fixture()
        val uploads = mutableListOf<ByteArray>()
        val owner = fixture.legacyHelperOwner(this, uploads, exactReadback = false, retainSource = true)
        val a = fixture.spec
        val stage = File(fixture.directory, "${a.apkSha256}.apk")
        assertEquals(202, owner.install("first-a", a.apkSha256).status)
        finishWork()

        fixture.observed = fixture.observed.copy(processId = "next-process")
        fixture.beforeInstall = { fixture.setInstalledReadback(null) }
        assertEquals(202, owner.install("retry-a", a.apkSha256).status)
        finishWork()
        val deferred = owner.observe().getJSONObject("transaction")
        assertEquals("deferred", deferred.getString("state"))
        assertEquals("readback_unavailable", deferred.getString("reason"))
        assertEquals("retry-a", deferred.getString("request_id"))
        assertEquals(1, uploads.size)
        assertArrayEquals(fixture.bytes, stage.readBytes())

        fixture.beforeInstall = {}
        val b = fixture.selectNextRelease()
        assertEquals(202, fixture.owner(this).install("release-b", b.apkSha256).status)
        finishWork()

        fixture.candidate = a
        fixture.observed = fixture.observed.copy(processId = "restarted-process")
        fixture.setInstalledReadback(null)
        val reopened = fixture.owner(this)
        val returned = reopened.observe()
        assertFalse(returned.getBoolean("eligible"))
        assertEquals("retry-a", returned.getJSONObject("transaction").getString("request_id"))
        for (id in listOf("first-a", "retry-a")) {
            val replay = reopened.install(id, a.apkSha256)
            assertEquals(200, replay.status)
            assertTrue(replay.body.getBoolean("accepted"))
        }
        assertFalse(reopened.install("fresh-a", a.apkSha256).body.getBoolean("accepted"))
        finishWork()
        assertEquals(1, fixture.submissions)
        assertEquals(1, uploads.size)
        assertArrayEquals(fixture.bytes, stage.readBytes())

        fixture.setInstalledReadback(true)
        val reconciled = reopened.observe().getJSONObject("transaction")
        assertEquals("installed", reconciled.getString("state"))
        assertEquals("retry-a", reconciled.getString("request_id"))
        assertFalse(stage.exists())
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
        fixture.setInstalledReadback(null)
        val unavailable = reopened.observe()
        assertEquals("readback_unavailable", unavailable.getString("reason"))
        assertEquals("no_space", unavailable.getJSONObject("transaction").getString("cause"))
        assertFalse(reopened.install("still-blocked", sha).body.getBoolean("accepted"))
        assertEquals(2, uploads.size)
        fixture.setInstalledReadback(true)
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
        retainSource: Boolean = false,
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
                        setInstalledReadback(if (uploads.size > 1) retryReply == "OK" else exactReadback)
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
                return HelperInstallTransaction(helper).install(
                    file, directory, strictUpgrade = true, retainSource = retainSource, beforeSubmit = beforeSubmit,
                )
            }
        }
        return WebViewUpdate(scope, { "pin" to spec }, adapter, rebind)
    }

    @Test fun `clean-up removes only a stage that no install reads or can use again`() = runBlocking {
        val fixture = Fixture()
        fun stage(name: String) = File(fixture.directory, name).apply { writeBytes(fixture.bytes) }
        val wanted = stage(fixture.spec.apkSha256 + ".apk")
        val partial = stage(fixture.spec.apkSha256 + ".apk.part")
        val earlier = stage("b".repeat(64) + ".apk")
        val owner = fixture.owner(this)

        assertNull("the update this panel can still make resumes from it", owner.deleteUnusedStage(wanted) { true })
        assertNull("staged again since the clean-up looked", owner.deleteUnusedStage(earlier) { false })
        assertEquals(true, owner.deleteUnusedStage(earlier) { true })
        assertEquals("a partial download is never resumed", true, owner.deleteUnusedStage(partial) { true })
        assertTrue(wanted.exists())

        // Another route brought the panel to this version, so nothing will install the stage any more.
        fixture.observed = fixture.observed.copy(versionCode = 900000000)
        assertEquals(true, owner.deleteUnusedStage(wanted) { true })
        assertEquals(listOf(false, false, false), listOf(wanted, partial, earlier).map(File::exists))
    }

    @Test fun `clean-up keeps the stage of an install that is running or not settled`() = runBlocking {
        val fixture = Fixture()
        val stage = File(fixture.directory, fixture.spec.apkSha256 + ".apk")
        val earlier = File(fixture.directory, "b".repeat(64) + ".apk").apply { writeBytes(fixture.bytes) }
        var whileInstalling: List<Boolean?>? = null
        lateinit var owner: WebViewUpdate
        fixture.reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
        fixture.afterInstall = {
            whileInstalling = listOf(stage, earlier).map { owner.deleteUnusedStage(it) { true } }
        }
        owner = fixture.owner(this)
        assertEquals(202, owner.install("owner", fixture.spec.apkSha256).status)
        finishWork()
        assertEquals(listOf(null, null), whileInstalling)

        // The package manager may still be reading it, whichever version this panel wants next.
        fixture.setInstalledReadback(null)
        fixture.selectNextRelease()
        assertNull(fixture.owner(this).deleteUnusedStage(stage) { true })
        assertTrue(stage.exists())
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
        fixture.setInstalledReadback(true)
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
        fixture.setInstalledReadback(true)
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
        fixture.installedDigest = fixture.spec.apkSha256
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

    @Test fun `tpa10 policy admits 32-bit com_android_webview and refuses arm64-only or wrong provider through install`() = runBlocking {
        val tpa10Policy = BundledProfileFixtures.profile("tpa10").webViewPolicy

        // Admits 32-bit armeabi-v7a com.android.webview on Android 11 TPA10.
        val ok = Fixture()
        ok.policy = tpa10Policy
        ok.spec = ok.spec.copy(version = "156.0.8078.47", versionCode = 807804700L, abis = setOf("armeabi-v7a"), minSdk = 29, maxSdk = null)
        ok.observed = ok.observed.copy(profileId = "tpa10", sdk = 30, abis = setOf("armeabi-v7a", "armeabi"),
            versionName = "150.0.7871.63", versionCode = 787106300L, engineVersion = "150.0.7871.63", route = "helper")
        ok.identity = WebViewApk("com.android.webview", ok.spec.version, ok.spec.versionCode, setOf(signer), 29, setOf("armeabi-v7a"))
        val okOwner = ok.owner(this)
        assertEquals(202, okOwner.install("tpa10-ok", ok.spec.apkSha256).status)
        finishWork()
        assertEquals(1, ok.submissions)
        assertEquals("installed", okOwner.observe().getJSONObject("transaction").getString("state"))

        // Refuses an arm64-v8a-only candidate on TPA10 before download or submission.
        val wrongAbi = Fixture()
        wrongAbi.policy = tpa10Policy
        wrongAbi.spec = ok.spec.copy(abis = setOf("arm64-v8a"))
        wrongAbi.observed = ok.observed.copy(abis = setOf("arm64-v8a", "armeabi-v7a"))
        val abiReply = wrongAbi.owner(this).install("tpa10-abi", wrongAbi.spec.apkSha256)
        assertEquals(200, abiReply.status)
        assertFalse(abiReply.body.getBoolean("accepted"))
        assertEquals("unsupported_abi", abiReply.body.optString("reason"))
        assertEquals(0, wrongAbi.downloads)
        assertEquals(0, wrongAbi.submissions)

        // Refuses a com.google.android.webview candidate even if the panel currently runs Google WebView.
        val wrongPkg = Fixture()
        wrongPkg.policy = tpa10Policy
        wrongPkg.spec = ok.spec.copy(packageName = "com.google.android.webview")
        wrongPkg.observed = ok.observed.copy(providerPackage = "com.google.android.webview")
        val pkgReply = wrongPkg.owner(this).install("tpa10-pkg", wrongPkg.spec.apkSha256)
        assertEquals(200, pkgReply.status)
        assertFalse(pkgReply.body.getBoolean("accepted"))
        assertEquals("different_provider", pkgReply.body.optString("reason"))
        assertEquals(0, wrongPkg.downloads)
        assertEquals(0, wrongPkg.submissions)

        // Refuses a staged APK whose inspected ABI or package disagrees with TPA10's policy.
        for (corrupt in listOf<(WebViewApk) -> WebViewApk>(
            { it.copy(abis = setOf("arm64-v8a")) },
            { it.copy(pkg = "com.google.android.webview") },
        )) {
            val badStage = Fixture()
            badStage.policy = tpa10Policy
            badStage.spec = ok.spec
            badStage.observed = ok.observed
            badStage.identity = corrupt(ok.identity)
            val owner = badStage.owner(this)
            assertEquals(202, owner.install("tpa10-stage", badStage.spec.apkSha256).status)
            finishWork()
            assertEquals(0, badStage.submissions)
            val tx = owner.observe().getJSONObject("transaction")
            assertEquals("rejected", tx.getString("state"))
            assertEquals("artifact_mismatch", tx.getString("reason"))
        }
    }

    @Test fun `s9e 64-bit policy refuses 32-bit-only webview apk even when device also supports armeabi-v7a`() = runBlocking {
        val s9ePolicy = BundledProfileFixtures.profile("s9e").webViewPolicy
        val fixture = Fixture()
        fixture.policy = s9ePolicy
        fixture.spec = fixture.spec.copy(version = "156.0.8078.47", versionCode = 807804700L, abis = setOf("armeabi-v7a"), minSdk = 29, maxSdk = null)
        fixture.observed = fixture.observed.copy(
            profileId = "s9e", sdk = 30, abis = setOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            versionName = "131.0.6778.200", versionCode = 677820001L, engineVersion = "131.0.6778.200",
        )
        val reply = fixture.owner(this).install("s9e-32bit", fixture.spec.apkSha256)
        assertEquals(200, reply.status)
        assertFalse(reply.body.getBoolean("accepted"))
        assertEquals("unsupported_abi", reply.body.optString("reason"))
        assertEquals(0, fixture.downloads)
        assertEquals(0, fixture.submissions)

        // Even without a profile policy, a 64-bit Android device refuses a 32-bit-only WebView APK.
        fixture.policy = WebViewPolicy.EMPTY
        val noPolicyReply = fixture.owner(this).install("s9e-32bit-nopolicy", fixture.spec.apkSha256)
        assertEquals(200, noPolicyReply.status)
        assertFalse(noPolicyReply.body.getBoolean("accepted"))
        assertEquals("unsupported_abi", noPolicyReply.body.optString("reason"))
        assertEquals(0, fixture.downloads)
        assertEquals(0, fixture.submissions)
    }

    @Test fun `gen1 and thinksmart Chromium 138 ceiling refuses major above 138 and admits 138 on api 27`() = runBlocking {
        val gen1Policy = BundledProfileFixtures.profile("nspanel-pro").webViewPolicy
        val thinkSmartPolicy = BundledProfileFixtures.unofficial
            .single { it.document.id == "community.lenovo-thinksmart-view-lineageos" }
            .profile().webViewPolicy

        for ((label, activePolicy, deviceAbis) in listOf(
            Triple("nspanel-pro", gen1Policy, setOf("arm64-v8a", "armeabi-v7a")),
            Triple("thinksmart-view", thinkSmartPolicy, setOf("armeabi-v7a")),
        )) {
            // Major 139+ is refused by policy.maxMajor even if the candidate declares minSdk=26 and maxSdk=null.
            val overCap = Fixture()
            overCap.policy = activePolicy
            overCap.spec = overCap.spec.copy(
                version = "139.0.7258.0", versionCode = 725800001L,
                abis = setOf("arm64-v8a", "armeabi-v7a"), minSdk = 26, maxSdk = null,
            )
            overCap.observed = overCap.observed.copy(profileId = label, sdk = 27, abis = deviceAbis)
            val refused = overCap.owner(this).install("cap-over-$label", overCap.spec.apkSha256)
            assertEquals("$label must refuse >138", 200, refused.status)
            assertFalse("$label must not accept >138", refused.body.getBoolean("accepted"))
            assertEquals("$label must refuse >138", "unsupported_sdk", refused.body.optString("reason"))
            assertEquals(0, overCap.downloads)
            assertEquals(0, overCap.submissions)

            // Chromium 138 universal ARM APK is admitted on both Gen 1 (arm64+v7a) and ThinkSmart View (v7a only).
            val atCap = Fixture()
            atCap.policy = activePolicy
            atCap.spec = atCap.spec.copy(
                version = "138.0.7204.63", versionCode = 720406301L,
                abis = setOf("arm64-v8a", "armeabi-v7a"), minSdk = 26, maxSdk = 28,
            )
            atCap.observed = atCap.observed.copy(profileId = label, sdk = 27, abis = deviceAbis)
            atCap.identity = WebViewApk("com.android.webview", atCap.spec.version, atCap.spec.versionCode, setOf(signer), 26, atCap.spec.abis)
            val owner = atCap.owner(this)
            assertEquals(202, owner.install("cap-ok-$label", atCap.spec.apkSha256).status)
            finishWork()
            assertEquals("$label must install Chromium 138", 1, atCap.submissions)
            assertEquals("installed", owner.observe().getJSONObject("transaction").getString("state"))
        }
    }

    @Test fun `policy tightened before submission blocks install inside beforeSubmit`() = runBlocking {
        val fixture = Fixture()
        fixture.spec = fixture.spec.copy(abis = setOf("arm64-v8a", "armeabi-v7a"))
        fixture.observed = fixture.observed.copy(abis = setOf("arm64-v8a", "armeabi-v7a"))
        fixture.identity = fixture.identity.copy(abis = fixture.spec.abis)
        fixture.beforeInstall = {
            fixture.policy = WebViewPolicy(providers = setOf("com.other.webview"))
        }
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("policy-race", fixture.spec.apkSha256).status)
        finishWork()
        assertEquals(0, fixture.submissions)
        assertEquals("deferred", owner.observe().getJSONObject("transaction").getString("state"))
    }
}
