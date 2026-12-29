package io.panelassistant.android.dashboard

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.Config
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.PreDatabaseSettings
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.SqliteStatePreferences
import java.io.File
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A panel that never ran version 1.0 is refused, on real SQLite, with every file of its settings as it was. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class SettingsBeforeVersion1Test {
    private val suite = "before-version-1-${System.nanoTime()}"
    private val application = ApplicationProvider.getApplicationContext<Context>()
    private val context: Context = object : ContextWrapper(HistoricalCatalogFixture.isolatedContext(application, suite)) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName() = "${baseContext.packageName}.$suite"
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            application.getSharedPreferences("$suite-$name", mode)
    }
    private val database get() = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
    private val preferences = File(application.dataDir, "shared_prefs")

    @After fun clean() {
        File(application.filesDir, "catalog-instrumentation/$suite").deleteRecursively()
        preferences.listFiles().orEmpty().filter { it.name.startsWith(suite) }.forEach { it.delete() }
    }

    @Test fun everyWayInIsRefusedAndNothingChanges() {
        panelOn(schema = 14, copiedSchema = 14)
        assertRefusedUnchanged()
    }

    /** Repairing the file would move it aside and fill a new one. */
    @Test fun aDamagedDatabaseIsRefusedByTheCopyOfItsSettings() {
        panelOn(schema = 14, copiedSchema = 14)
        RandomAccessFile(database, "rw").use { it.write(ByteArray(100)) }
        assertRefusedUnchanged()
    }

    /** The first start fails, and leaves what the next one needs to say why. */
    @Test fun withoutTheCopyTheNextStartIsToldAndTheSettingsStay() {
        panelOn(schema = 14, copiedSchema = null)
        assertFalse(SettingsBeforeVersion1.present(context))
        val stored = database.readBytes().toList()
        assertThrows(SettingsBeforeVersion1.Refused::class.java) { Config(context) }
        assertEquals(stored, database.readBytes().toList())
        assertRefusedUnchanged()
    }

    @Test fun aPanelOnVersion1OpensEvenBesideAnOldCopy() {
        for (schema in listOf(15, 17, 19)) {
            panelOn(schema, copiedSchema = 14)
            assertFalse(SettingsBeforeVersion1.present(context))
            EntityCatalogStore(context).use { store ->
                assertEquals(ADDRESS, SqliteStatePreferences(store, PreDatabaseSettings.NAMESPACE).getString("ha_url", null))
            }
        }
    }

    @Test fun aNewPanelOpens() {
        assertFalse(SettingsBeforeVersion1.present(context))
        EntityCatalogStore(context).use { assertTrue(SqliteStatePreferences(it, PreDatabaseSettings.NAMESPACE).all.isEmpty()) }
    }

    /** A panel whose newest saved copy is from before 1.0 gets a current one, and keeps a current one as it is. */
    @Test fun aSavedCopyFromBeforeVersion1IsReplaced() {
        panelOn(schema = 19, copiedSchema = null)
        val vault = File(context.filesDir, ConfigVault.VAULT_DIRECTORY)
        val old = ConfigVault.StateRow(PreDatabaseSettings.NAMESPACE, SettingsRegistry.SCHEMA_KEY, "int", "14", 1L)
        ConfigVault.write(vault, ConfigVault.Export(listOf(old), emptyMap()), 2_000)
        EntityCatalogStorePreOpen.replaceCopyFromBeforeVersion1(context)
        assertEquals(ADDRESS, ConfigVault.newest(vault)?.rows?.single { it.key == "ha_url" }?.valueText)

        val copies = vault.list().orEmpty().toSet()
        EntityCatalogStorePreOpen.replaceCopyFromBeforeVersion1(context)
        assertEquals(copies, vault.list().orEmpty().toSet())
    }

    private fun assertRefusedUnchanged() {
        val before = files()
        assertTrue(SettingsBeforeVersion1.present(context))
        repeat(2) {
            assertThrows(SettingsBeforeVersion1.Refused::class.java) { Config(context) }
            assertThrows(SettingsBeforeVersion1.Refused::class.java) { EntityCatalogStore(context) }
        }
        assertEquals(before, files())
    }

    /** What a panel holds: its database, the copy of its settings that 0.9 kept in XML, and a saved copy. */
    private fun panelOn(schema: Int, copiedSchema: Int?) {
        EntityCatalogStorePreOpen.clearedToOpen.clear()
        EntityCatalogStore(context).use { store ->
            assertTrue(SqliteStatePreferences(store, PreDatabaseSettings.NAMESPACE).edit()
                .putString("ha_url", ADDRESS).putInt(SettingsRegistry.SCHEMA_KEY, schema).commit())
            store.truncateWal()
        }
        val copy = context.getSharedPreferences(PreDatabaseSettings.FILE, Context.MODE_PRIVATE).edit().clear()
        if (copiedSchema != null) copy.putString("ha_url", ADDRESS).putInt(SettingsRegistry.SCHEMA_KEY, copiedSchema)
        assertTrue(copy.commit())
        assertTrue(context.getSharedPreferences("ha-paneld-controller-state", Context.MODE_PRIVATE).edit().putInt("kept", 1).commit())
        val row = ConfigVault.StateRow(PreDatabaseSettings.NAMESPACE, "ha_url", "string", ADDRESS, 1L)
        ConfigVault.write(File(context.filesDir, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(listOf(row), emptyMap()), 1_000)
        EntityCatalogStorePreOpen.clearedToOpen.clear()
    }

    /** SQLite may leave an empty log and its index beside a database it only read. */
    private fun files(): Map<String, List<Byte>> {
        val own = File(application.filesDir, "catalog-instrumentation/$suite").walk() + database.parentFile!!.walk()
        val xml = preferences.listFiles().orEmpty().filter { it.name.startsWith(suite) }
        return (own + xml).filter { it.isFile && !it.name.endsWith("-shm") && !(it.name.endsWith("-wal") && it.length() == 0L) }
            .associate { it.path to it.readBytes().toList() }
    }

    private companion object {
        const val ADDRESS = "https://ha.example.test"
    }
}
