package io.panelassistant.android.persistence

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.EntityCatalogStorePreOpen
import io.panelassistant.android.dashboard.HistoricalCatalogFixture
import io.panelassistant.android.dashboard.insertProximityModelIfAbsent
import io.panelassistant.android.dashboard.readLiveCatalog
import io.panelassistant.android.dashboard.use
import io.panelassistant.android.dashboard.writeProximityBatch
import io.panelassistant.android.storage.StorageDatabaseFailureKind
import io.panelassistant.android.storage.StorageHealthObservation
import io.panelassistant.android.storage.StorageHealthRuntime
import io.panelassistant.android.storage.StorageQuickCheck
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** What a backup reads from the live catalog: the last commit, whatever the rest of the file is like. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class BackupCatalogReadTest {
    private val context = HistoricalCatalogFixture.isolatedContext(
        ApplicationProvider.getApplicationContext<Context>(), "backup-read",
    )
    private val database get() = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
    private val issue = DashboardIgnoredIssue("1020304050607080", "/lovelace", "aabbccddeeff0011", 123L)
    private val calibration = EntityCatalogStore.ProximityModelRow("a".repeat(64), 1, "first", "{}", true, 1_000L)

    @Before fun cleanBefore() = HistoricalCatalogFixture.clean(context)
    @After fun cleanAfter() = HistoricalCatalogFixture.clean(context)

    @Test fun ignoredFindingsAndCalibrationsAreReadWhenAnUnrelatedTableIsDamaged() {
        seed()
        damageRootPageOf("ambient_lux_minute")

        assertEquals(listOf(issue), CatalogDashboardIssueCustody(context).export())
        assertEquals(listOf(calibration), CatalogProximityCalibrationCustody(context).export())
    }

    @Test fun storedStateIsReadWhenAnUnrelatedTableIsDamaged() {
        seed()
        damageRootPageOf("ambient_lux_minute")

        assertEquals("one", storedValue())
    }

    @Test fun aCorruptTableFailsTheReadKeepsTheFileAndRaisesStorageHealth() {
        seed()
        damageRootPageOf("app_state")
        val length = database.length()

        try {
            assertThrows(SQLiteDatabaseCorruptException::class.java) { storedValue() }

            assertTrue("a backup read must never delete the database", database.isFile)
            assertEquals(length, database.length())
            val health = StorageHealthRuntime.snapshot()
            assertEquals(StorageDatabaseFailureKind.CORRUPTION, health.databaseFailureKind)
            assertEquals("backup-read", health.databaseFailureOperationLabel)
        } finally {
            clearStorageFailure()
        }
    }

    @Test fun everyCommitIsReadAtOnceWhileTheStoreStaysOpen() {
        EntityCatalogStore(context).use { store ->
            val db = store.writableDatabase
            writeRows(store)
            assertEquals("one", storedValue())

            // Same length, so neither the file size nor the row count gives the change away.
            db.execSQL("UPDATE app_state SET value_text='two' WHERE namespace='$NAMESPACE'")
            assertEquals("two", storedValue())

            val second = issue.copy(fingerprint = "bbbbccddeeff0011")
            store.restoreIgnoredDashboardIssues(listOf(second))
            assertEquals(listOf(issue, second), CatalogDashboardIssueCustody(context).export())
            db.execSQL("DELETE FROM dashboard WHERE path='${issue.path}'")
            assertEquals(emptyList<DashboardIgnoredIssue>(), CatalogDashboardIssueCustody(context).export())

            val now = System.currentTimeMillis()
            val replacement = calibration.copy(behaviorSignature = "other", updatedAt = now)
            store.writeProximityBatch(replacement, emptyList(), emptyList(), now)
            assertEquals(listOf(replacement), CatalogProximityCalibrationCustody(context).export())
        }
    }

    private fun storedValue(): String? = readLiveCatalog(context, EntityCatalogStorePreOpen::readAppStateRows)
        .single { it.namespace == NAMESPACE }.valueText

    /** Closed and checkpointed, so everything is in the main file and nothing in the WAL can hide the damage. */
    private fun seed() {
        EntityCatalogStore(context).use { store ->
            writeRows(store)
            store.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("the checkpoint must finish", 0, cursor.getInt(0))
            }
        }
    }

    private fun writeRows(store: EntityCatalogStore) {
        store.writableDatabase.run {
            execSQL("INSERT INTO app_state_revision(revision,committed_at,namespace) VALUES(1000,1,'$NAMESPACE')")
            execSQL("INSERT INTO app_state VALUES('$NAMESPACE','key','string','one',1,1000)")
        }
        assertEquals(1, store.restoreIgnoredDashboardIssues(listOf(issue)))
        assertTrue(store.insertProximityModelIfAbsent(calibration))
    }

    private fun damageRootPageOf(table: String) {
        val (page, pageSize) = openReadOnly { db ->
            val root = db.rawQuery(
                "SELECT rootpage FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getLong(0)
            }
            root to db.pageSize
        }
        RandomAccessFile(database, "rw").use { file ->
            file.seek((page - 1) * pageSize)
            file.write(ByteArray(pageSize.toInt()) { -1 })
        }
        assertFalse("the damage must be real", passesQuickCheck())
    }

    /** SQLite may report damage as a row or refuse the check outright; both mean the file is not sound. */
    private fun passesQuickCheck(): Boolean = openReadOnly { db ->
        try {
            db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
        } catch (_: SQLiteDatabaseCorruptException) {
            false
        }
    }

    private fun <T> openReadOnly(read: (SQLiteDatabase) -> T): T = SQLiteDatabase.openDatabase(
        database.path, null, SQLiteDatabase.OPEN_READONLY, DatabaseErrorHandler { },
    ).use(read)

    /** Storage health is shared by the whole process; a clean check followed by a write clears the failure. */
    private fun clearStorageFailure() {
        StorageHealthRuntime.refresh(
            StorageHealthObservation(
                checkedAtMillis = System.currentTimeMillis(), usableBytes = 8L shl 30, totalBytes = 16L shl 30,
                mainDatabaseBytes = 1L, walBytes = 0L, sidecarBytes = 0L, pageSizeBytes = 4_096L, pageCount = 1L,
                freelistCount = 0L, schemaVersion = 1, quickCheck = StorageQuickCheck.OK,
            ),
        )
        assertEquals(null, StorageHealthRuntime.recordDatabaseWriteSuccess().databaseFailureKind)
    }

    private companion object {
        const val NAMESPACE = "backup-read-test"
    }
}
