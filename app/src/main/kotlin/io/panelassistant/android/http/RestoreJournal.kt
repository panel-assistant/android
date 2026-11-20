package io.panelassistant.android.http

import android.util.Log
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.InstallProgress
import java.io.File

/**
 * A durable note that a restore is under way, so one cut short by the end of the app process is reported
 * rather than lost. Android ends the process whenever one of the app's app-ops or permissions changes, and
 * a restore can then stop after some of its writes and before the rest; the in-memory result goes with it.
 *
 * The restore writes the note before its first durable write and marks it once the configuration is saved;
 * it removes the note before releasing the lane. A service start that finds the note reports an interrupted
 * restore through /api/v1/install/status. The note survives further restarts and failed attempts to restore
 * again. The owner restores the backup again to clear the interruption.
 */
internal class RestoreJournal(private val directory: () -> File) {
    private fun file() = File(directory(), FILE)

    /** Keep the earlier interruption's stage until a new restore reaches a durable configuration. */
    fun begin(): Boolean {
        val alreadyInterrupted = InstallProgress.hasInterruptedRestore() ||
            runCatching { file().isFile }.getOrDefault(false)
        if (!alreadyInterrupted) write(STAGE_STARTED)
        return alreadyInterrupted
    }

    fun configSaved() = write(STAGE_CONFIG_SAVED)

    fun end(): Boolean = runCatching {
        val target = file()
        check(target.delete() || !target.exists()) { "delete failed" }
        true
    }.onFailure { Log.w(TAG, "restore journal not removed", it) }.getOrDefault(false)

    /** Report a restore an earlier process left unfinished; false when there is none. */
    fun reportInterrupted(): Boolean {
        val stage = runCatching { file().takeIf(File::isFile)?.readText()?.trim() }.getOrNull() ?: return false
        val configSaved = stage == STAGE_CONFIG_SAVED
        val reported = InstallProgress.reportRestoreInterrupted(
            result = if (configSaved) {
                "Restore interrupted after the configuration was saved; restore the backup again"
            } else {
                "Restore interrupted before the configuration was saved; restore the backup again"
            },
            structured = InstallProgress.OperationResult(
                status = if (configSaved) InstallProgress.Outcome.PARTIAL else InstallProgress.Outcome.FAILED,
                config = InstallProgress.ComponentResult(
                    if (configSaved) InstallProgress.Outcome.PARTIAL else InstallProgress.Outcome.FAILED,
                    detail = if (configSaved) "interrupted after the configuration was saved"
                        else "interrupted before the configuration was saved",
                ),
                interrupted = true,
            ),
            presentation = InstallPresentation(if (configSaved) "restore-partial" else "restore-failed"),
        )
        if (reported) Log.w(TAG, "restore: an earlier restore was interrupted ($stage)")
        return reported
    }

    private fun write(stage: String) {
        runCatching {
            val target = file()
            val staged = File(target.parentFile, "$FILE.tmp")
            staged.writeText(stage)
            check(staged.renameTo(target)) { "rename failed" }
        }.onFailure { Log.w(TAG, "restore journal not written", it) }
    }

    private companion object {
        const val FILE = "restore-in-progress"
        const val STAGE_STARTED = "started"
        const val STAGE_CONFIG_SAVED = "config-saved"
    }
}

private const val TAG = "ha-paneld/http"
