package io.panelassistant.android.storage

import android.content.Context
import android.os.StatFs
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.http.ApkUploadStaging
import io.panelassistant.android.util.Cached
import io.panelassistant.android.util.HelperInstallTransaction
import io.panelassistant.android.util.WEBVIEW_STAGE_DIRECTORY
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Background-only metadata; status reads return the last completed sample, including on a slow filesystem. */
internal class PanelStorageUsage(
    private val scope: CoroutineScope,
    private val stopping: () -> Boolean,
    measure: () -> StorageUsageSample,
    nowMs: () -> Long = Cached.MONOTONIC_MS,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        emmcCollector: EmmcWearCollector = EmmcWearCollector(),
        maxAppUpdateBytes: () -> Long?,
        stopping: () -> Boolean,
    ) : this(scope, stopping, {
        val measuredAtMs = System.currentTimeMillis()
        val emmc = runCatching { emmcCollector.snapshot() }.getOrNull()
        try {
            measurePanelStorage(context, measuredAtMs, emmc)
                .copy(maxAppUpdateBytes = maxAppUpdateBytes())
        } catch (_: RuntimeException) {
            // Credential storage or package metadata may be unavailable during startup.
            StorageUsageSample(measuredAtMs, null, null, emptyMap(), emmc)
        }
    })

    private val sample = Cached(SAMPLE_TTL_MS, nowMs, measure)
    private val refreshing = AtomicBoolean()

    /** The last sample at any age, except its update limit: an hours-old one must not decide an update now. */
    fun snapshot(): StorageUsageSample? {
        val ageMs = sample.ageMs()
        if (ageMs >= SAMPLE_TTL_MS && !stopping() && refreshing.compareAndSet(false, true)) {
            val job = scope.launch(Dispatchers.IO) { if (!stopping()) sample.get() }
            job.invokeOnCompletion { refreshing.set(false) }
        }
        val last = sample.peek()
        return if (ageMs > UPDATE_LIMIT_MAX_AGE_MS) last?.copy(maxAppUpdateBytes = null) else last
    }

    private companion object {
        const val SAMPLE_TTL_MS = 60_000L
        const val UPDATE_LIMIT_MAX_AGE_MS = 3 * SAMPLE_TTL_MS
    }
}

internal data class StorageUsageSample(
    val measuredAtMs: Long,
    val availableBytes: Long?,
    val totalBytes: Long?,
    val categories: Map<String, Long?>,
    val emmc: EmmcWearSnapshot? = null,
    val maxAppUpdateBytes: Long? = null,
) {
    fun json(): JSONObject = JSONObject()
        .put("measured_at_ms", measuredAtMs)
        .put("available_bytes", availableBytes ?: JSONObject.NULL)
        .put("total_bytes", totalBytes ?: JSONObject.NULL)
        .put("max_app_update_bytes", maxAppUpdateBytes ?: JSONObject.NULL)
        .put("categories", JSONObject().apply {
            STORAGE_CATEGORIES.forEach { category -> put(category, categories[category] ?: JSONObject.NULL) }
        })
        .apply {
            if (emmc != null) put("emmc", emmc.json())
        }
}

private val STORAGE_CATEGORIES = listOf(
    "apk", "compiled_code", "sqlite_main", "sqlite_wal", "webview_http_cache", "webview_profile",
    "screenshots", "logs", "transient_stages",
)

private fun measurePanelStorage(
    context: Context,
    measuredAtMs: Long,
    emmc: EmmcWearSnapshot? = null,
): StorageUsageSample {
    val info = context.applicationInfo
    val data = context.dataDir.toPath()
    val apk = info.sourceDir?.let { File(it).toPath() }
    val paths = StorageUsagePaths(
        apk = if (apk == null) emptyList() else (listOf(apk) + info.splitSourceDirs.orEmpty().map { File(it).toPath() }).distinct(),
        compiledCode = apk?.parent?.resolve("oat"),
        database = data.resolve("databases").resolve(EntityCatalogStore.DATABASE_NAME),
        data = data,
        cache = data.resolve("cache"),
        files = data.resolve("files"),
        noBackup = data.resolve("no_backup"),
    )
    val filesystem = try {
        StatFs(paths.data.toString())
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }
    return measurePanelStorage(paths, measuredAtMs, filesystem?.availableBytes, filesystem?.totalBytes, emmc = emmc)
}

internal data class StorageUsagePaths(
    val apk: List<Path>,
    val compiledCode: Path?,
    val database: Path,
    val data: Path,
    val cache: Path,
    val files: Path,
    val noBackup: Path,
)

internal fun measurePanelStorage(
    paths: StorageUsagePaths,
    measuredAtMs: Long,
    availableBytes: Long?,
    totalBytes: Long?,
    nowMs: () -> Long = Cached.MONOTONIC_MS,
    maxEntries: Int = 8192,
    emmc: EmmcWearSnapshot? = null,
): StorageUsageSample {
    val started = nowMs()
    val reader = StorageMetadata { nowMs() - started < 200L }
    fun tree(root: Path, relative: String, absent: Long? = 0L): Long? = reader.observe {
        it.tree(root, relative, maxEntries) ?: absent
    }
    fun files(root: Path, relative: String, names: Regex): Long? = reader.observe {
        it.namedFiles(root, relative, names, maxEntries)
    }
    val apk = reader.observe { probe ->
        paths.apk.takeIf { it.isNotEmpty() && it.size <= maxEntries }
            ?.fold(0L) { bytes, path -> Math.addExact(bytes, probe.file(path) ?: return@observe null) }
    }
    val compiledCode = paths.compiledCode?.let { tree(it.parent, it.fileName.toString(), absent = null) }
    val sqliteMain = reader.observe { it.file(paths.database) }
    val sqliteWal = reader.observe { it.file(paths.database.resolveSibling(paths.database.fileName.toString() + "-wal")) ?: 0L }
    val screenshots = sumKnown(
        reader.observe { it.file(paths.files.resolve("last-panel-screenshot.png")) ?: 0L },
        files(paths.files, SCREENSHOT_DIRECTORY, SCREENSHOT_NAMES),
    )
    val logs = sumKnown(
        files(paths.noBackup, "panel-log-spool", LOG_SPOOL_NAMES),
        tree(paths.cache, "Crash Reports"),
    )
    val stages = sumKnown(
        files(paths.cache, "", CACHE_STAGE_NAMES),
        files(paths.files, HelperInstallTransaction.STAGING_DIR, HELPER_STAGE_NAMES),
        files(paths.files, WEBVIEW_STAGE_DIRECTORY, WEBVIEW_STAGE_NAMES),
    )
    val httpCache = reader.observe {
        // Chromium stores compiled JavaScript and Wasm in a sibling of Cache_Data.
        val modern = it.tree(paths.cache, "WebView/Default/HTTP Cache/Cache_Data", maxEntries)
        val legacy = it.tree(paths.cache, "org.chromium.android_webview", maxEntries)
        if (modern == null && legacy == null) null else Math.addExact(modern ?: 0L, legacy ?: 0L)
    }
    val profile = tree(paths.data, "app_webview", absent = null)
    return StorageUsageSample(measuredAtMs, availableBytes, totalBytes, linkedMapOf(
        "apk" to apk,
        "compiled_code" to compiledCode,
        "sqlite_main" to sqliteMain,
        "sqlite_wal" to sqliteWal,
        "webview_http_cache" to httpCache,
        "webview_profile" to profile,
        "screenshots" to screenshots,
        "logs" to logs,
        "transient_stages" to stages,
    ), emmc)
}

private fun sumKnown(vararg components: Long?): Long? {
    return try {
        components.fold(0L) { sum, bytes -> Math.addExact(sum, bytes ?: return null) }
    } catch (_: ArithmeticException) {
        null
    }
}

private val SCREENSHOT_NAMES = Regex("""[0-9a-f]{64}\.png(\.new)?|current(\.new)?""")
private val LOG_SPOOL_NAMES = Regex("""journal|compact""")
private val CACHE_STAGE_NAMES = Regex(
    ApkUploadStaging.fileName.pattern +
        """|(hapaneld-dl-|hapaneld-prepared-)[0-9]+\.apk|hapaneld-helper-[0-9]+\.bin""" +
        """|panel-backup-[0-9]+\.(zip|hpb)|panel-restore-[0-9]+\.(upload|plain)""" +
        """|(entity-filter|entity-overrides|entity-served|profile|app-state)-(backup|restore)-[0-9]+\.payload""" +
        """|companion-restore-[0-9]+\.payload|companion-prepare-[0-9]+\.db(-wal|-shm|-journal)?""" +
        """|database-recovery-[0-9]+\.db|bundle[0-9]+\.zip""",
)
internal val HELPER_STAGE_NAMES = Regex(HelperInstallTransaction.STAGING_PREFIX + """[0-9]+\.apk""")
internal val WEBVIEW_STAGE_NAMES = Regex("""[0-9a-f]{64}\.apk(\.part)?""")

private class StorageMetadata(private val withinTime: () -> Boolean) {
    fun observe(read: (StorageMetadata) -> Long?): Long? = try {
        checkBudget(withinTime())
        read(this)
    } catch (_: IOException) {
        null
    } catch (_: DirectoryIteratorException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    fun file(path: Path): Long? = attributes(path)?.let {
        if (!it.isRegularFile) throw IOException("expected app-owned file")
        it.size()
    }

    fun tree(root: Path, relative: String, maxEntries: Int): Long? {
        val directory = directory(root, relative) ?: return null
        var remaining = maxEntries
        fun count(path: Path, depth: Int): Long {
            checkBudget(depth <= 12)
            var bytes = 0L
            Files.newDirectoryStream(path).use { entries ->
                for (entry in entries) {
                    checkBudget(remaining-- > 0 && withinTime())
                    val attributes = attributes(entry) ?: continue
                    val size = when {
                        attributes.isRegularFile -> attributes.size()
                        attributes.isDirectory -> count(entry, depth + 1)
                        else -> 0L
                    }
                    bytes = Math.addExact(bytes, size)
                }
            }
            return bytes
        }
        return count(directory, 0)
    }

    fun namedFiles(root: Path, relative: String, names: Regex, maxEntries: Int): Long {
        val directory = directory(root, relative) ?: return 0L
        var remaining = maxEntries
        var bytes = 0L
        Files.newDirectoryStream(directory).use { entries ->
            for (entry in entries) {
                checkBudget(remaining-- > 0 && withinTime())
                if (names.matches(entry.fileName.toString())) bytes = Math.addExact(bytes, file(entry) ?: 0L)
            }
        }
        return bytes
    }

    private fun directory(root: Path, relative: String): Path? {
        var directory = root
        if (!isDirectory(directory)) return null
        for (level in relative.split('/').filter { it.isNotEmpty() }) {
            directory = directory.resolve(level)
            if (!isDirectory(directory)) return null
        }
        return directory
    }

    private fun isDirectory(path: Path): Boolean {
        val attributes = attributes(path) ?: return false
        if (!attributes.isDirectory) throw IOException("expected app-owned directory")
        return true
    }

    private fun attributes(path: Path): BasicFileAttributes? {
        checkBudget(withinTime())
        return try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }
    }

    private fun checkBudget(allowed: Boolean) {
        if (!allowed) throw IOException("storage observation budget exhausted")
    }
}
