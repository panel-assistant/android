@file:Suppress("DEPRECATION")

package io.panelassistant.android.util

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import android.test.mock.MockPackageManager
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.ApkUploadRouteDependencies
import io.panelassistant.android.http.ControlPlaneRouteDependencies
import io.panelassistant.android.http.PendingUploadStore
import io.panelassistant.android.http.UploadedApkIdentity
import io.panelassistant.android.http.controlPlaneRoutes
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.KeyStore
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import com.sun.net.httpserver.HttpsServer
import com.sun.net.httpserver.HttpsConfigurator
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.SSLContext
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe

/** Real adapter and pure-Java Android package/AtomicFile implementations, with scripted OS package facts. */
class AndroidWebViewUpdateIoTest {
    @get:Rule val temporary = TemporaryFolder()
    private val certificate = byteArrayOf(1, 3, 7)
    private val certificateHash = sha256(certificate)

    @Test fun archiveReadsActualSignerSdkAndNativeAbisFromPackageManagerAndZip() = withSdk(28) {
        val fixture = fixture()
        val archive = File(fixture.root, "candidate.apk")
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in listOf("lib/arm64-v8a/libwebview.so", "lib/arm64-v8a/libsecond.so", "lib/armeabi-v7a/libwebview.so", "assets/lib/x86/libignored.so", "lib/x86/ignored.txt")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(byteArrayOf(1))
                zip.closeEntry()
            }
        }
        val info = packageInfo(archive, modern = true, code = 0x1_0000_002aL).apply {
            // Android 9/10 archive inspection may omit signingInfo; the real AppInstaller fallback must read legacy signatures.
            signingInfo = null
            applicationInfo!!.minSdkVersion = 26
        }
        fixture.pm.archive = info
        val candidate = fixture.io.inspect(archive)
        assertNotNull("A supported archive must be inspected", candidate)
        val parsed = candidate!!
        assertEquals(AppInstaller.WEBVIEW_PKG, parsed.pkg)
        assertEquals("138.0.0.0", parsed.versionName)
        assertEquals(0x1_0000_002aL, parsed.versionCode)
        assertEquals(setOf(certificateHash), parsed.signers)
        assertEquals(26, parsed.minSdk)
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), parsed.abis)
        assertEquals(listOf(PackageManager.GET_META_DATA or PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES), fixture.pm.archiveFlags)
        info.signingInfo = signingInfo(arrayOf(Signature(certificate)))
        info.signatures = arrayOf(Signature(byteArrayOf(9)))
        assertEquals(setOf(certificateHash), fixture.io.inspect(archive)!!.signers)
        fixture.pm.archive = null
        assertNull(fixture.io.inspect(archive))
        fixture.pm.archive = info.apply { applicationInfo = null }
        assertNull(fixture.io.inspect(archive))
    }

    @Test fun installedReadbackRequiresVersionSignersSizeAndHashAcrossSupportedApis() {
        for (sdk in listOf(27, 28)) withSdk(sdk) {
            val fixture = fixture()
            val source = File(fixture.root, "installed.apk").apply { writeBytes(byteArrayOf(2, 4, 6, 8)) }
            val code = if (sdk == 27) 42L else 0x1_0000_002aL
            val info = packageInfo(source, modern = sdk >= 28, code = code)
            // Give the unused API's signer path a different signer so a wrong API branch cannot pass.
            if (sdk == 27) info.signingInfo = signingInfo(arrayOf(Signature(byteArrayOf(9))))
            else info.signatures = arrayOf(Signature(byteArrayOf(9)))
            fixture.pm.installed = info
            val spec = spec(source, code)
            assertEquals("SDK $sdk must read the installed package", InstalledApkReadback.EXACT, fixture.io.installedReadback(spec))
            assertEquals(listOf(if (sdk >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES), fixture.pm.installedFlags)
            assertEquals(InstalledApkReadback.DIFFERENT, fixture.io.installedReadback(spec.copy(version = "wrong")))
            assertEquals(InstalledApkReadback.DIFFERENT, fixture.io.installedReadback(spec.copy(versionCode = code + 1)))
            assertEquals(InstalledApkReadback.DIFFERENT, fixture.io.installedReadback(spec.copy(certSha256 = "f".repeat(64))))
            assertEquals(InstalledApkReadback.DIFFERENT, fixture.io.installedReadback(spec.copy(size = spec.size + 1)))
            source.writeBytes(byteArrayOf(8, 6, 4, 2))
            assertEquals(spec.size, source.length())
            assertEquals("Equal size cannot replace installed SHA-256 readback", InstalledApkReadback.DIFFERENT, fixture.io.installedReadback(spec))
            assertTrue(source.delete())
            assertEquals(InstalledApkReadback.UNAVAILABLE, fixture.io.installedReadback(spec))
            assertEquals(InstalledApkReadback.DIFFERENT, fixture.io.installedReadback(spec.copy(versionCode = code + 1)))
            fixture.pm.installed = null
            assertEquals(InstalledApkReadback.UNAVAILABLE, fixture.io.installedReadback(spec))
            fixture.pm.installed = info.apply { applicationInfo = null }
            assertEquals(InstalledApkReadback.UNAVAILABLE, fixture.io.installedReadback(spec))
        }
    }

    @Test fun receiptRecoversAtomicBackupAndRollsBackInterruptedWriteBeforeAnyRead() {
        val fixture = fixture()
        val original = JSONObject().put("request_id", "original").put("state", "submitted_unknown")
        val published = runCatching { fixture.io.writeReceipt(original) }
        assertNull("A completed receipt write must publish: ${published.exceptionOrNull()}", published.exceptionOrNull())
        val receipt = File(fixture.io.directory, "receipt.json")
        assertEquals(original.toString(), receipt.readText())
        val backup = File(receipt.path + ".bak")
        assertTrue(receipt.renameTo(backup))
        val recovered = fixture.io.readReceipt()
        assertNotNull("A backup-only receipt must recover", recovered)
        assertEquals("original", recovered!!.getString("request_id"))
        assertTrue(receipt.exists())
        assertFalse(backup.exists())
        original.put("state", "installed")
        val overwritten = runCatching { fixture.io.writeReceipt(original) }
        assertNull("A completed overwrite must publish: ${overwritten.exceptionOrNull()}", overwritten.exceptionOrNull())
        assertEquals("A successful overwrite must commit before readback", original.toString(), receipt.readText())
        assertFalse("A completed overwrite must retire its atomic backup", backup.exists())
        val broken = object : JSONObject() {
            override fun toString(): String = throw IOException("receipt serialization interrupted after startWrite")
        }
        try {
            fixture.io.writeReceipt(broken)
            fail("The write failure must be propagated")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("interrupted"))
        }
        // Read the filesystem first: readReceipt/openRead would itself recover a forgotten .bak.
        assertEquals("Rollback must already have restored the old receipt", original.toString(), receipt.readText())
        assertFalse("Rollback must not leave recovery debt", backup.exists())
        assertEquals("original", fixture.io.readReceipt()!!.getString("request_id"))
    }

    @Test fun aReceiptCutShortByAPowerCutDoesNotBlockTheNextUpdate() {
        val fixture = fixture()
        val value = JSONObject().put("request_id", "first").put("state", "downloading")
        for (kept in listOf(0, 9)) {
            fixture.io.directory.mkdirs()
            val cut = value.toString().take(kept)
            File(fixture.io.directory, "receipt.json").writeText(cut)
            assertNull("$kept bytes", fixture.io.readReceipt())
            assertEquals(cut, File(fixture.io.directory, "receipt.json.damaged").readText())
            fixture.io.writeReceipt(value)
            assertEquals("first", fixture.io.readReceipt()!!.getString("request_id"))
        }
    }

    @Test fun deletedReceiptLeavesNoFileOrBackupToRecover() {
        val fixture = fixture()
        val receipt = File(fixture.io.directory, "receipt.json")
        fixture.io.writeReceipt(JSONObject().put("request_id", "stale").put("state", "installed"))
        assertTrue(receipt.renameTo(File(receipt.path + ".bak")))
        fixture.io.deleteReceipt()
        assertNull("A deleted receipt must not come back from its atomic backup", fixture.io.readReceipt())
        fixture.io.writeReceipt(JSONObject().put("request_id", "stale").put("state", "installed"))
        fixture.io.deleteReceipt()
        assertNull(fixture.io.readReceipt())
        fixture.io.deleteReceipt()
        assertNull(fixture.io.readReceipt())
    }

    @Test fun providerObservationUsesPlatformPackageAndInstallerAdmission() {
        val factory = Class.forName("android.webkit.WebViewFactory").getDeclaredField("sPackageInfo").apply { isAccessible = true }
        val previous = factory.get(null)
        val abiField = Build::class.java.getDeclaredField("SUPPORTED_ABIS")
        val abiOwner = unsafe.staticFieldBase(abiField)
        val abiOffset = unsafe.staticFieldOffset(abiField)
        val oldAbis = unsafe.getObject(abiOwner, abiOffset)
        unsafe.putObject(abiOwner, abiOffset, arrayOf("arm64-v8a", "armeabi-v7a"))
        try {
            for (sdk in listOf(27, 28, 30)) withSdk(sdk) {
                val fixture = fixture()
                val source = File(fixture.root, "installed.apk").apply { writeBytes(byteArrayOf(1)) }
                val code = if (sdk < 28) 42L else 0x1_0000_002aL
                fixture.pm.installed = packageInfo(source, sdk >= 28, code)
                factory.set(null, packageInfo(source, sdk >= 28, 17).apply { versionName = "bound-version" })
                fixture.pm.installer = "com.android.vending"
                val observed = fixture.io.observe()
                assertEquals(sdk, observed.sdk)
                assertEquals(setOf("arm64-v8a", "armeabi-v7a"), observed.abis)
                assertEquals(AppInstaller.WEBVIEW_PKG, observed.providerPackage)
                assertEquals("138.0.0.0", observed.versionName)
                assertEquals(code, observed.versionCode)
                assertEquals(setOf(certificateHash), observed.signers)
                assertEquals("bound-version", observed.boundVersionName)
                assertEquals(17L, observed.boundVersionCode)
                assertEquals("com.android.vending", observed.installerPackage)
                assertEquals(true, observed.playManaged)
                assertEquals(if (sdk >= 30) 1 else 0, fixture.pm.modernInstallerReads)
                assertEquals(if (sdk < 30) 1 else 0, fixture.pm.legacyInstallerReads)
                fixture.pm.installer = "another.installer"
                assertEquals(false, fixture.io.observe().playManaged)
                fixture.pm.installer = null
                assertEquals(false, fixture.io.observe().playManaged)
                fixture.pm.installerFailure = true
                val failed = fixture.io.observe()
                assertNull(failed.installerPackage)
                assertNull("A failed installer lookup is unknown", failed.playManaged)

                // A named package is read in place of the active provider; its own version stands for the engine.
                val google = "com.google.android.webview"
                fixture.pm.installerFailure = false
                fixture.pm.installer = "com.android.vending"
                val absent = AndroidWebViewUpdateIo.observe(fixture.context, pkg = google)
                assertNull("A package that is not installed has no installed facts", absent.providerPackage)
                assertNull(absent.versionCode)
                assertEquals(emptySet<String>(), absent.signers)
                assertNull(absent.playManaged)
                assertEquals(AppInstaller.WEBVIEW_PKG, absent.boundPackage)
                assertEquals(sdk, absent.sdk)
                fixture.pm.othersUnreadable = true
                assertTrue("An unreadable package is not an absent one", runCatching { AndroidWebViewUpdateIo.observe(fixture.context, pkg = google) }.isFailure)
                fixture.pm.othersUnreadable = false
                fixture.pm.others[google] = packageInfo(source, sdk >= 28, 77L).apply { packageName = google; versionName = "126.0.6478.122" }
                val present = AndroidWebViewUpdateIo.observe(fixture.context, pkg = google)
                assertEquals(google, present.providerPackage)
                assertEquals(77L, present.versionCode)
                assertEquals("126.0.6478.122", present.engineVersion)
                assertEquals(setOf(certificateHash), present.signers)
                assertEquals(true, present.playManaged)
                assertEquals(AppInstaller.WEBVIEW_PKG, present.boundPackage)
            }
        } finally {
            factory.set(null, previous)
            unsafe.putObject(abiOwner, abiOffset, oldAbis)
        }
    }

    @Test fun downloadRefusesInsufficientSpaceAndTransportFailures() {
        val fixture = fixture()
        assertTrue(fixture.io.directory.mkdirs())
        val store = File(fixture.root, "localhost.p12")
        val password = "throwaway-provider-test"
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path,
            "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "2",
            "-keystore", store.path, "-storetype", "PKCS12", "-storepass", password)
            .redirectErrorStream(true).start()
        val keytoolOutput = process.inputStream.bufferedReader().readText()
        assertEquals(keytoolOutput, 0, process.waitFor())
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password.toCharArray()) }
        val serverContext = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val server = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(serverContext)
        val hits = AtomicInteger()
        var status = 200
        var bytes = byteArrayOf(2, 4, 6, 8)
        server.createContext("/provider.apk") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(clientContext.socketFactory)
        server.start()
        try {
            val source = File(fixture.root, "expected.apk").apply { writeBytes(bytes) }
            val expected = spec(source).copy(url = "https://localhost:${server.address.port}/provider.apk")
            val destination = File(fixture.io.directory, "candidate.apk")
            assertNull(fixture.io.download(expected, destination))
            assertArrayEquals(bytes, destination.readBytes())
            assertEquals(1, hits.get())
            assertEquals("no_space", fixture.io.download(expected.copy(size = Long.MAX_VALUE), destination))
            assertEquals("Insufficient space must prevent opening a connection", 1, hits.get())
            status = 503
            assertEquals("http_503", fixture.io.download(expected, destination))
            assertEquals(2, hits.get())
            status = 404
            assertEquals("An unpublished artifact is told apart from other statuses", "not_found", fixture.io.download(expected, destination))
            assertEquals(3, hits.get())
            status = 200
            bytes = ByteArray(8) { 1 }
            assertEquals("A response larger than the manifest bound must fail", "too_large", fixture.io.download(expected, destination))
            assertEquals(4, hits.get())
            server.stop(0)
            assertEquals("unreachable", fixture.io.download(expected, destination))
        } finally {
            server.stop(0)
            HttpsURLConnection.setDefaultSSLSocketFactory(previous)
        }
    }

    @Test fun genericApkUploadUrlAndCommitEnforceWebViewSafetyWithControlledPackageFixture() {
        val factory = Class.forName("android.webkit.WebViewFactory").getDeclaredField("sPackageInfo").apply { isAccessible = true }
        val previousFactory = factory.get(null)
        val abiField = Build::class.java.getDeclaredField("SUPPORTED_ABIS")
        val abiOwner = unsafe.staticFieldBase(abiField)
        val abiOffset = unsafe.staticFieldOffset(abiField)
        val previousAbis = unsafe.getObject(abiOwner, abiOffset)
        unsafe.putObject(abiOwner, abiOffset, arrayOf("arm64-v8a", "armeabi-v7a", "armeabi"))
        try {
            withSdk(27) {
                testApplication {
                val fixture = fixture()
                val installedSource = File(fixture.root, "installed-wv.apk").apply { writeBytes(byteArrayOf(1)) }
                val installedPkg = packageInfo(installedSource, modern = false, code = 720406301L).apply {
                    versionName = "138.0.7204.63"
                }
                fixture.pm.installed = installedPkg
                fixture.pm.installer = null
                factory.set(null, installedPkg)

                val nspanelPolicy = BundledProfileFixtures.profile("nspanel-pro").webViewPolicy
                var activePolicy: WebViewPolicy = nspanelPolicy
                var observedEngine = "138.0.7204.63"
                var observationCalls = 0
                fun liveObservation(): WebViewObservation {
                    observationCalls++
                    return AndroidWebViewUpdateIo.observe(fixture.context, "nspanel-pro")
                        .copy(engineVersion = observedEngine)
                }

                val suCommands = mutableListOf<String>()
                val outcomes = mutableListOf<InstallOutcome>()
                var fetchedBytes = byteArrayOf()
                val pending = PendingUploadStore { "fixture-token" }.apply { open() }

                val upload = ApkUploadRouteDependencies(
                    enabled = { true },
                    rootAvailable = { true },
                    ownPackage = AppInstaller.HA_PANELD.pkg,
                    directSuAvailable = { true },
                    pending = pending,
                    createStagingFile = { File.createTempFile("apk-upload-", ".apk", fixture.root) },
                    inspect = { staged ->
                        AppInstaller.inspect(fixture.context, staged.absolutePath)?.let {
                            UploadedApkIdentity(it.pkg, it.version, it.signerSha256, it.signerSha256s, it.versionCode, it.minSdk, it.abis)
                        }
                    },
                    startInstall = { entry, progress ->
                        val outcome = runBlocking {
                            AppInstaller.installLocalApkAdmitted(
                                context = fixture.context,
                                apk = entry.file,
                                component = "apk",
                                reviewedUpload = true,
                                webViewPolicy = { activePolicy },
                                observeWebView = ::liveObservation,
                                currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                                hasSu = { true },
                                hasDaemon = { false },
                                canConfirm = { false },
                                runSuInstall = { command, _ ->
                                    suCommands += command
                                    "Success"
                                },
                            )
                        }
                        outcomes += outcome
                        InstallProgress.finish(progress, if (outcome == InstallOutcome.Succeeded) "OK" else (outcome as InstallOutcome.Failure).message)
                    },
                    fetch = { _, dest, _, _ ->
                        dest.writeBytes(fetchedBytes)
                        AppInstaller.DownloadResult.Succeeded
                    },
                    webViewPolicy = { activePolicy },
                    currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                    observeWebView = ::liveObservation,
                )
                val routes = ControlPlaneRouteDependencies(
                    playAudio = { true },
                    installComponent = { _, _, _ -> true },
                    installedComponentVersion = { null },
                    buildBackup = { _, _ -> PanelBackup.Artifact(File(fixture.root, "unused.hpb")) },
                    backupFileStem = { "panel" },
                    apkUpload = upload,
                )
                application { routing { controlPlaneRoutes(routes) } }

                fun zipApk(vararg entries: String): ByteArray = ByteArrayOutputStream().use { out ->
                    ZipOutputStream(out).use { zip ->
                        for (name in entries) {
                            zip.putNextEntry(ZipEntry(name))
                            zip.write(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
                            zip.closeEntry()
                        }
                    }
                    out.toByteArray()
                }

                // 1. Same-signer WebView APK with incomplete ABIs (armeabi-v7a only on arm64+v7a panel):
                //    refused at upload, URL fetch, AND direct AppInstaller.installLocalApk; zero pm install calls.
                val incompleteAbiBytes = zipApk("lib/armeabi-v7a/libwebview.so")
                fetchedBytes = incompleteAbiBytes
                fixture.pm.archive = packageInfo(installedSource, modern = false, code = 720406302L).apply {
                    versionName = "138.0.7204.64"
                    applicationInfo!!.minSdkVersion = 26
                }
                val uploadBadAbi = client.post("/api/v1/install/apk") { setBody(incompleteAbiBytes) }
                assertEquals(HttpStatusCode.UnprocessableEntity, uploadBadAbi.status)
                assertEquals("webview-unsupported-abi", JSONObject(uploadBadAbi.bodyAsText()).getString("error"))
                val urlBadAbi = client.post("/api/v1/install/apk/from-url") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("url=${URLEncoder.encode("https://example.test/wv-32.apk", "UTF-8")}&request=req-abi")
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, urlBadAbi.status)
                assertEquals("webview-unsupported-abi", JSONObject(urlBadAbi.bodyAsText()).getString("error"))
                val directBadAbi = File(fixture.root, "direct-bad-abi.apk").apply { writeBytes(incompleteAbiBytes) }
                val directBadAbiOutcome = runBlocking {
                    AppInstaller.installLocalApk(
                        context = fixture.context, recordSettings = { error("not an update of this app") }, apk = directBadAbi,
                        webViewPolicy = { activePolicy }, observeWebView = ::liveObservation,
                        currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                    )
                }
                assertTrue(directBadAbiOutcome is InstallOutcome.Rejected)
                assertFalse(directBadAbi.exists())
                assertTrue(suCommands.isEmpty())

                // 1b. Direct production AppInstaller.installLocalApk enforces active profile policy
                //     (Chromium major cap 139 > 138 and profile ABI set arm64-only missing armeabi-v7a).
                val arm64OnlyBytes = zipApk("lib/arm64-v8a/libwebview.so")
                val directArm64Only = File(fixture.root, "direct-arm64-only.apk").apply { writeBytes(arm64OnlyBytes) }
                val directArm64Outcome = runBlocking {
                    AppInstaller.installLocalApk(
                        context = fixture.context, recordSettings = { error("not an update of this app") }, apk = directArm64Only,
                        webViewPolicy = { nspanelPolicy }, observeWebView = ::liveObservation,
                        currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                    )
                }
                assertTrue(directArm64Outcome is InstallOutcome.Rejected)
                assertFalse(directArm64Only.exists())

                val dualAbiBytes = zipApk("lib/arm64-v8a/libwebview.so", "lib/armeabi-v7a/libwebview.so")
                fixture.pm.archive = packageInfo(installedSource, modern = false, code = 725800001L).apply {
                    versionName = "139.0.7258.0"
                    applicationInfo!!.minSdkVersion = 26
                }
                val directMajorCap = File(fixture.root, "direct-major-cap.apk").apply { writeBytes(dualAbiBytes) }
                val directMajorCapOutcome = runBlocking {
                    AppInstaller.installLocalApk(
                        context = fixture.context, recordSettings = { error("not an update of this app") }, apk = directMajorCap,
                        webViewPolicy = { nspanelPolicy }, observeWebView = ::liveObservation,
                        currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                    )
                }
                assertTrue(directMajorCapOutcome is InstallOutcome.Rejected)
                assertFalse(directMajorCap.exists())

                // 2. Same-signer WebView APK with lower version, equal versionCode (higher engine), or
                //    equal engine (higher versionCode): refused on upload, URL fetch, AND direct AppInstaller.installLocalApk.
                fetchedBytes = dualAbiBytes
                for ((label, verName, verCode) in listOf(
                    Triple("lower", "107.0.5304.105", 530410501L),
                    Triple("eq-code", "138.0.7204.64", 720406301L),
                    Triple("eq-engine", "138.0.7204.63", 720406302L),
                )) {
                    fixture.pm.archive = packageInfo(installedSource, modern = false, code = verCode).apply {
                        versionName = verName
                        applicationInfo!!.minSdkVersion = 26
                    }
                    val uploadRefused = client.post("/api/v1/install/apk") { setBody(dualAbiBytes) }
                    assertEquals(label, HttpStatusCode.UnprocessableEntity, uploadRefused.status)
                    assertEquals(label, "webview-downgrade", JSONObject(uploadRefused.bodyAsText()).getString("error"))
                    val urlRefused = client.post("/api/v1/install/apk/from-url") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody("url=${URLEncoder.encode("https://example.test/wv-$label.apk", "UTF-8")}&request=req-$label")
                    }
                    assertEquals(label, HttpStatusCode.UnprocessableEntity, urlRefused.status)
                    assertEquals(label, "webview-downgrade", JSONObject(urlRefused.bodyAsText()).getString("error"))
                    val directFile = File(fixture.root, "direct-$label.apk").apply { writeBytes(dualAbiBytes) }
                    val directOutcome = runBlocking {
                        AppInstaller.installLocalApk(
                            context = fixture.context, recordSettings = { error("not an update of this app") }, apk = directFile,
                            webViewPolicy = { activePolicy }, observeWebView = ::liveObservation,
                            currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                        )
                    }
                    assertTrue(label, directOutcome is InstallOutcome.Rejected)
                    assertFalse(label, directFile.exists())
                }
                assertTrue(suCommands.isEmpty())

                // 3. TOCTOU protection: valid upgrade staged when 107 is installed, then installed WebView moves
                //    to 138 before commit -> commit is refused at AppInstaller boundary with zero pm install calls.
                fixture.pm.installed = packageInfo(installedSource, modern = false, code = 530410501L).apply {
                    versionName = "107.0.5304.105"
                }
                observedEngine = "107.0.5304.105"
                fixture.pm.archive = packageInfo(installedSource, modern = false, code = 720406301L).apply {
                    versionName = "138.0.7204.63"
                    applicationInfo!!.minSdkVersion = 26
                }
                val stagedUpgrade = client.post("/api/v1/install/apk") { setBody(dualAbiBytes) }
                assertEquals(HttpStatusCode.OK, stagedUpgrade.status)
                val tokenToctou = JSONObject(stagedUpgrade.bodyAsText()).getString("token")
                // Installed WebView upgrades to 138.0.7204.64 before operator commits the staged 138.0.7204.63.
                fixture.pm.installed = packageInfo(installedSource, modern = false, code = 720406401L).apply {
                    versionName = "138.0.7204.64"
                }
                observedEngine = "138.0.7204.64"
                val commitToctou = client.post("/api/v1/install/apk/commit") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("token=$tokenToctou")
                }
                assertEquals(HttpStatusCode.OK, commitToctou.status)
                assertTrue(outcomes.last() is InstallOutcome.Rejected)
                assertTrue(suCommands.isEmpty())

                // 3b. Late TOCTOU inside installLocalApkAdmitted: policy/Play state tightens after initial
                //     admission, right before privileged SU or CONFIRMED submission -> beforeSubmit blocks it.
                fixture.pm.installed = packageInfo(installedSource, modern = false, code = 530410501L).apply {
                    versionName = "107.0.5304.105"
                }
                observedEngine = "107.0.5304.105"
                val raceSuFile = File(fixture.root, "race-su.apk").apply { writeBytes(dualAbiBytes) }
                val raceSuOutcome = runBlocking {
                    AppInstaller.installLocalApkAdmitted(
                        context = fixture.context, apk = raceSuFile, component = "apk", reviewedUpload = true,
                        webViewPolicy = { activePolicy }, observeWebView = ::liveObservation,
                        currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                        hasSu = {
                            // Tightened between localInstallCandidateRefusal and beforeSubmit.
                            fixture.pm.installer = "com.android.vending"
                            true
                        },
                        hasDaemon = { false }, canConfirm = { false },
                        runSuInstall = { command, _ -> suCommands += command; "Success" },
                    )
                }
                assertTrue(raceSuOutcome is InstallOutcome.Rejected)
                assertFalse(raceSuFile.exists())
                assertTrue(suCommands.isEmpty())

                fixture.pm.installer = null
                var confirmedCommits = 0
                val raceConfirmedFile = File(fixture.root, "race-confirmed.apk").apply { writeBytes(dualAbiBytes) }
                val raceConfirmedOutcome = runBlocking {
                    AppInstaller.installLocalApkAdmitted(
                        context = fixture.context, apk = raceConfirmedFile, component = "apk", reviewedUpload = true,
                        webViewPolicy = { activePolicy }, observeWebView = ::liveObservation,
                        currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                        hasSu = { false },
                        hasDaemon = { true },
                        canConfirm = {
                            activePolicy = nspanelPolicy.copy(maxMajor = 130)
                            true
                        },
                        runConfirmedInstall = { _, _, _, submission ->
                            submission.submit { confirmedCommits++ } ?: InstallOutcome.Succeeded
                        },
                    )
                }
                assertTrue(raceConfirmedOutcome is InstallOutcome.Rejected)
                assertFalse(raceConfirmedFile.exists())
                assertEquals(0, confirmedCommits)
                activePolicy = nspanelPolicy

                // 4. Valid same-signer WebView upgrade (138 over installed 107 with arm64+v7a) commits WITHOUT `-d`.
                fixture.pm.installed = packageInfo(installedSource, modern = false, code = 530410501L).apply {
                    versionName = "107.0.5304.105"
                }
                observedEngine = "107.0.5304.105"
                val stagedValid = client.post("/api/v1/install/apk/from-url") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("url=${URLEncoder.encode("https://example.test/wv-138.apk", "UTF-8")}&request=req-ok")
                }
                assertEquals(HttpStatusCode.OK, stagedValid.status)
                val tokenValid = JSONObject(stagedValid.bodyAsText()).getString("token")
                val commitValid = client.post("/api/v1/install/apk/commit") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("token=$tokenValid")
                }
                assertEquals(HttpStatusCode.OK, commitValid.status)
                assertEquals(InstallOutcome.Succeeded, outcomes.last())
                assertEquals(1, suCommands.size)
                assertEquals("pm install -S ${dualAbiBytes.size} -r 2>&1", suCommands.last())

                // 4b. SU no-downgrade flag is derived directly from the beforeSubmit admission decision
                //     (no second live-provider re-read after beforeSubmit can silently re-enable `-d`).
                val nonAospSource = File(fixture.root, "custom-wv.apk").apply { writeBytes(byteArrayOf(2)) }
                val customInstalled = packageInfo(nonAospSource, modern = false, code = 530410501L).apply {
                    packageName = "com.custom.webview"
                    versionName = "107.0.5304.105"
                }
                val customCandidate = packageInfo(nonAospSource, modern = false, code = 720406301L).apply {
                    packageName = "com.custom.webview"
                    versionName = "138.0.7204.63"
                    applicationInfo!!.minSdkVersion = 26
                }
                val prevArchive = fixture.pm.archive
                fixture.pm.archive = customCandidate
                var providerLookups = 0
                val directCustomUpgrade = File(fixture.root, "custom-upgrade.apk").apply { writeBytes(dualAbiBytes) }
                val customOutcome = runBlocking {
                    AppInstaller.installLocalApkAdmitted(
                        context = fixture.context, apk = directCustomUpgrade, component = "apk", reviewedUpload = true,
                        webViewPolicy = { WebViewPolicy.EMPTY },
                        observeWebView = {
                            AndroidWebViewUpdateIo.observe(fixture.context, "custom").copy(
                                providerPackage = "com.custom.webview",
                                boundPackage = "com.custom.webview",
                                versionName = "107.0.5304.105",
                                versionCode = 530410501L,
                                engineVersion = "107.0.5304.105",
                                signers = setOf(certificateHash),
                                playManaged = false,
                            )
                        },
                        // Returns the live provider during preflight + beforeSubmit (2 reads); any extra
                        // post-beforeSubmit read returns null to prove SU derives upgradeOnly from beforeSubmit.
                        currentWebViewPackage = { if (++providerLookups <= 2) customInstalled.packageName else null },
                        hasSu = { true }, hasDaemon = { false }, canConfirm = { false },
                        runSuInstall = { command, _ -> suCommands += command; "Success" },
                    )
                }
                fixture.pm.archive = prevArchive
                assertEquals(InstallOutcome.Succeeded, customOutcome)
                assertEquals(2, providerLookups)
                assertEquals("pm install -S ${dualAbiBytes.size} -r 2>&1", suCommands.last())

                // 4c. A provider the profile lists beside the active one installs through the production package
                //     lookup: a first install is submitted without `-d`, and once installed its own version bounds it.
                val google = "com.google.android.webview"
                val smt1019Policy = BundledProfileFixtures.profile("smt1019").webViewPolicy
                fixture.pm.archive = packageInfo(nonAospSource, modern = false, code = 720406301L).apply {
                    packageName = google
                    versionName = "138.0.7204.63"
                    applicationInfo!!.minSdkVersion = 26
                }
                val listedCommands = mutableListOf<String>()
                suspend fun installListed(name: String, policy: WebViewPolicy = smt1019Policy) = AppInstaller.installLocalApkAdmitted(
                    context = fixture.context, apk = File(fixture.root, name).apply { writeBytes(dualAbiBytes) },
                    component = "apk", reviewedUpload = true,
                    webViewPolicy = { policy }, observeWebView = ::liveObservation,
                    currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                    hasSu = { true }, hasDaemon = { false }, canConfirm = { false },
                    runSuInstall = { command, _ -> listedCommands += command; "Success" },
                )
                assertTrue(runBlocking { installListed("unlisted-google.apk", nspanelPolicy) } is InstallOutcome.Rejected)
                assertTrue(listedCommands.isEmpty())
                fixture.pm.othersUnreadable = true
                assertTrue(runBlocking { installListed("unreadable-google.apk") } is InstallOutcome.Rejected)
                assertTrue("An unreadable listed provider is never treated as a first install", listedCommands.isEmpty())
                fixture.pm.othersUnreadable = false
                assertEquals(InstallOutcome.Succeeded, runBlocking { installListed("listed-google.apk") })
                assertEquals(listOf("pm install -S ${dualAbiBytes.size} -r 2>&1"), listedCommands)
                // Android's own out-of-space result carries the same reason on both routes as the helper's does.
                for (suReady in listOf(true, false)) {
                    val outcome = runBlocking {
                        AppInstaller.installLocalApkAdmitted(
                            context = fixture.context,
                            apk = File(fixture.root, "no-space-$suReady.apk").apply { writeBytes(dualAbiBytes) },
                            component = "apk", reviewedUpload = true,
                            webViewPolicy = { smt1019Policy }, observeWebView = ::liveObservation,
                            currentWebViewPackage = AndroidWebViewUpdateIo::currentWebViewPackage,
                            hasSu = { suReady }, hasDaemon = { true }, canConfirm = { true },
                            runSuInstall = { _, _ -> "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]" },
                            runConfirmedInstall = { _, _, _, _ ->
                                val report = ConfirmedSelfInstaller.SessionReport(
                                    android.content.pm.PackageInstaller.STATUS_FAILURE_STORAGE, "full",
                                )
                                (ConfirmedSelfInstaller.classify(report) as ConfirmedSelfInstaller.Step.Done).outcome
                            },
                        )
                    }
                    assertEquals(
                        InstallPresentation("install-retryable-failure", mapOf("component" to "apk", "install_reason" to "no_space")),
                        (outcome as InstallOutcome.Failure).presentation,
                    )
                }
                fixture.pm.others[google] = packageInfo(nonAospSource, modern = false, code = 720406301L).apply {
                    packageName = google
                    versionName = "138.0.7204.63"
                }
                assertTrue(runBlocking { installListed("listed-google-again.apk") } is InstallOutcome.Rejected)
                assertEquals(1, listedCommands.size)
                fixture.pm.others.clear()
                fixture.pm.archive = prevArchive

                // 5. Ordinary third-party APK (no native libs, different package/signer) is preserved WITH `-d`
                //    and triggers zero full WebView observations across staging and commit.
                val observeBeforeOrdinary = observationCalls
                val ordinaryBytes = zipApk("AndroidManifest.xml")
                fetchedBytes = ordinaryBytes
                fixture.pm.archive = PackageInfo().apply {
                    packageName = "org.example.ordinary"
                    versionName = "1.0"
                    setLongVersionCode(1L)
                    signatures = arrayOf(Signature(byteArrayOf(9, 9, 9)))
                    applicationInfo = ApplicationInfo().apply { minSdkVersion = 26 }
                }
                val uploadOrdinary = client.post("/api/v1/install/apk") { setBody(ordinaryBytes) }
                assertEquals(HttpStatusCode.OK, uploadOrdinary.status)
                val tokenOrdinary = JSONObject(uploadOrdinary.bodyAsText()).getString("token")
                val commitOrdinary = client.post("/api/v1/install/apk/commit") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("token=$tokenOrdinary")
                }
                assertEquals(HttpStatusCode.OK, commitOrdinary.status)
                assertEquals(InstallOutcome.Succeeded, outcomes.last())
                assertEquals(observeBeforeOrdinary, observationCalls)
                assertEquals(3, suCommands.size)
                assertEquals("pm install -S ${ordinaryBytes.size} -r -d 2>&1", suCommands.last())
                }
            }
        } finally {
            factory.set(null, previousFactory)
            unsafe.putObject(abiOwner, abiOffset, previousAbis)
        }
    }

    private fun fixture(): Fixture {
        val root = temporary.newFolder()
        val pm = unsafe.allocateInstance(ScriptedPackages::class.java) as ScriptedPackages
        pm.archiveFlags = mutableListOf()
        pm.installedFlags = mutableListOf()
        pm.others = mutableMapOf()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = root
            override fun getPackageManager(): PackageManager = pm
            override fun getPackageName(): String = AppInstaller.HA_PANELD.pkg
        }
        return Fixture(root, pm, context, AndroidWebViewUpdateIo(context, fakeProfile()))
    }

    private data class Fixture(val root: File, val pm: ScriptedPackages, val context: ContextWrapper, val io: AndroidWebViewUpdateIo)

    private class ScriptedPackages : MockPackageManager() {
        var installed: PackageInfo? = null
        lateinit var others: MutableMap<String, PackageInfo>
        var othersUnreadable = false
        var archive: PackageInfo? = null
        var installer: String? = null
        var installerFailure = false
        var modernInstallerReads = 0
        var legacyInstallerReads = 0
        override fun getInstallerPackageName(packageName: String): String? {
            legacyInstallerReads++
            if (installerFailure) throw SecurityException("installer unavailable")
            return installer
        }
        override fun getInstallSourceInfo(packageName: String): InstallSourceInfo {
            modernInstallerReads++
            if (installerFailure) throw SecurityException("installer unavailable")
            return InstallSourceInfo::class.java.getDeclaredConstructor(String::class.java, SigningInfo::class.java,
                String::class.java, String::class.java).apply { isAccessible = true }
                .newInstance("initiator", null, "originator", installer)
        }
        lateinit var installedFlags: MutableList<Int>
        lateinit var archiveFlags: MutableList<Int>
        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
            installedFlags += flags
            if (packageName != AppInstaller.WEBVIEW_PKG) {
                if (othersUnreadable) throw SecurityException("package unavailable")
                return others[packageName] ?: throw PackageManager.NameNotFoundException(packageName)
            }
            return installed ?: throw PackageManager.NameNotFoundException(packageName)
        }
        override fun getPackageArchiveInfo(archiveFilePath: String, flags: Int): PackageInfo? {
            check(File(archiveFilePath).exists())
            archiveFlags += flags
            return archive
        }
        override fun getApplicationEnabledSetting(packageName: String): Int =
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    }

    @Test fun ownershipCaptureParsesAndroid81And14HiddenSystemFallbackAndPersistsAtomically() {
        val factory = Class.forName("android.webkit.WebViewFactory").getDeclaredField("sPackageInfo").apply { isAccessible = true }
        val prevFactory = factory.get(null)
        val fpField = Build::class.java.getDeclaredField("FINGERPRINT")
        val fpBase = unsafe.staticFieldBase(fpField)
        val fpOff = unsafe.staticFieldOffset(fpField)
        val prevFp = unsafe.getObject(fpBase, fpOff)
        val fp1 = "vendor/panel/panel:8.1.0/OPM8.190605.003/100509:userdebug/test-keys"
        val panelId = "1".repeat(64)
        unsafe.putObject(fpBase, fpOff, fp1)
        try {
            withSdk(27) {
                val fixture = fixture()
                val sysDir = File(fixture.root, "sys/app/WebView").apply { mkdirs() }
                val sysApk = File(sysDir, "WebView.apk").apply {
                    ZipOutputStream(outputStream()).use { zip ->
                        zip.putNextEntry(ZipEntry("lib/arm64-v8a/libwebview.so"))
                        zip.write(byteArrayOf(1, 2, 3))
                        zip.closeEntry()
                    }
                }
                val activeApk = File(fixture.root, "data/app/wv-129/base.apk").apply {
                    parentFile!!.mkdirs()
                    writeBytes(byteArrayOf(9, 8, 7, 6))
                }
                fixture.pm.installed = packageInfo(activeApk, modern = false, code = 666810001L).apply {
                    versionName = "129.0.6668.100"
                    lastUpdateTime = 2000L
                    applicationInfo!!.flags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                    applicationInfo!!.enabled = true
                }
                fixture.pm.archive = packageInfo(sysApk, modern = false, code = 530410503L).apply {
                    versionName = "107.0.5304.105"
                    applicationInfo!!.minSdkVersion = 24
                    applicationInfo!!.flags = ApplicationInfo.FLAG_SYSTEM
                    applicationInfo!!.enabled = true
                }
                factory.set(null, fixture.pm.installed)

                val dumpsysPkg81 = """
                    Packages:
                      Package [com.android.webview] (15ece33):
                        codePath=${activeApk.parent}
                        versionCode=666810001 minSdk=26 targetSdk=35
                        versionName=129.0.6668.100
                        splits=[base]
                        pkgFlags=[ SYSTEM HAS_CODE UPDATED_SYSTEM_APP ]
                        User 0: ceDataInode=1899 installed=true hidden=false enabled=0

                    Hidden system packages:
                      Package [com.android.webview] (d6065ee):
                        codePath=${sysDir.path}
                        versionCode=530410503 minSdk=24 targetSdk=33
                        versionName=107.0.5304.105
                        splits=[base]
                        flags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ALLOW_BACKUP ]
                        pkgFlags=[ SYSTEM ]
                        User 0: ceDataInode=0 installed=true hidden=false suspended=false enabled=0 instant=false
                """.trimIndent()
                val dumpsysWebView81 = """
                    Current WebView Update Service state
                      Current WebView package (name, version): (com.android.webview, 129.0.6668.100)
                      Minimum WebView version code: 530410503
                      WebView packages:
                        Valid package com.android.webview (versionName: 129.0.6668.100, versionCode: 666810001, targetSdkVersion: 35) is  installed/enabled for all users
                """.trimIndent()
                var usersOut = "Users:\n\tUserInfo{0:Owner:13} running\n"
                var webViewServiceOut = dumpsysWebView81
                var pkgOut = dumpsysPkg81
                val io = AndroidWebViewUpdateIo(
                    fixture.context,
                    fakeProfile(),
                    panelId = { panelId },
                    shellRunner = { cmd ->
                        when {
                            cmd.startsWith("pm list users") -> usersOut
                            cmd.startsWith("dumpsys package ") -> pkgOut
                            cmd.startsWith("dumpsys webviewupdate") -> webViewServiceOut
                            else -> null
                        }
                    },
                    systemPathPrefixes = listOf(File(fixture.root, "sys").canonicalPath + "/"),
                )

                // 1. Updated-system baseline captures hidden system fallback 107 independently from active /data/app 129.
                val capture = io.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)
                assertNotNull(capture)
                val cap = capture!!
                assertEquals(true, cap.binding.singleUser)
                assertEquals("129.0.6668.100", cap.activeBaseline.versionName)
                assertTrue(cap.activeBaseline.updatedSystemApp)
                assertNotNull(cap.systemFallback)
                val fb = cap.systemFallback!!
                assertEquals(sysApk.canonicalPath, fb.codePath)
                assertEquals(530410503L, fb.versionCode)
                assertEquals(AppInstaller.sha256(sysApk), fb.apkSha256)
                assertEquals(setOf(certificateHash), fb.signers)
                assertTrue(fb.frameworkValid)

                // 2. Hidden fallback below Minimum WebView version code marks frameworkValid = false.
                webViewServiceOut = dumpsysWebView81.replace("530410503", "600000000")
                assertFalse(io.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!.systemFallback!!.frameworkValid)
                webViewServiceOut = dumpsysWebView81

                // 3. Multi-user panel is detected as singleUser = false.
                usersOut = "Users:\n\tUserInfo{0:Owner:13} running\n\tUserInfo{10:Guest:10}\n"
                assertEquals(false, io.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!.binding.singleUser)
                usersOut = "Users:\n\tUserInfo{0:Owner:13} running\n"

                // 4. Hidden fallback disabled for user 0 marks enabled = false.
                pkgOut = dumpsysPkg81.replace(
                    "User 0: ceDataInode=0 installed=true hidden=false suspended=false enabled=0",
                    "User 0: ceDataInode=0 installed=true hidden=false suspended=false enabled=2",
                )
                assertFalse(io.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!.systemFallback!!.enabled)
                pkgOut = dumpsysPkg81

                // 5. Unmodified system active package captures without needing Hidden system packages.
                fixture.pm.installed = packageInfo(sysApk, modern = false, code = 530410503L).apply {
                    versionName = "107.0.5304.105"
                    lastUpdateTime = 1000L
                    applicationInfo!!.flags = ApplicationInfo.FLAG_SYSTEM
                    applicationInfo!!.enabled = true
                }
                factory.set(null, fixture.pm.installed)
                pkgOut = "no hidden section"
                val direct = io.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
                val directFb = direct.systemFallback
                assertNotNull(directFb)
                assertFalse(direct.activeBaseline.updatedSystemApp)
                assertTrue(directFb!!.frameworkValid)
                assertEquals(sysApk.canonicalPath, directFb.codePath)

                // 6. AtomicFile writeOwnership / readOwnership recovers .bak and refuses > 4 KiB overflow.
                val preparedSpec = spec(activeApk, 720406301L).copy(version = "138.0.7204.63")
                val record = WebViewOwnership.prepare(null, direct, "req-atomic", preparedSpec).record
                io.writeOwnership(record)
                val file = File(io.directory, "ownership.json")
                val bak = File(file.path + ".bak")
                assertTrue(file.renameTo(bak))
                assertEquals(record.toString(), io.readOwnership()?.toString())
                file.writeBytes(ByteArray(WebViewOwnership.MAX_OWNERSHIP_BYTES + 10) { 'a'.code.toByte() })
                assertTrue("Oversized ownership.json must fail closed", runCatching { io.readOwnership() }.isFailure)

                // 7. Unknown user count admits non-removable updates (including updated-system without su);
                // proved multi-user refuses; proved single-user prepares removable ownership.
                fun noSuIo(singleUser: (Int) -> Boolean?) = AndroidWebViewUpdateIo(
                    fixture.context, fakeProfile(), panelId = { panelId }, shellRunner = { null },
                    systemPathPrefixes = listOf(File(fixture.root, "sys").canonicalPath + "/"),
                    singleUserFallback = singleUser,
                )
                val unverifiedScope = noSuIo { null }.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
                assertEquals(null, unverifiedScope.binding.singleUser)
                assertEquals(null, WebViewOwnership.preSubmitRefusal(unverifiedScope))
                val nonRemovable = WebViewOwnership.prepare(null, unverifiedScope, "req-unknown-scope", preparedSpec).record
                assertEquals(WebViewOwnership.STATE_UNKNOWN, nonRemovable.getString("state"))
                assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, nonRemovable.getString("reason"))
                val multiUserScope = noSuIo { false }.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
                assertEquals("multi_user_ambiguous", WebViewOwnership.preSubmitRefusal(multiUserScope))
                val verifiedScope = noSuIo { it == 0 }.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
                assertEquals(null, WebViewOwnership.preSubmitRefusal(verifiedScope))
                assertEquals(WebViewOwnership.STATE_PREPARED, WebViewOwnership.prepare(null, verifiedScope, "req-one-user", preparedSpec).record.getString("state"))
                fixture.pm.installed!!.applicationInfo!!.flags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                val updatedNoSu = noSuIo { null }.captureOwnershipPreSubmit(AppInstaller.WEBVIEW_PKG)!!
                assertEquals(null, updatedNoSu.systemFallback)
                assertEquals(null, WebViewOwnership.preSubmitRefusal(updatedNoSu))
            }
        } finally {
            factory.set(null, prevFactory)
            unsafe.putObject(fpBase, fpOff, prevFp)
        }
    }

    @Test fun `completion witness shell wrapper writes atomic witness only on exit zero terminal Success and survives broken stdout`() = runBlocking {
        val fixture = fixture()
        val io = AndroidWebViewUpdateIo(fixture.context, fakeProfile(), panelId = { "1".repeat(64) })
        io.directory.mkdirs()
        val witnessFile = File(io.directory, "witness.json")
        val witnessTmp = File(io.directory, "witness.json.tmp")
        val fakeBin = File(fixture.root, "fake-bin").apply { mkdirs() }
        val capturedStdin = File(fixture.root, "captured-stdin.bin")
        val pmScript = File(fakeBin, "pm")

        val capture = WebViewPreSubmitCapture(
            binding = WebViewOwnershipBinding("1".repeat(64), "2".repeat(64), 27, 0, true),
            activeBaseline = WebViewPackageBaseline(
                AppInstaller.WEBVIEW_PKG, "107.0.5304.105", 530410503L, setOf(certificateHash),
                "3".repeat(64), emptyList(), systemApp = true, updatedSystemApp = false,
                installerPackage = null, installerReadable = true,
            ),
            systemFallback = WebViewSystemFallback(
                AppInstaller.WEBVIEW_PKG, "/system/app/WebView/WebView.apk", "107.0.5304.105", 530410503L,
                setOf(certificateHash), "3".repeat(64), emptyList(), enabled = true, installed = true, frameworkValid = true,
            ),
        )
        val apkBytes = "fake-apk-stream-payload".toByteArray()
        val apkFile = File(fixture.root, "cand.apk").apply { writeBytes(apkBytes) }
        val candidateSpec = spec(apkFile, 720406301L).copy(version = "138.0.7204.63")
        val preparedRecord = WebViewOwnership.prepare(null, capture, "req-sh-1", candidateSpec).record
        val payload = WebViewOwnership.completionWitnessPayload(preparedRecord)!!
        val wrappedCmd = AppInstaller.pmInstallCommand(apkBytes.size.toLong(), upgradeOnly = true, witness = witnessFile to payload)

        fun runWrapper(pmBody: String, closeStdoutEarly: Boolean = false): Pair<Int, String> {
            assertTrue(io.clearCompletionWitness())
            capturedStdin.delete()
            pmScript.writeText("#!/bin/sh\ncat > '${capturedStdin.path}'\n$pmBody\n")
            assertTrue(pmScript.setExecutable(true))
            val pb = ProcessBuilder("/bin/sh", "-c", wrappedCmd)
            pb.environment()["PATH"] = "${fakeBin.path}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
            val proc = pb.start()
            proc.outputStream.use { it.write(apkBytes) }
            val out = if (closeStdoutEarly) {
                proc.inputStream.close()
                ""
            } else {
                proc.inputStream.bufferedReader().readText()
            }
            val rc = proc.waitFor()
            return rc to out.trim()
        }

        // 1. Exit 0 + terminal Success streams full APK bytes, writes valid witness, leaves no .tmp, and forwards stdout.
        val (rcOk, outOk) = runWrapper("printf 'Success\\n'; exit 0")
        assertEquals(0, rcOk)
        assertEquals("Success", outOk)
        assertEquals(apkBytes.toList(), capturedStdin.readBytes().toList())
        assertTrue(witnessFile.isFile)
        assertFalse(witnessTmp.exists())
        val parsed = io.readCompletionWitness()
        assertNotNull(parsed)
        assertTrue(WebViewOwnership.witnessMatchesPrepared(parsed, preparedRecord))
        assertTrue(io.clearCompletionWitness())
        assertFalse(witnessFile.exists())

        // 2. Exit 0 + warning line followed by terminal Success (with CRLF) writes valid witness.
        val (rcWarn, _) = runWrapper("printf 'Warning: compat\\nSuccess\\r\\n'; exit 0")
        assertEquals(0, rcWarn)
        assertTrue(WebViewOwnership.witnessMatchesPrepared(io.readCompletionWitness(), preparedRecord))

        // 3. Failure output (even with exit 0), non-terminal Success, or non-zero exit with Success never writes witness.
        for (badBody in listOf(
            "printf 'Failure [INSTALL_FAILED_VERSION_DOWNGRADE]\\n'; exit 0",
            "printf 'Success\\nFailure [INSTALL_FAILED_INVALID_APK]\\n'; exit 0",
            "printf 'Success \\n'; exit 0",
            "printf 'Success\\n'; exit 1",
            "exit 0",
        )) {
            runWrapper(badBody)
            assertNull("Non-success pm run must never write witness: $badBody", io.readCompletionWitness())
            assertFalse(witnessFile.exists())
            assertFalse(witnessTmp.exists())
        }

        // 4. Parent closing stdout mid-install (SIGPIPE, as when ActivityManager kills app) still writes witness.
        val (rcBrokenPipe, _) = runWrapper("sleep 0.2; printf 'Success\\n'; exit 0", closeStdoutEarly = true)
        assertEquals(0, rcBrokenPipe)
        assertTrue("Witness must survive closed parent stdout pipe", WebViewOwnership.witnessMatchesPrepared(io.readCompletionWitness(), preparedRecord))

        // 5. clearCompletionWitness removes both witness.json and stale witness.json.tmp; corrupt witness reads as null.
        witnessTmp.writeText("partial")
        assertTrue(io.clearCompletionWitness())
        assertFalse(witnessFile.exists())
        assertFalse(witnessTmp.exists())
        witnessFile.writeText("{corrupt")
        assertNull(io.readCompletionWitness())
        assertTrue(io.clearCompletionWitness())

        // 6. AppInstaller.installLocalApkAdmitted wraps pm install ONLY for admitted strictUpgrade installs, never ordinary uploads.
        var capturedStrictCmd: String? = null
        var witnessInvoked = 0
        val apkInfo = AppInstaller.ApkInfo(
            pkg = AppInstaller.WEBVIEW_PKG,
            version = candidateSpec.version,
            signerSha256 = certificateHash,
            databaseCompatibility = DatabaseCompatibilityApkContract.Parsed.Missing,
            versionCode = candidateSpec.versionCode,
            minSdk = 26,
            abis = setOf("arm64-v8a"),
        )
        val strictOutcome = AppInstaller.installLocalApkAdmitted(
            context = fixture.context,
            apk = apkFile,
            component = "webview",
            strictUpgrade = true,
            beforeStrictSubmit = { null },
            completionWitness = { witnessInvoked++; witnessFile to payload },
            inspectCandidate = { apkInfo },
            hasSu = { true },
            hasDaemon = { false },
            runSuInstall = { cmd, _ -> capturedStrictCmd = cmd; "Success" },
        )
        assertEquals(InstallOutcome.Succeeded, strictOutcome)
        assertEquals(1, witnessInvoked)
        assertEquals(wrappedCmd, capturedStrictCmd)

        var refusedWitnessInvoked = 0
        val refusedStrict = AppInstaller.installLocalApkAdmitted(
            context = fixture.context,
            apk = apkFile,
            component = "webview",
            strictUpgrade = true,
            beforeStrictSubmit = { InstallOutcome.Retryable("ownership_unavailable") },
            completionWitness = { refusedWitnessInvoked++; witnessFile to payload },
            inspectCandidate = { apkInfo },
            hasSu = { true },
            hasDaemon = { false },
            runSuInstall = { _, _ -> error("refused strict upgrade must never invoke su") },
        )
        assertTrue(refusedStrict is InstallOutcome.Retryable)
        assertEquals(0, refusedWitnessInvoked)

        var ordinaryCmd: String? = null
        var ordinaryWitnessInvoked = 0
        val ordinaryApk = File(fixture.root, "ordinary.apk").apply { writeBytes(apkBytes) }
        val ordinaryInfo = AppInstaller.ApkInfo(
            pkg = "org.example.ordinary",
            version = "1.0",
            signerSha256 = certificateHash,
            databaseCompatibility = DatabaseCompatibilityApkContract.Parsed.Missing,
            versionCode = 1L,
        )
        val ordinaryOutcome = AppInstaller.installLocalApkAdmitted(
            context = fixture.context,
            apk = ordinaryApk,
            component = "apk",
            strictUpgrade = false,
            completionWitness = { ordinaryWitnessInvoked++; witnessFile to payload },
            inspectCandidate = { ordinaryInfo },
            hasSu = { true },
            hasDaemon = { false },
            runSuInstall = { cmd, _ -> ordinaryCmd = cmd; "Success" },
        )
        assertEquals(InstallOutcome.Succeeded, ordinaryOutcome)
        assertEquals(0, ordinaryWitnessInvoked)
        assertEquals("pm install -S ${apkBytes.size} -r -d 2>&1", ordinaryCmd)
    }

    private fun packageInfo(source: File, modern: Boolean, code: Long) = PackageInfo().apply {
        packageName = AppInstaller.WEBVIEW_PKG
        versionName = "138.0.0.0"
        setLongVersionCode(code)
        signatures = arrayOf(Signature(certificate))
        if (modern) signingInfo = signingInfo(arrayOf(Signature(certificate)))
        applicationInfo = ApplicationInfo().apply { sourceDir = source.path; minSdkVersion = 26 }
    }

    private fun signingInfo(signatures: Array<Signature>): SigningInfo {
        val detailsClass = Class.forName("android.content.pm.PackageParser\$SigningDetails")
        val details = unsafe.allocateInstance(detailsClass)
        detailsClass.getDeclaredField("signatures").apply { isAccessible = true }.set(details, signatures)
        return (unsafe.allocateInstance(SigningInfo::class.java) as SigningInfo).also { info ->
            SigningInfo::class.java.getDeclaredField("mSigningDetails").apply { isAccessible = true }.set(info, details)
        }
    }

    private fun spec(file: File, code: Long = 42) = WebViewSpec(
        "https://example.invalid/provider.apk", "138.0.0.0", certificateHash, AppInstaller.sha256(file), code,
        file.length(), setOf("arm64-v8a"), 26, 28,
    )

    private fun <T> withSdk(sdk: Int, block: () -> T): T {
        val field = Build.VERSION::class.java.getDeclaredField("SDK_INT")
        val owner = unsafe.staticFieldBase(field)
        val offset = unsafe.staticFieldOffset(field)
        val before = unsafe.getInt(owner, offset)
        unsafe.putInt(owner, offset, sdk)
        return try { block() } finally { unsafe.putInt(owner, offset, before) }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run { isAccessible = true; get(null) as Unsafe }
    }
}
