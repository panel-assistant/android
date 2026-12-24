package io.panelassistant.android.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.StatFs
import android.util.AtomicFile
import android.webkit.WebView
import io.panelassistant.android.control.Su
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.http.PanelInfo
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import org.json.JSONObject

/** Android adapter for the provider owner; no package removal or system-partition route exists here. */
internal class AndroidWebViewUpdateIo(private val context: Context, private val profile: DeviceProfile) : WebViewUpdateIo {
    override val directory = File(context.filesDir, "webview-install")
    private val receipt = AtomicFile(File(directory, "receipt.json"))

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
        source.inputStream().use { input ->
            if (input.channel.size() == spec.size && AppInstaller.sha256(input) == spec.apkSha256) InstalledApkReadback.EXACT
            else InstalledApkReadback.DIFFERENT
        }
    }.getOrDefault(InstalledApkReadback.UNAVAILABLE)

    override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?): InstallOutcome =
        AppInstaller.installStrictUpgrade(context, file, beforeSubmit)

    companion object {
        private val PROCESS_ID = UUID.randomUUID().toString()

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
            val installer = installed?.let { info -> runCatching {
                if (Build.VERSION.SDK_INT >= 30) context.packageManager.getInstallSourceInfo(info.packageName).installingPackageName
                else context.packageManager.getInstallerPackageName(info.packageName)
            } }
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
