package io.panelassistant.android.dashboard

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.Config
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.control.AmbientHistoryKey
import io.panelassistant.android.control.AmbientMinuteAggregate
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.storage.WalCheckpointResult
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a panel does today when its settings database is damaged: one test per kind of damage, on real SQLite.
 *
 * These record behaviour, good or bad. Where the owner loses something, a comment starting "Loses:" says what,
 * and those are the lines a recovery design is expected to change.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class DamagedDatabaseTest {
    /**
     * A directory of its own for every test, and for the start after [runningApp]. A save that meets damage leaks its
     * connection. When that is collected, SQLite closes it and removes the log at the same path (seen on Android 9),
     * even if it is a newer database's.
     */
    private val suite = "damaged-database-${System.nanoTime()}"
    private val application = ApplicationProvider.getApplicationContext<Context>()
    private var context = HistoricalCatalogFixture.isolatedContext(application, suite)
    private val database get() = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
    private val wal get() = File(database.path + "-wal")
    private val shm get() = File(database.path + "-shm")
    private val snapshot get() = preMigrationBackupFile(database, EntityCatalogSchema.CURRENT_VERSION - 1)

    @After fun clean() {
        File(application.filesDir, "catalog-instrumentation/$suite").deleteRecursively()
    }

    // ---- Damage inside the main file ----

    @Test fun aDamagedHeaderIsRefusedAtEveryStartAndTheFileIsKept() {
        configuredPanel()
        damage(database, 0, 100)
        // Loses: the whole panel. The app cannot start until someone clears its data.
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_UNREADABLE)
        assertThrows(DatabaseCompatibilityException::class.java) { Config(ownProcess()) }
    }

    /** The log still holds a newer copy of the first page, which SQLite reads instead of the damaged one. */
    @Test fun aDamagedHeaderIsRepairedWhenTheLogStillHoldsTheFirstPage() {
        configuredPanel(powerCut = true) { store -> store.seedAmbientHistory(history("later"), NOW) }
        assertTrue("precondition: the log holds page 1", WalFrames(wal).frames.any { it.page == 1 })
        damage(database, 0, 100)
        assertEquals(Start(OPENED, SETTINGS), startApp())
        assertEquals("folding the log in repairs the header", "SQLite format 3", String(database.readBytes(), 0, 15))
    }

    @Test fun aDamagedSchemaPageIsRefusedAtEveryStartAndTheFileIsKept() {
        val pages = configuredPanel()
        damage(database, 100, pages.size - 100)
        // Loses: the whole panel, although every settings page is intact.
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_UNREADABLE)
    }

    /** The check before opening cannot finish on such a page. Android's default handler would delete the file for that. */
    @Test fun aDamagedSettingsPageCostsOnlyTheSettingsOnIt() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("app_state"))
        // Loses: the settings on that page, about one in eighteen, and the history.
        assertStartsAgainWithMostSettings()
    }

    /** Every index entry still looks sound, but one names a setting that does not exist. */
    @Test fun aSettingIsNeverRestoredUnderAnotherName() {
        val pages = configuredPanel()
        val bytes = String(database.readBytes(), Charsets.ISO_8859_1)
        val leaf = pages.offsetOf(pages.middleLeafOf(INDEX_OF_NAMES))
        val entry = bytes.indexOf("setting_", leaf)
        assertTrue("precondition: the name is on that page", entry in leaf until leaf + pages.size)
        damage(database, entry, 1)
        damagePage(pages, pages.middleLeafOf("app_state"))
        assertStartsAgainWithMostSettings()
    }

    /** With the index of the names damaged too, the other index still says where the rows are. */
    @Test fun aDamagedSettingsPageAndADamagedIndexCostOnlyTheSettingsOnThePage() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("app_state"))
        damagePage(pages, pages.middleLeafOf(INDEX_OF_NAMES))
        // Loses: the settings on that page, and the history.
        assertStartsAgainWithMostSettings()
    }

    /** The file is deleted later, so a failure that may pass must reach the start, wherever it comes up. */
    @Test fun aFailureThatMayPassIsNeverTakenForDamage() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("app_state"))
        // The last question is about the first row, and with both indexes damaged about the second index.
        for (index in listOf(INDEX_OF_NAMES, INDEX_OF_TIMES)) {
            damagePage(pages, pages.middleLeafOf(index))
            for (first in 0..2) {
                var asked = 0
                assertThrows(SQLiteDatabaseCorruptException::class.java) {
                    EntityCatalogStorePreOpen.readDamagedSettings(database) { asked++ == first }
                }
                assertEquals(first + 1, asked)
            }
        }
        assertTrue(database.exists())
    }

    /** Without the table's first page nothing leads to its rows. */
    @Test fun aDamagedFirstSettingsPageLeavesAnEmptyPanelAndNoFile() {
        val pages = configuredPanel()
        damagePage(pages, pages.rootOf("app_state"))
        // Loses: every setting.
        assertKeptUnderANewNameAnd(FRESH_AND_EMPTY)
        assertEquals(Start(OPENED, emptyMap<String, String>()), startApp())
        assertEquals("the new database works", emptyList<String>(), damagedMainFiles())
    }

    /** One changed type marker turns the text into bytes, which Android refuses to hand out as text. */
    @Test fun aSettingWhoseTypeIsDamagedCostsOnlyThatSetting() {
        val pages = configuredPanel { store ->
            store.writableDatabase.execSQL("UPDATE app_state SET value_text=x'00ff' WHERE state_key='$MIDDLE_SETTING'")
        }
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        // Loses: that setting and the history.
        assertStartsAgainWith(SETTINGS - MIDDLE_SETTING)
    }

    @Test fun aSaveThatIsStillInTheLogOfADamagedDatabaseComesBackToo() {
        val pages = configuredPanel(powerCut = true) { store -> assertTrue(save(store, "saved into the log")) }
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        assertStartsAgainWith(SETTINGS + (URL to "saved into the log"))
    }

    @Test fun aDamagedDatabaseStaysWhereItIsWhileGuardMayBeWorkingOnIt() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("app_state"))
        for (record in listOf("guard-db-prepared-arm.v1", "guard-db-maintenance.v1")) {
            val session = File(context.noBackupFilesDir, record).apply { writeText("a session in progress") }
            assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_UNREADABLE)
            assertTrue(session.delete())
        }
    }

    /** The page's own header is intact, so since Android 9 the check finishes and lists the damage. */
    @Test fun aSettingsPageWithDamagedEntriesCostsOnlyThoseSettings() {
        val pages = configuredPanel()
        damage(database, pages.offsetOf(pages.middleLeafOf("app_state")) + 12, 20)
        // Loses: the damaged settings and the history.
        assertStartsAgainWithMostSettings()
    }

    /** Only the text of one setting: the page is still well formed, so the check before opening passes it. */
    @Test fun aDamagedStripInsideOneSettingOpensWithThatSettingGarbled() {
        val pages = configuredPanel()
        damage(database, pages.middleEntryOf(pages.middleLeafOf("app_state")) + 60, 20)
        val before = database.readBytes()

        val start = startApp()

        // Loses: that setting's value, and nothing reports it.
        assertEquals(OPENED, start.decision)
        val read = checkNotNull(start.settings)
        assertEquals(SETTINGS.keys, read.keys)
        assertEquals(1, read.count { (key, value) -> value != SETTINGS[key] })
        assertArrayEquals("the file is unchanged", before, database.readBytes())
    }

    @Test fun aDamagedHistoryPageCostsOnlyTheHistory() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        // Loses: the history.
        assertStartsAgainWith(SETTINGS)
        EntityCatalogStore(context).use { store ->
            assertTrue(store.ambientHistory("room", "panel", 0).isEmpty())
        }
    }

    /** An upgraded panel has a snapshot beside its database, and a missing database beside one is refused. */
    @Test fun aDamagedHistoryPageBesideASnapshotCostsOnlyTheHistoryToo() {
        val pages = configuredPanel()
        snapshotFromTheLastUpgrade()
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        assertStartsAgainWith(SETTINGS)
        assertTrue(snapshot.exists())
    }

    /** An upgrade also writes the settings to the vault, so a panel with a snapshot has both. */
    @Test fun aDamagedSettingsPageTakesItsSettingsFromTheLastUpgrade() {
        val pages = configuredPanel { store ->
            assertTrue(store.writeVerifiedConfigurationBackup())
            save(store, "saved after the upgrade")
        }
        snapshotFromTheLastUpgrade()
        damagePage(pages, pages.middleLeafOf("app_state"))
        // Loses: the history, and what was saved since the upgrade on the damaged page alone.
        assertStartsAgainWith(SETTINGS + (URL to "saved after the upgrade"))
    }

    /** Nothing says which settings were on the page, so each one that was not read takes its older value. */
    @Test fun aDamagedSettingsPageAndADamagedIndexTakeTheirSettingsFromTheLastUpgradeToo() {
        val pages = configuredPanel { store ->
            assertTrue(store.writeVerifiedConfigurationBackup())
            save(store, "saved after the upgrade")
        }
        damagePage(pages, pages.middleLeafOf("app_state"))
        damagePage(pages, pages.middleLeafOf(INDEX_OF_NAMES))
        assertStartsAgainWith(SETTINGS + (URL to "saved after the upgrade"))
    }

    @Test fun aDamagedFirstSettingsPageBesideASnapshotStartsWithTheSettingsOfTheLastUpgrade() {
        val pages = configuredPanel { store ->
            assertTrue(store.writeVerifiedConfigurationBackup())
            save(store, "saved after the upgrade")
        }
        snapshotFromTheLastUpgrade()
        damagePage(pages, pages.rootOf("app_state"))
        // Loses: the history, and every setting saved since the upgrade.
        assertKeptUnderANewNameAnd(Start("fresh", SETTINGS))
        assertEquals(Start(OPENED, SETTINGS), startApp())
        assertEquals("the new database works", emptyList<String>(), damagedMainFiles())
    }

    /** The copy of an upgrade holds every row, also a command that was still waiting then. */
    @Test fun aCommandFromBeforeTheLastUpgradeIsNotRunAgain() {
        val pages = configuredPanel { store ->
            assertTrue(SqliteStatePreferences(store, JOURNAL).edit().putString("command", "old").commit())
            assertTrue(store.writeVerifiedConfigurationBackup())
        }
        damagePage(pages, pages.rootOf("app_state"))
        assertEquals(Start("fresh", SETTINGS), startApp())
        EntityCatalogStore(context).use { assertEquals(emptyMap<String, Any>(), SqliteStatePreferences(it, JOURNAL).all) }
    }

    /** The copy can turn unreadable after the check before opening, while the new database is being created. */
    @Test fun noDatabaseIsCreatedWhileTheCopiedSettingsCannotBeRead() {
        val pages = configuredPanel { store ->
            assertTrue(save(store, "older"))
            assertTrue(store.writeVerifiedConfigurationBackup())
            assertTrue(save(store, SETTINGS.getValue(URL)))
        }
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        EntityCatalogStorePreOpen.clearedToOpen.clear()
        EntityCatalogStorePreOpen.reconcileSchema(context)
        val copy = ConfigVault.generations(File(context.filesDir, ConfigVault.VAULT_DIRECTORY)).first()
        copy.writeText("damaged")
        SQLiteDatabase.create(null).use { db ->
            EntityCatalogSchema.createTables(db)
            assertThrows(IOException::class.java) { EntityCatalogStorePreOpen.restoreConfigurationInto(db, context) }
        }
        // The start after that takes the settings from the damaged file again.
        assertEquals(Start("refused PRIMARY_UNREADABLE", null), startApp())
        assertStartsAgainWith(SETTINGS)
    }

    /** On a full disk the damaged file was emptied, so an older copy is all that is left. */
    @Test fun aLostCopyOfAnEmptiedFileRefusesOneStartAndThenTheOlderCopyIsUsed() {
        val pages = configuredPanel { store -> assertTrue(store.writeVerifiedConfigurationBackup()) }
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        EntityCatalogStorePreOpen.clearedToOpen.clear()
        EntityCatalogStorePreOpen.reconcileSchema(context)
        ConfigVault.generations(File(context.filesDir, ConfigVault.VAULT_DIRECTORY)).first().writeText("damaged")
        File(database.path + ".damaged-1.saved").writeBytes(ByteArray(0))
        assertEquals(Start("refused PRIMARY_UNREADABLE", null), startApp())
        assertStartsAgainWith(SETTINGS)
    }

    /** Nothing in the damaged file is left to copy, so the only settings are in a copy that a later start can read. */
    @Test fun aCopyThatCannotBeReadJustNowIsWaitedFor() {
        val pages = configuredPanel { store -> assertTrue(store.writeVerifiedConfigurationBackup()) }
        damagePage(pages, pages.rootOf("app_state"))
        val copy = ConfigVault.generations(File(context.filesDir, ConfigVault.VAULT_DIRECTORY)).single()
        val bytes = copy.readBytes()
        RandomAccessFile(copy, "rw").use { it.setLength(3L shl 30) }
        repeat(2) { assertEquals(Start("refused PRIMARY_UNREADABLE", null), startApp()) }
        SQLiteDatabase.create(null).use { db ->
            EntityCatalogSchema.createTables(db)
            assertThrows(IOException::class.java) { EntityCatalogStorePreOpen.restoreConfigurationInto(db, context) }
        }
        copy.writeBytes(bytes)
        assertStartsAgainWith(SETTINGS)
    }

    @Test fun aDamagedFirstSettingsPageBesideASnapshotWithoutAVaultIsKeptUnderANewNameAndEveryStartIsRefused() {
        val pages = configuredPanel()
        snapshotFromTheLastUpgrade()
        damagePage(pages, pages.rootOf("app_state"))
        // Loses: the whole panel, although the snapshot holds the settings as they were at the upgrade.
        assertKeptUnderANewNameAnd(Start("refused PRIMARY_MISSING_WITH_RECOVERY", null))
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_MISSING_WITH_RECOVERY)
    }

    @Test fun aSecondDamagedDatabaseGivesItsSettingsAndNoSetIsLeft() {
        var pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        assertEquals(Start("fresh", SETTINGS), startApp())
        // Damaged again before the start that would have deleted the first set.
        pages = configuredPanel { store -> assertTrue(save(store, "saved in the second")) }
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        assertStartsAgainWith(SETTINGS + (URL to "saved in the second"))
    }

    @Test fun aGarbledSettingsIndexCostsNoSetting() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf(INDEX_OF_TIMES))
        // Loses: the history.
        assertStartsAgainWith(SETTINGS)
    }

    /** One changed letter in the index: still a valid page, so the check before opening passes it. */
    @Test fun aWellFormedIndexThatDisagreesWithTheSettingsCostsNothing() {
        val pages = configuredPanel()
        val entry = pages.middleEntryOf(pages.middleLeafOf(INDEX_OF_TIMES))
        val group = String(database.readBytes(), Charsets.ISO_8859_1).indexOf("config", entry)
        assertTrue("precondition: the entry names its group", group in entry until entry + 16)
        damage(database, group + 5, 1)
        assertTrue("precondition", settingsTheIndexShows() < SETTINGS.size)
        assertEquals(Start(OPENED, SETTINGS), startApp())
    }

    @Test fun aFileMissingItsLastThirdIsRefusedAtEveryStartAndTheRestIsKept() {
        configuredPanel()
        RandomAccessFile(database, "rw").use { it.setLength(it.length() * 2 / 3) }
        // Loses: the whole panel, and with it whatever settings the remaining two thirds hold.
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_UNREADABLE)
    }

    // ---- Damage to the log beside it ----

    @Test fun aHalfWrittenLastLogFrameLosesOnlyTheLastSave() {
        configuredPanelWithThreeSavesInTheLog()
        val frames = WalFrames(wal)
        RandomAccessFile(wal, "rw").use { it.setLength(it.length() - frames.frameSize / 2) }
        assertEquals(Start(OPENED, SETTINGS + (URL to "second save")), startApp())
        assertFalse("the log is folded in and removed", wal.exists())
    }

    @Test fun aDamagedFrameInTheMiddleOfTheLogLosesThatSaveAndEveryLaterOne() {
        configuredPanelWithThreeSavesInTheLog()
        val frames = WalFrames(wal)
        val secondSave = frames.saves[1].first()
        damage(wal, secondSave.offset + WalFrames.FRAME_HEADER, 100)
        // Loses: the third save too, whose own frames are intact. The log is removed, so nothing can retrieve it.
        assertEquals(Start(OPENED, SETTINGS + (URL to "first save")), startApp())
        assertFalse(wal.exists())
    }

    @Test fun aDamagedLogHeaderLosesEverySaveStillInTheLog() {
        configuredPanelWithThreeSavesInTheLog()
        damage(wal, 0, WalFrames.HEADER)
        // Loses: every save since the log was last folded into the main file, and the log is removed.
        assertEquals(Start(OPENED, SETTINGS), startApp())
        assertFalse(wal.exists())
    }

    @Test fun aGarbledSharedMemoryFileIsRebuiltAndNothingIsLost() {
        configuredPanelWithThreeSavesInTheLog()
        damage(shm, 0, shm.length().toInt())
        assertEquals(Start(OPENED, SETTINGS + (URL to "third save")), startApp())
    }

    // ---- Main file missing or empty ----

    @Test fun aMissingDatabaseBesideASnapshotIsRefusedAtEveryStartAndTheSnapshotIsKept() {
        configuredPanel()
        snapshotFromTheLastUpgrade()
        removeMainFiles()
        // Loses: the whole panel, although the snapshot beside it holds the settings.
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_MISSING_WITH_RECOVERY)
        assertFalse(database.exists())
    }

    /** Only damage that a start put aside explains a missing database, and never while Guard may be working on it. */
    @Test fun aMissingDatabaseBesideASnapshotIsRefusedEvenWithASettingsVault() {
        configuredPanel { store -> assertTrue(store.writeVerifiedConfigurationBackup()) }
        snapshotFromTheLastUpgrade()
        removeMainFiles()
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_MISSING_WITH_RECOVERY)

        File(database.path + ".damaged-1.saved").writeText("put aside")
        val session = File(context.noBackupFilesDir, "guard-db-prepared-arm.v1").apply { writeText("a session in progress") }
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_MISSING_WITH_RECOVERY)
        assertTrue(session.delete())
        assertEquals(Start("fresh", SETTINGS), startApp())
    }

    @Test fun aMissingDatabaseBesideItsLogIsRefusedAtEveryStartAndTheLogIsKept() {
        configuredPanelWithThreeSavesInTheLog()
        assertTrue(database.delete())
        // Loses: the whole panel. The log alone holds only the latest saves.
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_UNREADABLE)
        assertFalse(database.exists())
        assertTrue(wal.length() > 0)
    }

    @Test fun aMissingDatabaseWithASettingsVaultStartsFreshWithTheVaultedSettings() {
        configuredPanel { store ->
            assertTrue(store.writeVerifiedConfigurationBackup())
            save(store, "saved after the vault")
        }
        removeMainFiles()
        // Loses: the history, and every setting saved since the vault was written.
        assertEquals(Start("fresh", SETTINGS), startApp())
    }

    @Test fun aMissingDatabaseWithNothingBesideItStartsFreshAndEmpty() {
        configuredPanel()
        removeMainFiles()
        // Loses: everything, silently: the panel looks newly installed.
        assertEquals(FRESH_AND_EMPTY, startApp())
    }

    @Test fun anEmptyDatabaseFileBesideASnapshotIsRefusedAtEveryStartAndTheSnapshotIsKept() {
        configuredPanel()
        snapshotFromTheLastUpgrade()
        database.writeBytes(ByteArray(0))
        // Loses: the whole panel, although the snapshot beside it holds the settings.
        assertRefusedAndKept(DatabaseCompatibilityRefusal.PRIMARY_MISSING_WITH_RECOVERY)
    }

    @Test fun anEmptyDatabaseFileWithNothingBesideItStartsFreshAndEmpty() {
        configuredPanel()
        database.writeBytes(ByteArray(0))
        // Loses: everything, silently: the panel looks newly installed.
        assertEquals(FRESH_AND_EMPTY, startApp())
    }

    // ---- Damage while the app is running, with two of its owners connected ----

    @Test fun aHistoryPageDamagedWhileRunningCostsOneRestartAndNoSetting() {
        val pages = configuredPanel()
        runningApp { settings, history, _ ->
            damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
            assertMeetsDamage { history.ambientHistory("room", "panel", 0) }
            // Both owners are still connected, and the settings owner goes on saving into the real file.
            assertTrue(save(settings, "saved after the damage"))
        }
        assertStartsAgainWith(SETTINGS + (URL to "saved after the damage"))
        assertFalse("one restart is enough", restartWanted())
    }

    @Test fun aSettingsIndexDamagedWhileRunningCostsOneRestartAndNoSetting() {
        val pages = configuredPanel()
        runningApp { _, _, preferences ->
            damagePage(pages, pages.middleLeafOf(INDEX_OF_TIMES))
            assertFalse(preferences.edit().putString(MIDDLE_SETTING, "never saved").commit())
            assertTrue(restartWanted())
        }
        assertStartsAgainWith(SETTINGS)
    }

    /** The check before opening does not compare an index with its table, so only the mark stops the next damage. */
    @Test fun damageThatTheCheckBeforeOpeningPassesCostsOneRestartToo() {
        val pages = configuredPanel()
        val names = pages.middleLeafOf(INDEX_OF_NAMES)
        val bytes = String(database.readBytes(), Charsets.ISO_8859_1)
        val entry = bytes.indexOf("setting_", pages.offsetOf(names))
        val name = bytes.substring(entry, entry + MIDDLE_SETTING.length)
        runningApp { _, history, _ ->
            // Where the entry says its row is: now a row that does not exist.
            damage(database, entry + name.length, 1, 0x7D)
            assertMeetsDamage {
                history.readableDatabase.rawQuery(
                    "SELECT value_text FROM app_state WHERE namespace='config' AND state_key=?", arrayOf(name),
                ).use { it.moveToFirst() }
            }
        }
        assertTrue("precondition: the check passes the file", passesTheCheck())
        assertStartsAgainWith(SETTINGS)
    }

    @Test fun aBackupReportsADamagedSettingsPage() =
        assertFirstToMeetADamagedSettingsPage { readLiveCatalog(context, EntityCatalogStorePreOpen::readAppStateRows) }

    @Test fun theHealthCheckReportsADamagedSettingsPage() =
        assertFirstToMeetADamagedSettingsPage { it.storageHealthObservation() }

    /** The settings are read once per process, so on a quiet panel a backup or the health check is the first to meet the damage. */
    private fun assertFirstToMeetADamagedSettingsPage(check: (EntityCatalogStore) -> Unit) {
        val pages = configuredPanel()
        EntityCatalogStore(context).use { store ->
            damagePage(pages, pages.middleLeafOf("app_state"))
            assertFalse(restartWanted())
            runCatching { check(store) }
            assertTrue(restartWanted())
        }
        assertStartsAgainWithMostSettings()
    }

    /** While Guard may be working on the file, the next start would not put it aside, so a restart would only repeat. */
    @Test fun damageMetWhileGuardMayBeWorkingOnTheFileChangesNothing() {
        val pages = configuredPanel()
        val session = File(context.noBackupFilesDir, "guard-db-prepared-arm.v1").apply { writeText("a session in progress") }
        EntityCatalogStore(context).use { history ->
            damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
            assertThrows(SQLiteDatabaseCorruptException::class.java) { history.ambientHistory("room", "panel", 0) }
            assertTrue(database.exists())
            assertFalse(restartWanted())
        }
        assertTrue(session.delete())
        assertStartsAgainWith(SETTINGS)
    }

    /** Storage that fails again and again must not keep the panel restarting. */
    @Test fun damageToTheNewDatabaseWaitsTenMinutesForItsRestart() {
        val pages = configuredPanel()
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        assertEquals(Start("fresh", SETTINGS), startApp())
        EntityCatalogStore(context).use { it.seedAmbientHistory(history("room"), NOW) }
        EntityCatalogStorePreOpen.keepDamageForNextStart(context)
        assertFalse(restartWanted())
        assertTrue(restartWanted(processAgeMs = 10 * 60 * 1000L))
        // The mark is still there when that start could not put the file aside.
        EntityCatalogStorePreOpen.markedByThisProcess = false
        assertFalse(restartWanted())
        assertEquals(Start("fresh", SETTINGS), startApp())
        assertFalse(restartWanted(processAgeMs = Long.MAX_VALUE))
    }

    /** Every status request and backup opens one more store. The settings owner must go on saving into the real file. */
    @Test fun damageThatALaterOpenOfTheRunningAppFindsLeavesTheDatabaseInPlace() {
        val pages = configuredPanel()
        runningApp { settings, _, _ ->
            damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
            assertThrows(DatabaseCompatibilityException::class.java) { EntityCatalogStore(context) }
            assertTrue(restartWanted())
            assertTrue(save(settings, "saved afterwards"))
            assertTrue(database.exists())
        }
        assertStartsAgainWith(SETTINGS + (URL to "saved afterwards"))
    }

    @Test fun savingOntoADamagedSettingsPageCostsOneRestartAndTheSettingsOnThePage() {
        val pages = configuredPanel()
        runningApp { _, _, preferences ->
            damagePage(pages, pages.middleLeafOf("app_state"))
            assertFalse(preferences.edit().putString(MIDDLE_SETTING, "changed").commit())
            assertTrue(database.exists())
            assertTrue(restartWanted())
        }
        // Loses: the settings on that page, which only the app's memory still held, and the history.
        assertStartsAgainWithMostSettings()
    }

    /** The app keeps every setting in memory, so a page it can no longer read costs nothing, nor does the failed save. */
    @Test fun theSettingsOnADamagedPageComeBackFromTheMemoryOfTheApp() {
        val pages = configuredPanel()
        context = ownProcess()
        val preferences = AppState.preferences(context, "config")
        damagePage(pages, pages.middleLeafOf("app_state"))
        assertFalse(preferences.edit().putString(MIDDLE_SETTING, "changed").commit())
        assertTrue(restartWanted())
        endProcess()
        assertStartsAgainWith(SETTINGS + (MIDDLE_SETTING to "changed"))
    }

    /** The row of the setting can still be read, but a damaged index makes its save fail. */
    @Test fun aSaveThatADamagedIndexRefusesComesBackFromTheMemoryOfTheApp() {
        val pages = configuredPanel()
        val index = pages.middleLeafOf(INDEX_OF_TIMES)
        context = ownProcess()
        val preferences = AppState.preferences(context, "config")
        damagePage(pages, index)
        assertFalse(preferences.edit().putString(MIDDLE_SETTING, "changed").remove("setting_010").commit())
        assertTrue(restartWanted())
        preferences.edit().putString(URL, "changed before the restart").commit()
        AppState.flush(context, 10_000)
        endProcess()
        assertStartsAgainWith(SETTINGS - "setting_010" + mapOf(MIDDLE_SETTING to "changed", URL to "changed before the restart"))
    }

    /** The check before opening does not compare an index with its table. The app would store a default over the setting. */
    @Test fun aSettingThatADamagedIndexHidesIsStillRead() {
        configuredPanel()
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val definition = db.rawQuery("SELECT sql FROM sqlite_master WHERE name='ix_app_state_updated'", null).use { it.moveToFirst(); it.getString(0) }
            // An index over fewer rows, under the definition of the whole one.
            db.execSQL("DROP INDEX ix_app_state_updated")
            db.execSQL("$definition WHERE state_key<>'$MIDDLE_SETTING'")
            db.execSQL("PRAGMA writable_schema=ON")
            db.execSQL("UPDATE sqlite_master SET sql=? WHERE name='ix_app_state_updated'", arrayOf(definition))
        }
        assertTrue("precondition: the check passes the file", passesTheCheck())
        assertEquals("precondition", SETTINGS.size - 1, settingsTheIndexShows())
        assertEquals(Start(OPENED, SETTINGS), startApp())
    }

    /** The entry is whole, so no check finds that it names the row of another setting. */
    @Test fun aSaveThroughAnIndexThatNamesAnotherRowTakesNoOtherSetting() {
        configuredPanel()
        pointNameAt(MIDDLE_SETTING, rowOf("setting_151"))
        EntityCatalogStore(context).use { store ->
            assertTrue(SqliteStatePreferences(store, "config").edit().putString(MIDDLE_SETTING, "changed").commit())
        }
        assertFalse(restartWanted())
        assertEquals(Start(OPENED, SETTINGS + (MIDDLE_SETTING to "changed")), startApp())
    }

    @Test fun removingThroughAnIndexThatNamesAnotherRowTakesNoOtherSetting() {
        configuredPanel()
        pointNameAt(MIDDLE_SETTING, rowOf("setting_151"))
        EntityCatalogStore(context).use { store ->
            assertTrue(SqliteStatePreferences(store, "config").edit().remove(MIDDLE_SETTING).commit())
        }
        assertFalse(restartWanted())
        assertEquals(Start(OPENED, SETTINGS - MIDDLE_SETTING), startApp())
    }

    /** Whether SQLite reports the wrong entry depends on its version, but the other group must be left alone. */
    @Test fun clearingAGroupThroughAnIndexThatNamesAnotherRowLeavesTheOtherGroups() {
        configuredPanel { store -> assertTrue(SqliteStatePreferences(store, OTHER_GROUP).edit().putString("key", "kept").commit()) }
        pointTimeAt(MIDDLE_SETTING, rowOf("key", OTHER_GROUP))
        EntityCatalogStore(context).use { SqliteStatePreferences(it, "config").edit().clear().putString(URL, "new").commit() }
        assertEquals(mapOf("key" to "kept"), settingsInTheTable(OTHER_GROUP))
    }

    /** The file would refuse this name at every save, and only the memory has the setting. */
    @Test fun aSaveUnderANameThatOnlyTheIndexHoldsCostsOneRestartAndNoSetting() {
        configuredPanel()
        val name = "setting_15/"
        replaceEntry("config$MIDDLE_SETTING" + twoBytes(rowOf(MIDDLE_SETTING)), "config$name" + twoBytes(rowOf(MIDDLE_SETTING)))
        context = ownProcess()
        assertFalse(AppState.preferences(context, "config").edit().putString(name, "new").commit())
        assertTrue(restartWanted())
        endProcess()
        assertStartsAgainWith(SETTINGS + (name to "new"))
    }

    /** SQLite deletes by row number, so it would delete the setting whose number the damaged row has. */
    @Test fun aRowWithTheNumberOfAnotherSettingCostsOneRestartAndNoSetting() {
        configuredPanel()
        val (row, other) = rowOf(MIDDLE_SETTING) to rowOf("setting_130")
        context = ownProcess()
        val preferences = AppState.preferences(context, "config")
        val cell = cellOf(MIDDLE_SETTING)
        val number = database.readBytes().copyOfRange(cell, cell + 2)
        assertEquals("precondition: the number of the row", row, (number[0].toInt() and 0x7F shl 7) or number[1].toInt())
        damage(database, cell + 1, 1, other and 0x7F)
        assertFalse(preferences.edit().remove(MIDDLE_SETTING).commit())
        assertTrue(restartWanted())
        endProcess()
        assertStartsAgainWith(SETTINGS - MIDDLE_SETTING)
    }

    /** A restore stores every group under one revision, and saves in one group must not delete it from under another. */
    @Test fun aRestoredDatabaseGoesOnSaving() {
        val pages = configuredPanel { store -> assertTrue(SqliteStatePreferences(store, OTHER_GROUP).edit().putString("key", "kept").commit()) }
        damagePage(pages, pages.middleLeafOf(INDEX_OF_TIMES))
        assertStartsAgainWith(SETTINGS)
        EntityCatalogStore(context).use { store ->
            val config = SqliteStatePreferences(store, "config")
            assertTrue(config.edit().clear().putString(URL, "new").commit())
            repeat(300) { assertTrue("save $it", config.edit().putString(URL, "save $it").commit()) }
        }
        assertFalse(restartWanted())
        assertEquals(mapOf("key" to "kept"), settingsInTheTable(OTHER_GROUP))
    }

    /** An app update ends the process without an orderly stop, after it waited for the saves. */
    @Test fun aSettingRemovedAfterTheDamageWasMetStaysRemoved() {
        val pages = configuredPanel()
        context = ownProcess()
        val preferences = AppState.preferences(context, "config")
        assertTrue(preferences.edit().putString(MIDDLE_SETTING, "changed").commit())
        damagePage(pages, pages.middleLeafOf("ambient_lux_minute"))
        EntityCatalogStorePreOpen.keepDamageForNextStart(context)
        assertTrue(preferences.edit().remove(MIDDLE_SETTING).putString(URL, "changed too").commit())
        assertTrue(AppState.flush(context, 10_000))
        endProcess()
        assertStartsAgainWith(SETTINGS - MIDDLE_SETTING + (URL to "changed too"))
    }

    // ---- The panel, and starting it ----

    /** What a start decided, and the settings it then reads; none when it is refused. */
    private data class Start(val decision: String, val settings: Map<String, *>?)

    /** Opens the store as a new process does and reads the settings as its typed callers do. */
    private fun startApp(): Start {
        EntityCatalogStorePreOpen.lastSchemaReconcile = null
        EntityCatalogStorePreOpen.markedByThisProcess = false
        EntityCatalogStorePreOpen.clearedToOpen.clear()
        return try {
            EntityCatalogStore(context).use { store ->
                val from = checkNotNull(EntityCatalogStorePreOpen.lastSchemaReconcile).fromVersion
                Start(if (from == 0) "fresh" else "opened schema $from", SqliteStatePreferences(store, "config").all)
            }
        } catch (refused: DatabaseCompatibilityException) {
            Start("refused ${refused.refusal}", null)
        }
    }

    /** Two starts, because one refusal can change what the next one finds. */
    private fun assertRefusedAndKept(refusal: DatabaseCompatibilityRefusal) {
        val before = fileBytes()
        repeat(2) { assertEquals(Start("refused $refusal", null), startApp()) }
        val after = fileBytes()
        before.forEach { (name, bytes) -> assertArrayEquals("$name is unchanged", bytes, after[name]) }
    }

    /** One start is enough: the damaged file keeps every byte, and [start] is what the panel then does without it. */
    private fun assertKeptUnderANewNameAnd(start: Start) {
        val before = database.readBytes()
        assertEquals(start, startApp())
        assertArrayEquals(before, File(database.path + ".damaged-1").readBytes())
    }

    /** The first start fills a new database with [settings]; the next one finds it whole and deletes the damaged file. */
    private fun assertStartsAgainWith(settings: Map<String, String>) {
        assertEquals(Start("fresh", settings), startApp())
        assertEquals("until the new database is known to work", 1, damagedMainFiles().size)
        assertEquals(Start(OPENED, settings), startApp())
        assertTrue("${fileBytes().keys}", fileBytes().keys.none { ".damaged-" in it })
    }

    /** The same, when a damaged page of settings had no older copy. */
    private fun assertStartsAgainWithMostSettings() {
        val start = startApp()
        val settings = checkNotNull(start.settings)
        assertEquals("fresh", start.decision)
        assertTrue("${settings.size} of ${SETTINGS.size} settings", settings.size in SETTINGS.size * 9 / 10 until SETTINGS.size)
        assertTrue(SETTINGS.entries.containsAll(settings.entries))
        assertEquals(Start(OPENED, settings), startApp())
        assertEquals("the new database works", emptyList<String>(), damagedMainFiles())
    }

    private fun damagedMainFiles() = fileBytes().keys.filter { ".damaged-" in it && !it.contains(Regex("-(wal|shm|journal)$")) }

    private fun fileBytes() = checkNotNull(database.parentFile?.listFiles()).associate { it.name to it.readBytes() }

    /**
     * A panel with settings on several pages, history beside them, and all of it folded into the main file.
     * [then] runs before the app stops. With [powerCut] the files are left as they were at that moment;
     * otherwise the store closes, which folds the log in and removes it.
     */
    private fun configuredPanel(powerCut: Boolean = false, then: (EntityCatalogStore) -> Unit = {}): DatabasePages {
        val pages = EntityCatalogStore(context).use { store ->
            val stored = SqliteStatePreferences(store, "config").edit()
                .apply { SETTINGS.forEach { (key, value) -> putString(key, value) } }.commit()
            assertTrue(stored)
            store.seedAmbientHistory(history("room"), NOW)
            assertEquals(WalCheckpointResult.COMPLETED, store.truncateWal().result)
            val roots = store.readableDatabase.rawQuery("SELECT name,rootpage FROM sqlite_master WHERE rootpage>0", null)
                .use { rows -> buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getInt(1)) } }
            then(store)
            val left = if (powerCut) fileBytes() else null
            roots to left
        }.let { (roots, left) ->
            left?.forEach { (name, bytes) -> File(database.parentFile, name).writeBytes(bytes) }
            DatabasePages(database, roots)
        }
        assertEquals("precondition: only a power cut leaves a log", powerCut, wal.exists())
        return pages
    }

    private fun configuredPanelWithThreeSavesInTheLog() {
        configuredPanel(powerCut = true) { store ->
            listOf("first save", "second save", "third save").forEach { assertTrue(save(store, it)) }
        }
        assertEquals("precondition", 3, WalFrames(wal).saves.size)
    }

    private fun save(store: EntityCatalogStore, url: String) =
        SqliteStatePreferences(store, "config").edit().putString(URL, url).commit()

    /**
     * Runs [act] with a settings owner and a history owner connected, as the service has, then ends the process:
     * the files are left as they were when [act] returned, in a directory that no leaked connection points at.
     */
    private fun runningApp(act: (EntityCatalogStore, EntityCatalogStore, SqliteStatePreferences) -> Unit) {
        EntityCatalogStore(context).use { settings ->
            EntityCatalogStore(context).use { history ->
                act(settings, history, SqliteStatePreferences(settings, "config"))
                endProcess()
            }
        }
    }

    private fun endProcess() {
        val left = fileBytes()
        val files = context.filesDir
        context = HistoricalCatalogFixture.isolatedContext(application, "$suite/restarted")
        left.forEach { (name, bytes) -> File(database.parentFile, name).writeBytes(bytes) }
        files.copyRecursively(context.filesDir, overwrite = true)
    }

    private fun assertMeetsDamage(read: () -> Unit) {
        assertThrows(SQLiteDatabaseCorruptException::class.java) { read() }
        assertTrue("Android's own handler would delete the file", database.exists())
        assertTrue("the next start is told", restartWanted())
    }

    private fun restartWanted(processAgeMs: Long = 0) = EntityCatalogStorePreOpen.damageRestartDelay(context, processAgeMs) == 0L

    private fun passesTheCheck(): Boolean {
        val copy = database.copyTo(File(context.cacheDir, "check.db"), overwrite = true)
        return SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
        }.also { SQLiteDatabase.deleteDatabase(copy) }
    }

    private fun history(room: String) = (1L..1_000L).map { minute ->
        AmbientMinuteAggregate(
            AmbientHistoryKey(room, "panel", NOW / 60_000 - minute),
            luxIntegral = 6e5, coverageMs = 60_000, minLux = 10.0, maxLux = 10.0, lastLux = 10.0, sampleCount = 6,
        )
    }

    private fun settingsTheIndexShows(): Int {
        val copy = database.copyTo(File(context.cacheDir, "index.db"), overwrite = true)
        return SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT state_key FROM app_state INDEXED BY $INDEX_OF_TIMES WHERE namespace='config'", null).use { it.count }
        }.also { SQLiteDatabase.deleteDatabase(copy) }
    }

    private fun <T> readFile(read: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READWRITE).use(read)

    private fun settingsInTheTable(group: String): Map<String, String> = readFile { db ->
        db.rawQuery("SELECT state_key,value_text FROM app_state NOT INDEXED WHERE namespace=?", arrayOf(group))
            .use { rows -> buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getString(1)) } }
    }

    private fun rowOf(setting: String, group: String = "config"): Int = readFile { db ->
        db.rawQuery("SELECT rowid FROM app_state NOT INDEXED WHERE namespace=? AND state_key=?", arrayOf(group, setting))
            .use { assertTrue(it.moveToFirst()); it.getInt(0) }
    }

    /** Lets the index of names say that [setting] is in [row]. Row numbers of two bytes keep the page valid. */
    private fun pointNameAt(setting: String, row: Int) =
        replaceEntry("config$setting" + twoBytes(rowOf(setting)), "config$setting" + twoBytes(row))

    /** The same in the index of times, whose entries hold the group, the time in six bytes and the row. */
    private fun pointTimeAt(setting: String, row: Int) {
        val time = readFile { db ->
            db.rawQuery("SELECT updated_at FROM app_state NOT INDEXED WHERE state_key=?", arrayOf(setting)).use { it.moveToFirst(); it.getLong(0) }
        }
        val group = "config" + (5 downTo 0).joinToString("") { (time shr (8 * it) and 0xFF).toInt().toChar().toString() }
        replaceEntry(group + twoBytes(rowOf(setting)), group + twoBytes(row))
    }

    private fun replaceEntry(entry: String, with: String) {
        val bytes = String(database.readBytes(), Charsets.ISO_8859_1)
        val at = bytes.indexOf(entry)
        assertTrue("precondition: one entry", at >= 0 && at == bytes.lastIndexOf(entry) && entry.length == with.length)
        RandomAccessFile(database, "rw").use {
            it.seek(at.toLong())
            it.write(with.toByteArray(Charsets.ISO_8859_1))
        }
        assertTrue("precondition: the check passes the file", passesTheCheck())
    }

    /** Where the two bytes of a setting's row number start: before the eight that describe its columns. */
    private fun cellOf(setting: String): Int {
        val bytes = String(database.readBytes(), Charsets.ISO_8859_1)
        val at = bytes.indexOf("config${setting}string")
        assertTrue("precondition: one row", at >= 0 && at == bytes.lastIndexOf("config${setting}string"))
        assertEquals("precondition: the length of the description", 8, bytes[at - 8].code)
        return at - 10
    }

    private fun twoBytes(row: Int): String {
        assertTrue("precondition: $row takes two bytes", row in 128..32_767)
        return "${(row shr 8).toChar()}${(row and 0xFF).toChar()}"
    }

    /** The app's context as a separate process would hold it, so no state cached by another test is reused. */
    private fun ownProcess(): Context {
        val panel = context
        return object : ContextWrapper(panel) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName() = "${panel.packageName}.$suite"
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                panel.getSharedPreferences("damaged-$name", mode)
        }
    }

    // ---- Doing the damage ----

    /** The copy an upgrade takes before it changes the schema, so it is one version behind. */
    private fun snapshotFromTheLastUpgrade() {
        database.copyTo(snapshot)
        RandomAccessFile(snapshot, "rw").use {
            it.seek(USER_VERSION_OFFSET)
            it.writeInt(EntityCatalogSchema.CURRENT_VERSION - 1)
        }
    }

    private fun removeMainFiles() = listOf(database, wal, shm).forEach { it.delete() }

    private fun damage(file: File, offset: Int, count: Int, byte: Int = 0xA5) {
        RandomAccessFile(file, "rw").use {
            it.seek(offset.toLong())
            it.write(ByteArray(count) { byte.toByte() })
        }
    }

    private fun damagePage(pages: DatabasePages, page: Int) = damage(database, pages.offsetOf(page), pages.size)

    /** Finds a table's pages from the b-tree page headers in the file. */
    private class DatabasePages(file: File, private val roots: Map<String, Int>) {
        private val bytes = file.readBytes()
        val size = short(bytes, 16).let { if (it == 1) 65_536 else it }

        fun offsetOf(page: Int) = (page - 1) * size

        fun rootOf(name: String) = roots.getValue(name)

        fun middleLeafOf(name: String): Int {
            val leaves = leaves(rootOf(name))
            assertTrue("$name must have several pages", leaves.size >= 2)
            return leaves[leaves.size / 2]
        }

        /** Where the middle entry of a leaf page starts in the file. */
        fun middleEntryOf(leaf: Int): Int {
            val start = offsetOf(leaf)
            return start + short(bytes, start + 8 + 2 * (short(bytes, start + 3) / 2))
        }

        private fun leaves(page: Int): List<Int> {
            val start = offsetOf(page)
            val interior = bytes[start].toInt() == INTERIOR_INDEX || bytes[start].toInt() == INTERIOR_TABLE
            if (!interior) return listOf(page)
            val children = (0 until short(bytes, start + 3)).map { int(bytes, start + short(bytes, start + 12 + 2 * it)) }
            return (children + int(bytes, start + 8)).flatMap(::leaves)
        }
    }

    /** The frames of a write-ahead log, grouped by the save that wrote them. */
    private class WalFrames(file: File) {
        class Frame(val offset: Int, val page: Int, val ends: Boolean)

        private val bytes = file.readBytes()
        val frameSize = FRAME_HEADER + int(bytes, 8)
        val frames = (HEADER..bytes.size - frameSize step frameSize).map { Frame(it, int(bytes, it), int(bytes, it + 4) != 0) }
        val saves = buildList<List<Frame>> {
            var save = emptyList<Frame>()
            frames.forEach { frame -> save = save + frame; if (frame.ends) { add(save); save = emptyList() } }
        }

        companion object {
            const val HEADER = 32
            const val FRAME_HEADER = 24
        }
    }

    private companion object {
        /** Where the database header keeps the schema version. */
        const val USER_VERSION_OFFSET = 60L
        const val INTERIOR_INDEX = 2
        const val INTERIOR_TABLE = 5
        const val OPENED = "opened schema ${EntityCatalogSchema.CURRENT_VERSION}"
        const val URL = "ha_url"
        const val MIDDLE_SETTING = "setting_150"
        const val JOURNAL = "live-setting-journal"
        const val OTHER_GROUP = "wifi-stability"

        /** SQLite's own index for the key of the settings table. */
        const val INDEX_OF_NAMES = "sqlite_autoindex_app_state_1"
        const val INDEX_OF_TIMES = "ix_app_state_updated"
        val FRESH_AND_EMPTY = Start("fresh", emptyMap<String, String>())
        val NOW = System.currentTimeMillis()
        val SETTINGS = mapOf(URL to "https://ha.example.test") +
            (0 until 300).associate { "setting_%03d".format(it) to "value $it ".padEnd(150, '.') }

        fun short(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 0xFF shl 8) or (bytes[at + 1].toInt() and 0xFF)
        fun int(bytes: ByteArray, at: Int) = (short(bytes, at) shl 16) or short(bytes, at + 2)
    }
}
