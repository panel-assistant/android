package io.panelassistant.android.http

import android.content.Context
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.control.Su
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.storage.allocatableBytes
import io.panelassistant.android.util.AndroidWebViewUpdateIo
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.CompanionInstaller
import io.panelassistant.android.util.ConfigUpgradeBackup
import io.panelassistant.android.util.ConfirmedSelfInstaller
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.InstallOperationResult
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.WebViewObservation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun controlPlaneDependencies(
    appContext: Context,
    config: Config,
    scope: CoroutineScope,
    pendingApks: PendingUploadStore,
    playAudio: (String) -> Boolean,
    onInstallComponent: (String, String, String) -> Boolean,
    buildBackupArtifact: (CompanionBackupRequest, String) -> PanelBackup.Artifact,
    streamableBackup: () -> PanelBackupBuilder.Streamable,
    webViewPolicy: () -> WebViewPolicy = { WebViewPolicy.EMPTY },
    currentWebViewPackage: () -> String? = AndroidWebViewUpdateIo::currentWebViewPackage,
    observeWebView: () -> WebViewObservation? = { AndroidWebViewUpdateIo.observe(appContext) },
    observeWebViewPackage: (String) -> WebViewObservation? = { AndroidWebViewUpdateIo.observe(appContext, pkg = it) },
): ControlPlaneRouteDependencies = ControlPlaneRouteDependencies(
    playAudio = playAudio,
    installComponent = onInstallComponent,
    installedComponentVersion = { name ->
        when (name) {
            "paneld" -> Config.VERSION
            "companion" -> CompanionInstaller.installedPkg(appContext)?.let { pkg ->
                AppInstaller.installedVersion(appContext, pkg).takeIf { it.isNotBlank() }
            }
            "webview" -> runCatching {
                android.webkit.WebView.getCurrentWebViewPackage()?.versionName
            }.getOrNull()
            else -> null
        }
    },
    buildBackup = { request, passphrase ->
        withContext(Dispatchers.IO) {
            buildBackupArtifact(request, passphrase)
        }
    },
    streamableBackup = { withContext(Dispatchers.IO) { streamableBackup() } },
    backupFileStem = { config.panelId },
    supersededBackups = { io.panelassistant.android.dashboard.SupersededDatabaseBackups(appContext) },
    apkUpload = ApkUploadRouteDependencies(
        enabled = { config.apkUploadAllowed },
        rootAvailable = { HelperClient.available() || Su.availableCachedIsolated() },
        confirmedSelfUpdate = { ConfirmedSelfInstaller.available(appContext) },
        ownPackage = appContext.packageName,
        directSuAvailable = { Su.availableCachedIsolated() },
        confirmOtherUpload = { ConfirmedSelfInstaller.available(appContext, otherPackage = true) },
        pending = pendingApks,
        createStagingFile = { ApkUploadStaging.create(appContext.cacheDir) },
        allocatableBytes = { staged -> allocatableBytes(appContext, staged) },
        inspect = { staged ->
            withContext(Dispatchers.IO) { AppInstaller.inspect(appContext, staged.absolutePath) }?.let {
                UploadedApkIdentity(it.pkg, it.version, it.signerSha256, it.signerSha256s, it.versionCode, it.minSdk, it.abis)
            }
        },
        webViewPolicy = webViewPolicy,
        currentWebViewPackage = currentWebViewPackage,
        observeWebView = observeWebView,
        observeWebViewPackage = observeWebViewPackage,
        startInstall = { claimed, progress ->
            val apk = claimed.file
            val job = scope.launch {
                val result = runCatching {
                    installUploadedApk(claimed) { file ->
                        AppInstaller.installLocalApk(
                            context = appContext,
                            recordSettings = { ConfigUpgradeBackup.snapshot(config, appContext.filesDir) },
                            apk = file,
                            webViewPolicy = webViewPolicy,
                            observeWebView = observeWebView,
                            observeWebViewPackage = observeWebViewPackage,
                            currentWebViewPackage = currentWebViewPackage,
                        )
                    }
                }.getOrElse {
                    apk.delete()
                    InstallOperationResult(
                        "error: the install stopped unexpectedly. Check which version is installed, then try again. (${it.message})",
                    )
                }
                Log.i("ha-paneld/http", "APK upload install: ${result.message}")
                InstallProgress.finish(progress, result.message, presentation = result.presentation)
            }
            job.invokeOnCompletion { cause -> if (cause != null) apk.delete() }
            InstallProgress.finishOnFailure(progress, job)
        },
    ),
)
