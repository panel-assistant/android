package io.panelassistant.android.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.StatFs
import android.os.UserManager
import android.util.AtomicFile
import android.webkit.WebView
import io.panelassistant.android.control.Su
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.http.PanelInfo
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import org.json.JSONObject

/** Android adapter for the provider owner; no package removal or system-partition route exists here. */
internal class AndroidWebViewUpdateIo(
    private val context: Context,
    private val profile: DeviceProfile,
    private val panelId: () -> String? = { null },
    private val shellRunner: (String) -> String? = { command -> if (Su.availableCachedIsolated()) Su.runOutput(command) else null },
    private val systemPathPrefixes: List<String> = listOf("/system/", "/product/", "/system_ext/", "/vendor/", "/apex/"),
    private val singleUserFallback: (Int) -> Boolean? = { userId -> querySingleUserFromUserManager(context, userId) },
) : WebViewUpdateIo {
    override val directory = File(context.filesDir, WEBVIEW_STAGE_DIRECTORY)
    private val receipt = AtomicFile(File(directory, "receipt.json"))
    private val ownershipFile = AtomicFile(File(directory, "ownership.json"))
    private val witnessFile = File(directory, "witness.json")
    private val witnessTempFile = File(directory, "witness.json.tmp")

    private data class CachedDigest(
        val sourcePath: String,
        val lastUpdateMs: Long,
        val size: Long,
        val splitPaths: List<String>,
        val apkSha256: String,
        val splitSha256: List<String>,
    )
    @Volatile private var digestCache: CachedDigest? = null

    override fun observe(): WebViewObservation = observe(context, profile.id)

    override fun inspect(file: File): WebViewApk? {
        val info = AppInstaller.inspect(context, file.path) ?: return null
        val minSdk = info.minSdk ?: return null
        return WebViewApk(info.pkg, info.version, info.versionCode, info.signerSha256s.toSet(), minSdk, info.abis)
    }

    override fun readReceipt(): JSONObject? {
        if (!receipt.baseFile.exists() && !File(receipt.baseFile.path + ".bak").exists()) return null
        val bytes = receipt.openRead().use { BoundedStreams.readBytes(it, 4096L) }
        // A power cut can leave the first receipt, written before anything is submitted, empty or cut short with no
        // older copy behind it. An unreadable receipt is set aside, because refusing it would refuse every later update.
        return runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrElse {
            receipt.baseFile.renameTo(File(directory, "receipt.json.damaged"))
            null
        }
    }

    override fun writeReceipt(receipt: JSONObject) {
        directory.mkdirs()
        val stream = this.receipt.startWrite()
        try {
            stream.write(receipt.toString().toByteArray(Charsets.UTF_8))
            this.receipt.finishWrite(stream)
        } catch (failure: Exception) {
            this.receipt.failWrite(stream)
            throw failure
        }
        // AtomicFile can log a failed replacement without throwing. Custody changes require readback.
        check(readReceipt()?.toString() == receipt.toString()) { "WebView receipt was not published" }
    }

    override fun deleteReceipt() = receipt.delete()

    override fun readOwnership(): JSONObject? {
        if (!ownershipFile.baseFile.exists() && !File(ownershipFile.baseFile.path + ".bak").exists()) return null
        val bytes = ownershipFile.openRead().use { BoundedStreams.readBytes(it, WebViewOwnership.MAX_OWNERSHIP_BYTES.toLong()) }
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    override fun writeOwnership(record: JSONObject) {
        require(WebViewOwnership.validRecord(record)) { "WebView ownership record failed schema validation" }
        val encoded = record.toString().toByteArray(Charsets.UTF_8)
        require(encoded.size <= WebViewOwnership.MAX_OWNERSHIP_BYTES) { "WebView ownership record exceeds 4 KiB" }
        directory.mkdirs()
        val stream = ownershipFile.startWrite()
        try {
            stream.write(encoded)
            ownershipFile.finishWrite(stream)
        } catch (failure: Exception) {
            ownershipFile.failWrite(stream)
            throw failure
        }
        check(readOwnership()?.toString() == record.toString()) { "WebView ownership record was not published" }
    }

    override fun currentBinding(): WebViewOwnershipBinding? {
        val did = runCatching { panelId() }.getOrNull()?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: return null
        val fingerprint = Build.FINGERPRINT?.takeIf { it.isNotBlank() } ?: return null
        val userId = Process.myUid() / 100_000
        if (userId < 0) return null
        return WebViewOwnershipBinding(
            panelId = did,
            buildFingerprintSha256 = WebViewOwnership.sha256Text(fingerprint),
            androidSdk = Build.VERSION.SDK_INT,
            userId = userId,
            singleUser = null,
        )
    }

    override fun readInstalledPackageSnapshot(pkg: String): WebViewInstalledSnapshot? = runCatching {
        val installed = packageInfo(context, pkg) ?: return@runCatching null
        val appInfo = installed.applicationInfo ?: return@runCatching null
        val versionName = installed.versionName?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val versionCode = versionCode(installed).takeIf { it > 0L } ?: return@runCatching null
        val signers = signers(installed).takeIf { it.isNotEmpty() } ?: return@runCatching null
        val sourcePath = appInfo.sourceDir?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val splitPaths = appInfo.splitSourceDirs?.toList().orEmpty()
        val (apkSha256, splitSha256) = readPackageDigests(sourcePath, splitPaths, installed.lastUpdateTime)
            ?: return@runCatching null
        val installerResult = readInstaller(context, installed.packageName)
        val installerPkg = installerResult.getOrNull()
        val playManaged = if (installerResult.isSuccess) installerPkg == "com.android.vending" else null
        val flags = appInfo.flags
        WebViewInstalledSnapshot(
            pkg = installed.packageName,
            versionName = versionName,
            versionCode = versionCode,
            signers = signers,
            apkSha256 = apkSha256,
            splitSha256 = splitSha256,
            sourcePath = sourcePath,
            lastUpdateMs = installed.lastUpdateTime.takeIf { it > 0L },
            systemApp = (flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            updatedSystemApp = (flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
            installerPackage = installerPkg,
            installerReadable = installerResult.isSuccess,
            playManaged = playManaged,
        )
    }.getOrNull()

    override fun captureOwnershipPreSubmit(pkg: String): WebViewPreSubmitCapture? = runCatching {
        val baseBinding = currentBinding() ?: return@runCatching null
        val snapshot = readInstalledPackageSnapshot(pkg) ?: return@runCatching null
        val singleUser = runCatching { shellRunner("pm list users") }.getOrNull()
            ?.let { WebViewOwnership.parseSingleUser(it, baseBinding.userId) }
            ?: runCatching { singleUserFallback(baseBinding.userId) }.getOrNull()
        val binding = baseBinding.copy(singleUser = singleUser)
        val baseline = WebViewPackageBaseline(
            pkg = snapshot.pkg,
            versionName = snapshot.versionName,
            versionCode = snapshot.versionCode,
            signers = snapshot.signers,
            apkSha256 = snapshot.apkSha256,
            splitSha256 = snapshot.splitSha256,
            systemApp = snapshot.systemApp,
            updatedSystemApp = snapshot.updatedSystemApp,
            installerPackage = snapshot.installerPackage,
            installerReadable = snapshot.installerReadable,
        )
        val fallback = when {
            !snapshot.systemApp -> null
            !snapshot.updatedSystemApp -> captureActiveSystemFallback(snapshot)
            else -> captureHiddenSystemFallback(pkg, binding.userId)
        }
        WebViewPreSubmitCapture(binding, baseline, fallback)
    }.getOrNull()

    private fun captureActiveSystemFallback(snapshot: WebViewInstalledSnapshot): WebViewSystemFallback? {
        val installed = packageInfo(context, snapshot.pkg) ?: return null
        val appInfo = installed.applicationInfo ?: return null
        val canonical = runCatching { File(snapshot.sourcePath).canonicalPath }.getOrNull() ?: return null
        if (!WebViewOwnership.isSystemPath(canonical, systemPathPrefixes)) return null
        val enabledState = runCatching { context.packageManager.getApplicationEnabledSetting(snapshot.pkg) }.getOrNull()
        val enabled = appInfo.enabled && (enabledState == null ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
        val bound = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
        val boundMatches = bound != null && bound.packageName == snapshot.pkg && versionCode(bound) == snapshot.versionCode
        val serviceCheck = runCatching { shellRunner("dumpsys webviewupdate") }.getOrNull()
            ?.let { WebViewOwnership.parseWebViewUpdateService(it, snapshot.pkg) }
        val frameworkValid = boundMatches && (serviceCheck == null || (
            serviceCheck.packageConfigured &&
                serviceCheck.packageValid &&
                (serviceCheck.minVersionCode == null || snapshot.versionCode >= serviceCheck.minVersionCode)
            ))
        return WebViewSystemFallback(
            pkg = snapshot.pkg,
            codePath = canonical,
            versionName = snapshot.versionName,
            versionCode = snapshot.versionCode,
            signers = snapshot.signers,
            apkSha256 = snapshot.apkSha256,
            splitSha256 = snapshot.splitSha256,
            enabled = enabled,
            installed = true,
            frameworkValid = frameworkValid,
        )
    }

    private fun captureHiddenSystemFallback(pkg: String, userId: Int): WebViewSystemFallback? {
        val dumpsysPkg = runCatching { shellRunner("dumpsys package $pkg") }.getOrNull() ?: return null
        val hidden = WebViewOwnership.parseHiddenSystemPackage(dumpsysPkg, pkg, userId) ?: return null
        if (!hidden.systemApp || hidden.updatedSystemApp) return null
        val resolved = WebViewOwnership.resolveSystemApkFiles(File(hidden.codePath), hidden.splits, systemPathPrefixes)
            ?: return null
        val inspected = inspect(resolved.baseApk) ?: return null
        if (inspected.pkg != pkg || inspected.versionCode != hidden.versionCode ||
            inspected.versionName != hidden.versionName || inspected.signers.isEmpty()
        ) return null
        val baseSha256 = AppInstaller.sha256(resolved.baseApk)
        val splitDigests = resolved.splitApks.map { (name, file) -> "$name:${AppInstaller.sha256(file)}" }.sorted()
        val dumpsysWebView = runCatching { shellRunner("dumpsys webviewupdate") }.getOrNull() ?: return null
        val serviceState = WebViewOwnership.parseWebViewUpdateService(dumpsysWebView, pkg) ?: return null
        val meetsFloor = (serviceState.minVersionCode == null || hidden.versionCode >= serviceState.minVersionCode) &&
            (serviceState.minTargetSdk == null || (hidden.targetSdk != null && hidden.targetSdk >= serviceState.minTargetSdk))
        val frameworkValid = serviceState.packageConfigured && serviceState.packageValid && meetsFloor
        return WebViewSystemFallback(
            pkg = pkg,
            codePath = resolved.baseApk.path,
            versionName = hidden.versionName,
            versionCode = hidden.versionCode,
            signers = inspected.signers,
            apkSha256 = baseSha256,
            splitSha256 = splitDigests,
            enabled = hidden.userEnabled && !hidden.userHidden,
            installed = hidden.userInstalled,
            frameworkValid = frameworkValid,
        )
    }

    private fun readPackageDigests(
        sourcePath: String,
        splitPaths: List<String>,
        lastUpdateMs: Long,
    ): Pair<String, List<String>>? {
        val baseFile = File(sourcePath)
        if (!baseFile.isFile) return null
        val size = baseFile.length()
        val cached = digestCache
        if (cached != null && lastUpdateMs > 0L && cached.sourcePath == sourcePath &&
            cached.lastUpdateMs == lastUpdateMs && cached.size == size && cached.splitPaths == splitPaths
        ) {
            return cached.apkSha256 to cached.splitSha256
        }
        val baseSha256 = baseFile.inputStream().use { AppInstaller.sha256(it) }
        val splitDigests = splitPaths.map { path ->
            val file = File(path)
            if (!file.isFile) return null
            val name = file.name.removeSuffix(".apk").removePrefix("split_")
            "$name:${file.inputStream().use { AppInstaller.sha256(it) }}"
        }.sorted()
        if (lastUpdateMs > 0L) {
            digestCache = CachedDigest(sourcePath, lastUpdateMs, size, splitPaths, baseSha256, splitDigests)
        }
        return baseSha256 to splitDigests
    }

    override fun download(spec: io.panelassistant.android.device.WebViewSpec, destination: File): String? =
        fetch(spec, destination, directory.usableSpace)

    override fun installedReadback(spec: io.panelassistant.android.device.WebViewSpec): InstalledApkReadback = runCatching {
        val installed = packageInfo(context, spec.packageName) ?: return@runCatching InstalledApkReadback.UNAVAILABLE
        val code = versionCode(installed)
        val version = installed.versionName
        if ((code > 0 && code != spec.versionCode) || (version != null && version != spec.version)) {
            return@runCatching InstalledApkReadback.DIFFERENT
        }
        val signers = signers(installed)
        if (signers.isNotEmpty() && signers != setOf(spec.certSha256)) return@runCatching InstalledApkReadback.DIFFERENT
        if (code <= 0 || version == null || signers.isEmpty()) return@runCatching InstalledApkReadback.UNAVAILABLE
        val source = installed.applicationInfo?.sourceDir?.let(::File) ?: return@runCatching InstalledApkReadback.UNAVAILABLE
        if (!source.isFile) return@runCatching InstalledApkReadback.UNAVAILABLE
        val size = source.length()
        if (size != spec.size) return@runCatching InstalledApkReadback.DIFFERENT
        val cached = digestCache
        val digest = if (cached != null && installed.lastUpdateTime > 0L && cached.sourcePath == source.path &&
            cached.lastUpdateMs == installed.lastUpdateTime && cached.size == size
        ) {
            cached.apkSha256
        } else {
            source.inputStream().use { input ->
                if (input.channel.size() != spec.size) return@runCatching InstalledApkReadback.DIFFERENT
                AppInstaller.sha256(input)
            }
        }
        if (digest == spec.apkSha256) InstalledApkReadback.EXACT else InstalledApkReadback.DIFFERENT
    }.getOrDefault(InstalledApkReadback.UNAVAILABLE)

    override fun readCompletionWitness(): JSONObject? {
        if (!witnessFile.isFile) return null
        return runCatching {
            val bytes = witnessFile.inputStream().use {
                BoundedStreams.readBytes(it, WebViewOwnership.MAX_OWNERSHIP_BYTES.toLong())
            }
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull()
    }

    override fun clearCompletionWitness(): Boolean {
        if (witnessTempFile.exists()) witnessTempFile.delete()
        if (witnessFile.exists()) witnessFile.delete()
        return !witnessTempFile.exists() && !witnessFile.exists()
    }

    override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome =
        AppInstaller.installStrictUpgrade(context, file, beforeSubmit) {
            runCatching { readOwnership() }.getOrNull()
                ?.let(WebViewOwnership::completionWitnessPayload)
                ?.let { witnessFile to it }
        }

    companion object {
        private val PROCESS_ID = UUID.randomUUID().toString()

        @SuppressLint("MissingPermission") // Android refuses the user count to ordinary apps; a refusal reads as unknown.
        internal fun querySingleUserFromUserManager(context: Context, expectedUserId: Int): Boolean? {
            val um = runCatching { context.getSystemService(UserManager::class.java) }.getOrNull() ?: return null
            val profiles = runCatching { um.userProfiles }.getOrNull()
            if (profiles != null && profiles.size > 1) return false
            if (expectedUserId == 0 && runCatching { !um.isSystemUser }.getOrDefault(false)) return false
            val count = runCatching { um.userCount }.getOrNull() ?: return null
            if (count > 1) return false
            return count == 1 && expectedUserId == 0 && profiles?.size == 1 && runCatching { um.isSystemUser }.getOrDefault(false)
        }

        /** Cheap provider-package lookup that does not load the WebView engine into this process. */
        internal fun currentWebViewPackage(): String? =
            runCatching { WebView.getCurrentWebViewPackage()?.packageName }.getOrNull()

        /**
         * Observe the panel's active WebView provider without mutating state. With [pkg], the installed facts
         * are that package's instead (none when it is not installed) and its own version stands for the engine.
         * A named lookup that fails for any other reason throws: an unreadable package is not an absent one.
         */
        @Suppress("DEPRECATION")
        internal fun observe(context: Context, profileId: String = "", pkg: String? = null): WebViewObservation {
            // This process's default UA binds the provider. Installed package facts are read separately below.
            val engine = if (pkg == null) PanelInfo.engineVersion(context) else null
            val bound = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
            val installed = if (pkg == null) bound?.packageName?.let { packageInfo(context, it) }
            else try { readPackageInfo(context, pkg) } catch (_: PackageManager.NameNotFoundException) { null }
            val installer = installed?.let { info -> readInstaller(context, info.packageName) }
            val data = runCatching { StatFs(context.filesDir.path) }.getOrNull()
            return WebViewObservation(
                profileId, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.toSet(), PROCESS_ID, Process.myPid(), Process.getStartElapsedRealtime(),
                installed?.packageName, installed?.versionName, installed?.let(::versionCode), installed?.let(::signers).orEmpty(),
                installer?.getOrNull(), installer?.takeIf { it.isSuccess }?.let { it.getOrNull() == "com.android.vending" },
                if (pkg == null) engine else installed?.versionName, when { Su.observedUsable() -> "su"; HelperClient.available() -> "helper"; else -> "none" },
                bound?.packageName, bound?.versionName, bound?.let(::versionCode),
                data?.availableBytes, data?.totalBytes,
                providerLastUpdateMs = installed?.lastUpdateTime, providerSourcePath = installed?.applicationInfo?.sourceDir,
            )
        }

        /** Native ABIs actually packaged under top-level lib/<abi> shared libraries inside an APK archive. */
        internal fun readApkAbis(file: File): Set<String> = ZipFile(file).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                .mapNotNull { name ->
                    val relative = name.removePrefix("lib/")
                    val slash = relative.indexOf('/')
                    if (slash > 0 && relative.indexOf('/', slash + 1) < 0) relative.substring(0, slash) else null
                }.toSet()
        }

        @Suppress("DEPRECATION")
        private fun readInstaller(context: Context, pkg: String): Result<String?> = runCatching {
            if (Build.VERSION.SDK_INT >= 30) context.packageManager.getInstallSourceInfo(pkg).installingPackageName
            else context.packageManager.getInstallerPackageName(pkg)
        }

        @Suppress("DEPRECATION")
        private fun packageInfo(context: Context, pkg: String): PackageInfo? = runCatching { readPackageInfo(context, pkg) }.getOrNull()

        @Suppress("DEPRECATION")
        private fun readPackageInfo(context: Context, pkg: String): PackageInfo =
            context.packageManager.getPackageInfo(pkg, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)

        @Suppress("DEPRECATION")
        private fun signers(info: PackageInfo): Set<String> {
            val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
            return signatures.orEmpty().mapTo(linkedSetOf()) {
                MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b.toInt() and 255) }
            }
        }

        @Suppress("DEPRECATION")
        private fun versionCode(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

        /** Null when [destination] holds the pinned response; otherwise the transaction's download cause. */
        internal fun fetch(
            spec: io.panelassistant.android.device.WebViewSpec,
            destination: File,
            usableSpace: Long,
            openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        ): String? {
            if (usableSpace < spec.size) return "no_space"
            var cause = "failed"
            val result = AppInstaller.download(spec.url, destination, spec.size, cause = { cause = it }, openConnection = openConnection)
            return if (result == AppInstaller.DownloadResult.Succeeded) null else cause
        }
    }
}
