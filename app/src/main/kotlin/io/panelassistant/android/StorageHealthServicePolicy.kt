package io.panelassistant.android

import io.panelassistant.android.storage.StorageHealthObservation
import io.panelassistant.android.storage.StorageHealthSeverity
import io.panelassistant.android.storage.StorageHealthSnapshot
import io.panelassistant.android.storage.StorageHealthThresholds
import io.panelassistant.android.storage.StorageQuickCheck

// The service's pure storage-health policy: the notification it shows and the daily probe's retry rule.

internal sealed interface StorageHealthNotificationDecision {
    data object KeepExisting : StorageHealthNotificationDecision
    data object Cancel : StorageHealthNotificationDecision
    /** [databaseFileOnly]: the database's write-ahead file is too large while storage itself is not nearly full. */
    data class Show(val databaseFileOnly: Boolean) : StorageHealthNotificationDecision
}

/** Pure notification projection: the storage authority owns thresholds, hysteresis and failure latching. */
internal fun storageHealthNotificationDecision(
    snapshot: StorageHealthSnapshot,
): StorageHealthNotificationDecision = when (snapshot.severity) {
    StorageHealthSeverity.UNCHECKED -> StorageHealthNotificationDecision.KeepExisting
    StorageHealthSeverity.HEALTHY,
    StorageHealthSeverity.WARNING -> StorageHealthNotificationDecision.Cancel
    StorageHealthSeverity.CRITICAL -> {
        val bands = StorageHealthThresholds.DEFAULT
        val fileTooLarge = snapshot.walBytes > bands.criticalWalBytesClear
        when {
            // Critical only because the free-space reading was lost: nothing new is known, so the notice stands.
            snapshot.totalBytes <= 0L && !fileTooLarge -> StorageHealthNotificationDecision.KeepExisting
            else -> StorageHealthNotificationDecision.Show(databaseFileOnly = fileTooLarge && !storageFull(snapshot, bands))
        }
    }
    StorageHealthSeverity.DATABASE_FAILURE -> StorageHealthNotificationDecision.Show(databaseFileOnly = false)
}

/** The clear bands, not the entry ones: a critical state holds until every signal is back past its clear band. */
private fun storageFull(snapshot: StorageHealthSnapshot, bands: StorageHealthThresholds): Boolean =
    snapshot.totalBytes > 0L &&
        (snapshot.usableBytes < bands.criticalFreeBytesClear || (snapshot.usedPercent ?: 0.0) > bands.criticalUsedPercentClear)

internal enum class StorageHealthObservationQuality { COMPLETE, FAILED, INCOMPLETE }

/** Pure admission rule for the daily probe's bounded retry loop. */
internal fun storageHealthObservationQuality(
    observation: StorageHealthObservation,
): StorageHealthObservationQuality = when {
    observation.quickCheck == StorageQuickCheck.FAILED -> StorageHealthObservationQuality.FAILED
    observation.checkedAtMillis <= 0L || observation.totalBytes <= 0L ||
        observation.mainDatabaseBytes <= 0L || observation.pageSizeBytes <= 0L ||
        observation.pageCount <= 0L || observation.schemaVersion <= 0 ||
        observation.quickCheck == StorageQuickCheck.NOT_RUN -> StorageHealthObservationQuality.INCOMPLETE
    else -> StorageHealthObservationQuality.COMPLETE
}

internal fun storageHealthObservationNeedsRetry(observation: StorageHealthObservation): Boolean =
    storageHealthObservationQuality(observation) == StorageHealthObservationQuality.INCOMPLETE

internal sealed interface StorageHealthObservationAttempt {
    data object Complete : StorageHealthObservationAttempt
    data object Retry : StorageHealthObservationAttempt
    data object Stopped : StorageHealthObservationAttempt
}

/** A stopped or complete observation must not spend another prompt-recovery attempt. */
internal fun storageHealthRecoveryAttemptComplete(attempt: StorageHealthObservationAttempt): Boolean =
    attempt != StorageHealthObservationAttempt.Retry
