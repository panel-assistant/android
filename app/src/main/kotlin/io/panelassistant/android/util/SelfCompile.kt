package io.panelassistant.android.util

import android.content.Context
import android.os.StatFs
import android.util.Log
import io.panelassistant.android.control.Su
import io.panelassistant.android.platform.DaemonLongResult
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

/**
 * Compiles the app's own code once after each update, from the startup profile in the APK and the use Android
 * recorded since that update.
 *
 * Every update discards the compiled code and the recorded use. Android's own compile job waits for an idle
 * device, and a wall panel never counts as idle, so without this the app runs uncompiled for good. On a Sonoff
 * NSPanel 86 the compile takes about 35 s and 6 MB, and a restart then answers in 19 s instead of 31 s.
 */
internal class SelfCompile(
    /** Holds the install time of the last update a compile was started for. Not part of any backup. */
    private val attempted: File,
    private val installedAtMs: () -> Long,
    private val quiet: () -> Boolean,
    private val dataBytes: () -> Pair<Long, Long>?,
    /** This panel's root route, or null when it has none now. */
    private val route: () -> CompileRoute?,
) {
    constructor(context: Context, quiet: () -> Boolean) : this(
        File(context.noBackupFilesDir, "self-compile"),
        { lastUpdateMs(context) },
        quiet,
        { runCatching { StatFs(context.filesDir.path).let { it.availableBytes to it.totalBytes } }.getOrNull() },
        { rootRoute(context.packageName) },
    )

    fun check() {
        val installed = installedAtMs()
        if (installed <= 0L || runCatching { attempted.readText() }.getOrNull() == "$installed" || !quiet()) return
        if (!hasRoom()) {
            Log.i(TAG, "app code not compiled for this update: storage is short")
            return
        }
        // Asked again at the last moment, because an update may have begun. Recorded before the compile, and
        // required: one attempt per update, even if the process ends or the power fails during it.
        route()?.invoke { quiet() && record(installed) }
    }

    private fun record(installed: Long): Boolean = runCatching {
        FileOutputStream(attempted).use {
            it.write("$installed".toByteArray())
            it.fd.sync()
        }
    }.isSuccess

    /** Leaves Android's low-storage reserve (10% of /data, at most 500 MiB) and the compile's working space. */
    private fun hasRoom(): Boolean {
        val (available, total) = dataBytes() ?: return false
        return available >= minOf(total / 10, 500L shl 20) + WORKING_BYTES
    }

    companion object {
        const val CHECK_MS = 10 * 60_000L
        private const val TAG = "ha-paneld/compile"
        /** The old and new files coexist while Android writes them: 36 MB on a Sonoff NSPanel 86. */
        private const val WORKING_BYTES = 100L shl 20
        private const val HELPER_TIMEOUT_MS = 185_000L

        /** A panel whose screen is never dark still gets its one compile, a day after the update. */
        fun waitedADay(context: Context): Boolean =
            System.currentTimeMillis() - lastUpdateMs(context) >= 24 * 3_600_000L

        private fun lastUpdateMs(context: Context): Long =
            runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)

        /**
         * A helper that knows the command, else su. Neither holds up the app: a service stop must not wait out
         * the compile, and su leaves it in the background because root commands queue behind each other.
         */
        private fun rootRoute(packageName: String): CompileRoute? = compileRoute(
            (HelperClient.identityStatus() as? HelperIdentityStatus.Compatible)?.identity?.protocolMinor,
            Su::observedUsable,
            viaHelper = { mayStart ->
                thread(name = "self-compile", isDaemon = true) {
                    val reply = runCatching { HelperClient.sendLong("COMPILE SELF", HELPER_TIMEOUT_MS, mayStart) }.getOrElse { it }
                    val done = (reply as? DaemonLongResult.Reply)?.value == "OK"
                    Log.i(TAG, if (done) "app code compiled for this update" else "app code compile did not finish: $reply")
                }
            },
            viaSu = { mayStart ->
                // A one-shot: the shared root shell cannot take a command that ends in `&`. It asks once su is free.
                val started = Su.runObservedSingleAttempt {
                    if (mayStart()) "nohup cmd package compile -m speed-profile $packageName >/dev/null 2>&1 &" else null
                }
                Log.i(TAG, "app code compile through su ${if (started) "started" else "did not start"} for this update")
            },
        )
    }
}

/** Starts the compile without waiting for it, if the check it is given still allows that at the last moment. */
internal typealias CompileRoute = (mayStart: () -> Boolean) -> Unit

/** The helper when it knows the command (protocol 1.24): an older one would answer ERR and spend the attempt. */
internal fun compileRoute(
    helperMinor: Int?,
    suUsable: () -> Boolean,
    viaHelper: CompileRoute,
    viaSu: CompileRoute,
): CompileRoute? = when {
    helperMinor != null && helperMinor >= 24 -> viaHelper
    suUsable() -> viaSu
    else -> null
}
