package io.panelassistant.android.dashboard

import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.testsupport.PowerCut
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which rows of a damaged database may fill the new one, when an older copy of the settings is there too. */
class DamagedSettingsTest {
    private val directory = scratchDirectory("damaged-settings").toFile()
    private val url = row("config", "ha_url", "https://ha.example.test")
    private val older = row("config", "ha_url", "https://older.example.test")

    @After fun clean() {
        directory.deleteRecursively()
    }

    @Test fun `every lasting setting fills the new database and what must start clean does not`() {
        val lasting = listOf(url, row("config", "volume", "7", "int"), row("wifi-stability", "outages", "2", "int"))
        val clean = listOf("startup-recovery", "live-setting-journal", "auto-brightness-runtime").map { row(it, "key", "old") }
        vault(older)
        assertTrue(save(lasting + clean))
        assertEquals(lasting.toSet(), vaulted()?.toSet())
    }

    /** One value that does not parse stops the panel from reading its whole group. */
    @Test fun `a value that cannot be used refuses all of them`() {
        vault(older)
        assertFalse(save(listOf(url, row("config", "volume", "7\u0000", "int"))))
        assertFalse(save(listOf(url, row("config", "volume", "7", "inu"))))
        assertEquals(listOf(older), vaulted())
    }

    /** A panel damaged again before it was set up must not hide the settings it had. */
    @Test fun `settings without a Home Assistant do not replace an older copy`() {
        val unconnected = listOf(row("config", "panel_id", "new"), row("config", "ha_url", " "))
        vault(older)
        assertFalse(save(unconnected))
        assertEquals(listOf(older), vaulted())
    }

    @Test fun `settings without a Home Assistant are used when there is nothing else`() {
        val unconnected = listOf(row("config", "panel_id", "new"))
        assertTrue(save(unconnected))
        assertEquals(unconnected, vaulted())
        assertFalse("no rows at all", save(emptyList()))
    }

    @Test fun `imported profiles are carried and the last copy stands in for unreadable ones`() {
        val profile = File(directory, "device-profiles/imported/custom/aa.yaml")
        assertTrue(profile.parentFile!!.mkdirs())
        profile.writeText("id: custom")
        assertTrue(save(listOf(url)))
        assertEquals(mapOf("custom/aa.yaml" to "id: custom"), newest()?.profiles)

        val imported = File(directory, "device-profiles/imported")
        assertTrue(imported.deleteRecursively())
        imported.writeText("not a directory")
        assertTrue(save(listOf(url)))
        assertEquals(mapOf("custom/aa.yaml" to "id: custom"), newest()?.profiles)
    }

    @Test fun `a copy the storage refuses stops the start instead of using older settings`() {
        val writer = PowerCut(prepare = { vault(older, it) }) { root, files ->
            EntityCatalogStorePreOpen.saveDamagedSettings(root, listOf(url), 2_000, files)
        }
        var refused = 0
        writer.whenEveryStepIsRefused { next ->
            next.returned!!.onSuccess { assertTrue(it); assertEquals(listOf(url), vaulted(next.root)) }.onFailure { refused++ }
        }
        assertTrue("$refused", refused > 0)
        writer.afterEveryStep { next ->
            assertTrue(vaulted(next.root) in if (next.returned == null) listOf(listOf(older), listOf(url)) else listOf(listOf(url)))
        }
    }

    private fun row(namespace: String, key: String, value: String, type: String = "string") =
        ConfigVault.StateRow(namespace, key, type, value, 1L)

    private fun save(rows: List<ConfigVault.StateRow>) = EntityCatalogStorePreOpen.saveDamagedSettings(directory, rows, 2_000)

    private fun vault(row: ConfigVault.StateRow, root: File = directory) =
        checkNotNull(ConfigVault.write(File(root, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(listOf(row), emptyMap()), 1_000))

    private fun newest(root: File = directory) = ConfigVault.newestValid(File(root, ConfigVault.VAULT_DIRECTORY))

    private fun vaulted(root: File = directory) = newest(root)?.rows
}
