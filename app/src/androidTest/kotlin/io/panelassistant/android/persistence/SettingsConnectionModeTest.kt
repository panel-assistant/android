package io.panelassistant.android.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.use
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A saved setting is on storage when the save answers, on every Android version, so a power cut cannot take it back. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class SettingsConnectionModeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val namespace = "settings-connection-mode-test"

    @Test fun aSettingsConnectionSyncsEverySaveAfterAReaderWasOpened() {
        EntityCatalogStore(context, savesSettings = true).use { helper ->
            val state = SqliteStatePreferences(helper, namespace)
            helper.readableDatabase.rawQuery("SELECT 1 FROM app_state", null).use { reader ->
                reader.moveToFirst()
                assertTrue(state.edit().putInt("level", 1).commit())
                assertEquals(SYNCHRONOUS_FULL, writerMode(helper))
            }
            assertTrue(state.edit().clear().commit())
        }
    }

    @Test fun itStillDoesAfterTheDatabaseIsClosedAndOpenedAgain() {
        EntityCatalogStore(context, savesSettings = true).use { helper ->
            assertEquals(SYNCHRONOUS_FULL, writerMode(helper))
            helper.close()
            assertEquals(SYNCHRONOUS_FULL, writerMode(helper))
        }
    }

    @Test fun theAppSavesItsSettingsThroughSuchAConnection() {
        val state = AppState.preferences(context, namespace)
        assertTrue(state.edit().putInt("level", 1).commit())
        val processes = AppState::class.java.getDeclaredField("processes").apply { isAccessible = true }
            .get(AppState) as AtomicFactoryCache<*, *>
        // Other tests leave processes of their own behind, whose databases are gone.
        val process = checkNotNull(processes.snapshot()[context.packageName])
        val helper = process.javaClass.getDeclaredField("helper").apply { isAccessible = true }.get(process)
        assertEquals(SYNCHRONOUS_FULL, writerMode(helper as EntityCatalogStore))
        assertTrue(state.edit().clear().commit())
    }

    /** Read inside a transaction, which holds the connection that writes; every other connection has a mode of its own. */
    private fun writerMode(helper: EntityCatalogStore): Int {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            return db.rawQuery("PRAGMA synchronous", null).use { check(it.moveToFirst()); it.getInt(0) }
        } finally {
            db.endTransaction()
        }
    }

    private companion object {
        const val SYNCHRONOUS_FULL = 2
    }
}
