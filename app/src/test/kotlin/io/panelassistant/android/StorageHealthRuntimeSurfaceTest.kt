package io.panelassistant.android

import io.panelassistant.android.storage.StorageAutoVacuumMode
import io.panelassistant.android.storage.StorageDatabaseFailureKind
import io.panelassistant.android.storage.StorageHealthObservation
import io.panelassistant.android.storage.StorageHealthSeverity
import io.panelassistant.android.storage.StorageHealthSnapshot
import io.panelassistant.android.storage.StorageQuickCheck
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageHealthRuntimeSurfaceTest {
    @Test fun dailyObservationQualityRetriesFailedAndIncompleteEvidence() {
        assertEquals(
            StorageHealthObservationQuality.COMPLETE,
            storageHealthObservationQuality(observation()),
        )
        assertEquals(
            StorageHealthObservationQuality.FAILED,
            storageHealthObservationQuality(observation().copy(quickCheck = StorageQuickCheck.FAILED)),
        )
        assertFalse(storageHealthObservationNeedsRetry(observation()))
        assertFalse(storageHealthObservationNeedsRetry(observation().copy(quickCheck = StorageQuickCheck.FAILED)))
        val incomplete = listOf(
            observation().copy(checkedAtMillis = 0L),
            observation().copy(totalBytes = 0L, usableBytes = 0L),
            observation().copy(mainDatabaseBytes = 0L),
            observation().copy(pageSizeBytes = 0L),
            observation().copy(pageCount = 0L, freelistCount = 0L),
            observation().copy(schemaVersion = 0),
            observation().copy(quickCheck = StorageQuickCheck.NOT_RUN),
        )
        incomplete.forEach {
            assertEquals(StorageHealthObservationQuality.INCOMPLETE, storageHealthObservationQuality(it))
            assertTrue(storageHealthObservationNeedsRetry(it))
        }
    }

    @Test fun promptRecoveryOnlyCompletesForFinishedOrStoppedObservations() {
        assertTrue(storageHealthRecoveryAttemptComplete(StorageHealthObservationAttempt.Complete))
        assertTrue(storageHealthRecoveryAttemptComplete(StorageHealthObservationAttempt.Stopped))
        assertFalse(storageHealthRecoveryAttemptComplete(StorageHealthObservationAttempt.Retry))
    }

    @Test fun notificationPolicyKeepsUncheckedCancelsNonCriticalAndShowsActionableFaults() {
        assertEquals(
            StorageHealthNotificationDecision.KeepExisting,
            storageHealthNotificationDecision(StorageHealthSnapshot.UNCHECKED),
        )
        for (severity in listOf(StorageHealthSeverity.HEALTHY, StorageHealthSeverity.WARNING)) {
            assertEquals(
                StorageHealthNotificationDecision.Cancel,
                storageHealthNotificationDecision(snapshot(severity)),
            )
        }

        val mib = 1024L * 1024L
        fun critical(usableBytes: Long, totalBytes: Long, usedPercent: Double?, walBytes: Long) =
            storageHealthNotificationDecision(
                snapshot(StorageHealthSeverity.CRITICAL).copy(
                    usableBytes = usableBytes, totalBytes = totalBytes, usedPercent = usedPercent, walBytes = walBytes,
                ),
            )
        val storage = StorageHealthNotificationDecision.Show(databaseFileOnly = false)
        val databaseFile = StorageHealthNotificationDecision.Show(databaseFileOnly = true)
        assertEquals("a full panel", storage, critical(42L * mib, 8_000L * mib, 99.0, 0L))
        assertEquals("a full panel with a large file is still full", storage, critical(42L * mib, 8_000L * mib, 99.0, 200L * mib))
        assertEquals("a large file with room to spare", databaseFile, critical(4_000L * mib, 8_000L * mib, 50.0, 200L * mib))
        assertEquals("a large file with free space unknown", databaseFile, critical(0L, 0L, null, 200L * mib))
        assertEquals("a lost reading does not blame the file", storage, critical(0L, 0L, null, 0L))

        for (kind in StorageDatabaseFailureKind.entries) {
            assertEquals(storage, storageHealthNotificationDecision(
                snapshot(StorageHealthSeverity.DATABASE_FAILURE, failureKind = kind).copy(walBytes = 200L * mib),
            ))
        }
    }

    @Test fun attributesAreTypedSanitizedAndPreserveUnderlyingPressure() {
        val payload = storageHealthAttributes(
            snapshot(
                severity = StorageHealthSeverity.DATABASE_FAILURE,
                pressure = StorageHealthSeverity.CRITICAL,
                usableBytes = 123L,
                failureKind = StorageDatabaseFailureKind.STORAGE_FULL,
            ).copy(databaseFailureOperation = "/data/private.db insert secret"),
        )
        val json = JSONObject(payload)

        assertEquals("critical", json.getString("storage_pressure"))
        assertEquals("storage_full", json.getString("failure_category"))
        assertEquals(123L, json.getLong("usable_bytes"))
        assertEquals(1_000L, json.getLong("total_bytes"))
        assertEquals(877L, json.getLong("database_files_bytes"))
        assertTrue(json.get("used_percent") is Number)
        assertTrue(json.get("page_count") is Number)
        assertFalse(payload.contains("/data/"))
        assertFalse(payload.contains("secret"))
        assertFalse(payload.contains("databaseFailureOperation"))
    }

    @Test fun uncheckedAttributesUseExplicitNullsAndValidVocabulary() {
        val json = JSONObject(storageHealthAttributes(StorageHealthSnapshot.UNCHECKED))
        assertEquals("unchecked", json.getString("storage_pressure"))
        assertTrue(json.isNull("failure_category"))
        assertTrue(json.isNull("usable_bytes"))
        assertTrue(json.isNull("total_bytes"))
        assertTrue(json.isNull("main_database_bytes"))
        assertTrue(json.isNull("checked_at_epoch_seconds"))
        assertEquals("not_run", json.getString("quick_check"))

        val sqliteUnknown = JSONObject(
            storageHealthAttributes(
                snapshot(StorageHealthSeverity.HEALTHY).copy(pageCount = 0L, freelistCount = 0L),
            ),
        )
        assertTrue(sqliteUnknown.isNull("page_size_bytes"))
        assertTrue(sqliteUnknown.isNull("page_count"))
        assertTrue(sqliteUnknown.isNull("freelist_count"))
        assertTrue(sqliteUnknown.isNull("schema_version"))
        assertEquals(
            setOf("unchecked", "healthy", "warning", "critical", "database_failure"),
            StorageHealthSeverity.entries.mapTo(linkedSetOf()) { it.name.lowercase() },
        )
    }

    @Test fun completedUnknownCapacityRetainsDatabaseEvidenceInAttributes() {
        val json = JSONObject(
            storageHealthAttributes(
                snapshot(StorageHealthSeverity.UNCHECKED).copy(
                    pressureSeverity = StorageHealthSeverity.UNCHECKED,
                    usableBytes = 0L,
                    totalBytes = 0L,
                    usedPercent = null,
                ),
            ),
        )
        assertTrue(json.isNull("usable_bytes"))
        assertTrue(json.isNull("total_bytes"))
        assertTrue(json.isNull("used_percent"))
        assertEquals(800L, json.getLong("main_database_bytes"))
        assertEquals(44L, json.getLong("wal_bytes"))
        assertEquals(4_096L, json.getLong("page_size_bytes"))
        assertEquals(100L, json.getLong("page_count"))
        assertEquals(14, json.getInt("schema_version"))
        assertEquals("ok", json.getString("quick_check"))
        assertEquals(1_700_000_000L, json.getLong("checked_at_epoch_seconds"))
    }

    @Test fun theAttributesNameTheFailingOperationAndTheReclamationMode() {
        val json = JSONObject(
            storageHealthAttributes(
                snapshot(
                    severity = StorageHealthSeverity.DATABASE_FAILURE,
                    failureKind = StorageDatabaseFailureKind.UNKNOWN,
                ).copy(
                    databaseFailureOperation = "catalog-maintenance",
                    autoVacuumMode = StorageAutoVacuumMode.INCREMENTAL,
                ),
            ),
        )

        // `failure_category=unknown` on its own is what a report used to carry: an outcome with no
        // subject. The operation is the half that makes it reproducible.
        assertEquals("unknown", json.getString("failure_category"))
        assertFalse("the payload must carry the operation, not an explicit null", json.isNull("failure_operation"))
        assertEquals("catalog-maintenance", json.optString("failure_operation"))
        assertEquals("incremental", json.optString("auto_vacuum"))
    }

    @Test fun theAttributesUseAnExplicitNullWhenNoOperationWasRecorded() {
        val json = JSONObject(storageHealthAttributes(StorageHealthSnapshot.UNCHECKED))

        assertTrue(json.isNull("failure_operation"))
        assertEquals("unknown", json.getString("auto_vacuum"))
    }

    @Test fun theNotificationNamesTheFailingOperation() {
        val decision = storageHealthNotificationDecision(
            snapshot(
                severity = StorageHealthSeverity.DATABASE_FAILURE,
                failureKind = StorageDatabaseFailureKind.UNKNOWN,
            ).copy(databaseFailureOperation = "catalog-maintenance"),
        ) as StorageHealthNotificationDecision.Show

        assertTrue(decision.body.contains("during catalog-maintenance"))
    }

    @Test fun theNotificationOmitsTheClauseWhenNoOperationWasRecorded() {
        val decision = storageHealthNotificationDecision(
            snapshot(
                severity = StorageHealthSeverity.DATABASE_FAILURE,
                failureKind = StorageDatabaseFailureKind.UNKNOWN,
            ),
        ) as StorageHealthNotificationDecision.Show

        assertFalse("an absent operation must not leave a dangling clause", decision.body.contains("during"))
    }

    private fun snapshot(
        severity: StorageHealthSeverity,
        pressure: StorageHealthSeverity = severity,
        usableBytes: Long = 900L,
        failureKind: StorageDatabaseFailureKind? = null,
    ): StorageHealthSnapshot = StorageHealthSnapshot(
        severity = severity,
        pressureSeverity = pressure,
        checkedAtMillis = 1_700_000_000_000L,
        usableBytes = usableBytes,
        totalBytes = 1_000L,
        usedPercent = (1_000L - usableBytes).toDouble() / 10.0,
        mainDatabaseBytes = 800L,
        walBytes = 44L,
        sidecarBytes = 33L,
        pageSizeBytes = 4_096L,
        pageCount = 100L,
        freelistCount = 4L,
        schemaVersion = 14,
        quickCheck = StorageQuickCheck.OK,
        databaseFailureKind = failureKind,
    )

    private fun observation(): StorageHealthObservation = StorageHealthObservation(
        checkedAtMillis = 1_700_000_000_000L,
        usableBytes = 900L,
        totalBytes = 1_000L,
        mainDatabaseBytes = 800L,
        walBytes = 44L,
        sidecarBytes = 33L,
        pageSizeBytes = 4_096L,
        pageCount = 100L,
        freelistCount = 4L,
        schemaVersion = 14,
        quickCheck = StorageQuickCheck.OK,
    )
}
