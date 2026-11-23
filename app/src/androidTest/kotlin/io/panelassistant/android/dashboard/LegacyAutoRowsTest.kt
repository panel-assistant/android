package io.panelassistant.android.dashboard

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class LegacyAutoRowsTest {
    private val context = HistoricalCatalogFixture.isolatedContext(ApplicationProvider.getApplicationContext<Context>(), "legacy-auto")
    private val source = """{"views":[{"title":"Upstairs"}]}"""
    private val filter = "sensor.alpha\nsensor.beta"
    private val route = """{"owner":"test-account","entry_id":"entry"}"""

    @Before fun before() = HistoricalCatalogFixture.clean(context)
    @After fun after() = HistoricalCatalogFixture.clean(context)

    private fun ready(db: SQLiteDatabase) =
        verifyLegacyAutoRows(db, "url-key", "uuid-key", "/upstairs", route, filter)

    private fun fixture(run: (SQLiteDatabase) -> Unit) {
        EntityCatalogStore(context).use { store ->
            val db = store.writableDatabase
            db.execSQL("INSERT INTO app_state_revision(committed_at,namespace,source) VALUES(1,'config','test')")
            for ((key, value, time) in listOf(
                Triple("device_local_ha_connection_routes", route, 10),
                Triple("dashboard_entity_filter_ids", filter, 30),
            )) {
                db.execSQL(
                    "INSERT INTO app_state(namespace,state_key,value_type,value_text,updated_at,revision) " +
                        "VALUES('config',?,'string',?,?,(SELECT max(revision) FROM app_state_revision))",
                    arrayOf<Any>(key, value, time),
                )
            }
            for (instance in listOf("uuid-key", "url-key")) {
                db.execSQL(
                    "INSERT INTO dashboard(instance,path,config_json,config_hash,status,sync_generation,last_sync_at,analyzer_policy_version) " +
                        "VALUES(?,'/upstairs',?,?,'active',1,20,?)",
                    arrayOf<Any>(instance, source, DashboardConfigurationLint.revision(source), DashboardConfigurationLint.ANALYZER_POLICY_VERSION),
                )
            }
            db.execSQL("INSERT INTO dashboard_entity(instance,path,entity_id,pinned) VALUES('uuid-key','/upstairs','sensor.alpha',1)")
            db.execSQL("INSERT INTO dashboard_ignored_issue VALUES('uuid-key','/upstairs','keep',17)")
            assertTrue("existing stable manual rows may be preserved", ready(db))
            run(db)
        }
    }

    @Test fun exactRouteFilterAndChronologyAreRequired() = fixture { db ->
        assertFalse(verifyLegacyAutoRows(db, "url-key", "uuid-key", "/upstairs", "$route ", filter))
        assertFalse(verifyLegacyAutoRows(db, "url-key", "uuid-key", "/upstairs", route, "sensor.beta"))
        db.execSQL("UPDATE app_state SET updated_at=20 WHERE state_key='device_local_ha_connection_routes'")
        assertFalse("route first recorded at the sync cannot prove the original account", ready(db))
        db.execSQL("UPDATE app_state SET updated_at=10 WHERE state_key='device_local_ha_connection_routes'")
        db.execSQL("UPDATE app_state SET updated_at=19 WHERE state_key='dashboard_entity_filter_ids'")
        assertFalse("selection predating the bound source", ready(db))
    }

    @Test fun sourcesMustBeCompleteCurrentAndByteEqual() = fixture { db ->
        for (change in listOf(
            "status='error'", "error='unavailable'", "last_sync_at=0", "sync_generation=0",
            "analyzer_policy_version=0", "config_hash='1234567890abcdef'", "config_json=config_json||' '",
        )) {
            db.beginTransaction()
            try {
                db.execSQL("UPDATE dashboard SET $change WHERE instance='uuid-key'")
                assertFalse(change, ready(db))
            } finally { db.endTransaction() }
        }
        // JSONTokener accepts bare keys, but stored malformed spelling cannot prove a source.
        db.execSQL("UPDATE dashboard SET config_json='{views:[{title:\"Upstairs\"}]}'")
        assertFalse(ready(db))
        db.execSQL("UPDATE dashboard SET config_json=' { } ',config_hash=?", arrayOf<Any>(DashboardConfigurationLint.revision("{}")))
        assertFalse(ready(db))
    }

    @Test fun historicalManualAndIgnoredFactsOnOtherLegacyPathsPreventRebinding() = fixture { db ->
        for (flag in listOf("pinned", "excluded")) {
            db.execSQL("INSERT INTO dashboard_entity(instance,path,entity_id,$flag) VALUES('url-key','/older','sensor.orphan',1)")
            assertFalse(flag, ready(db))
            db.execSQL("DELETE FROM dashboard_entity WHERE instance='url-key'")
        }
        db.execSQL("INSERT INTO dashboard(instance,path) VALUES('url-key','/older')")
        db.execSQL("INSERT INTO dashboard_ignored_issue VALUES('url-key','/older','retain',19)")
        assertFalse(ready(db))
    }
}
