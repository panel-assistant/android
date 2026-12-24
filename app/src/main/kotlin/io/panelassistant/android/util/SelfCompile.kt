package io.panelassistant.android.util

import android.content.Context
import android.content.SharedPreferences
import android.os.StatFs
import android.util.Log
import io.panelassistant.android.control.Su
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.platform.DaemonLongResult

/**
 * Compiles the app's own code once after each update, from the use Android recorded since that update.
 *
 * Every update discards the compiled code and the recorded use. Android's own compile job waits for an idle
 * device, and a wall panel never counts as idle, so without this the app runs uncompiled for good. On a Sonoff
 * NSPanel 86 the compile takes about 37 s and 8 MB, and a restart then answers in 19 s instead of 31 s.
 */
internal class SelfCompile(
    private val state: SharedPreferences,
    private val installedAtMs: () -> Long,
    private val quiet: () -> Boolean,
    private val dataBytes: () -> Pair<Long, Long>?,
    private val compile: () -> Boolean?,
) {
    constructor(context: Context, quiet: () -> Boolean) : this(
        AppState.preferences(context, "controller-state"),
        { lastUpdateMs(context) },
        quiet,
        { runCatching { StatFs(context.filesDir.path).let { it.availableBytes to it.totalBytes } }.getOrNull() },
        { compileThroughRoot(context.packageName) },
    )

    fun check() {
        val installed = installedAtMs()
        if (installed <= 0L || state.getLong(COMPILED_INSTALL, 0L) == installed) return
        if (!quiet() || !hasRoom()) return
        // Recorded first: one attempt per update, even if the process ends during it.
        state.edit().putLong(COMPILED_INSTALL, installed).commit()
        when (compile()) {
            true -> Log.i(TAG, "app code compiled for this update")
            false -> Log.w(TAG, "app code was not compiled for this update")
            null -> state.edit().remove(COMPILED_INSTALL).commit()
        }
    }

    /** Leaves Android's low-storage reserve (10% of /data, at most 500 MiB) and the compile's working space. */
    private fun hasRoom(): Boolean {
        val (available, total) = dataBytes() ?: return false
        return available >= minOf(total / 10, 500L shl 20) + WORKING_BYTES
    }

    companion object {
        const val CHECK_MS = 10 * 60_000L
        private const val TAG = "ha-paneld/compile"
        private const val COMPILED_INSTALL = "self_compiled_install_ms"
        /** The old and new files coexist while Android writes them: 36 MB on a Sonoff NSPanel 86. */
        private const val WORKING_BYTES = 100L shl 20
        private const val TIMEOUT_MS = 185_000L

        /** A panel whose screen is never dark still gets its one compile, a day after the update. */
        fun waitedADay(context: Context): Boolean =
            System.currentTimeMillis() - lastUpdateMs(context) >= 24 * 3_600_000L

        private fun lastUpdateMs(context: Context): Long =
            runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)

        /** True or false once a root route answered; null when this panel has none right now. */
        private fun compileThroughRoot(packageName: String): Boolean? {
            val helper = HelperClient.sendLong("COMPILE SELF", TIMEOUT_MS)
            if (helper is DaemonLongResult.Reply && helper.value == "OK") return true
            if (helper is DaemonLongResult.Indeterminate) return false
            if (Su.observedUsable()) return Su.runLong("cmd package compile -m speed-profile $packageName", TIMEOUT_MS)
            return if (helper is DaemonLongResult.Reply) false else null
        }
    }
}
