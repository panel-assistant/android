package io.panelassistant.android.http

import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.util.CompanionHelperProtocol
import java.io.File

/** Conservative disk peak while source entries, archive plaintext and optional ciphertext overlap. */
internal fun backupStagingRequirement(includeCompanion: Boolean, encrypted: Boolean): Long {
    val sources = MAX_BACKUP_MANIFEST_BYTES +
        3L * MAX_ENTITY_BACKUP_TEXT_BYTES +
        MAX_PROFILE_BACKUP_ENTRY_BYTES +
        MAX_STATE_BACKUP_BYTES +
        io.panelassistant.android.backup.WakeWordBackup.MAX_ENTRY_BYTES +
        if (includeCompanion) MAX_COMPANION_BACKUP_BYTES else 0L
    val archives = MAX_RESTORE_BYTES * if (encrypted) 2L else 1L
    val archivePeak = sources + archives
    val rawCapturePeak = if (includeCompanion) CompanionHelperProtocol.MAX_BACKUP_STREAM_BYTES else 0L
    return BACKUP_STORAGE_MARGIN_BYTES + maxOf(archivePeak, rawCapturePeak)
}

internal class BackupStagingRetainedException : Exception("sensitive backup staging file retained")

/** Attempt one bounded cleanup without allowing it to replace an earlier backup failure. */
internal inline fun attemptBackupCleanup(primary: Exception?, cleanup: () -> Unit): Exception? = try {
    cleanup()
    primary
} catch (failure: Exception) {
    if (primary == null) failure else primary.apply {
        if (failure !== this) addSuppressed(failure)
    }
}

internal inline fun <R> withBackupArtifactCleanup(
    plain: File,
    sealed: () -> File?,
    ownedFiles: () -> List<File>,
    block: () -> R,
): R {
    var primary: Exception? = null
    var failed = false
    try {
        return block()
    } catch (error: Exception) {
        failed = true
        primary = error
        primary = attemptBackupCleanup(primary) { plain.delete() }
        primary = attemptBackupCleanup(primary) { sealed()?.delete() }
        throw error
    } finally {
        ownedFiles().forEach { file ->
            primary = attemptBackupCleanup(primary) { file.delete() }
        }
        if (!failed) primary?.let { throw it }
    }
}

internal inline fun <T : java.io.Closeable, R> withBackupCaptureAndPlaintext(
    capture: T?,
    createPlaintext: () -> File,
    block: (T?, File) -> R,
): R {
    var primary: Exception? = null
    try {
        return block(capture, createPlaintext())
    } catch (error: Exception) {
        primary = error
        throw error
    } finally {
        val failure = attemptBackupCleanup(primary) { capture?.close() }
        if (primary == null && failure != null) throw failure
    }
}

internal fun encryptedBackupArtifact(
    plain: File,
    sealed: File,
    stateUnavailable: Boolean = false,
): PanelBackup.Artifact {
    val retained = runCatching {
        plain.delete()
        plain.exists()
    }.getOrDefault(true)
    if (retained) {
        // The encrypted temp is never returned, even if its best-effort cleanup also fails.
        runCatching { sealed.delete() }
        throw BackupStagingRetainedException()
    }
    return PanelBackup.Artifact(sealed, stateUnavailable = stateUnavailable)
}

/**
 * The largest restore body [usableBytes] has room for. The received bundle and its decrypted copy are each the
 * body's size. Extracted entries are compressed in it, so the margin is what they can grow to: the Companion
 * files, the largest set extracted at once. The third share is left for what the restore writes when it applies.
 * A body of unknown size keeps the wider fixed reserve.
 */
internal fun restoreBodyStagingLimit(usableBytes: Long, sizeDeclared: Boolean): Long {
    val margin = if (sizeDeclared) MAX_COMPANION_BACKUP_BYTES else BACKUP_STORAGE_MARGIN_BYTES
    return ((usableBytes - margin) / 3L).coerceIn(0L, MAX_RESTORE_BYTES)
}
