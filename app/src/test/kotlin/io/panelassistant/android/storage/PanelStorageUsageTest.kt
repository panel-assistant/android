package io.panelassistant.android.storage

import io.panelassistant.android.testsupport.scratchDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PanelStorageUsageTest {
    @Test fun namedStorageCategoriesExcludeUnrelatedFilesAndUseApparentBytes() {
        val data = scratchDirectory("storage-usage")
        try {
            val paths = paths(data)
            paths.apk[0].write(19)
            paths.apk[1].write(11)
            data.resolve("install/oat/arm/base.odex").write(29)
            paths.database.write(17)
            data.resolve("db/ha-paneld.db-wal").write(13)
            data.resolve("db/ha-paneld.db-shm").write(113)
            data.resolve("cache/WebView/Default/HTTP Cache/Cache_Data/cache").write(23)
            data.resolve("cache/org.chromium.android_webview/old").write(31)
            data.resolve("cache/WebView/Default/HTTP Cache/Code Cache/js/script").write(101)
            data.resolve("cache/WebView/Default/HTTP Cache/Code Cache/wasm/module").write(127)
            data.resolve("app_webview/Default/Cookies").write(43)
            data.resolve("files/panel-screenshots/" + "a".repeat(64) + ".png").write(37)
            data.resolve("files/last-panel-screenshot.png").write(7)
            data.resolve("no_backup/panel-log-spool/journal").write(41)
            data.resolve("no_backup/panel-log-spool/compact").write(5)
            data.resolve("cache/Crash Reports/pending/report.dmp").write(3)
            data.resolve("cache/panel-backup-123.zip").write(47)
            data.resolve("cache/apk-upload-456.apk").write(53)
            data.resolve("cache/apk-upload-" + "c".repeat(32) + "-789.apk").write(67)
            data.resolve("cache/companion-capture-123-0/databases/main.db").write(131)
            data.resolve("cache/database-compatibility-123/copy.db").write(137)
            data.resolve("cache/adb-recovery/helper-" + "a".repeat(64)).write(107)
            data.resolve("files/webview-install/" + "b".repeat(64) + ".apk.part").write(61)
            data.resolve("files/webview-install/receipt.json").write(103)
            data.resolve("files/helper-install-staging/hapaneld-helper-install-124.apk").write(59)
            data.resolve("operator-artifact").write(109)
            Files.createSymbolicLink(data.resolve("app_webview/operator"), data.resolve("operator-artifact"))

            val sample = measurePanelStorage(paths, 10L, 100L, 1000L, nowMs = { 0L })
            val categories = sample.json().getJSONObject("categories")
            val expected = mapOf(
                "apk" to 30L, "compiled_code" to 29L, "sqlite_main" to 17L, "sqlite_wal" to 13L,
                "webview_http_cache" to 54L, "webview_profile" to 43L, "screenshots" to 44L,
                "logs" to 49L, "transient_stages" to 287L,
            )
            assertEquals(expected.keys, categories.keys().asSequence().toSet())
            expected.forEach { (name, bytes) -> assertEquals(bytes, categories.getLong(name), name) }
        } finally {
            data.toFile().deleteRecursively()
        }
    }

    @Test fun incompleteLayoutAndEntryBudgetRemainUnavailableWhileKnownEmptyWalIsZero() {
        val data = scratchDirectory("storage-usage-bounds")
        try {
            val paths = paths(data)
            data.resolve("db/ha-paneld.db").write(7)
            data.resolve("cache/WebView/Default/HTTP Cache/Code Cache/js/script").write(11)
            data.resolve("app_webview/Default/subtree/cookies").write(13)
            val sample = measurePanelStorage(paths, 10L, null, null, nowMs = { 0L }, maxEntries = 2)
            val categories = sample.json().getJSONObject("categories")
            assertTrue(categories.has("compiled_code") && categories.isNull("compiled_code"))
            assertTrue(categories.has("webview_http_cache") && categories.isNull("webview_http_cache"))
            assertTrue(categories.has("webview_profile") && categories.isNull("webview_profile"))
            assertEquals(0L, categories.getLong("sqlite_wal"))
            assertEquals(7L, categories.getLong("sqlite_main"))
        } finally {
            data.toFile().deleteRecursively()
        }
    }

    @Test fun statusReturnsLastCompletedSampleWhileOneBackgroundRefreshIsInFlight() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val now = AtomicLong(0)
        val count = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val observer = PanelStorageUsage(scope, { false }, {
            val sampleNumber = count.incrementAndGet()
            if (sampleNumber == 2) {
                entered.countDown()
                check(release.await(5, SECONDS))
            }
            StorageUsageSample(sampleNumber.toLong(), null, null, emptyMap())
        }, now::get)
        try {
            withTimeout(5_000) {
                while (observer.snapshot() == null) delay(1)
            }
            assertEquals(1L, observer.snapshot()?.measuredAtMs)
            now.set(59_999L)
            assertEquals(1L, observer.snapshot()?.measuredAtMs)
            assertEquals(1, count.get())
            now.set(60_000L)
            assertEquals(1L, observer.snapshot()?.measuredAtMs)
            assertTrue(entered.await(5, SECONDS))
            repeat(10) { assertEquals(1L, observer.snapshot()?.measuredAtMs) }
            assertEquals(2, count.get())
            release.countDown()
            withTimeout(5_000) {
                while (observer.snapshot()?.measuredAtMs != 2L) delay(1)
            }
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun theUpdateLimitIsPublishedOnlyWhileItsSampleIsRecent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val now = AtomicLong(0)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val observer = PanelStorageUsage(scope, { false }, {
            if (count.incrementAndGet() > 1) release.await(5, SECONDS)
            StorageUsageSample(1L, 100L, 200L, emptyMap(), maxAppUpdateBytes = 42L)
        }, now::get)
        fun published() = checkNotNull(observer.snapshot()).json()
        try {
            withTimeout(5_000) { while (observer.snapshot()?.maxAppUpdateBytes == null) delay(1) }
            now.set(180_000L)
            assertEquals(42L, published().getLong("max_app_update_bytes"))
            now.set(180_001L)
            assertTrue(published().isNull("max_app_update_bytes"))
            assertEquals(100L, published().getLong("available_bytes"))
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun anUpdateFitsInWhatIsLeftForEveryCopyOneMoreApkAndItsLibraries() {
        assertEquals(25L, largestAppUpdateBytes(100L, apkCopies = 2))
        assertEquals(20L, largestAppUpdateBytes(100L, apkCopies = 3))
        // An abandoned upload is deleted before the next one arrives, so it does not hold the limit down.
        assertEquals(30L, largestAppUpdateBytes(100L, apkCopies = 2, pendingUploadBytes = 20L))
    }

    private fun paths(data: Path) = StorageUsagePaths(
        apk = listOf(data.resolve("install/base.apk"), data.resolve("install/split_config.apk")),
        compiledCode = data.resolve("install/oat"),
        database = data.resolve("db/ha-paneld.db"),
        data = data,
        cache = data.resolve("cache"),
        files = data.resolve("files"),
        noBackup = data.resolve("no_backup"),
    )

    private fun Path.write(bytes: Int) {
        Files.createDirectories(parent)
        Files.write(this, ByteArray(bytes))
    }
}
