package io.panelassistant.android.dashboard

import android.database.CursorWindowAllocationException
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOutOfMemoryException
import android.database.sqlite.SQLiteTableLockedException
import io.panelassistant.android.dashboard.EntityCatalogStorePreOpen.DamagedSettings
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.SettingsInMemory
import io.panelassistant.android.testsupport.PowerCut
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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

    /** 0.9.11 and older stored at most schema 14. */
    @Test fun `a copy from before version 1_0 fills no new database and adds nothing to a damaged one`() {
        val schema = row("config", "config_schema", "14", "int")
        vault(listOf(older, schema))
        assertEquals(null, vaulted())
        assertTrue(save(listOf(row("config", "panel_id", "new")), lost = setOf("config" to "ha_url")))
        assertEquals(listOf(row("config", "panel_id", "new")), vaulted())
    }

    @Test fun `a copy from version 1_0 or of unknown age fills a new database`() {
        for (schema in listOf(listOf(row("config", "config_schema", "17", "int")), emptyList())) {
            vault(schema + older)
            assertEquals((schema + older).toSet(), vaulted()?.toSet())
        }
    }

    /** One value that does not parse stops the panel from reading its whole group. */
    @Test fun `a value that cannot be used costs only that setting`() {
        vault(older)
        assertTrue(save(listOf(url, row("config", "volume", "7\u0000", "int"), row("wifi-stability", "outages", "7", "inu"))))
        assertEquals(listOf(url), vaulted())
    }

    @Test fun `a lost or unusable setting takes its older value`() {
        val volume = row("config", "volume", "5", "int")
        val removed = row("config", "removed since", "old")
        val journal = row("live-setting-journal", "key", "old")
        checkNotNull(ConfigVault.write(File(directory, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(listOf(older, volume, removed, journal), emptyMap()), 1_000))
        val name = row("config", "panel_id", "new")
        val lost = setOf("config" to "volume", "config" to "never copied", "live-setting-journal" to "key")
        val garbledUrl = row("config", "ha_url", "x", "no such type")
        assertTrue(EntityCatalogStorePreOpen.saveDamagedSettings(directory, listOf(name, garbledUrl), 2_000, lost = lost))
        assertEquals(setOf(name, volume, older), vaulted()?.toSet())
        assertFalse("nothing but older values", EntityCatalogStorePreOpen.saveDamagedSettings(directory, emptyList(), 3_000, lost = lost + ("config" to "ha_url")))
    }

    /** An upgrade copies every row, also a command that the owner has replaced since. */
    @Test fun `a new database takes nothing from any copy that must start clean`() {
        val clean = listOf("startup-recovery", "live-setting-journal", "auto-brightness-runtime").map { row(it, "key", "old") }
        checkNotNull(ConfigVault.write(File(directory, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(clean + url, mapOf("a.yaml" to "id: a")), 1_000))
        for (copied in listOf(false, true)) {
            assertEquals(ConfigVault.Export(listOf(url), mapOf("a.yaml" to "id: a")), EntityCatalogStorePreOpen.settingsForNewDatabase(directory, copied))
        }
    }

    @Test fun `an unreadable copy of a damaged database is never replaced by older settings`() {
        assertEquals("a new panel", null, EntityCatalogStorePreOpen.settingsForNewDatabase(directory, copied = false))
        vault(older)
        assertTrue(save(listOf(url)))
        ConfigVault.generations(File(directory, ConfigVault.VAULT_DIRECTORY)).first().writeText("damaged")
        assertThrows(IOException::class.java) { EntityCatalogStorePreOpen.settingsForNewDatabase(directory, copied = true) }
        assertEquals(listOf(older), EntityCatalogStorePreOpen.settingsForNewDatabase(directory, copied = false)?.rows)
    }

    /** Settings copied without their older values would become the newest copy, and those values would be lost. */
    @Test fun `an older copy that cannot be read just now stops the start instead of being left out`() {
        vault(older)
        val copy = ConfigVault.generations(File(directory, ConfigVault.VAULT_DIRECTORY)).single()
        val bytes = copy.readBytes()
        RandomAccessFile(copy, "rw").use { it.setLength(3L shl 30) }
        val volume = row("config", "volume", "5", "int")
        fun copyWithoutUrl() = EntityCatalogStorePreOpen.saveDamagedSettings(directory, listOf(volume), 2_000, lost = setOf("config" to "ha_url"))
        assertThrows(ConfigVault.NotReadableNow::class.java) { copyWithoutUrl() }
        assertThrows(ConfigVault.NotReadableNow::class.java) { EntityCatalogStorePreOpen.settingsForNewDatabase(directory, copied = false) }
        copy.writeBytes(bytes)
        assertTrue(copyWithoutUrl())
        assertEquals(setOf(volume, older), vaulted()?.toSet())
    }

    /** The index that names the lost settings can be damaged too. */
    @Test fun `every setting that was not read takes its older value when nobody knows which are lost`() {
        val volume = row("config", "volume", "5", "int")
        checkNotNull(ConfigVault.write(File(directory, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(listOf(older, volume), emptyMap()), 1_000))
        assertTrue(EntityCatalogStorePreOpen.saveDamagedSettings(directory, listOf(url), 2_000, lost = null))
        assertEquals(setOf(url, volume), vaulted()?.toSet())
    }

    /** Damage makes saves fail, so the file still holds what the owner has changed or removed since. */
    @Test fun `settings held in memory win over the file and what the app removed stays removed`() {
        val changed = row("config", "ha_url", "https://new.example.test")
        val memory = SettingsInMemory(listOf(changed), removed = setOf("config" to "token", "emptied" to "only"))
        // The app never saw the name, because a damaged index hid it. Nobody removed it.
        val name = row("config", "name", "only in the file")
        val notLoaded = row("wifi-stability", "outages", "file")
        val file = listOf(older, row("config", "token", "signed out"), row("emptied", "only", "old"), name, notLoaded)
        vault(row("config", "token", "signed out"))
        // The second time is a start that repeats a copy whose end was cut off.
        repeat(2) {
            assertTrue(EntityCatalogStorePreOpen.saveDamagedSettings(directory, file, 2_000L + it, lost = setOf("config" to "token"), memory = memory))
            assertEquals(setOf(changed, name, notLoaded), vaulted()?.toSet())
        }
    }

    @Test fun `memory stands in for a file that gives nothing`() {
        val volume = row("config", "volume", "5", "int")
        val removedLongAgo = row("config", "token", "signed out last week")
        val notLoaded = row("wifi-stability", "outages", "older copy")
        checkNotNull(ConfigVault.write(File(directory, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(listOf(older, removedLongAgo, notLoaded), emptyMap()), 1_000))
        assertTrue(
            EntityCatalogStorePreOpen.saveSettingsOf(File(directory, "damaged"), directory, Long.MAX_VALUE, SettingsInMemory(listOf(url, volume))) { _, _ ->
                throw SQLiteDatabaseCorruptException()
            },
        )
        assertEquals(setOf(url, volume, notLoaded), vaulted()?.toSet())
    }

    /** What a save leaves when a damaged index hides the row it should replace. */
    @Test fun `the later of two rows for one setting is used`() {
        assertTrue(save(listOf(url, row("config", "volume", "5", "int"), row("config", "volume", "7", "int"))))
        assertEquals(setOf(url, row("config", "volume", "7", "int")), vaulted()?.toSet())
    }

    /** The app stores a cleared address as an empty setting. */
    @Test fun `an owner who cleared the address of Home Assistant keeps the current settings`() {
        val current = listOf(row("config", "ha_url", ""), row("config", "volume", "5", "int"))
        checkNotNull(ConfigVault.write(File(directory, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(listOf(older, row("config", "volume", "9", "int")), emptyMap()), 1_000))
        assertTrue(EntityCatalogStorePreOpen.saveDamagedSettings(directory, current, 2_000, memory = SettingsInMemory(current)))
        assertEquals(current.toSet(), vaulted()?.toSet())
    }

    @Test fun `an owner who removed the address of Home Assistant does not get the older one back`() {
        val name = row("config", "panel_id", "new")
        vault(older)
        val memory = SettingsInMemory(listOf(name), removed = setOf("config" to "ha_url"))
        assertTrue(EntityCatalogStorePreOpen.saveDamagedSettings(directory, listOf(older), 2_000, memory = memory))
        assertEquals(listOf(name), vaulted())
    }

    /** That app read the damaged database, which may lack what the earlier one could not save. */
    @Test fun `a later process adds only what it changed to an earlier copy of the memory`() {
        val earlier = SettingsInMemory(listOf(url, row("config", "volume", "5")), removed = setOf("config" to "token", "config" to "name"))
        val read = listOf(older, row("config", "volume", "7"), row("config", "token", "old"), row("config", "name", "set again"), row("config", "seen", "now"))
        val changed = setOf("config" to "volume", "config" to "name", "config" to "gone")
        val now = SettingsInMemory(read, removed = setOf("config" to "gone")).over(earlier, changed)
        assertEquals(setOf(url, row("config", "volume", "7"), row("config", "name", "set again"), row("config", "seen", "now")), now.values.toSet())
        assertEquals(setOf("config" to "token", "config" to "gone"), now.removed)
        assertEquals(now.copy(values = now.values.sortedBy { it.key }), SettingsInMemory.decode(now.encode()))
        assertEquals(null, SettingsInMemory.decode(now.encode().dropLast(1)))
    }

    /** The file is deleted once a new database works, so a reason that may pass must stop the start instead. */
    @Test fun `only damage counts as a file that does not give its settings`() {
        val full = 0L
        val roomy = Long.MAX_VALUE
        fun ask(space: Long, failure: Throwable) =
            EntityCatalogStorePreOpen.saveSettingsOf(File(directory, "damaged"), directory, space) { _, _ -> throw failure }
        for (failure in listOf(
            SQLiteFullException(), SQLiteCantOpenDatabaseException(), SQLiteDatabaseLockedException(), OutOfMemoryError(),
            CursorWindowAllocationException("no buffer"), SQLiteOutOfMemoryException(), SQLiteTableLockedException(),
        )) assertThrows(failure.javaClass) { ask(roomy, failure) }
        assertThrows(SQLiteDiskIOException::class.java) { ask(full, SQLiteDiskIOException()) }
        assertEquals("a bad place in the flash", false, runCatching { ask(roomy, SQLiteDiskIOException()) }.getOrNull())
        assertFalse(ask(full, SQLiteDatabaseCorruptException()))
        assertTrue(EntityCatalogStorePreOpen.saveSettingsOf(File(directory, "damaged"), directory, roomy) { _, _ -> DamagedSettings(listOf(url)) })
        assertEquals(listOf(url), vaulted())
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
        val newer = listOf(row("config", "panel_id", "newer"))
        assertTrue("the older copy names none either", save(newer))
        assertEquals(newer, vaulted())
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

    private fun save(rows: List<ConfigVault.StateRow>, lost: Set<Pair<String, String>>? = emptySet()) =
        EntityCatalogStorePreOpen.saveDamagedSettings(directory, rows, 2_000, lost = lost)

    private fun vault(row: ConfigVault.StateRow, root: File = directory) = vault(listOf(row), root)

    private fun vault(rows: List<ConfigVault.StateRow>, root: File = directory) =
        checkNotNull(ConfigVault.write(File(root, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(rows, emptyMap()), 1_000))

    private fun newest(root: File = directory) = ConfigVault.newestValid(File(root, ConfigVault.VAULT_DIRECTORY))

    private fun vaulted(root: File = directory) = newest(root)?.rows
}
