package io.panelassistant.android.http

import android.util.Log
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.replace
import java.io.File

/**
 * A durable note that a restore is under way, so one cut short by the end of the app process or by a power
 * cut is reported rather than lost. Android ends the process whenever one of the app's app-ops or permissions changes, and
 * a restore can then stop after some of its writes and before the rest; the in-memory result goes with it.
 *
 * The restore writes the note before its first durable write and marks it once the configuration is saved;
 * it removes the note before releasing the lane. A service start that finds the note reports an interrupted
 * restore through /api/v1/install/status. The note survives further restarts and failed attempts to restore
 * again. The owner restores the backup again to clear the interruption.
 */
internal class RestoreJournal(
    private val files: DurableFiles = DeviceFiles,
    private val directory: () -> File,
) {
    private fun file() = File(directory(), FILE)

    private fun containsMarker(target: File): Boolean = checkNotNull(
        target.parentFile?.list { _, name -> name == FILE },
    ) { "restore journal directory unreadable" }.isNotEmpty()

    /** Return whether a prior interruption must be kept, or null if no marker is certain to survive a power cut. */
    fun begin(): Boolean? {
        if (runCatching { file().isFile }.getOrDefault(false)) {
            // The process that wrote it may have ended before its name was synced. If that is refused the note stays: the
            // earlier restore was cut short all the same.
            return if (saved { files.syncDirectory(directory()) }) true else null
        }
        if (!saved { files.replace(file(), STAGE_STARTED.toByteArray()) }) {
            // The restore will not run, so a note that is in place but was not synced must not report one.
            saved { if (files.delete(file())) files.syncDirectory(directory()) }
            return null
        }
        return InstallProgress.hasInterruptedRestore()
    }

    fun configSaved() {
        // If the stage update fails, the original marker still records the interruption.
        saved { files.replace(file(), STAGE_CONFIG_SAVED.toByteArray()) }
    }

    fun end(): Boolean = runCatching {
        val target = file()
        check(files.delete(target) || !containsMarker(target)) { "delete failed" }
        files.syncDirectory(directory())
        true
    }.onFailure { Log.w(TAG, "restore journal not removed", it) }.getOrDefault(false)

    /** Report a restore an earlier process left unfinished. Only a readable directory can prove absence. */
    fun reportInterrupted(recoverRestApi: () -> Boolean = { true }): Boolean {
        val target = runCatching { file().takeIf(::containsMarker) }.getOrElse {
            Log.w(TAG, "restore journal directory unreadable", it)
            InstallProgress.reportRestoreJournalAvailability(available = false)
            return false
        }
        if (target == null) {
            InstallProgress.reportRestoreJournalAvailability(available = true)
            return false
        }
        val stage = runCatching { target.readText().trim() }
            .onFailure { Log.w(TAG, "restore journal stage unreadable", it) }.getOrNull()
        val outcome = if (stage == STAGE_STARTED) InstallProgress.Outcome.FAILED else InstallProgress.Outcome.PARTIAL
        val detail = when (stage) {
            STAGE_STARTED -> "interrupted before the configuration was saved"
            STAGE_CONFIG_SAVED -> "interrupted after the configuration was saved"
            else -> "interrupted at an unknown stage"
        }
        val recovered = recoverRestApi()
        val recoveryDetail = if (recovered) detail else "REST API recovery could not be saved; $detail"
        val reported = InstallProgress.reportRestoreInterrupted(
            result = "Restore $recoveryDetail; restore the backup again",
            structured = InstallProgress.OperationResult(
                status = outcome,
                config = InstallProgress.ComponentResult(
                    if (recovered) outcome else InstallProgress.Outcome.FAILED,
                    detail = recoveryDetail,
                ),
                interrupted = true,
            ),
            presentation = InstallPresentation(if (outcome == InstallProgress.Outcome.PARTIAL) "restore-partial" else "restore-failed"),
        )
        if (reported) Log.w(TAG, "restore: an earlier restore was interrupted ($stage)")
        return reported
    }

    private fun saved(step: () -> Unit): Boolean =
        runCatching(step).onFailure { Log.w(TAG, "restore journal not written", it) }.isSuccess

    private companion object {
        const val FILE = "restore-in-progress"
        const val STAGE_STARTED = "started"
        const val STAGE_CONFIG_SAVED = "config-saved"
    }
}

private const val TAG = "ha-paneld/http"
