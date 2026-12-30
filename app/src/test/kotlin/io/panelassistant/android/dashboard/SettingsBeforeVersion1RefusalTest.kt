package io.panelassistant.android.dashboard

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.panelassistant.android.PreDatabaseSettings
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SQLite does not run here, so the copy that versions before 1.0 kept in XML decides, as it does for a database
 * that cannot be read. The real database is covered on a device, in SettingsBeforeVersion1Test.
 */
class SettingsBeforeVersion1RefusalTest {
    private val directory = scratchDirectory("before-version-1").toFile()

    @After fun clean() {
        directory.deleteRecursively()
        EntityCatalogStorePreOpen.clearedToOpen.clear()
    }

    @Test fun `settings from before version 1_0 are refused before any file is repaired or replaced`() {
        val panel = Panel(directory, mapOf(SettingsRegistry.SCHEMA_KEY to 14, "ha_url" to "https://ha.example.test"))
        File(directory, EntityCatalogStore.DATABASE_NAME).writeText("a database this test cannot open")
        val copy = ConfigVault.Export(listOf(ConfigVault.StateRow("config", "ha_url", "string", "https://ha.example.test", 1L)), emptyMap())
        checkNotNull(ConfigVault.write(File(directory, ConfigVault.VAULT_DIRECTORY), copy, 1_000))
        val before = files()

        assertTrue(SettingsBeforeVersion1.present(panel))
        repeat(2) { assertThrows(SettingsBeforeVersion1.Refused::class.java) { EntityCatalogStorePreOpen.reconcileSchema(panel) } }

        assertEquals(before, files())
        assertEquals(14, panel.copied.values[SettingsRegistry.SCHEMA_KEY])
    }

    @Test fun `a new panel and one on version 1_0 are not refused`() {
        for (copied in listOf(emptyMap(), mapOf("ui_language" to "de"), mapOf(SettingsRegistry.SCHEMA_KEY to 15))) {
            assertFalse("$copied", SettingsBeforeVersion1.present(Panel(directory, copied)))
        }
    }

    private fun files() = directory.walk().filter { it.isFile }.associate { it.path to it.readBytes().toList() }

    private class Panel(private val directory: File, copied: Map<String, Any>) : ContextWrapper(null) {
        val copied = fakePreferences(copied)
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = directory
        override fun getNoBackupFilesDir(): File = directory
        override fun getDatabasePath(name: String): File = File(directory, name)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == PreDatabaseSettings.FILE) { "unexpected preference file $name" }
            return copied.instance
        }
    }
}
