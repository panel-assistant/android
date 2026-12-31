package io.panelassistant.android.util

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.http.PaneldServerHttpFixture
import io.panelassistant.android.http.webViewRoutes
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WebViewOwnershipTest {
    @get:Rule val temporary = TemporaryFolder()

    private val signer = "518325ef7f96c0d1194c2e856b040d636166ffb846717d72fa87f4fae5be7bbb"
    private val panelId = "1".repeat(64)
    private val otherPanelId = "a".repeat(64)
    private val fp1 = "vendor/panel/panel:8.1.0/OPM8.190605.003/100509:userdebug/test-keys"
    private val fp2 = "vendor/panel/panel:8.1.0/OPM8.190605.003/100999:userdebug/test-keys"

    private inner class OwnershipFixture : WebViewUpdateIo {
        override val directory: File = temporary.newFolder()
        private val seed1 = File(directory, "v138.bin").apply { writeBytes(byteArrayOf(1, 3, 8, 1)) }
        var spec = WebViewSpec(
            "https://panel-assistant.io/downloads/webview/v138.apk",
            "138.0.7204.63",
            signer,
            AppInstaller.sha256(seed1),
            720406301L,
            seed1.length(),
            setOf("arm64-v8a"),
            26,
            28,
        )
        var currentBytes = byteArrayOf(1, 3, 8, 1)
        var observed = WebViewObservation(
            "nspanel-pro", 27, setOf("arm64-v8a"), "proc-1", 10, 100L,
            AppInstaller.WEBVIEW_PKG, "107.0.5304.105", 530410503L, setOf(signer),
            null, false, "107.0.5304.105", "su",
            providerLastUpdateMs = 1000L, providerSourcePath = "/system/app/WebView/WebView.apk",
        )
        var bindingPanelId: String? = panelId
        var bindingFingerprint: String = fp1
        var bindingUserId: Int = 0
        var bindingSingleUser: Boolean? = true
        var baselineSha256 = "0a7341b41a7a711e15b4550c11b9666bb316f2f0a5daab0133057e22facb8152"
        var fallbackSha256 = "0a7341b41a7a711e15b4550c11b9666bb316f2f0a5daab0133057e22facb8152"
        var fallbackVersion = "107.0.5304.105"
        var fallbackCode = 530410503L
        var fallbackPath = "/system/app/WebView/WebView.apk"
        var baselineSystemApp = true
        var baselineUpdated = false
        var fallbackEnabled = true
        var fallbackInstalled = true
        var fallbackFrameworkValid = true
        var fallbackMissing = false
        var captureReturnsNull = false
        var failOwnershipWrite = false
        var failOwnershipWriteAfterSubmit = false
        var failReceiptWrite = false
        var failReceiptAfterSubmit = false
        var snapshotUnavailableAfterSubmit = false
        var playManagedNullAfterSubmit = false
        var ownershipWrites = 0
        var submissions = 0
        var reply: InstallOutcome = InstallOutcome.Succeeded
        var postInstallReadbackUnavailable = false
        var postInstallTamperedDigest: String? = null
        var crashAfterSubmit = false
        var throwAfterSubmit = false

        var receiptFile = File(directory, "receipt.json")
        var ownershipFile = File(directory, "ownership.json")
        var witnessFile = File(directory, "witness.json")
        var failClearWitness = false
        var writeWitnessOnSubmit = false
        var installedSnapshot: WebViewInstalledSnapshot? = WebViewInstalledSnapshot(
            AppInstaller.WEBVIEW_PKG, "107.0.5304.105", 530410503L, setOf(signer),
            baselineSha256, emptyList(), "/system/app/WebView/WebView.apk", 1000L,
            systemApp = true, updatedSystemApp = false, installerPackage = null, installerReadable = true, playManaged = false,
        )
        var snapshotUnavailable = false

        override fun observe() = observed
        override fun inspect(file: File) = WebViewApk(
            AppInstaller.WEBVIEW_PKG, spec.version, spec.versionCode, setOf(spec.certSha256), spec.minSdk, spec.abis,
        )
        override fun readReceipt(): JSONObject? = if (receiptFile.exists()) JSONObject(receiptFile.readText()) else null
        override fun writeReceipt(receipt: JSONObject) {
            if (failReceiptWrite) throw IOException("receipt write failed")
            directory.mkdirs()
            receiptFile.writeText(receipt.toString())
        }
        override fun deleteReceipt() { receiptFile.delete() }
        override fun readOwnership(): JSONObject? {
            if (!ownershipFile.exists()) return null
            val bytes = ownershipFile.readBytes()
            if (bytes.size > WebViewOwnership.MAX_OWNERSHIP_BYTES) throw IOException("ownership overflow")
            return JSONObject(String(bytes, Charsets.UTF_8))
        }
        override fun writeOwnership(record: JSONObject) {
            if (failOwnershipWrite) throw IOException("ownership disk full")
            directory.mkdirs()
            ownershipWrites++
            ownershipFile.writeText(record.toString())
        }
        override fun currentBinding(): WebViewOwnershipBinding? {
            val did = bindingPanelId ?: return null
            return WebViewOwnershipBinding(
                did, WebViewOwnership.sha256Text(bindingFingerprint), observed.sdk, bindingUserId, bindingSingleUser,
            )
        }
        override fun captureOwnershipPreSubmit(pkg: String): WebViewPreSubmitCapture? {
            if (captureReturnsNull) return null
            val binding = currentBinding() ?: return null
            val snap = installedSnapshot ?: return null
            val baseline = WebViewPackageBaseline(
                pkg = pkg,
                versionName = snap.versionName,
                versionCode = snap.versionCode,
                signers = snap.signers,
                apkSha256 = snap.apkSha256,
                splitSha256 = snap.splitSha256,
                systemApp = baselineSystemApp && snap.systemApp,
                updatedSystemApp = baselineUpdated || snap.updatedSystemApp,
                installerPackage = snap.installerPackage,
                installerReadable = snap.installerReadable,
            )
            val fallback = if (fallbackMissing) null else WebViewSystemFallback(
                pkg = pkg,
                codePath = fallbackPath,
                versionName = fallbackVersion,
                versionCode = fallbackCode,
                signers = setOf(signer),
                apkSha256 = fallbackSha256,
                splitSha256 = emptyList(),
                enabled = fallbackEnabled,
                installed = fallbackInstalled,
                frameworkValid = fallbackFrameworkValid,
            )
            return WebViewPreSubmitCapture(binding, baseline, fallback)
        }
        override fun readInstalledPackageSnapshot(pkg: String): WebViewInstalledSnapshot? =
            if (snapshotUnavailable) null else installedSnapshot

        override fun readCompletionWitness(): JSONObject? =
            if (!witnessFile.isFile) null else runCatching { JSONObject(witnessFile.readText()) }.getOrNull()

        override fun clearCompletionWitness(): Boolean {
            if (failClearWitness) return false
            witnessFile.delete()
            return !witnessFile.exists()
        }

        override fun download(spec: WebViewSpec, destination: File): String? {
            destination.writeBytes(currentBytes)
            return null
        }

        override fun installedReadback(spec: WebViewSpec): InstalledApkReadback {
            if (postInstallReadbackUnavailable) return InstalledApkReadback.UNAVAILABLE
            val snap = installedSnapshot ?: return InstalledApkReadback.UNAVAILABLE
            return if (snap.pkg == spec.packageName && snap.versionCode == spec.versionCode &&
                snap.versionName == spec.version && snap.signers == setOf(spec.certSha256) &&
                snap.apkSha256 == spec.apkSha256
            ) InstalledApkReadback.EXACT else InstalledApkReadback.DIFFERENT
        }

        override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome {
            beforeSubmit()?.let { return it }
            val persisted = readOwnership()
            assertNotNull("Ownership record must be written before submission", persisted)
            if (bindingSingleUser == null) {
                assertEquals(WebViewOwnership.STATE_UNKNOWN, persisted!!.getString("state"))
                assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, persisted.getString("reason"))
                assertTrue("Unknown user count must record null single_user", persisted.isNull("single_user"))
                assertTrue("Non-removable record must never carry prepared state", persisted.isNull("prepared"))
                assertTrue("Non-removable record must never carry committed ownership", persisted.isNull("committed"))
            } else {
                // Durable prepared ownership MUST already exist on disk before PackageManager is invoked.
                assertEquals(WebViewOwnership.STATE_PREPARED, persisted!!.getString("state"))
                assertTrue("Prepared record must never carry committed ownership", persisted.isNull("committed"))
            }
            submissions++
            if (reply == InstallOutcome.Succeeded || crashAfterSubmit) {
                if (writeWitnessOnSubmit) {
                    val payload = WebViewOwnership.completionWitnessPayload(persisted)
                    assertNotNull("Prepared record must produce valid witness payload", payload)
                    witnessFile.writeText(payload!!)
                }
                val digest = postInstallTamperedDigest ?: AppInstaller.sha256(file)
                val updatedAt = (installedSnapshot?.lastUpdateMs ?: 1000L) + 1000L
                val sourcePath = "/data/app/${spec.packageName}-${spec.versionCode}/base.apk"
                installedSnapshot = WebViewInstalledSnapshot(
                    spec.packageName, spec.version, spec.versionCode, setOf(spec.certSha256),
                    digest, emptyList(), sourcePath, updatedAt,
                    systemApp = true, updatedSystemApp = true, installerPackage = null, installerReadable = true, playManaged = false,
                )
                observed = observed.copy(
                    versionName = spec.version,
                    versionCode = spec.versionCode,
                    engineVersion = spec.version,
                    providerLastUpdateMs = updatedAt,
                    providerSourcePath = sourcePath,
                )
            }
            if (failReceiptAfterSubmit) failReceiptWrite = true
            if (failOwnershipWriteAfterSubmit) failOwnershipWrite = true
            if (snapshotUnavailableAfterSubmit) snapshotUnavailable = true
            if (playManagedNullAfterSubmit) {
                installedSnapshot = installedSnapshot?.copy(installerReadable = false, playManaged = null)
                observed = observed.copy(playManaged = null)
            }
            if (throwAfterSubmit) throw IOException("su pipe broke after witness write")
            return reply
        }

        fun nextCandidate(version: String, code: Long, payload: ByteArray): WebViewSpec {
            val f = File(directory, "cand-$code.bin").apply { writeBytes(payload) }
            currentBytes = payload
            spec = spec.copy(version = version, versionCode = code, apkSha256 = AppInstaller.sha256(f), size = f.length())
            return spec
        }

        fun owner(scope: CoroutineScope) = WebViewUpdate(scope, { "pin" to spec }, this)
    }

    private suspend fun CoroutineScope.finishWork() {
        coroutineContext[Job]!!.children.toList().joinAll()
    }

    @Test fun `baseline capture fallback validation multi-user and ownership persistence failures refuse before submission`() = runBlocking {
        val cases: List<Pair<String, (OwnershipFixture) -> Unit>> = listOf(
            "baseline_unavailable" to { it.captureReturnsNull = true },
            "baseline_unavailable" to { it.baselineSystemApp = false },
            "multi_user_ambiguous" to { it.bindingSingleUser = false },
            "fallback_unverified" to { it.fallbackMissing = true },
            "fallback_unverified" to { it.fallbackEnabled = false },
            "fallback_unverified" to { it.fallbackInstalled = false },
            "fallback_unverified" to { it.fallbackFrameworkValid = false },
            "ownership_unavailable" to { it.failOwnershipWrite = true },
            "ownership_unavailable" to { it.fallbackPath = "/data/app/not-system/base.apk" },
        )
        for ((expectedReason, mutate) in cases) {
            val fixture = OwnershipFixture().apply(mutate)
            val owner = fixture.owner(this)
            assertEquals(expectedReason, 202, owner.install("req-$expectedReason", fixture.spec.apkSha256).status)
            finishWork()
            assertEquals("Refused case $expectedReason must never submit", 0, fixture.submissions)
            val snap = owner.observe()
            assertEquals(expectedReason, "deferred", snap.getJSONObject("transaction").getString("state"))
            assertEquals(expectedReason, expectedReason, snap.getJSONObject("transaction").getString("reason"))
            assertEquals(expectedReason, WebViewOwnership.STATE_UNKNOWN, snap.getJSONObject("ownership").getString("state"))
        }
    }

    @Test fun `lost completion or crash with prepared record never manufactures ownership even when candidate bytes install`() = runBlocking {
        // Case A: reply_lost (mayHaveCommitted = true) while candidate APK actually installed.
        val lostFixture = OwnershipFixture().apply {
            reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
            crashAfterSubmit = true
        }
        val lostOwner = lostFixture.owner(this)
        assertEquals(202, lostOwner.install("req-lost", lostFixture.spec.apkSha256).status)
        finishWork()
        assertEquals(1, lostFixture.submissions)
        val afterLost = lostOwner.observe()
        // Updater reconciles exact installed bytes to installed, while rollback ownership MUST remain unknown.
        assertEquals("installed", afterLost.getJSONObject("transaction").getString("state"))
        assertEquals(WebViewOwnership.STATE_UNKNOWN, afterLost.getJSONObject("ownership").getString("state"))
        assertEquals("completion_unwitnessed", afterLost.getJSONObject("ownership").getString("reason"))
        assertTrue(afterLost.getJSONObject("ownership").isNull("committed"))

        // Case B: process crash leaving `state = prepared` on disk, then fresh owner observes exact installed bytes.
        val crashFixture = OwnershipFixture()
        val firstOwner = crashFixture.owner(this)
        val capture = crashFixture.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
        val prepared = WebViewOwnership.prepare(null, capture, "req-crash", crashFixture.spec).record
        crashFixture.writeOwnership(prepared)
        crashFixture.writeReceipt(JSONObject().put("schema", 1).put("request_id", "req-crash")
            .put("artifact_sha256", crashFixture.spec.apkSha256).put("state", "submitted_unknown")
            .put("reason", JSONObject.NULL).put("process_id", "proc-old"))
        // Simulate candidate bytes having landed during the crash.
        crashFixture.installedSnapshot = crashFixture.installedSnapshot!!.copy(
            versionName = crashFixture.spec.version, versionCode = crashFixture.spec.versionCode,
            apkSha256 = crashFixture.spec.apkSha256, updatedSystemApp = true,
            sourcePath = "/data/app/com.android.webview-1/base.apk",
        )
        crashFixture.observed = crashFixture.observed.copy(
            versionName = crashFixture.spec.version, versionCode = crashFixture.spec.versionCode,
            engineVersion = crashFixture.spec.version,
        )
        val restarted = crashFixture.owner(this)
        val reconciled = restarted.observe()
        assertEquals("installed", reconciled.getJSONObject("transaction").getString("state"))
        assertEquals(WebViewOwnership.STATE_UNKNOWN, reconciled.getJSONObject("ownership").getString("state"))
        assertEquals("completion_unwitnessed", reconciled.getJSONObject("ownership").getString("reason"))
        assertTrue(reconciled.getJSONObject("ownership").isNull("committed"))
        assertEquals(0, crashFixture.submissions)
        // Fresh request must never replay to manufacture provenance when already current.
        val replay = restarted.install("req-replay", crashFixture.spec.apkSha256)
        assertFalse(replay.body.getBoolean("accepted"))
        assertEquals("current", replay.body.getString("reason"))
        assertEquals(0, crashFixture.submissions)
        assertNotNull(firstOwner)
    }

    @Test fun `already current bytes and legacy installed receipt without ownership record stay unknown`() = runBlocking {
        val fixture = OwnershipFixture()
        // Pre-existing panel already on 138 with legacy v1 receipt and no ownership.json.
        fixture.writeReceipt(JSONObject().put("schema", 1).put("request_id", "legacy-138")
            .put("artifact_sha256", fixture.spec.apkSha256).put("state", "installed")
            .put("reason", JSONObject.NULL).put("process_id", "proc-old"))
        fixture.installedSnapshot = fixture.installedSnapshot!!.copy(
            versionName = fixture.spec.version, versionCode = fixture.spec.versionCode,
            apkSha256 = fixture.spec.apkSha256, updatedSystemApp = true,
            sourcePath = "/data/app/com.android.webview-legacy/base.apk",
        )
        fixture.observed = fixture.observed.copy(
            versionName = fixture.spec.version, versionCode = fixture.spec.versionCode,
            engineVersion = fixture.spec.version,
        )
        val owner = fixture.owner(this)
        val observed = owner.observe()
        assertFalse(observed.getBoolean("eligible"))
        assertEquals("current", observed.getString("reason"))
        assertEquals(WebViewOwnership.STATE_UNKNOWN, observed.getJSONObject("ownership").getString("state"))
        assertEquals("no_record", observed.getJSONObject("ownership").getString("reason"))
        assertTrue(observed.getJSONObject("ownership").isNull("committed"))
        assertFalse("Observing must not invent an ownership file", fixture.ownershipFile.exists())
    }

    @Test fun `repeated PA upgrades preserve original baseline and system fallback within 4 KiB and failed retry keeps prior custody`() = runBlocking {
        val fixture = OwnershipFixture()
        val owner = fixture.owner(this)
        val spec1 = fixture.spec
        assertEquals(202, owner.install("pa-u1", spec1.apkSha256).status)
        finishWork()
        val after1 = owner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, after1.getString("state"))
        assertEquals(530410503L, after1.getJSONObject("original_baseline").getLong("version_code"))
        assertEquals(530410503L, after1.getJSONObject("system_fallback").getLong("version_code"))
        assertEquals(spec1.apkSha256, after1.getJSONObject("committed").getString("apk_sha256"))
        assertEquals(fixture.baselineSha256, after1.getJSONObject("committed").getString("predecessor_apk_sha256"))

        // Second PA upgrade fails with PackageManager rejection without modifying V1: prior committed ownership survives.
        val spec2 = fixture.nextCandidate("138.0.7204.64", 720406401L, byteArrayOf(1, 3, 8, 2))
        fixture.reply = InstallOutcome.Rejected("rejected", null)
        assertEquals(202, owner.install("pa-u2-fail", spec2.apkSha256).status)
        finishWork()
        val afterFail = owner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, afterFail.getString("state"))
        assertEquals(spec1.apkSha256, afterFail.getJSONObject("committed").getString("apk_sha256"))

        // Second PA upgrade now succeeds: original_baseline & system_fallback remain 107; predecessor is spec1.
        val spec2Ok = fixture.nextCandidate("138.0.7204.65", 720406501L, byteArrayOf(1, 3, 8, 3))
        fixture.reply = InstallOutcome.Succeeded
        assertEquals(202, owner.install("pa-u2-ok", spec2Ok.apkSha256).status)
        finishWork()
        val after2 = owner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, after2.getString("state"))
        assertEquals(530410503L, after2.getJSONObject("original_baseline").getLong("version_code"))
        assertEquals(530410503L, after2.getJSONObject("system_fallback").getLong("version_code"))
        assertEquals(spec2Ok.apkSha256, after2.getJSONObject("committed").getString("apk_sha256"))
        assertEquals(spec1.apkSha256, after2.getJSONObject("committed").getString("predecessor_apk_sha256"))
        assertEquals(spec1.versionCode, after2.getJSONObject("committed").getLong("predecessor_version_code"))

        // Twelve consecutive PA upgrades stay strictly bounded well under 4 KiB (no unbounded hash list).
        for (i in 1..12) {
            val next = fixture.nextCandidate("138.0.7204.${70 + i}", 720407001L + i * 100L, byteArrayOf(9, i.toByte(), 3, 4))
            assertEquals(202, owner.install("pa-u-loop-$i", next.apkSha256).status)
            finishWork()
        }
        assertTrue(
            "Ownership record must stay within 4 KiB after repeated upgrades",
            fixture.ownershipFile.readBytes().size <= WebViewOwnership.MAX_OWNERSHIP_BYTES,
        )
        val afterLoop = owner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, afterLoop.getString("state"))
        assertEquals(530410503L, afterLoop.getJSONObject("original_baseline").getLong("version_code"))
    }

    @Test fun `replacing an earlier owner update records baseline and verified system fallback without archiving earlier update`() = runBlocking {
        val fixture = OwnershipFixture().apply {
            val ownerUpdateSha = "9".repeat(64)
            baselineSha256 = ownerUpdateSha
            baselineUpdated = true
            observed = observed.copy(
                versionName = "129.0.6668.100",
                versionCode = 666810001L,
                engineVersion = "129.0.6668.100",
                providerSourcePath = "/data/app/com.android.webview-owner/base.apk",
            )
            installedSnapshot = WebViewInstalledSnapshot(
                AppInstaller.WEBVIEW_PKG, "129.0.6668.100", 666810001L, setOf(signer),
                ownerUpdateSha, emptyList(), "/data/app/com.android.webview-owner/base.apk", 2000L,
                systemApp = true, updatedSystemApp = true, installerPackage = "com.example.sideload", installerReadable = true, playManaged = false,
            )
        }
        val owner = fixture.owner(this)
        assertEquals(202, owner.install("pa-replace-owner-update", fixture.spec.apkSha256).status)
        finishWork()
        val ownership = owner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, ownership.getString("state"))
        val baseline = ownership.getJSONObject("original_baseline")
        assertEquals("129.0.6668.100", baseline.getString("version_name"))
        assertTrue(baseline.getBoolean("updated_system_app"))
        assertEquals("com.example.sideload", baseline.getString("installer_package"))
        val fallback = ownership.getJSONObject("system_fallback")
        assertEquals("107.0.5304.105", fallback.getString("version_name"))
        assertEquals("/system/app/WebView/WebView.apk", fallback.getString("code_path"))
        assertEquals(fixture.spec.apkSha256, ownership.getJSONObject("committed").getString("apk_sha256"))
        // No archive of the replaced earlier update APK is kept on disk.
        val leftoverApks = fixture.directory.walkTopDown().filter { it.isFile && it.extension == "apk" }.toList()
        assertEquals(emptyList<File>(), leftoverApks)
    }

    @Test fun `foreign replacement Play takeover firmware change panel mismatch and system restoration invalidate or settle custody`() = runBlocking {
        // 1. Foreign APK replacement at same version (different bytes/hash) -> foreign.
        val foreignFixture = OwnershipFixture()
        val foreignOwner = foreignFixture.owner(this)
        assertEquals(202, foreignOwner.install("pa-1", foreignFixture.spec.apkSha256).status)
        finishWork()
        assertEquals(WebViewOwnership.STATE_COMMITTED, foreignOwner.observe().getJSONObject("ownership").getString("state"))
        foreignFixture.installedSnapshot = foreignFixture.installedSnapshot!!.copy(
            apkSha256 = "f".repeat(64),
            lastUpdateMs = 9999L,
            sourcePath = "/data/app/com.android.webview-foreign/base.apk",
        )
        foreignFixture.observed = foreignFixture.observed.copy(
            providerLastUpdateMs = 9999L,
            providerSourcePath = "/data/app/com.android.webview-foreign/base.apk",
        )
        val foreignObs = foreignOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_FOREIGN, foreignObs.getString("state"))
        assertEquals("foreign_replacement", foreignObs.getString("reason"))
        assertTrue(foreignObs.isNull("committed"))

        // 2. Play takeover -> foreign.
        val playFixture = OwnershipFixture()
        val playOwner = playFixture.owner(this)
        assertEquals(202, playOwner.install("pa-play", playFixture.spec.apkSha256).status)
        finishWork()
        playFixture.observed = playFixture.observed.copy(installerPackage = "com.android.vending", playManaged = true)
        val playObs = playOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_FOREIGN, playObs.getString("state"))
        assertEquals("play_managed", playObs.getString("reason"))

        // 3. Firmware change -> unknown (firmware_changed); panel copy -> unknown (panel_mismatch).
        val bindFixture = OwnershipFixture()
        val bindOwner = bindFixture.owner(this)
        assertEquals(202, bindOwner.install("pa-bind", bindFixture.spec.apkSha256).status)
        finishWork()
        bindFixture.bindingFingerprint = fp2
        val fwObs = bindOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, fwObs.getString("state"))
        assertEquals("firmware_changed", fwObs.getString("reason"))
        bindFixture.bindingFingerprint = fp1
        bindFixture.bindingPanelId = otherPanelId
        val panelObs = bindOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, panelObs.getString("state"))
        assertEquals("panel_mismatch", panelObs.getString("reason"))

        // 4. Rollback to unmodified system fallback -> restored (and receipt deletion does not delete ownership.json).
        val restoreFixture = OwnershipFixture()
        val restoreOwner = restoreFixture.owner(this)
        assertEquals(202, restoreOwner.install("pa-rest", restoreFixture.spec.apkSha256).status)
        finishWork()
        restoreFixture.installedSnapshot = WebViewInstalledSnapshot(
            AppInstaller.WEBVIEW_PKG, "107.0.5304.105", 530410503L, setOf(signer),
            restoreFixture.fallbackSha256, emptyList(), "/system/app/WebView/WebView.apk", 500L,
            systemApp = true, updatedSystemApp = false, installerPackage = null, installerReadable = true, playManaged = false,
        )
        restoreFixture.observed = restoreFixture.observed.copy(
            versionName = "107.0.5304.105", versionCode = 530410503L, engineVersion = "107.0.5304.105",
            providerLastUpdateMs = 500L, providerSourcePath = "/system/app/WebView/WebView.apk",
        )
        val restored = restoreOwner.observe()
        assertTrue("Restored panel has old receipt cleaned up", restored.isNull("transaction"))
        assertTrue("Ownership record remains on disk as restored", restoreFixture.ownershipFile.exists())
        assertEquals(WebViewOwnership.STATE_RESTORED, restored.getJSONObject("ownership").getString("state"))
    }

    @Test fun `corrupt or oversized ownership file fails closed without deleting custody and blocks new updates`() = runBlocking {
        for (bad in listOf("{truncated", "{\"schema\":1,\"pad\":\"" + "x".repeat(4200) + "\"}")) {
            val fixture = OwnershipFixture()
            fixture.directory.mkdirs()
            fixture.ownershipFile.writeText(bad)
            val owner = fixture.owner(this)
            val observed = owner.observe()
            assertFalse(observed.getBoolean("eligible"))
            assertEquals("ownership_unreadable", observed.getString("reason"))
            assertEquals(WebViewOwnership.STATE_UNKNOWN, observed.getJSONObject("ownership").getString("state"))
            assertEquals("ownership_unreadable", observed.getJSONObject("ownership").getString("reason"))
            assertTrue("Corrupt ownership file must never be silently deleted", fixture.ownershipFile.exists())
            val reply = owner.install("req-bad", fixture.spec.apkSha256)
            assertFalse(reply.body.getBoolean("accepted"))
            assertEquals("ownership_unreadable", reply.body.getString("reason"))
            assertEquals(0, fixture.submissions)
        }
    }

    @Test fun `USB HTTP and native session mirror handover and acknowledgement track pending revision without erasing unmirrored records`() = testApplication {
        val scope = CoroutineScope(SupervisorJob())
        val fixture = OwnershipFixture()
        val owner = fixture.owner(scope)
        try {
            application {
                routing {
                    route("/api/v1") {
                        webViewRoutes(owner, { PublicVendorMetadata(listOf("com.vendor.secret")) })
                    }
                }
            }
            val start = client.post("/api/v1/webview") {
                contentType(ContentType.Application.Json)
                setBody(JSONObject().put("request_id", "usb-1").put("artifact_sha256", fixture.spec.apkSha256).toString())
            }
            assertEquals(HttpStatusCode.Accepted, start.status)
            scope.coroutineContext[Job]!!.children.toList().joinAll()

            val beforeAck = JSONObject(client.get("/api/v1/webview").bodyAsText())
            val ownBefore = beforeAck.getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_COMMITTED, ownBefore.getString("state"))
            assertTrue("Unmirrored committed record stays pending", ownBefore.getBoolean("mirror_pending"))
            val rev = ownBefore.getInt("revision")
            assertEquals(0, ownBefore.getInt("mirror_acked_revision"))

            // Wrong panel_id and out-of-range revision are refused.
            val badPanel = client.post("/api/v1/webview/ownership-ack") {
                contentType(ContentType.Application.Json)
                setBody(JSONObject().put("revision", rev).put("panel_id", otherPanelId).toString())
            }
            assertEquals(HttpStatusCode.BadRequest, badPanel.status)
            val futureRev = client.post("/api/v1/webview/ownership-ack") {
                contentType(ContentType.Application.Json)
                setBody(JSONObject().put("revision", rev + 1).put("panel_id", panelId).toString())
            }
            assertEquals(HttpStatusCode.Conflict, futureRev.status)

            // Valid USB HTTP acknowledgement clears mirror_pending and is idempotent without extra flash writes.
            val writesBeforeAck = fixture.ownershipWrites
            val acked = client.post("/api/v1/webview/ownership-ack") {
                contentType(ContentType.Application.Json)
                setBody(JSONObject().put("revision", rev).put("panel_id", panelId).toString())
            }
            assertEquals(HttpStatusCode.OK, acked.status)
            val ackBody = JSONObject(acked.bodyAsText())
            assertTrue(ackBody.getBoolean("accepted"))
            assertFalse(ackBody.getJSONObject("ownership").getBoolean("mirror_pending"))
            assertEquals(rev, ackBody.getJSONObject("ownership").getInt("mirror_acked_revision"))
            assertEquals(writesBeforeAck + 1, fixture.ownershipWrites)

            val repeat = client.post("/api/v1/webview/ownership-ack") {
                contentType(ContentType.Application.Json)
                setBody(JSONObject().put("revision", rev).put("panel_id", panelId).toString())
            }
            assertEquals(HttpStatusCode.OK, repeat.status)
            assertEquals("Idempotent ack must not rewrite flash", writesBeforeAck + 1, fixture.ownershipWrites)

            // Native management session also serves webview.ownership_ack.
            PaneldServerHttpFixture().use { serverFixture ->
                PaneldServer::class.java.getDeclaredField("webViewUpdate\$delegate").apply {
                    isAccessible = true
                    set(serverFixture.server, lazyOf(owner))
                }
                val auth = HaApiSessionProvider { error("no blob") }
                val nativeAck = serverFixture.server.managementRequest(
                    "webview.observe",
                    JSONObject().put("ack_revision", rev).put("ack_panel_id", panelId),
                    auth,
                )!!
                assertEquals(PanelAssistantTransportProtocol.OUTCOME_APPLIED, nativeAck.outcome)
                assertTrue((nativeAck.result as JSONObject).getBoolean("accepted"))

                val nativeBad = serverFixture.server.managementRequest(
                    "webview.observe",
                    JSONObject().put("ack_revision", rev + 5).put("ack_panel_id", panelId),
                    auth,
                )!!
                assertEquals(PanelAssistantTransportProtocol.OUTCOME_REFUSED, nativeBad.outcome)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun `portable settings backup never exports WebView ownership custody`() {
        PaneldServerHttpFixture().use { fixture ->
            val ownershipDir = File(fixture.directory, "webview-install").apply { mkdirs() }
            File(ownershipDir, "ownership.json").writeText("{\"schema\":1,\"sentinel\":\"device-local-custody\"}")
            val builder = fixture.backupBuilder(
                wakeWords = null,
                calibrations = object : io.panelassistant.android.persistence.ProximityCalibrationCustody {
                    override fun export() = emptyList<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>()
                    override fun restore(rows: List<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>): Nothing =
                        error("Backup capture must not restore calibration")
                },
                exportState = { emptyList() },
            )
            val artifact = builder.build(io.panelassistant.android.http.CompanionBackupRequest.EXCLUDED, "")
            java.util.zip.ZipFile(artifact.file).use { zip ->
                val entries = zip.entries().asSequence().toList()
                assertTrue("Backup archive must contain manifest", entries.any { it.name == "manifest.json" })
                for (entry in entries) {
                    assertFalse("Backup must not include ownership.json", entry.name.contains("ownership"))
                    assertFalse("Backup must not include webview-install", entry.name.contains("webview-install"))
                    val body = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText()
                    assertFalse("Backup entry ${entry.name} must not carry WebView custody", body.contains("device-local-custody"))
                    assertFalse("Backup entry ${entry.name} must not carry webview_ownership", body.contains("webview_ownership"))
                }
            }
        }
    }

    @Test fun `transient null provider lookup reports unavailable without destroying committed custody`() = runBlocking {
        val fixture = OwnershipFixture()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val owner = fixture.owner(scope)
            val reply = owner.install("req-transient-null", fixture.spec.apkSha256)
            assertEquals(202, reply.status)
            assertTrue(reply.body.getBoolean("accepted"))
            scope.finishWork()

            val committed = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_COMMITTED, committed.getString("state"))
            val committedRev = committed.getInt("revision")

            // A transient provider lookup failure (providerPackage == null) must fail closed as
            // readback_unavailable without marking the durable record foreign.
            val savedObserved = fixture.observed
            fixture.observed = savedObserved.copy(providerPackage = null, versionName = null, versionCode = null)
            val unavailable = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_UNKNOWN, unavailable.getString("state"))
            assertEquals("readback_unavailable", unavailable.getString("reason"))
            assertEquals(WebViewOwnership.STATE_COMMITTED, JSONObject(fixture.ownershipFile.readText()).getString("state"))

            // Acknowledging mirror while readback is unavailable preserves readback_unavailable in the reply.
            val ackDuringOutage = owner.acknowledgeMirror(committedRev, panelId)
            assertEquals(200, ackDuringOutage.status)
            assertEquals(WebViewOwnership.STATE_UNKNOWN, ackDuringOutage.body.getJSONObject("ownership").getString("state"))
            assertEquals("readback_unavailable", ackDuringOutage.body.getJSONObject("ownership").getString("reason"))

            // Once positive readback resumes, committed custody is intact at the same revision.
            fixture.observed = savedObserved
            val recovered = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_COMMITTED, recovered.getString("state"))
            assertEquals(committedRev, recovered.getInt("revision"))

            // A positive observation of a different provider package still marks custody foreign.
            fixture.observed = savedObserved.copy(providerPackage = "com.google.android.webview")
            val switched = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_FOREIGN, switched.getString("state"))
            assertEquals("provider_changed", switched.getString("reason"))
        } finally {
            scope.cancel()
        }
    }

    @Test fun `failed foreign ownership persistence stays unknown across retries and refuses mirror ack until write succeeds`() = runBlocking {
        val fixture = OwnershipFixture()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val owner = fixture.owner(scope)
            assertTrue(owner.install("req-disk-full-foreign", fixture.spec.apkSha256).body.getBoolean("accepted"))
            scope.finishWork()

            val committed = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_COMMITTED, committed.getString("state"))
            val committedRev = committed.getInt("revision")

            // Replace APK outside PA while /data is full so persisting STATE_FOREIGN throws IOException.
            val foreignBytes = byteArrayOf(9, 9, 9, 9)
            fixture.currentBytes = foreignBytes
            fixture.observed = fixture.observed.copy(
                versionName = "139.0.0.1",
                versionCode = 730000001L,
                engineVersion = "139.0.0.1",
                providerLastUpdateMs = 3000L,
            )
            fixture.installedSnapshot = fixture.installedSnapshot!!.copy(
                versionName = "139.0.0.1",
                versionCode = 730000001L,
                apkSha256 = AppInstaller.sha256(foreignBytes.inputStream()),
                lastUpdateMs = 3000L,
            )
            fixture.failOwnershipWrite = true

            // Same observe and subsequent retry must report unknown (ownership_unavailable), never committed.
            val first = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_UNKNOWN, first.getString("state"))
            assertEquals("ownership_unavailable", first.getString("reason"))

            val retry = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_UNKNOWN, retry.getString("state"))
            assertEquals("ownership_unavailable", retry.getString("reason"))

            // Mirror ack must refuse with 503 ownership_unavailable rather than acking stale committed custody.
            val ackWhileFull = owner.acknowledgeMirror(committedRev, panelId)
            assertEquals(503, ackWhileFull.status)
            assertFalse(ackWhileFull.body.getBoolean("accepted"))
            assertEquals("ownership_unavailable", ackWhileFull.body.getString("reason"))
            assertEquals(WebViewOwnership.STATE_UNKNOWN, ackWhileFull.body.getJSONObject("ownership").getString("state"))

            // New install requests are also blocked while ownership persistence is unavailable.
            val blockedInstall = owner.install("req-blocked-while-full", fixture.spec.apkSha256)
            assertEquals(200, blockedInstall.status)
            assertFalse(blockedInstall.body.getBoolean("accepted"))
            assertEquals("ownership_unavailable", blockedInstall.body.getString("reason"))

            // Once disk space returns, the pending foreign transition flushes durably and projection reports foreign.
            fixture.failOwnershipWrite = false
            val flushed = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_FOREIGN, flushed.getString("state"))
            assertEquals("foreign_replacement", flushed.getString("reason"))
            assertEquals(committedRev + 1, flushed.getInt("revision"))
            assertEquals(WebViewOwnership.STATE_FOREIGN, JSONObject(fixture.ownershipFile.readText()).getString("state"))
        } finally {
            scope.cancel()
        }
    }

    @Test fun `unknown installer status invalidates cached ownership verification instead of reusing stale trust`() = runBlocking {
        val fixture = OwnershipFixture()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val owner = fixture.owner(scope)
            assertTrue(owner.install("req-cached-installer", fixture.spec.apkSha256).body.getBoolean("accepted"))
            scope.finishWork()

            // Prime the VerifiedOwnership cache with a clean committed observation.
            val primed = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_COMMITTED, primed.getString("state"))

            // Now installer lookup fails (playManaged == null) while version/mtime/path/signers stay unchanged.
            val savedObserved = fixture.observed
            val savedSnap = fixture.installedSnapshot!!
            fixture.observed = savedObserved.copy(playManaged = null)
            fixture.installedSnapshot = savedSnap.copy(installerReadable = false, playManaged = null)

            // Cached verification must NOT be reused; must report readback_unavailable without destroying custody.
            val unknownInstaller = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_UNKNOWN, unknownInstaller.getString("state"))
            assertEquals("readback_unavailable", unknownInstaller.getString("reason"))
            assertEquals(WebViewOwnership.STATE_COMMITTED, JSONObject(fixture.ownershipFile.readText()).getString("state"))

            // If live snapshot reveals Play takeover while observation still had playManaged == null, mark foreign.
            fixture.installedSnapshot = savedSnap.copy(installerPackage = "com.android.vending", installerReadable = true, playManaged = true)
            val playTakeover = owner.observe().getJSONObject("ownership")
            assertEquals(WebViewOwnership.STATE_FOREIGN, playTakeover.getString("state"))
            assertEquals("play_managed", playTakeover.getString("reason"))
        } finally {
            scope.cancel()
        }
    }

    @Test fun `restarted process commits prepared ownership when durable completion witness and live readback agree`() = runBlocking {
        val fixture = OwnershipFixture()
        // Simulate process killed by ActivityManager during installPackageLI (stop com.android.webview):
        // ownership.json stays STATE_PREPARED, receipt.json stays submitted_unknown, and the surviving root
        // shell wrote witness.json after pm install exited 0 with terminal Success.
        val capture1 = fixture.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
        val prepared1 = WebViewOwnership.prepare(null, capture1, "req-kill-v1", fixture.spec).record
        fixture.writeOwnership(prepared1)
        fixture.writeReceipt(JSONObject().put("schema", 1).put("request_id", "req-kill-v1")
            .put("artifact_sha256", fixture.spec.apkSha256).put("state", "submitted_unknown")
            .put("reason", JSONObject.NULL).put("process_id", "proc-killed-1"))
        fixture.witnessFile.writeText(WebViewOwnership.completionWitnessPayload(prepared1)!!)
        fixture.installedSnapshot = fixture.installedSnapshot!!.copy(
            versionName = fixture.spec.version,
            versionCode = fixture.spec.versionCode,
            apkSha256 = fixture.spec.apkSha256,
            updatedSystemApp = true,
            sourcePath = "/data/app/com.android.webview-v1/base.apk",
            lastUpdateMs = 2000L,
        )
        fixture.observed = fixture.observed.copy(
            processId = "proc-restarted-1",
            versionName = fixture.spec.version,
            versionCode = fixture.spec.versionCode,
            engineVersion = fixture.spec.version,
            providerLastUpdateMs = 2000L,
            providerSourcePath = "/data/app/com.android.webview-v1/base.apk",
        )

        val restarted1 = fixture.owner(this)
        val afterV1 = restarted1.observe()
        assertEquals("installed", afterV1.getJSONObject("transaction").getString("state"))
        val own1 = afterV1.getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, own1.getString("state"))
        assertEquals(2, own1.getInt("revision"))
        assertTrue(own1.getBoolean("mirror_pending"))
        assertEquals(530410503L, own1.getJSONObject("original_baseline").getLong("version_code"))
        assertEquals(530410503L, own1.getJSONObject("system_fallback").getLong("version_code"))
        assertEquals("req-kill-v1", own1.getJSONObject("committed").getString("request_id"))
        assertEquals(fixture.spec.apkSha256, own1.getJSONObject("committed").getString("apk_sha256"))
        assertEquals(fixture.baselineSha256, own1.getJSONObject("committed").getString("predecessor_apk_sha256"))
        assertEquals(530410503L, own1.getJSONObject("committed").getLong("predecessor_version_code"))
        assertFalse("Witness file must be retired after committed ownership is persisted", fixture.witnessFile.exists())

        // Second PA upgrade (V1 -> V2) also killed mid-install: preserves factory baseline/fallback and V1 predecessor.
        val v1Sha = fixture.spec.apkSha256
        val v1Code = fixture.spec.versionCode
        val spec2 = fixture.nextCandidate("138.0.7204.99", 720409901L, byteArrayOf(1, 3, 8, 99))
        val capture2 = fixture.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
        val existingCommitted = fixture.readOwnership()!!
        val prepared2 = WebViewOwnership.prepare(existingCommitted, capture2, "req-kill-v2", spec2).record
        fixture.writeOwnership(prepared2)
        fixture.writeReceipt(JSONObject().put("schema", 1).put("request_id", "req-kill-v2")
            .put("artifact_sha256", spec2.apkSha256).put("state", "submitted_unknown")
            .put("reason", JSONObject.NULL).put("process_id", "proc-killed-2"))
        fixture.witnessFile.writeText(WebViewOwnership.completionWitnessPayload(prepared2)!!)
        fixture.installedSnapshot = fixture.installedSnapshot!!.copy(
            versionName = spec2.version,
            versionCode = spec2.versionCode,
            apkSha256 = spec2.apkSha256,
            updatedSystemApp = true,
            sourcePath = "/data/app/com.android.webview-v2/base.apk",
            lastUpdateMs = 3000L,
        )
        fixture.observed = fixture.observed.copy(
            processId = "proc-restarted-2",
            versionName = spec2.version,
            versionCode = spec2.versionCode,
            engineVersion = spec2.version,
            providerLastUpdateMs = 3000L,
            providerSourcePath = "/data/app/com.android.webview-v2/base.apk",
        )

        val restarted2 = fixture.owner(this)
        val own2 = restarted2.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, own2.getString("state"))
        assertEquals(530410503L, own2.getJSONObject("original_baseline").getLong("version_code"))
        assertEquals(530410503L, own2.getJSONObject("system_fallback").getLong("version_code"))
        assertEquals("req-kill-v2", own2.getJSONObject("committed").getString("request_id"))
        assertEquals(spec2.apkSha256, own2.getJSONObject("committed").getString("apk_sha256"))
        assertEquals(v1Sha, own2.getJSONObject("committed").getString("predecessor_apk_sha256"))
        assertEquals(v1Code, own2.getJSONObject("committed").getLong("predecessor_version_code"))
        assertFalse(fixture.witnessFile.exists())

        // In-process success also clears any witness written by the su wrapper.
        val spec3 = fixture.nextCandidate("138.0.7204.100", 720410001L, byteArrayOf(1, 3, 8, 100))
        fixture.writeWitnessOnSubmit = true
        assertEquals(202, restarted2.install("req-live-v3", spec3.apkSha256).status)
        finishWork()
        assertEquals(WebViewOwnership.STATE_COMMITTED, restarted2.observe().getJSONObject("ownership").getString("state"))
        assertFalse("In-process commit must retire witness file", fixture.witnessFile.exists())
    }

    @Test fun `mismatched or corrupt witness never commits prepared ownership and stale witness refusal blocks submission`() = runBlocking {
        // 1. Failing to clear stale witness before submit must refuse before PackageManager invocation.
        val blockedFixture = OwnershipFixture().apply {
            witnessFile.writeText("{\"schema\":1}")
            failClearWitness = true
        }
        val blockedOwner = blockedFixture.owner(this)
        assertEquals(202, blockedOwner.install("req-stale-block", blockedFixture.spec.apkSha256).status)
        finishWork()
        assertEquals(0, blockedFixture.submissions)
        assertEquals("ownership_unavailable", blockedOwner.observe().getJSONObject("transaction").getString("reason"))

        // 2. Every field mismatch or corrupt witness on STATE_PREPARED must settle to completion_unwitnessed.
        val mutations: List<Pair<String, (JSONObject) -> String>> = listOf(
            "corrupt" to { "{truncated" },
            "schema" to { JSONObject(it.toString()).put("schema", 2).toString() },
            "panel_id" to { JSONObject(it.toString()).put("panel_id", otherPanelId).toString() },
            "revision" to { JSONObject(it.toString()).put("revision", it.getInt("revision") + 1).toString() },
            "request_id" to { JSONObject(it.toString()).put("request_id", "other-req").toString() },
            "package" to { JSONObject(it.toString()).put("package", "com.google.android.webview").toString() },
            "version_name" to { JSONObject(it.toString()).put("version_name", "138.0.0.0").toString() },
            "version_code" to { JSONObject(it.toString()).put("version_code", it.getLong("version_code") + 1).toString() },
            "apk_sha256" to { JSONObject(it.toString()).put("apk_sha256", "0".repeat(64)).toString() },
        )
        for ((label, tamper) in mutations) {
            val fixture = OwnershipFixture()
            val capture = fixture.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
            val prepared = WebViewOwnership.prepare(null, capture, "req-mismatch-$label", fixture.spec).record
            fixture.writeOwnership(prepared)
            val validPayload = JSONObject(WebViewOwnership.completionWitnessPayload(prepared)!!)
            fixture.witnessFile.writeText(tamper(validPayload))
            fixture.installedSnapshot = fixture.installedSnapshot!!.copy(
                versionName = fixture.spec.version,
                versionCode = fixture.spec.versionCode,
                apkSha256 = fixture.spec.apkSha256,
                updatedSystemApp = true,
                sourcePath = "/data/app/com.android.webview-m/base.apk",
            )
            fixture.observed = fixture.observed.copy(
                versionName = fixture.spec.version,
                versionCode = fixture.spec.versionCode,
                engineVersion = fixture.spec.version,
            )
            val own = fixture.owner(this).observe().getJSONObject("ownership")
            assertEquals(label, WebViewOwnership.STATE_UNKNOWN, own.getString("state"))
            assertEquals(label, "completion_unwitnessed", own.getString("reason"))
            assertTrue(label, own.isNull("committed"))
            assertFalse("Mismatched witness ($label) should be cleaned after settling", fixture.witnessFile.exists())
        }
    }

    @Test fun `witnessed prepared recovery survives transient readback outage and disk full and rejects live mismatch`() = runBlocking {
        // Case A: Transient readback outage (providerPackage == null, then snap == null, then playManaged == null)
        // keeps STATE_PREPARED and witness intact until positive readback succeeds, then commits.
        val outageFixture = OwnershipFixture()
        val captureA = outageFixture.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
        val preparedA = WebViewOwnership.prepare(null, captureA, "req-outage", outageFixture.spec).record
        outageFixture.writeOwnership(preparedA)
        outageFixture.witnessFile.writeText(WebViewOwnership.completionWitnessPayload(preparedA)!!)
        outageFixture.installedSnapshot = outageFixture.installedSnapshot!!.copy(
            versionName = outageFixture.spec.version,
            versionCode = outageFixture.spec.versionCode,
            apkSha256 = outageFixture.spec.apkSha256,
            updatedSystemApp = true,
            sourcePath = "/data/app/com.android.webview-outage/base.apk",
            lastUpdateMs = 4000L,
        )
        val goodObs = outageFixture.observed.copy(
            versionName = outageFixture.spec.version,
            versionCode = outageFixture.spec.versionCode,
            engineVersion = outageFixture.spec.version,
            providerLastUpdateMs = 4000L,
            providerSourcePath = "/data/app/com.android.webview-outage/base.apk",
        )
        val outageOwner = outageFixture.owner(this)

        outageFixture.observed = goodObs.copy(providerPackage = null)
        val nullProvider = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, nullProvider.getString("state"))
        assertEquals("readback_unavailable", nullProvider.getString("reason"))
        assertTrue("Witness must survive transient provider outage", outageFixture.witnessFile.exists())
        assertEquals(WebViewOwnership.STATE_PREPARED, outageFixture.readOwnership()!!.getString("state"))

        outageFixture.observed = goodObs
        outageFixture.snapshotUnavailable = true
        val nullSnap = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, nullSnap.getString("state"))
        assertEquals("readback_unavailable", nullSnap.getString("reason"))
        assertTrue(outageFixture.witnessFile.exists())

        outageFixture.snapshotUnavailable = false
        outageFixture.failOwnershipWrite = true
        val fullDisk = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, fullDisk.getString("state"))
        assertEquals("ownership_unavailable", fullDisk.getString("reason"))
        assertTrue("Witness must remain on disk until committed ownership persists", outageFixture.witnessFile.exists())

        outageFixture.failOwnershipWrite = false
        val recovered = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, recovered.getString("state"))
        assertFalse("Witness must be removed once committed ownership persists", outageFixture.witnessFile.exists())

        // Case B: Valid witness but live APK bytes disagree (or Play took over) -> post_install_mismatch, never committed.
        val mismatchFixture = OwnershipFixture()
        val captureB = mismatchFixture.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
        val preparedB = WebViewOwnership.prepare(null, captureB, "req-live-mismatch", mismatchFixture.spec).record
        mismatchFixture.writeOwnership(preparedB)
        mismatchFixture.witnessFile.writeText(WebViewOwnership.completionWitnessPayload(preparedB)!!)
        mismatchFixture.installedSnapshot = mismatchFixture.installedSnapshot!!.copy(
            versionName = mismatchFixture.spec.version,
            versionCode = mismatchFixture.spec.versionCode,
            apkSha256 = "f".repeat(64),
            updatedSystemApp = true,
            sourcePath = "/data/app/com.android.webview-foreign/base.apk",
        )
        mismatchFixture.observed = mismatchFixture.observed.copy(
            versionName = mismatchFixture.spec.version,
            versionCode = mismatchFixture.spec.versionCode,
            engineVersion = mismatchFixture.spec.version,
        )
        val mismatchOwn = mismatchFixture.owner(this).observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, mismatchOwn.getString("state"))
        assertEquals("post_install_mismatch", mismatchOwn.getString("reason"))
        assertFalse(mismatchFixture.witnessFile.exists())
    }

    @Test fun `surviving app with pm success and valid witness preserves custody through transient readback outage and commits on recovery`() = runBlocking {
        // Case A: null package snapshot right after pm install Success (while witness.json exists on disk).
        val nullSnapFixture = OwnershipFixture().apply {
            writeWitnessOnSubmit = true
            postInstallReadbackUnavailable = true
            snapshotUnavailableAfterSubmit = true
        }
        val nullSnapOwner = nullSnapFixture.owner(this)
        assertEquals(202, nullSnapOwner.install("req-live-null-snap", nullSnapFixture.spec.apkSha256).status)
        finishWork()
        val duringNullSnap = nullSnapOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, duringNullSnap.getString("state"))
        assertEquals("readback_unavailable", duringNullSnap.getString("reason"))
        assertEquals(WebViewOwnership.STATE_PREPARED, nullSnapFixture.readOwnership()!!.getString("state"))
        assertTrue("Witness must survive transient readback outage in surviving app", nullSnapFixture.witnessFile.exists())

        nullSnapFixture.postInstallReadbackUnavailable = false
        nullSnapFixture.snapshotUnavailable = false
        val recoveredSnap = nullSnapOwner.observe()
        assertEquals("installed", recoveredSnap.getJSONObject("transaction").getString("state"))
        assertEquals(WebViewOwnership.STATE_COMMITTED, recoveredSnap.getJSONObject("ownership").getString("state"))
        assertFalse("Witness must be retired after commit recovers", nullSnapFixture.witnessFile.exists())

        // Case B: playManaged == null right after pm install Success in surviving app also preserves prepared + witness.
        val nullInstallerFixture = OwnershipFixture().apply {
            writeWitnessOnSubmit = true
            playManagedNullAfterSubmit = true
        }
        val nullInstallerOwner = nullInstallerFixture.owner(this)
        assertEquals(202, nullInstallerOwner.install("req-live-null-inst", nullInstallerFixture.spec.apkSha256).status)
        finishWork()
        val duringNullInst = nullInstallerOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, duringNullInst.getString("state"))
        assertEquals("readback_unavailable", duringNullInst.getString("reason"))
        assertEquals(WebViewOwnership.STATE_PREPARED, nullInstallerFixture.readOwnership()!!.getString("state"))
        assertTrue(nullInstallerFixture.witnessFile.exists())

        nullInstallerFixture.installedSnapshot = nullInstallerFixture.installedSnapshot!!.copy(installerReadable = true, playManaged = false)
        nullInstallerFixture.observed = nullInstallerFixture.observed.copy(playManaged = false)
        val recoveredInst = nullInstallerOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, recoveredInst.getString("state"))
        assertFalse(nullInstallerFixture.witnessFile.exists())
    }

    @Test fun `surviving app with pm success and valid witness preserves custody through disk full commit failure`() = runBlocking {
        // Case A: in-process recovery when /data stops being full commits STATE_COMMITTED (never queues UNKNOWN).
        val inProcFixture = OwnershipFixture().apply {
            writeWitnessOnSubmit = true
            failOwnershipWriteAfterSubmit = true
        }
        val inProcOwner = inProcFixture.owner(this)
        assertEquals(202, inProcOwner.install("req-live-disk-full", inProcFixture.spec.apkSha256).status)
        finishWork()
        val whileFull = inProcOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, whileFull.getString("state"))
        assertEquals("ownership_unavailable", whileFull.getString("reason"))
        assertEquals(WebViewOwnership.STATE_PREPARED, inProcFixture.readOwnership()!!.getString("state"))
        assertTrue("Witness must remain on disk while commit write is failing", inProcFixture.witnessFile.exists())
        val ackWhileFull = inProcOwner.acknowledgeMirror(1, panelId)
        assertEquals(503, ackWhileFull.status)
        assertEquals("ownership_unavailable", ackWhileFull.body.getString("reason"))

        inProcFixture.failOwnershipWrite = false
        val recoveredInProc = inProcOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, recoveredInProc.getString("state"))
        assertEquals(inProcFixture.spec.apkSha256, recoveredInProc.getJSONObject("committed").getString("apk_sha256"))
        assertEquals(WebViewOwnership.STATE_COMMITTED, inProcFixture.readOwnership()!!.getString("state"))
        assertFalse("Witness must be retired once committed record persists", inProcFixture.witnessFile.exists())

        // Case B: process restarts before /data frees up -> prepared + witness on disk still recover to COMMITTED.
        val restartFixture = OwnershipFixture().apply {
            writeWitnessOnSubmit = true
            failOwnershipWriteAfterSubmit = true
        }
        val firstOwner = restartFixture.owner(this)
        assertEquals(202, firstOwner.install("req-live-full-restart", restartFixture.spec.apkSha256).status)
        finishWork()
        assertEquals(WebViewOwnership.STATE_PREPARED, restartFixture.readOwnership()!!.getString("state"))
        assertTrue(restartFixture.witnessFile.exists())
        restartFixture.failOwnershipWrite = false
        val restarted = restartFixture.owner(this)
        val recoveredRestart = restarted.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, recoveredRestart.getString("state"))
        assertFalse(restartFixture.witnessFile.exists())

        // Case C: foreign replacement arrives while disk is full -> recovery immediately detects foreign instead of returning committed.
        val foreignWhileFull = OwnershipFixture().apply {
            writeWitnessOnSubmit = true
            failOwnershipWriteAfterSubmit = true
        }
        val foreignOwner = foreignWhileFull.owner(this)
        assertEquals(202, foreignOwner.install("req-live-full-foreign", foreignWhileFull.spec.apkSha256).status)
        finishWork()
        assertEquals(WebViewOwnership.STATE_UNKNOWN, foreignOwner.observe().getJSONObject("ownership").getString("state"))
        foreignWhileFull.installedSnapshot = foreignWhileFull.installedSnapshot!!.copy(
            apkSha256 = "f".repeat(64),
            lastUpdateMs = 9999L,
            sourcePath = "/data/app/com.android.webview-foreign/base.apk",
        )
        foreignWhileFull.observed = foreignWhileFull.observed.copy(
            providerLastUpdateMs = 9999L,
            providerSourcePath = "/data/app/com.android.webview-foreign/base.apk",
        )
        foreignWhileFull.failOwnershipWrite = false
        val settledForeign = foreignOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_FOREIGN, settledForeign.getString("state"))
        assertEquals("foreign_replacement", settledForeign.getString("reason"))
        assertFalse(foreignWhileFull.witnessFile.exists())
    }

    @Test fun `lost reply or post-submit exception with valid completion witness commits ownership instead of aborting`() = runBlocking {
        // Case A: reply_lost (mayHaveCommitted = true) after su wrapper already wrote matching witness.json.
        val lostWithWitness = OwnershipFixture().apply {
            reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
            crashAfterSubmit = true
            writeWitnessOnSubmit = true
        }
        val lostOwner = lostWithWitness.owner(this)
        assertEquals(202, lostOwner.install("req-lost-witnessed", lostWithWitness.spec.apkSha256).status)
        finishWork()
        val afterLost = lostOwner.observe()
        assertEquals("installed", afterLost.getJSONObject("transaction").getString("state"))
        val ownLost = afterLost.getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, ownLost.getString("state"))
        assertEquals("req-lost-witnessed", ownLost.getJSONObject("committed").getString("request_id"))
        assertEquals(lostWithWitness.spec.apkSha256, ownLost.getJSONObject("committed").getString("apk_sha256"))
        assertFalse("Witness must be retired after lost-reply commit persists", lostWithWitness.witnessFile.exists())

        // Case B: lost reply with valid witness AND transient readback outage + disk full preserves custody until recovery.
        val lostOutage = OwnershipFixture().apply {
            reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
            crashAfterSubmit = true
            writeWitnessOnSubmit = true
            snapshotUnavailableAfterSubmit = true
            failOwnershipWriteAfterSubmit = true
        }
        val outageOwner = lostOutage.owner(this)
        assertEquals(202, outageOwner.install("req-lost-outage", lostOutage.spec.apkSha256).status)
        finishWork()
        val duringOutage = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, duringOutage.getString("state"))
        assertEquals("readback_unavailable", duringOutage.optString("reason"))
        assertEquals(WebViewOwnership.STATE_PREPARED, lostOutage.readOwnership()!!.getString("state"))
        assertTrue(lostOutage.witnessFile.exists())
        lostOutage.snapshotUnavailable = false
        val whileFullLost = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, whileFullLost.getString("state"))
        assertEquals("ownership_unavailable", whileFullLost.optString("reason"))
        assertTrue(lostOutage.witnessFile.exists())
        lostOutage.failOwnershipWrite = false
        val recoveredOutage = outageOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, recoveredOutage.getString("state"))
        assertFalse(lostOutage.witnessFile.exists())

        // Case C: exception thrown after submitted_unknown and witness publication still reconciles to COMMITTED.
        val excWithWitness = OwnershipFixture().apply {
            crashAfterSubmit = true
            writeWitnessOnSubmit = true
            throwAfterSubmit = true
        }
        val excOwner = excWithWitness.owner(this)
        assertEquals(202, excOwner.install("req-exc-witnessed", excWithWitness.spec.apkSha256).status)
        finishWork()
        val afterExc = excOwner.observe()
        assertEquals("installed", afterExc.getJSONObject("transaction").getString("state"))
        assertEquals(WebViewOwnership.STATE_COMMITTED, afterExc.getJSONObject("ownership").getString("state"))
        assertFalse(excWithWitness.witnessFile.exists())

        // Case D: exception thrown after submitted_unknown WITHOUT witness still fails closed as completion_unwitnessed.
        val excNoWitness = OwnershipFixture().apply {
            crashAfterSubmit = true
            writeWitnessOnSubmit = false
            throwAfterSubmit = true
        }
        val excNoWitnessOwner = excNoWitness.owner(this)
        assertEquals(202, excNoWitnessOwner.install("req-exc-unwitnessed", excNoWitness.spec.apkSha256).status)
        finishWork()
        val afterExcNoWitness = excNoWitnessOwner.observe()
        assertEquals(WebViewOwnership.STATE_UNKNOWN, afterExcNoWitness.getJSONObject("ownership").getString("state"))
        assertEquals("completion_unwitnessed", afterExcNoWitness.getJSONObject("ownership").getString("reason"))
    }

    @Test fun `unknown user count lets WebView update go ahead as not removable while several users still refuses`() = runBlocking {
        // 1. Helper-only panel on factory WebView (route="helper", singleUser=null): update proceeds and records non-removable.
        val helperFresh = OwnershipFixture().apply {
            observed = observed.copy(route = "helper")
            bindingSingleUser = null
        }
        val helperFreshOwner = helperFresh.owner(this)
        assertEquals(202, helperFreshOwner.install("req-helper-fresh", helperFresh.spec.apkSha256).status)
        finishWork()
        assertEquals(1, helperFresh.submissions)
        val afterFresh = helperFreshOwner.observe()
        assertEquals("installed", afterFresh.getJSONObject("transaction").getString("state"))
        assertTrue(afterFresh.getJSONObject("transaction").isNull("reason"))
        val ownFresh = afterFresh.getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, ownFresh.getString("state"))
        assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, ownFresh.getString("reason"))
        assertTrue(ownFresh.isNull("single_user"))
        assertTrue(ownFresh.isNull("prepared"))
        assertTrue(ownFresh.isNull("committed"))
        assertTrue(ownFresh.isNull("system_fallback"))
        assertEquals(1, ownFresh.getInt("revision"))
        assertTrue(ownFresh.getBoolean("mirror_pending"))
        assertEquals(200, helperFreshOwner.acknowledgeMirror(1, panelId).status)
        assertFalse(helperFreshOwner.observe().getJSONObject("ownership").getBoolean("mirror_pending"))

        // 2. Already-updated helper-only panel (updatedSystemApp=true, singleUser=null, fallbackMissing=true because no su for dumpsys):
        // update still goes ahead as in 1.1.0-rc1 and records non-removable.
        val helperUpdated = OwnershipFixture().apply {
            observed = observed.copy(route = "helper")
            baselineUpdated = true
            installedSnapshot = installedSnapshot!!.copy(updatedSystemApp = true)
            bindingSingleUser = null
            fallbackMissing = true
        }
        val helperUpdatedOwner = helperUpdated.owner(this)
        assertEquals(202, helperUpdatedOwner.install("req-helper-updated", helperUpdated.spec.apkSha256).status)
        finishWork()
        assertEquals(1, helperUpdated.submissions)
        val afterUpdated = helperUpdatedOwner.observe()
        assertEquals("installed", afterUpdated.getJSONObject("transaction").getString("state"))
        val ownUpdated = afterUpdated.getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, ownUpdated.getString("state"))
        assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, ownUpdated.getString("reason"))
        assertTrue(ownUpdated.isNull("single_user"))
        assertTrue(ownUpdated.isNull("committed"))

        // 3. Previously committed one-user update followed by unknown-user-count update:
        //    (a) PM rejection without mutating prior bytes preserves prior committed custody;
        //    (b) successful update supersedes prior committed custody at a higher revision as non-removable.
        val transition = OwnershipFixture()
        val transitionOwner = transition.owner(this)
        val spec1 = transition.spec
        assertEquals(202, transitionOwner.install("req-one-user", spec1.apkSha256).status)
        finishWork()
        val committed1 = transitionOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, committed1.getString("state"))
        assertEquals(true, committed1.getBoolean("single_user"))
        val rev1 = committed1.getInt("revision")

        // (a) Unknown user count + PM rejection preserves prior committed custody.
        val spec2Reject = transition.nextCandidate("138.0.7204.64", 720406401L, byteArrayOf(1, 3, 8, 2))
        transition.bindingSingleUser = null
        transition.fallbackMissing = true
        transition.reply = InstallOutcome.Rejected("rejected", null)
        assertEquals(202, transitionOwner.install("req-unknown-reject", spec2Reject.apkSha256).status)
        finishWork()
        val afterReject = transitionOwner.observe().getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_COMMITTED, afterReject.getString("state"))
        assertEquals(true, afterReject.getBoolean("single_user"))
        assertEquals(spec1.apkSha256, afterReject.getJSONObject("committed").getString("apk_sha256"))
        assertTrue(afterReject.getInt("revision") > rev1)
        val revAfterReject = afterReject.getInt("revision")

        // (b) Unknown user count + successful install supersedes prior committed custody as non-removable.
        val spec2Ok = transition.nextCandidate("138.0.7204.65", 720406501L, byteArrayOf(1, 3, 8, 3))
        transition.reply = InstallOutcome.Succeeded
        assertEquals(202, transitionOwner.install("req-unknown-ok", spec2Ok.apkSha256).status)
        finishWork()
        val afterTransition = transitionOwner.observe()
        assertEquals("installed", afterTransition.getJSONObject("transaction").getString("state"))
        val ownTransition = afterTransition.getJSONObject("ownership")
        assertEquals(WebViewOwnership.STATE_UNKNOWN, ownTransition.getString("state"))
        assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, ownTransition.getString("reason"))
        assertTrue(ownTransition.isNull("single_user"))
        assertTrue(ownTransition.isNull("committed"))
        assertTrue(ownTransition.getInt("revision") > revAfterReject)
        assertTrue(ownTransition.getBoolean("mirror_pending"))

        // 4. Lost reply (mayHaveCommitted = true) with unknown user count still keeps user_count_unknown.
        val lostUnknown = OwnershipFixture().apply {
            observed = observed.copy(route = "helper")
            bindingSingleUser = null
            reply = InstallOutcome.Retryable("reply lost", mayHaveCommitted = true)
            crashAfterSubmit = true
        }
        val lostOwner = lostUnknown.owner(this)
        assertEquals(202, lostOwner.install("req-unknown-lost", lostUnknown.spec.apkSha256).status)
        finishWork()
        assertEquals(1, lostUnknown.submissions)
        val afterLost = lostOwner.observe()
        assertEquals("installed", afterLost.getJSONObject("transaction").getString("state"))
        assertEquals(WebViewOwnership.STATE_UNKNOWN, afterLost.getJSONObject("ownership").getString("state"))
        assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, afterLost.getJSONObject("ownership").getString("reason"))
        assertTrue(afterLost.getJSONObject("ownership").isNull("committed"))

        // 5. Proved several users (singleUser = false) keeps today's refusal even on helper-only route.
        val multiUser = OwnershipFixture().apply {
            observed = observed.copy(route = "helper")
            bindingSingleUser = false
        }
        val multiOwner = multiUser.owner(this)
        assertEquals(202, multiOwner.install("req-multi-user", multiUser.spec.apkSha256).status)
        finishWork()
        assertEquals(0, multiUser.submissions)
        val afterMulti = multiOwner.observe()
        assertEquals("deferred", afterMulti.getJSONObject("transaction").getString("state"))
        assertEquals("multi_user_ambiguous", afterMulti.getJSONObject("transaction").getString("reason"))

        // 6. Calling commit() directly on a non-removable record never promotes it to committed.
        val nonRemovableCapture = helperFresh.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
        val nonRemovablePlan = WebViewOwnership.prepare(null, nonRemovableCapture, "req-direct-commit", helperFresh.spec)
        val afterDirectCommit = WebViewOwnership.commit(
            nonRemovablePlan.record, nonRemovablePlan, "req-direct-commit", helperFresh.spec, helperFresh.installedSnapshot,
        )
        assertEquals(WebViewOwnership.STATE_UNKNOWN, afterDirectCommit.getString("state"))
        assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, afterDirectCommit.getString("reason"))
        assertTrue(afterDirectCommit.isNull("committed"))
    }

    @Test fun `Android 8_1 hidden system package prefers pkgFlags over live flags`() {
        // Real Android 8.1 dumpsys package prints UPDATED_SYSTEM_APP in flags=[] on Hidden system packages,
        // while pkgFlags=[] holds the unmodified hidden system package flags.
        val android81Dumpsys = """
            Packages:
              Package [com.android.webview] (f2718f5):
                codePath=/data/app/com.android.webview-X_EpP3D92xRKTtdcoEHFNA==
                versionCode=720406301 minSdk=26 targetSdk=35
                versionName=138.0.7204.63
                flags=[ SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA UPDATED_SYSTEM_APP ALLOW_BACKUP ]
                pkgFlags=[ SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA UPDATED_SYSTEM_APP ALLOW_BACKUP ]
                User 0: ceDataInode=1426 installed=true hidden=false enabled=0
            Hidden system packages:
              Package [com.android.webview] (564226):
                codePath=/system/app/WebView
                versionCode=530410503 minSdk=24 targetSdk=33
                versionName=107.0.5304.105
                splits=[base]
                flags=[ SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA UPDATED_SYSTEM_APP ALLOW_BACKUP ]
                pkgFlags=[ SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA ALLOW_BACKUP ]
                User 0: ceDataInode=1426 installed=true hidden=false suspended=false enabled=0
        """.trimIndent()
        val parsed = WebViewOwnership.parseHiddenSystemPackage(android81Dumpsys, AppInstaller.WEBVIEW_PKG, 0)
        assertNotNull(parsed)
        assertTrue(parsed!!.systemApp)
        assertFalse(parsed.updatedSystemApp)
        assertEquals(530410503L, parsed.versionCode)
        assertEquals("/system/app/WebView", parsed.codePath)

        // When pkgFlags itself still claims UPDATED_SYSTEM_APP, updatedSystemApp remains true.
        val stillUpdated = android81Dumpsys.replace(
            "pkgFlags=[ SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA ALLOW_BACKUP ]",
            "pkgFlags=[ SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA UPDATED_SYSTEM_APP ALLOW_BACKUP ]",
        )
        val bad = WebViewOwnership.parseHiddenSystemPackage(stillUpdated, AppInstaller.WEBVIEW_PKG, 0)
        assertNotNull(bad)
        assertTrue(bad!!.updatedSystemApp)
    }
}
