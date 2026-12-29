package io.panelassistant.android.storage

import io.panelassistant.android.dashboard.EntityCatalogSchema
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.HelperInstallStaging
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The largest files the app leaves behind: APKs and helpers staged for an install, and copies of its database. Each
 * goes once nothing can use it, and a file that something still uses stays however old it is.
 */
class KeptInstallAndDatabaseFilesTest {
    private lateinit var root: File
    private val cacheDir get() = File(root, "cache")
    private val filesDir get() = File(root, "files")
    private val databases get() = File(root, "databases")
    private val current = EntityCatalogSchema.CURRENT_VERSION

    private val now = 1_800_000_000_000L
    private val processStart = now - 2L * DISPOSABLE_ORPHAN_MINIMUM_AGE_MS
    private val old = processStart - 2L * DISPOSABLE_ORPHAN_MINIMUM_AGE_MS

    @Before fun createDirectory() {
        root = scratchDirectory("kept-files").toFile()
    }

    @After fun removeDirectory() {
        root.deleteRecursively()
    }

    private fun file(directory: File, name: String, modified: Long = old): File = File(directory, name).apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(100))
        assertTrue(setLastModified(modified))
    }

    private fun sweep(
        outsideReadersDone: Boolean = true,
        bundledHelperName: () -> String = { "helper-" + "a".repeat(64) },
        lowStorage: Boolean = false,
        whileDatabaseCopiesIdle: (() -> Boolean?) -> Boolean? = { delete -> delete() },
    ) = appOwnedDisposableFileRules(
        cacheDir, filesDir,
        outsideReadersDone = outsideReadersDone,
        bundledHelperName = bundledHelperName,
        lowStorage = { lowStorage },
        whileDatabaseCopiesIdle = whileDatabaseCopiesIdle,
    ) { true }.map(DisposableFileSweeper(processStart, nowMillis = { now })::sweep)

    private fun assertKept(vararg files: File) = files.forEach { assertTrue("${it.name} is still used", it.exists()) }

    private fun assertGone(vararg files: File) = files.forEach { assertFalse("${it.name} has no use left", it.exists()) }

    @Test fun anApkStagedForAnOlderHelperGoesOnceNoInstallCanStillReadIt() {
        val staging = File(filesDir, "helper-install-staging")
        val left = file(staging, "hapaneld-helper-install-1.apk")
        val installing = checkNotNull(HelperInstallStaging.shared.claim(file(root, "update.apk"), staging))
        val stranger = file(staging, "notes.apk")
        try {
            sweep(outsideReadersDone = false)
            // The helper outlives the app, so it can still be reading what an earlier process gave it.
            assertKept(left, installing)

            val results = sweep()

            assertGone(left)
            assertKept(installing, stranger)
            assertEquals(100L, results.sumOf { it.bytesFreed })
        } finally {
            HelperInstallStaging.shared.release(installing, delete = true)
        }
    }

    @Test fun aHelperOfAnEarlierBuildGoesAndTheOneThisBuildHandsOutStays() {
        val directory = File(cacheDir, "adb-recovery")
        val handedOut = file(directory, "helper-" + "a".repeat(64))
        val earlier = file(directory, "helper-" + "b".repeat(64))
        // Panel Assistant returns its lease on this one, and that deletes it.
        val leased = file(directory, "managed-" + "b".repeat(64))

        sweep(outsideReadersDone = false)
        assertKept(handedOut, earlier, leased)
        sweep(bundledHelperName = { error("asset unreadable") })
        assertKept(handedOut, earlier, leased)

        sweep()
        assertGone(earlier)
        assertKept(handedOut, leased)
    }

    @Test fun aStagedWebViewGoesOnlyWhenItsOwnerLetsItGo() {
        val stage = file(File(filesDir, "webview-install"), "c".repeat(64) + ".apk")
        val receipt = file(File(filesDir, "webview-install"), "receipt.json")

        sweep()

        // WebViewUpdateTest covers what the owner decides; with no owner to ask, the file stays.
        assertKept(stage, receipt)
    }

    @Test fun aDatabaseCopyCutShortGoesAtAnyStorageUnlessTheDatabaseIsBusy() {
        val cutShort = file(databases, "ha-paneld.db.v${current - 1}.premigrate.tmp")

        sweep(whileDatabaseCopiesIdle = { null })
        assertKept(cutShort)

        sweep(outsideReadersDone = false)
        assertGone(cutShort)
    }

    @Test fun aDatabaseCopyTheRunningUpgradeWritesStays() {
        val writing = file(databases, "ha-paneld.db.v${current - 1}.premigrate.tmp", modified = processStart + 1_000L)

        sweep(lowStorage = true)

        assertKept(writing)
    }

    @Test fun onlyLowStorageRemovesADatabaseCopyAndNeverTheOneARollbackRestores() {
        val older = file(databases, "ha-paneld.db.v${current - 1}.premigrate")
        val setAside = file(databases, "ha-paneld.db.v${current + 2}.superseded")
        val newerBuilds = file(databases, "ha-paneld.db.v${current + 1}.premigrate")
        val used = listOf(
            "ha-paneld.db.v$current.premigrate",
            "ha-paneld.db", "ha-paneld.db-wal", "ha-paneld.db-shm",
            ".ha-paneld.db.restore.v1", ".ha-paneld.db.restore.prepared.v1",
            // SQLite wrote beside this copy, so it is not one the app set aside.
            "ha-paneld.db.v${current + 3}.superseded", "ha-paneld.db.v${current + 3}.superseded-wal",
        ).map { file(databases, it) }.toTypedArray()

        sweep()
        assertKept(older, setAside, newerBuilds, *used)
        sweep(lowStorage = true, outsideReadersDone = false)
        assertKept(older, setAside, newerBuilds, *used)
        sweep(lowStorage = true, whileDatabaseCopiesIdle = { null })
        assertKept(older, setAside, newerBuilds, *used)

        sweep(lowStorage = true)
        assertGone(older, setAside, newerBuilds)
        assertKept(*used)
    }
}
