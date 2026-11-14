package io.panelassistant.android.dashboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android SQLite/CursorWindow and store entry point. Runtime execution is a separate receipt. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class EntityCatalogEvidenceStoreTest {
    private val context = HistoricalCatalogFixture.isolatedContext(ApplicationProvider.getApplicationContext<Context>(), "catalog-evidence")
    @Before fun before() = HistoricalCatalogFixture.clean(context)
    @After fun after() = HistoricalCatalogFixture.clean(context)

    @Test fun coldDiagnosticDoesNotCreateOrOpenTheCatalogDatabase() {
        val path = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        assertFalse(path.exists())
        EntityCatalogStore(context).use { store ->
            val receipt = JSONObject(store.evidenceJson("instance", "home"))
            assertFalse(receipt.getBoolean("available"))
            assertEquals("database_unopened", receipt.getString("reason"))
            assertFalse("diagnostic must not create or migrate the database", path.exists())
        }
        assertFalse(path.exists())
    }

    @Test fun realStoreReturnsOneCompleteWindowIncludingOrphansAndSuppressesOversizedSource() {
        EntityCatalogStore(context).use { store ->
            val db = store.writableDatabase
            val source = "{\"views\":[],\"padding\":\"" + "x".repeat(100_000) + "\"}"
            db.execSQL("INSERT INTO dashboard(instance,path,config_json,config_hash,analyzer_policy_version,sync_generation,last_sync_at) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>("instance", "home", source, DashboardConfigurationLint.revision(source), 7, 9, 123))
            db.beginTransaction()
            try {
                repeat(2000) { id -> db.execSQL("INSERT INTO dashboard_entity(instance,path,entity_id,referenced_by_config) VALUES(?,?,?,1)", arrayOf<Any>("instance", "home", "sensor.e" + id.toString().padStart(4, '0'))) }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val receipt = JSONObject(store.evidenceJson("instance", "home"))
            assertTrue(receipt.toString(), receipt.getBoolean("available"))
            assertEquals(source, receipt.getString("source_json"))
            assertEquals(DashboardConfigurationLint.revision(source), receipt.getJSONObject("native_config_hash").getString("value"))
            assertEquals(16, receipt.getJSONObject("native_config_hash").getString("value").length)
            assertEquals(64, receipt.getString("source_utf8_sha256").length)
            assertEquals(64, receipt.getJSONObject("cohort").getString("sha256").length)
            assertEquals(2000, receipt.getJSONArray("static_ids").length())
            assertEquals("sensor.e0000", receipt.getJSONArray("static_ids").getString(0))
            assertEquals("sensor.e1999", receipt.getJSONArray("static_ids").getString(1999))
            db.rawQuery(EntityCatalogEvidence.SQL, EntityCatalogEvidence.selectionArgs("instance", "home")).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertFalse("evidence is one row", cursor.moveToNext())
            }
            db.execSQL("UPDATE dashboard SET config_json=?", arrayOf<Any>("x".repeat(128 * 1024 + 1)))
            db.rawQuery(EntityCatalogEvidence.SQL, EntityCatalogEvidence.selectionArgs("instance", "home")).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(cursor.getColumnIndexOrThrow("source_hex")))
                assertTrue(cursor.isNull(cursor.getColumnIndexOrThrow("ids_hex")))
            }
            assertFalse(JSONObject(store.evidenceJson("instance", "home")).getBoolean("available"))
        }
    }
}
