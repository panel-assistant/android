package io.panelassistant.android

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import io.panelassistant.android.storage.ProcessStartWallClock
import androidx.appcompat.app.AppCompatDelegate
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.security.AndroidTls13
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.util.GuardDbProcessAdmission
import io.panelassistant.android.util.GuardDbSentinelLoad

/**
 * On Android 9- panels (no system dark/light setting — the NSPanel Pro fleet) the DayNight default is
 * set from the panel's `dark_mode` config before any activity is created, so ha-paneld's own screens
 * (admin launcher, dialogs, on-device config) follow the Display-card toggle. Android 10+ panels have
 * a real OS control and are left on FOLLOW_SYSTEM — ha-paneld never fights the system setting there.
 * Runtime changes are applied by the config POST handler; this covers process start.
 */
class HaPaneldApp : Application() {
    /** Only a process born with a valid Guard sentinel owes the one startup acknowledgment. */
    internal var guardDbFreshStartupPending = false
        private set

    internal lateinit var processDiagnostics: AppProcessDiagnostics
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // The earliest point this process runs; storage remediation proves files orphaned against it.
        val startElapsed = android.os.Process.getStartElapsedRealtime()
        val startMillis = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - startElapsed)
        ProcessStartWallClock.capture(startMillis, startElapsed)
        processDiagnostics = AppProcessDiagnostics.capture(base, startMillis)
        io.panelassistant.android.control.Su.installBootHistory(base)
        // Install before providers and components so debug mutations publish a durable transition
        // epoch and Guard maintenance successors can verify the sealed epoch without opening the DB.
        RemoteDebugSecurityTransitionGate.install(base.noBackupFilesDir)
        // This is earlier than ContentProvider creation. Merely finding a valid or corrupt marker
        // closes ordinary DB/service admission until onCreate reconciles the root journal.
        GuardDbProcessAdmission.prime(base)
        keepWebViewStatisticsInMemory(base.noBackupFilesDir)
        // Before anything builds an SSLContext, TrustManagerFactory, or HttpsURLConnection (the
        // WebView included). AndroidTls13 runs first so Conscrypt supplies TLS 1.3 on API < 29
        // without taking over TrustManagerFactory, leaving HaServerTrust in front of platform trust.
        // The snapshot is read lazily at the first refused handshake, never here: no database at attach.
        AndroidTls13.install()
        HaServerTrust.install()
        val config by lazy { Config(this) }
        HaServerTrust.setSource { config.haTrustBinding() }
    }

    override fun onCreate() {
        super.onCreate()
        observeWallClockSteps()
        io.panelassistant.android.util.ConfirmedSelfInstaller.watchActivities(this)
        watchAppScreenActivities(this)
        // Guard DB recovery returns before Config may open the protected database. Its UI and foreground
        // notification still need the last selected language, so restore it from the pre-database settings
        // file before taking that early return.
        NativeLocale.applyBeforeDatabase(this)
        // A valid helper-owned transaction takes the maintenance foreground-service route before
        // status reacquisition or the one controlled pending-health database open. Ordinary owners
        // remain fenced by the sentinel until that service settles the exact helper generation.
        val guardDbAdmission = GuardDbProcessAdmission.current()
        if (guardDbAdmission !is GuardDbSentinelLoad.Absent) {
            if (guardDbAdmission is GuardDbSentinelLoad.Valid) {
                guardDbFreshStartupPending = true
                GuardDbMaintenanceService.start(this)
            }
            return
        }
        // NOTHING BELOW HERE MAY OPEN THE DATABASE, INCLUDING THROUGH A CALLEE. On an out-of-process
        // cold start — the provisioner's `am start-foreground-service` after `adb install -r`, a
        // START_STICKY re-create, or the process
        // boundary PaneldService.onDestroy re-arms — Android has already armed the
        // startForegroundService deadline before this method runs, so every millisecond spent here is
        // taken out of PaneldService's budget to reach startForeground.
        //
        // Constructing Config here used to open ha-paneld.db, which runs two full `PRAGMA quick_check`
        // scans over a database that reaches tens of megabytes, plus the namespace load. That is what
        // made Android 8.1 panels die with `RemoteServiceException: startForegroundService() did not
        // then call Service.startForeground()`. Measured on such a panel on 2026-09-18, on a *warm*
        // start with page cache hot: 2.31 s from am_proc_start to the promote. A cold post-install
        // start, where the dex is still interpreted, clears the deadline outright.
        //
        // `ui_language` is already applied above from the pre-database settings file, and `dark_mode` is
        // read from that same file. PaneldService.onCreate re-asserts both from the authoritative database, after it
        // has promoted — see reconcileNativePresentationAfterPromotion there.
        if (Build.VERSION.SDK_INT < 29) {
            AppCompatDelegate.setDefaultNightMode(
                if (darkModeBeforeDatabase(this)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO,
            )
        }
    }

    /**
     * A backward clock step that is undone again (a manual set, then NTP) leaves no trace for the
     * next remediation run to see, so every step is observed as it happens. ACTION_TIME_CHANGED is a
     * protected system broadcast, still delivered to a NOT_EXPORTED receiver.
     */
    private fun observeWallClockSteps() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                ProcessStartWallClock.observe(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
            }
        }
        val filter = IntentFilter(Intent.ACTION_TIME_CHANGED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        }
    }
}

/** Bind the delivered certificate to the URL from the same settings snapshot. */
internal fun Config.haTrustBinding(): HaServerTrust.Binding {
    val settings = prefs.all
    return HaServerTrust.Binding(
        settings["ha_url"] as? String ?: "",
        settings[HaServerTrust.SETTING_KEY] as? String ?: "",
    )
}
