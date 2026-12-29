package io.panelassistant.android

import android.database.SQLException
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.CancellationSignal
import io.panelassistant.android.storage.ProcessStartWallClock
import io.panelassistant.android.storage.StorageHealthObservation
import io.panelassistant.android.storage.StorageHealthRuntime
import io.panelassistant.android.storage.StorageQuickCheck
import io.panelassistant.android.storage.VacuumOutcome
import io.panelassistant.android.storage.VacuumResult
import io.panelassistant.android.storage.WalCheckpointOutcome
import io.panelassistant.android.storage.WalCheckpointResult
import io.panelassistant.android.util.InstallProgress
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The service's storage-health owner, driven through the entry points the service calls: the status
 * refresh, the daily check started at runtime start, and close at teardown. The database is a fake
 * that records which operations ran, because what matters is whether maintenance touched the data.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServiceStorageHealthTest {
    private open class RecordingDatabase(private val observation: StorageHealthObservation) : ServiceStorageHealth.Database {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun storageHealthObservation(cancellationSignal: CancellationSignal): StorageHealthObservation {
            calls += "observe"
            return observation
        }

        override fun enforceHistoryRetention(): Boolean {
            calls += "retention"
            return false
        }

        override fun truncateDatabaseWal(): WalCheckpointOutcome {
            calls += "checkpoint"
            return WalCheckpointOutcome(WalCheckpointResult.NOT_NEEDED, 0L, 0L)
        }

        override fun writeVerifiedConfigurationBackup(): Boolean {
            calls += "backup"
            return false
        }

        override fun vacuumDatabase(): VacuumOutcome {
            calls += "vacuum"
            return VacuumOutcome(VacuumResult.FAILED)
        }
    }

    private val root: File = Files.createTempDirectory("service-storage-health").toFile()

    /** Real directories, so the remediation sweep has somewhere to look when a test reaches it. */
    private val context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, "databases/$name")
        override fun getApplicationInfo(): ApplicationInfo =
            ApplicationInfo().apply { sourceDir = File(root, "base.apk").path }
    }

    /** The health authority is process-wide: start every test from a clean, unlatched state. */
    @Before fun clearDatabaseFailureLatch() {
        StorageHealthRuntime.refresh(observation(usedPercent = 50))
        StorageHealthRuntime.recordDatabaseWriteSuccess()
        // A process that has run for two hours; the clock since boot stands at zero here.
        ProcessStartWallClock.capture(System.currentTimeMillis(), -2 * HOUR_MS)
    }

    @Test fun aStatusRefreshReportsTheCleanObservationItJustTook() = runBlocking {
        val taken = observation(usedPercent = 50)
        val database = RecordingDatabase(taken)

        val snapshot = unit(database, CoroutineScope(coroutineContext)).refreshStorageHealthForStatus()

        assertNotNull("a clean observation earns a status snapshot", snapshot)
        assertEquals(taken.checkedAtMillis, snapshot!!.checkedAtMillis)
        assertEquals(listOf("observe"), database.calls)
    }

    @Test fun aStoppingServiceTakesNoObservationForStatus() = runBlocking {
        val database = RecordingDatabase(observation(usedPercent = 50))

        val snapshot = unit(database, CoroutineScope(coroutineContext), stopping = true).refreshStorageHealthForStatus()

        assertNull(snapshot)
        assertEquals(emptyList<String>(), database.calls)
    }

    @Test fun nothingReadsTheDatabaseAfterTheOwnerCloses() = runBlocking {
        val database = RecordingDatabase(observation(usedPercent = 50))
        val health = unit(database, CoroutineScope(coroutineContext))

        health.close()

        assertNull(health.refreshStorageHealthForStatus())
        assertEquals(emptyList<String>(), database.calls)
    }

    @Test fun aDatabaseFailureReachesTheServiceUntilTheOwnerCloses() = runTest {
        var failures = 0
        val unit = unit(RecordingDatabase(observation(usedPercent = 10)), backgroundScope)
        unit.subscribe({}, { failures++ })
        StorageHealthRuntime.recordDatabaseFailure("test", SQLException("damaged"))
        assertEquals(1, failures)
        unit.close()
        StorageHealthRuntime.recordDatabaseFailure("test", SQLException("damaged"))
        assertEquals(1, failures)
    }

    @Test fun theDailyCheckOnAHealthyPanelConvergesHistoryRetention() = runTest {
        val database = RecordingDatabase(observation(usedPercent = 50))
        val health = unit(database, backgroundScope)

        health.startStorageHealthChecks()
        runCurrent()

        assertEquals(listOf("observe", "retention"), database.calls)
        health.close()
    }

    @Test fun remediationUnderPressureLeavesTheDataAloneWhileACompanionOperationOwnsIt() = runTest {
        val database = RecordingDatabase(observation(usedPercent = 90))
        val health = unit(database, backgroundScope, companionPending = true)

        health.startStorageHealthChecks()
        runCurrent()

        assertTrue("the daily check must still observe", "observe" in database.calls)
        for (write in listOf("retention", "checkpoint", "backup", "vacuum")) {
            assertFalse("$write must wait for the companion operation", write in database.calls)
        }
        health.close()
    }

    @Test fun remediationUnderPressurePrunesHistoryWhenNothingElseOwnsTheData() = runTest {
        val database = RecordingDatabase(observation(usedPercent = 90))
        val health = unit(database, backgroundScope, companionPending = false)

        health.startStorageHealthChecks()
        runCurrent()

        assertTrue("retention runs under pressure: ${database.calls}", "retention" in database.calls)
        health.close()
    }

    /** What a bundled-engine build leaves behind, written moments ago, beside files that are not the engine's. */
    @Test fun aNormalBuildRemovesTheFilesABundledEngineLeft() = runTest {
        val left = listOf(
            "files/mozilla/profiles.ini",
            "files/mozilla/ab12cd34.default/cookies.sqlite",
            "files/mozilla/Crash Reports/events/one",
            "files/geckoview-config.yaml",
            "cache/ab12cd34.default/cache2/entries/one",
        ).map(::write)
        val others = listOf(
            "files/settings.json",
            "cache/WebView/Default/one",
            // Another writer's folder, though the engine's own folder holds one of the same name.
            "cache/Crash Reports/one",
            "cache/ef56ab78.default/one",
        ).map(::write)
        val outside = write("outside/one")
        Files.createSymbolicLink(File(root, "files/mozilla/ab12cd34.default/link").toPath(), outside.parentFile!!.toPath())
        val health = unit(RecordingDatabase(observation(usedPercent = 50)), backgroundScope)

        health.startStorageHealthChecks()
        runCurrent()

        if (DashboardEngine.bundled == null) {
            assertEquals("everything the engine left is gone", emptyList<File>(), left.filter { it.exists() })
            assertFalse(File(root, "files/mozilla").exists())
            assertFalse(File(root, "cache/ab12cd34.default").exists())
        } else {
            assertEquals("a build with the engine keeps the engine's files", left, left.filter { it.exists() })
        }
        assertEquals("nothing else is touched", others + outside, (others + outside).filter { it.exists() })
        health.close()
    }

    @Test fun aFailedDatabaseCheckStillRemovesLeftoverFilesAndKeepsThoseInUse() = runTest {
        val failures = mapOf(
            "the read throws" to object : RecordingDatabase(observation(usedPercent = 50)) {
                override fun storageHealthObservation(cancellationSignal: CancellationSignal): StorageHealthObservation =
                    throw SQLException("damaged")
            },
            "the check finds damage" to RecordingDatabase(observation(usedPercent = 50).copy(quickCheck = StorageQuickCheck.FAILED)),
        )
        for ((failure, database) in failures) {
            val leftover = leftover("cache/hapaneld-dl-1.apk")
            val used = write("cache/hapaneld-dl-2.apk")
            val health = unit(database, backgroundScope)

            health.startStorageHealthChecks()
            advanceTimeBy(60_000L)
            runCurrent()

            assertFalse("$failure: the leftover goes", leftover.exists())
            assertTrue("$failure: this process may still use its own file", used.exists())
            assertFalse("$failure: the database is left alone", "retention" in database.calls)
            health.close()
        }
    }

    @Test fun leftoverFilesWaitWhileACompanionOperationOwnsTheDataAndGoAtALaterRound() = runTest {
        var pending = true
        val leftover = leftover("files/helper-install-staging/hapaneld-helper-install-1.apk")
        val health = ServiceStorageHealth(
            context, backgroundScope, { false }, RecordingDatabase(observation(usedPercent = 50)), { pending }, { _, _ -> null },
        )

        health.startStorageHealthChecks()
        runCurrent()
        assertTrue(leftover.exists())

        pending = false
        advanceTimeBy(HOUR_MS + 1)
        runCurrent()
        assertFalse(leftover.exists())
        health.close()
    }

    /** At low storage the copy a rollback set aside goes, but not while anything can be about to use it. */
    @Test fun lowStorageRemovesADatabaseCopyOnlyWhileNothingCanUseOne() = runTest {
        val copy = leftover("databases/ha-paneld.db.v99.superseded")
        fun afterOneRound(database: RecordingDatabase, freeBytes: Long? = LOW_SPACE): Boolean {
            val health = unit(database, backgroundScope, freeBytes = { freeBytes })
            health.startStorageHealthChecks()
            runCurrent()
            health.close()
            return copy.exists()
        }
        val low = observation(usedPercent = 90)

        val installing = checkNotNull(InstallProgress.start("app"))
        assertTrue("an install may be about to start the build that needs it", afterOneRound(RecordingDatabase(low)))
        InstallProgress.finish(installing, "done")
        val restoring = write("databases/.ha-paneld.db.restore.v1")
        assertTrue("a restore is not finished", afterOneRound(RecordingDatabase(low)))
        assertTrue(restoring.delete())
        assertTrue("a damaged database may need it", afterOneRound(RecordingDatabase(low.copy(quickCheck = StorageQuickCheck.FAILED))))
        clearDatabaseFailureLatch()
        assertTrue("storage is not low", afterOneRound(RecordingDatabase(observation(usedPercent = 50)), LOW_SPACE + 1))
        val largeLog = observation(usedPercent = 50).copy(walBytes = 64L * 1024L * 1024L)
        assertTrue("a large write-ahead log is not low storage", afterOneRound(RecordingDatabase(largeLog), LOW_SPACE + 1))
        assertTrue("storage the app cannot read is not low storage", afterOneRound(RecordingDatabase(largeLog), null))

        assertFalse(afterOneRound(RecordingDatabase(low)))
    }

    /** The good check before it says nothing about the database now. */
    @Test fun aDatabaseCopyStaysAfterALaterCheckThatCouldNotReadTheDatabase() = runTest {
        var readable = true
        var free = LOW_SPACE + 1
        val database = object : RecordingDatabase(observation(usedPercent = 90)) {
            override fun storageHealthObservation(cancellationSignal: CancellationSignal): StorageHealthObservation =
                if (readable) super.storageHealthObservation(cancellationSignal) else throw SQLException("not read")
        }
        val copy = leftover("databases/ha-paneld.db.v99.superseded")
        val health = unit(database, backgroundScope, freeBytes = { free })
        health.startStorageHealthChecks()
        runCurrent()

        readable = false
        free = LOW_SPACE
        assertNull(health.refreshStorageHealthForStatus())
        advanceTimeBy(HOUR_MS + 1)
        runCurrent()
        assertTrue(copy.exists())

        readable = true
        advanceTimeBy(24 * HOUR_MS)
        runCurrent()
        assertFalse(copy.exists())
        health.close()
    }

    private fun leftover(path: String) = write(path).apply { assertTrue(setLastModified(System.currentTimeMillis() - 4 * HOUR_MS)) }

    private fun write(path: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText("left") }

    private fun unit(
        database: ServiceStorageHealth.Database,
        scope: CoroutineScope,
        stopping: Boolean = false,
        companionPending: Boolean = false,
        freeBytes: (File) -> Long? = { null },
    ) = ServiceStorageHealth(context, scope, { stopping }, database, { companionPending }, { _, _ -> null }, freeBytes)

    /** A clean SQLite read on a 10 GiB filesystem with [usedPercent] of it used and an empty WAL. */
    private fun observation(usedPercent: Int): StorageHealthObservation {
        val total = 10L * 1024L * 1024L * 1024L
        return StorageHealthObservation(
            checkedAtMillis = System.currentTimeMillis(),
            usableBytes = total / 100L * (100L - usedPercent),
            totalBytes = total,
            mainDatabaseBytes = 4L * 1024L * 1024L,
            walBytes = 0L,
            sidecarBytes = 0L,
            pageSizeBytes = 4096L,
            pageCount = 1024L,
            freelistCount = 0L,
            schemaVersion = 14,
            quickCheck = StorageQuickCheck.OK,
        )
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        /** The most free space that still counts as low. */
        const val LOW_SPACE = 512L * 1024L * 1024L
    }
}
