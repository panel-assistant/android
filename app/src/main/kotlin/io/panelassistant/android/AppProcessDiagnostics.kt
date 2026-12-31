package io.panelassistant.android

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.time.Instant

/** One snapshot per Application, shared by every service, activity and HA session in this process. */
internal class AppProcessDiagnostics(
    startMillis: Long,
    private val readExit: (() -> String?)? = null,
) {
    val started = Instant.ofEpochMilli(startMillis).toString()
    val supportsExit = readExit != null
    val exit by lazy { runCatching { readExit?.invoke() }.getOrNull() }

    companion object {
        fun capture(context: Context, startMillis: Long): AppProcessDiagnostics {
            if (Build.VERSION.SDK_INT < 30) return AppProcessDiagnostics(startMillis)

            // Advance even when sharing is off. Android's history can skip an entire run.
            val previous = runCatching {
                rotate(File(context.noBackupFilesDir, "app-process"), Process.myPid(), startMillis)
            }.getOrNull()
            return AppProcessDiagnostics(startMillis) {
                if (previous == null) return@AppProcessDiagnostics null
                val manager = context.getSystemService(ActivityManager::class.java)
                val record = manager?.getHistoricalProcessExitReasons(context.packageName, 0, 1)?.firstOrNull()
                    ?: return@AppProcessDiagnostics null
                if (record.processName != context.packageName) return@AppProcessDiagnostics null
                reason(previous, startMillis, record.pid, record.timestamp, record.reason)
            }
        }

        internal fun rotate(file: File, pid: Int, startMillis: Long): String? {
            val previous = if (file.isFile && file.length() in 1..64) file.readText() else null
            file.writeText("$pid $startMillis")
            return previous
        }

        internal fun reason(previous: String, startMillis: Long, pid: Int, timestamp: Long, reason: Int): String? {
            val since = previous.substringAfter(' ', "").toLongOrNull() ?: return null
            if (previous != "$pid $since" || since <= 0 || timestamp !in since until startMillis) return null
            return when (reason) {
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "Crash"
                ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "App update"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "Low memory"
                ApplicationExitInfo.REASON_ANR -> "Not responding"
                else -> null // Older Android releases conflate package updates with user stops.
            }
        }
    }
}
