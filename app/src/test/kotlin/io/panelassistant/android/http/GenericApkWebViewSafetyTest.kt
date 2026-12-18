package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.InstallPins
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.WebViewObservation
import java.io.File
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Exercises the real Install-tab upload (`/api/v1/install/apk`), URL fetch
 * (`/api/v1/install/apk/from-url`), and Panel Assistant session (`install.apk`) callers against
 * controlled package metadata for the panel's installed WebView and ordinary third-party APKs.
 */
class GenericApkWebViewSafetyTest {
    @get:Rule val temporary = TemporaryFolder()
    private val signer = InstallPins.WEBVIEW_CERT_SHA256_A

    @Test
    fun apkUploadAndUrlRefuseUnsafeWebViewCandidatesAndPreserveOrdinaryApks() = testApplication {
        var policy: WebViewPolicy = BundledProfileFixtures.profile("s9e").webViewPolicy
        var observed: WebViewObservation? = baseObservation()
        var currentProvider: String? = null
        var observedCalls = 0
        var identity = UploadedApkIdentity(
            AppInstaller.WEBVIEW_PKG, "150.0.7871.63", signer, setOf(signer), 787106300L,
            minSdk = 29, abis = setOf("armeabi-v7a"),
        )
        val stagedFiles = mutableListOf<File>()
        val started = mutableListOf<PendingUploadStore.Entry>()
        val pending = PendingUploadStore { "wv-token" }.apply { open() }
        val upload = ApkUploadRouteDependencies(
            enabled = { true },
            rootAvailable = { true },
            ownPackage = AppInstaller.HA_PANELD.pkg,
            directSuAvailable = { true },
            pending = pending,
            createStagingFile = { temporary.newFile("wv-${stagedFiles.size}.apk").also { stagedFiles += it } },
            inspect = { identity },
            startInstall = { entry, progress ->
                started += entry
                InstallProgress.finish(progress, "installed")
            },
            fetch = { _, dest, _, _ ->
                dest.writeBytes("apk".toByteArray())
                AppInstaller.DownloadResult.Succeeded
            },
            webViewPolicy = { policy },
            currentWebViewPackage = { currentProvider ?: observed?.providerPackage },
            observeWebView = { observedCalls++; observed },
        )
        application { routing { controlPlaneRoutes(routeDependencies(upload)) } }
        val url = "https://example.test/candidate.apk"

        // Same-signer incomplete ABIs (32-bit only on 64-bit S9E) refused on BOTH upload and URL.
        assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-unsupported-abi"}""")
        assertFalse(stagedFiles.last().exists())
        assertNull(pending.pendingSummary())
        assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-unsupported-abi"$OWNER}""")
        assertFalse(stagedFiles.last().exists())
        assertNull(pending.pendingSummary())

        // Same-signer lower version, equal versionCode (higher engine), and equal engine (higher versionCode,
        // even when package versionName is absent) are each refused independently on BOTH upload and URL.
        for ((obs, nonUpgrade) in listOf(
            baseObservation() to UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "107.0.5304.105", signer, setOf(signer), 530410501L,
                minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
            ),
            baseObservation() to UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "150.0.7871.63", signer, setOf(signer), 720406301L,
                minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
            ),
            baseObservation().copy(versionName = null) to UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "138.0.7204.63", signer, setOf(signer), 720406302L,
                minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
            ),
        )) {
            observed = obs
            identity = nonUpgrade
            assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-downgrade"}""")
            assertFalse(stagedFiles.last().exists())
            assertNull(pending.pendingSummary())
            assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-downgrade"$OWNER}""")
            assertFalse(stagedFiles.last().exists())
            assertNull(pending.pendingSummary())
        }
        observed = baseObservation()

        // Chromium major ceiling (139 > 138 on NSPanel Pro) refused on BOTH upload and URL.
        policy = BundledProfileFixtures.profile("nspanel-pro").webViewPolicy
        observed = baseObservation().copy(
            profileId = "nspanel-pro", sdk = 27,
            versionName = "107.0.5304.105", versionCode = 530410501L, engineVersion = "107.0.5304.105",
        )
        identity = UploadedApkIdentity(
            AppInstaller.WEBVIEW_PKG, "139.0.7258.0", signer, setOf(signer), 725800001L,
            minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
        )
        assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-unsupported-sdk"}""")
        assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-unsupported-sdk"$OWNER}""")

        // Active non-AOSP provider (Google WebView, Play-managed) is protected too, and retains
        // classification even when full observation is missing or disagrees with the live provider.
        policy = WebViewPolicy.EMPTY
        currentProvider = "com.google.android.webview"
        observed = baseObservation().copy(
            providerPackage = "com.google.android.webview",
            boundPackage = "com.google.android.webview",
            playManaged = true,
        )
        identity = UploadedApkIdentity(
            "com.google.android.webview", "156.0.8078.47", signer, setOf(signer), 807804701L,
            minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
        )
        assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-play-managed"}""")
        assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-play-managed"$OWNER}""")
        observed = null
        assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-provider-unknown"}""")
        assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-provider-unknown"$OWNER}""")
        observed = baseObservation().copy(providerPackage = AppInstaller.WEBVIEW_PKG, boundPackage = AppInstaller.WEBVIEW_PKG)
        assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-different-provider"}""")
        assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"webview-different-provider"$OWNER}""")
        currentProvider = null
        assertEquals(0, started.size)

        // Valid same-signer WebView upgrade passes staging and commits.
        policy = BundledProfileFixtures.profile("nspanel-pro").webViewPolicy
        observed = baseObservation().copy(
            profileId = "nspanel-pro", sdk = 27,
            versionName = "107.0.5304.105", versionCode = 530410501L, engineVersion = "107.0.5304.105",
        )
        identity = UploadedApkIdentity(
            AppInstaller.WEBVIEW_PKG, "138.0.7204.63", signer, setOf(signer), 720406301L,
            minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
        )
        assertUpload(
            "apk",
            HttpStatusCode.OK,
            """{"ok":true,"token":"wv-token","package":"com.android.webview","version":"138.0.7204.63","signer":"$signer"}""",
        )
        assertCommit("wv-token", HttpStatusCode.OK, """{"status":"started"}""")
        assertEquals(1, started.size)
        started.last().file.delete()

        // Ordinary third-party APKs are preserved on BOTH upload and URL without invoking WebView observation.
        val observationsBeforeOrdinary = observedCalls
        identity = UploadedApkIdentity("org.example.ordinary", "1.0.0", null, emptySet(), 1L, minSdk = null, abis = emptySet())
        assertUpload(
            "apk",
            HttpStatusCode.OK,
            """{"ok":true,"token":"wv-token","package":"org.example.ordinary","version":"1.0.0","signer":"unsigned"}""",
        )
        assertFetch(
            url,
            HttpStatusCode.OK,
            """{"ok":true,"token":"wv-token","package":"org.example.ordinary","version":"1.0.0","signer":"unsigned"$OWNER}""",
        )
        assertEquals(observationsBeforeOrdinary, observedCalls)
        assertCommit("wv-token", HttpStatusCode.OK, """{"status":"started"}""")
        assertEquals(2, started.size)
        started.last().file.delete()
    }

    @Test
    fun apkUploadAndUrlAdmitAnInactiveProviderOnlyWhenTheProfileListsIt() = testApplication {
        val google = WebViewPolicy.GOOGLE_WEBVIEW_PACKAGE
        val googleSigner = "b".repeat(64)
        var policy: WebViewPolicy = BundledProfileFixtures.profile("smt1019").webViewPolicy
        var observed = baseObservation().copy(profileId = "smt1019", sdk = 34, abis = setOf("arm64-v8a", "armeabi-v7a"))
        // The listed provider's own installed facts; a null package means it is not installed.
        fun inactive(code: Long? = null, signers: Set<String> = setOf(googleSigner), play: Boolean? = false) = observed.copy(
            providerPackage = google.takeIf { code != null }, versionName = code?.let { "126.0.6478.122" }, versionCode = code,
            signers = if (code == null) emptySet() else signers, playManaged = play.takeIf { code != null },
            engineVersion = code?.let { "126.0.6478.122" },
        )
        var other: WebViewObservation? = inactive()
        val asked = mutableListOf<String>()
        fun candidate(
            pkg: String = google, version: String = "138.0.7204.63", code: Long = 720406301L, abis: Set<String> = setOf("arm64-v8a"),
        ) = UploadedApkIdentity(pkg, version, googleSigner, setOf(googleSigner), code, minSdk = 26, abis = abis)
        var identity = candidate()
        val started = mutableListOf<PendingUploadStore.Entry>()
        val pending = PendingUploadStore { "wv-token" }.apply { open() }
        val upload = ApkUploadRouteDependencies(
            enabled = { true },
            rootAvailable = { true },
            ownPackage = AppInstaller.HA_PANELD.pkg,
            directSuAvailable = { true },
            pending = pending,
            createStagingFile = { temporary.newFile("multi-${System.nanoTime()}.apk") },
            inspect = { identity },
            startInstall = { entry, progress ->
                started += entry
                InstallProgress.finish(progress, "installed")
            },
            fetch = { _, dest, _, _ ->
                dest.writeBytes("apk".toByteArray())
                AppInstaller.DownloadResult.Succeeded
            },
            webViewPolicy = { policy },
            currentWebViewPackage = { observed.providerPackage },
            observeWebView = { observed },
            observeWebViewPackage = { asked += it; other },
        )
        application { routing { controlPlaneRoutes(routeDependencies(upload)) } }
        val url = "https://example.test/candidate.apk"
        val accepted = """{"ok":true,"token":"wv-token","package":"$google","version":"138.0.7204.63","signer":"$googleSigner"}"""
        suspend fun assertAdmitted() {
            assertUpload("apk", HttpStatusCode.OK, accepted)
            assertFetch(url, HttpStatusCode.OK, accepted.dropLast(1) + "$OWNER}")
        }
        suspend fun assertRefused(error: String) {
            assertUpload("apk", HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"$error"}""")
            assertNull(pending.pendingSummary())
            assertFetch(url, HttpStatusCode.UnprocessableEntity, """{"ok":false,"error":"$error"$OWNER}""")
            assertNull(pending.pendingSummary())
        }

        // SMT1019 lists both providers and com.android.webview is active: Google WebView is a first install.
        assertAdmitted()
        assertEquals(setOf(google), asked.toSet())
        assertCommit("wv-token", HttpStatusCode.OK, """{"status":"started"}""")
        assertEquals(1, started.size)
        started.last().file.delete()

        // Installed but inactive: a newer build from the same signer updates it.
        other = inactive(code = 647812201L)
        assertAdmitted()
        pending.clear()

        // The inactive package's own signer, Play ownership and version bound the update, not the active provider's.
        other = inactive(code = 647812201L, signers = setOf("c".repeat(64)))
        assertRefused("webview-signer-mismatch")
        other = inactive(code = 647812201L, play = true)
        assertRefused("webview-play-managed")
        other = inactive(code = 647812201L, play = null)
        assertRefused("webview-installer-unknown")
        other = inactive(code = 720406301L)
        assertRefused("webview-downgrade")
        other = null
        assertRefused("webview-provider-unknown")

        // The panel's ABI and Chromium ceiling apply to a first install too.
        other = inactive()
        identity = candidate(abis = setOf("armeabi-v7a"))
        assertRefused("webview-unsupported-abi")
        policy = BundledProfileFixtures.profile("shelly-wall-display-x1").webViewPolicy
        observed = observed.copy(profileId = "shelly-wall-display-x1", sdk = 26, abis = setOf("armeabi-v7a"))
        other = inactive()
        identity = candidate(version = "120.0.6099.230", code = 609923001L, abis = setOf("armeabi-v7a"))
        assertRefused("webview-unsupported-sdk")

        // A package the profile does not list stays refused, as does any switch when the profile lists none.
        asked.clear()
        policy = BundledProfileFixtures.profile("smt1019").webViewPolicy
        identity = candidate(pkg = "com.facebook.portal.webview")
        assertRefused("webview-different-provider")
        policy = BundledProfileFixtures.profile("s9e").webViewPolicy
        identity = candidate()
        assertRefused("webview-different-provider")
        policy = WebViewPolicy.EMPTY
        assertRefused("webview-different-provider")
        assertEquals(emptyList<String>(), asked)
        assertEquals(1, started.size)
    }

    @Test
    fun sessionInstallApkEnforcesWebViewSafetyBoundsAndPreservesOrdinaryApks() {
        val served = mutableMapOf<String, ByteArray>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH) { exchange ->
                val token = exchange.requestURI.path.removePrefix(PanelAssistantBlobs.PATH)
                val bytes = served.remove(token)
                if (bytes == null) exchange.sendResponseHeaders(404, -1)
                else {
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
                exchange.close()
            }
            start()
        }
        try {
            val blobs = PanelAssistantBlobs({ HaApiSession("http://127.0.0.1:${server.address.port}", "token") })
            var installed = baseObservation()
            val s9ePolicy = BundledProfileFixtures.profile("s9e").webViewPolicy
            var sessionPolicy = s9ePolicy
            val pending = PendingUploadStore { "session-token" }.apply { open() }
            var sessionObserveCalls = 0
            var candidate = UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "150.0.7871.63", signer, setOf(signer), 787106300L,
                minSdk = 29, abis = setOf("armeabi-v7a"),
            )
            val routes = routeDependencies(
                ApkUploadRouteDependencies(
                    enabled = { true },
                    rootAvailable = { true },
                    ownPackage = AppInstaller.HA_PANELD.pkg,
                    directSuAvailable = { true },
                    pending = pending,
                    createStagingFile = { temporary.newFile("session-${System.nanoTime()}.apk") },
                    inspect = { candidate },
                    startInstall = { _, progress -> InstallProgress.finish(progress, "installed") },
                    webViewPolicy = { sessionPolicy },
                    currentWebViewPackage = { installed.providerPackage },
                    observeWebView = { sessionObserveCalls++; installed },
                    observeWebViewPackage = { installed.copy(providerPackage = null) },
                ),
            )
            fun sendBlob(token: String, bytes: ByteArray) = runBlocking {
                served[token] = bytes
                ControlPlaneSessionOps.request(
                    ControlPlaneSessionOps.INSTALL_APK,
                    JSONObject().put(
                        "blob",
                        JSONObject().put("url", PanelAssistantBlobs.PATH + token).put("size", bytes.size)
                            .put("sha256", sha256(bytes)).put("type", "application/octet-stream"),
                    ),
                    routes,
                    blobs,
                )!!
            }

            val badAbi = sendBlob("wv-abi-token-0001", "apk".toByteArray())
            assertEquals("refused", badAbi.outcome)
            assertEquals("invalid_value", badAbi.code)
            assertEquals("webview-unsupported-abi", (badAbi.result as JSONObject).optString("error"))
            assertNull(pending.pendingSummary())

            candidate = UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "107.0.5304.105", signer, setOf(signer), 530410501L,
                minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
            )
            val downgrade = sendBlob("wv-old-token-0002", "apk".toByteArray())
            assertEquals("refused", downgrade.outcome)
            assertEquals("invalid_value", downgrade.code)
            assertEquals("webview-downgrade", (downgrade.result as JSONObject).optString("error"))
            assertNull(pending.pendingSummary())

            candidate = UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "150.0.7871.63", signer, setOf(signer), 720406301L,
                minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
            )
            val equalCode = sendBlob("wv-eqcode-token-0002b", "apk".toByteArray())
            assertEquals("refused", equalCode.outcome)
            assertEquals("webview-downgrade", (equalCode.result as JSONObject).optString("error"))
            assertNull(pending.pendingSummary())

            installed = baseObservation().copy(versionName = null)
            candidate = UploadedApkIdentity(
                AppInstaller.WEBVIEW_PKG, "138.0.7204.63", signer, setOf(signer), 720406302L,
                minSdk = 26, abis = setOf("arm64-v8a", "armeabi-v7a"),
            )
            val equalEngine = sendBlob("wv-eqeng-token-0002c", "apk".toByteArray())
            assertEquals("refused", equalEngine.outcome)
            assertEquals("webview-downgrade", (equalEngine.result as JSONObject).optString("error"))
            assertNull(pending.pendingSummary())
            installed = baseObservation()

            // A provider the profile lists but that is not the active one installs over the session too.
            sessionPolicy = BundledProfileFixtures.profile("smt1019").webViewPolicy
            candidate = UploadedApkIdentity(
                WebViewPolicy.GOOGLE_WEBVIEW_PACKAGE, "138.0.7204.63", "b".repeat(64), setOf("b".repeat(64)), 720406301L,
                minSdk = 26, abis = setOf("arm64-v8a"),
            )
            val listed = sendBlob("wv-listed-token-0002d", "apk".toByteArray())
            assertEquals("applied", listed.outcome)
            assertEquals(WebViewPolicy.GOOGLE_WEBVIEW_PACKAGE, (listed.result as JSONObject).optString("package"))
            pending.clear()
            candidate = candidate.copy(pkg = "com.facebook.portal.webview")
            val unlisted = sendBlob("wv-unlisted-token-0002e", "apk".toByteArray())
            assertEquals("refused", unlisted.outcome)
            assertEquals("webview-different-provider", (unlisted.result as JSONObject).optString("error"))
            assertNull(pending.pendingSummary())
            sessionPolicy = s9ePolicy

            val observeBeforeOrdinary = sessionObserveCalls
            candidate = UploadedApkIdentity("org.example.ordinary", "2.0", null, emptySet(), 2L)
            val ordinary = sendBlob("ord-ok-token-0003", "apk".toByteArray())
            assertEquals("applied", ordinary.outcome)
            assertEquals("org.example.ordinary", (ordinary.result as JSONObject).optString("package"))
            assertEquals(observeBeforeOrdinary, sessionObserveCalls)
            pending.clear()
        } finally {
            server.stop(0)
        }
    }

    private fun baseObservation() = WebViewObservation(
        profileId = "s9e",
        sdk = 30,
        abis = setOf("arm64-v8a", "armeabi-v7a", "armeabi"),
        processId = "p1",
        pid = 1,
        processStartedMs = 1L,
        providerPackage = AppInstaller.WEBVIEW_PKG,
        versionName = "138.0.7204.63",
        versionCode = 720406301L,
        signers = setOf(signer),
        installerPackage = null,
        playManaged = false,
        engineVersion = "138.0.7204.63",
        route = "su",
        boundPackage = AppInstaller.WEBVIEW_PKG,
    )

    private fun routeDependencies(upload: ApkUploadRouteDependencies) = ControlPlaneRouteDependencies(
        playAudio = { true },
        installComponent = { _, _, _ -> true },
        installedComponentVersion = { null },
        buildBackup = { _, _ -> PanelBackup.Artifact(temporary.newFile("unused.hpb")) },
        backupFileStem = { "test-panel" },
        apkUpload = upload,
    )

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.assertUpload(
        body: String,
        status: HttpStatusCode,
        responseBody: String,
    ) {
        val response = client.post("/api/v1/install/apk") { setBody(body) }
        assertEquals(status, response.status)
        assertEquals(responseBody, response.bodyAsText())
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.assertFetch(
        url: String,
        status: HttpStatusCode,
        responseBody: String,
    ) {
        val response = client.post("/api/v1/install/apk/from-url") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("url=${URLEncoder.encode(url, "UTF-8")}&request=$FETCH_REQUEST")
        }
        assertEquals(status, response.status)
        assertEquals(responseBody, response.bodyAsText())
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.assertCommit(
        token: String,
        status: HttpStatusCode,
        responseBody: String,
    ) {
        val response = client.post("/api/v1/install/apk/commit") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("token=$token")
        }
        assertEquals(status, response.status)
        val body = JSONObject(response.bodyAsText())
        if (body.optString("status") == "started") {
            assertEquals(JSONObject(InstallProgress.json()).getString("attempt_id"), body.remove("attempt_id"))
        }
        assertEquals(JSONObject(responseBody).toString(), body.toString())
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val FETCH_REQUEST = "req-1"
        const val OWNER = ",\"request\":\"$FETCH_REQUEST\""
    }
}
