package io.panelassistant.android.dashboard

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Opens databases that other versions left, on Android's own SQLite. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class EntityCatalogUpgradeTest {
    private val context = HistoricalCatalogFixture.isolatedContext(
        ApplicationProvider.getApplicationContext<Context>(), "schema-upgrade",
    )

    @Before fun cleanBefore() = clean()
    @After fun cleanAfter() = clean()

    /**
     * No step carries a structure from before 1.0 forward. The compatibility boundary must refuse the owned
     * open and leave the exact database untouched; silently replacing it with a fresh store would discard state.
     */
    @Test fun aDatabaseBelowTheSupportedFloorIsRefusedWithoutReplacement() {
        legacyDatabase(13).use { db ->
            db.execSQL("CREATE TABLE entity(instance TEXT NOT NULL, entity_id TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(instance,entity_id))")
            db.execSQL("INSERT INTO entity(instance,entity_id,state) VALUES('home','sensor.room','21.5')")
            db.version = 13
        }

        val refusal = try {
            EntityCatalogStore(context).use { it.writableDatabase }
            throw AssertionError("below-minimum database was opened")
        } catch (expected: DatabaseCompatibilityException) {
            expected
        }
        assertEquals(DatabaseCompatibilityRefusal.PRIMARY_BELOW_MINIMUM, refusal.refusal)

        val target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        SQLiteDatabase.openDatabase(
            target.path,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ).use { preserved ->
            assertEquals(13, preserved.version)
            assertEquals("21.5", scalar(preserved, "SELECT state FROM entity WHERE entity_id='sensor.room'"))
        }
        assertFalse(java.io.File(target.parentFile, "${target.name}.v13.superseded").exists())
    }

    /**
     * An open that failed or died inside onCreate leaves what Android wrote before it: its locale table at user_version 0.
     * That holds nothing of the panel's, so the next open creates the database instead of refusing it for ever.
     */
    @Test fun aCreationThatDidNotCommitIsCreatedAgainOnTheNextOpen() {
        val target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        SQLiteDatabase.openOrCreateDatabase(target, null).use { db ->
            assertEquals(0, db.version)
            assertEquals("android_metadata", scalar(db, "SELECT group_concat(name) FROM sqlite_master"))
            // The exact shape the startup check passes over, as this Android writes it.
            assertEquals(ANDROID_LOCALE_TABLE_SQL, scalar(db, "SELECT sql FROM sqlite_master WHERE name='android_metadata'"))
        }

        EntityCatalogStore(context).use { assertEquals(EntityCatalogSchema.CURRENT_VERSION, it.writableDatabase.version) }
    }

    /** A version-zero file whose locale table has any other shape may hold data, so it is refused and kept, not created over. */
    @Test fun aVersionZeroFileWithADifferentLocaleTableIsRefusedAndKept() {
        val target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        SQLiteDatabase.openDatabase(
            target.path, null, SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ).use { db ->
            db.execSQL("CREATE TABLE android_metadata (locale TEXT, owner_data TEXT)")
            db.execSQL("INSERT INTO android_metadata(locale, owner_data) VALUES('en_GB', 'kept')")
            assertEquals(0, db.version)
        }

        val refusal = try {
            EntityCatalogStore(context).use { it.writableDatabase }
            throw AssertionError("a version-zero file holding data was created over")
        } catch (expected: DatabaseCompatibilityException) {
            expected
        }
        assertEquals(DatabaseCompatibilityRefusal.PRIMARY_BELOW_MINIMUM, refusal.refusal)
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { kept ->
            assertEquals("kept", scalar(kept, "SELECT owner_data FROM android_metadata"))
        }
    }

    @Test fun aDatabaseOfVersion1OpensWithEverythingInItAndNeedsNoCopy() {
        HistoricalCatalogFixture.create(context).use { db ->
            db.execSQL("INSERT INTO dashboard(instance,path,status,last_sync_at) VALUES('fixture','home','synced',101)")
            db.execSQL("INSERT INTO dashboard_ignored_issue VALUES('fixture','home','ignored-warning',102)")
            db.execSQL("INSERT INTO entity(instance,entity_id,first_seen_at,last_seen_at) VALUES('fixture','sensor.room',103,104)")
            db.execSQL("INSERT INTO dashboard_entity(instance,path,entity_id,pinned) VALUES('fixture','home','sensor.room',1)")
            db.execSQL("INSERT INTO app_state_revision(committed_at,namespace,source) VALUES(1700000000000,'config','fixture')")
            db.execSQL(
                "INSERT INTO app_state(namespace,state_key,value_type,value_text,updated_at,revision) VALUES" +
                    "('config','ha_url','string','https://ha.example.test',1700000000000,1)," +
                    "('config','config_schema','int','17',1700000000000,1)",
            )
        }

        EntityCatalogStore(context).use { store ->
            val db = store.writableDatabase
            assertEquals(EntityCatalogSchema.CURRENT_VERSION, db.version)
            assertEquals("https://ha.example.test", scalar(db, "SELECT value_text FROM app_state WHERE namespace='config' AND state_key='ha_url'"))
            assertEquals("17", scalar(db, "SELECT value_text FROM app_state WHERE namespace='config' AND state_key='config_schema'"))
            assertEquals("101", scalar(db, "SELECT last_sync_at FROM dashboard WHERE instance='fixture' AND path='home'"))
            assertEquals("102", scalar(db, "SELECT ignored_at FROM dashboard_ignored_issue WHERE fingerprint='ignored-warning'"))
            assertEquals("103,104", scalar(db, "SELECT first_seen_at||','||last_seen_at FROM entity WHERE entity_id='sensor.room'"))
            assertEquals("1", scalar(db, "SELECT pinned FROM dashboard_entity WHERE entity_id='sensor.room'"))
        }
        assertFalse(preMigrationBackupFile(context.getDatabasePath(EntityCatalogStore.DATABASE_NAME), 14).exists())
    }

    @Test fun newerDatabaseRestoresStandaloneCurrentSnapshotWithoutCanonicalSidecars() {
        val target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        EntityCatalogStore(context).use { store ->
            store.writableDatabase.execSQL("CREATE TABLE guard_restore_marker(value TEXT NOT NULL)")
            store.writableDatabase.execSQL("INSERT INTO guard_restore_marker(value) VALUES('baseline')")
        }
        assertWalHeader(target)
        assertStandalone(target)

        val premigration = preMigrationBackupFile(target, EntityCatalogSchema.CURRENT_VERSION)
        target.copyTo(premigration, overwrite = true)
        assertWalHeader(premigration)
        assertStandalone(premigration)

        leaveNewerDatabase(target, EntityCatalogSchema.CURRENT_VERSION + 1)
        assertWalHeader(target)

        EntityCatalogStore(context).use { store ->
            val restored = store.writableDatabase
            assertTrue(restored.isWriteAheadLoggingEnabled)
            val wal = java.io.File(target.path + "-wal")
            assertTrue("the owned open must retain its WAL sidecar", wal.isFile)
            assertEquals(0L, wal.length())
            assertTrue(java.io.File(target.path + "-shm").isFile)
            assertEquals(EntityCatalogSchema.CURRENT_VERSION, restored.version)
            assertEquals("baseline", scalar(restored, "SELECT value FROM guard_restore_marker"))
            assertFalse(tableExists(restored, "db_compatibility_canary_v15"))
            assertFalse(
                "ordinary restore receipt must be consumed during the successful owned open",
                java.io.File(target.parentFile, ".${target.name}.restore.v1").exists(),
            )
        }

        assertWalHeader(target)
        assertStandalone(target)
        assertTrue(
            "the newer primary must remain recoverable",
            supersededFile(target, EntityCatalogSchema.CURRENT_VERSION + 1).isFile,
        )
    }

    /** An owner who tries two newer releases and goes back each time still has an app that starts. */
    @Test fun aSecondRollbackFromAnotherVersionStartsAndKeepsOnlyTheNewestCopy() {
        val target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        EntityCatalogStore(context).use { store ->
            store.writableDatabase.execSQL("CREATE TABLE rollback_marker(value TEXT NOT NULL)")
            store.writableDatabase.execSQL("INSERT INTO rollback_marker(value) VALUES('kept')")
        }
        target.copyTo(preMigrationBackupFile(target, EntityCatalogSchema.CURRENT_VERSION))

        for (newer in listOf(EntityCatalogSchema.CURRENT_VERSION + 1, EntityCatalogSchema.CURRENT_VERSION + 2)) {
            leaveNewerDatabase(target, newer)
            EntityCatalogStore(context).use { store ->
                assertEquals(EntityCatalogSchema.CURRENT_VERSION, store.writableDatabase.version)
                assertEquals("kept", scalar(store.writableDatabase, "SELECT value FROM rollback_marker"))
            }
            assertEquals(
                listOf(supersededFile(target, newer).name),
                target.parentFile!!.list()!!.filter { ".superseded" in it && !it.startsWith(".") },
            )
        }
    }

    private fun legacyDatabase(version: Int): SQLiteDatabase {
        context.deleteDatabase(EntityCatalogStore.DATABASE_NAME)
        return context.openOrCreateDatabase(EntityCatalogStore.DATABASE_NAME, Context.MODE_PRIVATE, null).also { it.version = version }
    }

    /** What a newer release leaves behind: the live database at its version, with a table this build does not know. */
    private fun leaveNewerDatabase(target: java.io.File, version: Int) = SQLiteDatabase.openDatabase(
        target.path,
        null,
        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS or
            SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
    ).use { future ->
        future.execSQL("CREATE TABLE db_compatibility_canary_v15(value TEXT NOT NULL)")
        future.execSQL("INSERT INTO db_compatibility_canary_v15(value) VALUES('future')")
        future.version = version
    }

    private fun scalar(db: SQLiteDatabase, sql: String): String? =
        db.rawQuery(sql, emptyArray()).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean =
        scalar(db, "SELECT name FROM sqlite_master WHERE type='table' AND name='$table'") == table

    private fun assertWalHeader(database: java.io.File) {
        val header = database.inputStream().use { input -> ByteArray(20).also { assertEquals(20, input.read(it)) } }
        assertEquals("SQLite read version must remain WAL", 2, header[18].toInt())
        assertEquals("SQLite write version must remain WAL", 2, header[19].toInt())
    }

    private fun assertStandalone(database: java.io.File) {
        listOf("-wal", "-shm", "-journal", ".tmp").forEach { suffix ->
            assertFalse("database must be standalone: $suffix", java.io.File(database.path + suffix).exists())
        }
    }

    private fun clean() = HistoricalCatalogFixture.clean(context)
}
