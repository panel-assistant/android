package io.panelassistant.android.dashboard

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.SQLException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.LinkOption
import io.panelassistant.android.device.profile.PROFILE_PLACEMENT
import android.content.Context
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOutOfMemoryException
import android.database.sqlite.SQLiteTableLockedException
import android.util.Log
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.SettingsInMemory
import io.panelassistant.android.persistence.StateBackupPolicy
import io.panelassistant.android.persistence.decodeStateValue
import io.panelassistant.android.persistence.name
import io.panelassistant.android.storage.DatabaseBusyRetry
import io.panelassistant.android.storage.StorageHealthRuntime
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.createDirectoriesDurably
import io.panelassistant.android.util.guardDbSessionPresent

internal enum class SchemaReconcileAction { NONE, BACKED_UP, RESTORED, PRESERVED_FRESH }

/** What the config vault put back into a freshly created database. */
internal data class ConfigRestore(val settings: Int, val profiles: Int)

/** Result of [reconcilePreOpen]; surfaced via EntityCatalogStorePreOpen.lastSchemaReconcile for health. */
internal data class SchemaReconcile(
    val action: SchemaReconcileAction,
    val fromVersion: Int,
    val toVersion: Int,
    val restoredVersion: Int = 0,
)

internal class DatabaseCompatibilityException(
    val refusal: DatabaseCompatibilityRefusal,
) : SQLException("database compatibility refused: $refusal")

/** Keep a meaningful downgrade outcome visible for the lifetime of the process. */
internal fun retainFirstSchemaReconcile(
    previous: SchemaReconcile?,
    current: SchemaReconcile,
): SchemaReconcile? = when {
    previous == null || previous.action == SchemaReconcileAction.NONE -> current
    current.action == SchemaReconcileAction.NONE -> previous
    else -> previous
}

private const val PREMIGRATE_SUFFIX = "premigrate"

private const val SUPERSEDED_SUFFIX = "superseded"

private const val MAX_PREMIGRATE_BACKUPS = 2

private const val MAX_PREMIGRATE_BYTES = 64L * 1024 * 1024

private const val SPACE_MARGIN_BYTES = 8L * 1024 * 1024

/** Path of the pre-migration snapshot taken at [version] for [target] (a restore source). */
internal fun preMigrationBackupFile(target: File, version: Int): File =
    File(target.parentFile, "${target.name}.v$version.$PREMIGRATE_SUFFIX")

/** Path where a too-new database is preserved for manual recovery (never a restore source). */
internal fun supersededFile(target: File, version: Int): File =
    File(target.parentFile, "${target.name}.v$version.$SUPERSEDED_SUFFIX")

/**
 * Reconcile the on-disk schema version against this build before the database is opened. Pure file
 * operations; [checkpoint] flushes WAL for the real store and is stubbed in tests. A refusal throws
 * before vault, checkpoint, or file mutations so SQLiteOpenHelper cannot bypass the decision.
 */
internal fun reconcilePreOpen(
    target: File,
    boundary: DatabaseCompatibilityBoundary,
    observation: DatabaseCompatibilityObservation,
    keepBackups: Int = MAX_PREMIGRATE_BACKUPS,
    maxBackupBytes: Long = MAX_PREMIGRATE_BYTES,
    freeSpace: (File) -> Long = { it.usableSpace },
    checkpoint: (File) -> Boolean = { true },
    vaultConfig: (File) -> Unit = {},
    revalidateObservation: () -> DatabaseCompatibilityObservation = { observation },
    stageRecovery: (RecoveryDatabaseObservation) -> File? = { it.file },
    restoreTransaction: DatabaseRestoreTransaction = DatabaseRestoreTransaction(target),
    files: DurableFiles = DeviceFiles,
): SchemaReconcile {
    val currentVersion = boundary.maximumSchema
    when (val durable = restoreTransaction.reconcile()) {
        DatabaseRestoreResult.Absent -> Unit
        is DatabaseRestoreResult.Hold -> throw DatabaseRestoreHoldException(durable.reason)
        is DatabaseRestoreResult.Restored -> {
            if (durable.reconcile.toVersion != currentVersion ||
                durable.reconcile.restoredVersion != currentVersion
            ) throw DatabaseRestoreHoldException("database restore receipt is for another schema")
            return durable.reconcile
        }
    }
    val decision = DatabaseCompatibility.decide(
        boundary,
        observation,
        DatabaseOwnerState.RUNTIME_STARTUP,
    )
    if (decision is DatabaseCompatibilityDecision.Refuse) {
        throw DatabaseCompatibilityException(decision.reason)
    }
    // DB_COMPAT_MUTATION_ANCHOR: OBSERVATION_REVALIDATION
    // DB_COMPAT_MUTATION_ANCHOR: RUNTIME_FRESH_REVALIDATION
    // Fresh is only an observation, not a durable state. Reobserve it at the same last pre-open gate as
    // every existing database so a file, recovery, retained sidecar, or unreadable path that appears
    // after the initial observation cannot be opened, created over, or otherwise mutated by the helper.
    val revalidatedObservation = revalidateObservation()
    if (revalidatedObservation != observation ||
        DatabaseCompatibility.decide(
            boundary,
            revalidatedObservation,
            DatabaseOwnerState.RUNTIME_STARTUP,
        ) != decision
    ) {
        throw DatabaseCompatibilityException(
            DatabaseCompatibilityRefusal.DATABASE_CHANGED_AFTER_OBSERVATION,
        )
    }
    if (decision is DatabaseCompatibilityDecision.Fresh) {
        return SchemaReconcile(SchemaReconcileAction.NONE, 0, currentVersion)
    }
    val onDiskVersion = (observation.primary as? PrimaryDatabaseObservation.Readable)?.schema
        ?: throw IllegalStateException("non-fresh decision requires readable primary database")
    if (decision is DatabaseCompatibilityDecision.Direct && onDiskVersion == currentVersion) {
        return SchemaReconcile(SchemaReconcileAction.NONE, onDiskVersion, currentVersion)
    }
    val restore = (decision as? DatabaseCompatibilityDecision.Recover)?.recovery
    val stagedRestore = restore?.let(stageRecovery)
    if (restore != null && stagedRestore == null) {
        throw DatabaseCompatibilityException(
            DatabaseCompatibilityRefusal.DATABASE_CHANGED_AFTER_OBSERVATION,
        )
    }
    // The structure is about to change, the file is about to be replaced, or an older build is about to
    // operate on a newer one. Copy configuration out first, unconditionally: it is a fraction of a
    // percent of the bytes and effectively all of the value, whereas the whole-database snapshot below is
    // deliberately skipped when the file is large or space is short — exactly the conditions under which
    // loss is most likely. It dumps raw rows, so it captures keys this build does not itself understand.
    runCatching { vaultConfig(target) }
    if (decision is DatabaseCompatibilityDecision.Direct && onDiskVersion < currentVersion) {
        // Upgrade imminent: snapshot the pre-migration structure so a later downgrade can roll back.
        // Space-aware and best-effort — an upgrade must never fail for lack of room to archive a copy.
        val backedUp = writePreMigrationBackup(
            target,
            onDiskVersion,
            keepBackups,
            maxBackupBytes,
            freeSpace,
            checkpoint,
            files,
        )
        return SchemaReconcile(
            if (backedUp) SchemaReconcileAction.BACKED_UP else SchemaReconcileAction.NONE,
            onDiskVersion,
            currentVersion,
        )
    }
    try {
        restore ?: throw IllegalStateException("non-direct decision requires recovery")
        when (val restored = restoreTransaction.restore(
            staged = checkNotNull(stagedRestore),
            sourceSchema = onDiskVersion,
            stagedSchema = checkNotNull(restore.namedSchema),
            checkpoint = checkpoint,
        )) {
            DatabaseRestoreResult.Absent -> throw IllegalStateException("database restore did not start")
            is DatabaseRestoreResult.Hold -> throw DatabaseRestoreHoldException(restored.reason)
            is DatabaseRestoreResult.Restored -> return restored.reconcile
        }
    } finally {
        if (stagedRestore != null && stagedRestore != restore?.file) runCatching { stagedRestore.delete() }
    }
}

private data class VersionedFile(val file: File, val version: Int)

private fun listVersioned(target: File, suffix: String): List<VersionedFile> {
    val dir = target.parentFile ?: return emptyList()
    val pattern = Regex("^" + Regex.escape(target.name) + "\\.v(\\d+)\\." + suffix + "$")
    return (dir.listFiles() ?: emptyArray()).mapNotNull { file ->
        pattern.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()?.let { VersionedFile(file, it) }
    }
}

private fun pruneOtherVersions(target: File, suffix: String, version: Int, keep: Int) {
    listVersioned(target, suffix).filter { it.version != version }.sortedByDescending { it.version }.drop(keep.coerceAtLeast(0))
        .forEach { runCatching { it.file.delete() } }
}

private fun writePreMigrationBackup(
    target: File,
    version: Int,
    keepBackups: Int,
    maxBytes: Long,
    freeSpace: (File) -> Long,
    checkpoint: (File) -> Boolean,
    files: DurableFiles,
): Boolean {
    return runCatching {
        if (!target.isFile || !checkpoint(target)) return false
        val size = target.length()
        if (size > maxBytes) return false
        val dir = target.parentFile ?: return false
        val dest = preMigrationBackupFile(target, version)
        val tmp = File(dest.path + ".tmp")
        // A copy cut short earlier can be what leaves too little room for this one.
        if (tmp.exists()) files.delete(tmp)
        // Retain at most keepBackups-1 existing snapshots so the new copy stays within budget, then drop
        // further snapshots while disk space is tight. An upgrade must never fail for lack of room to
        // archive a rollback copy: a reduced or absent backup is acceptable, a failed upgrade is not.
        // An earlier snapshot of this same version holds the new copy's slot until the copy replaces it.
        var keepExisting = (keepBackups - 1).coerceAtLeast(0)
        pruneOtherVersions(target, PREMIGRATE_SUFFIX, version, keepExisting)
        while (freeSpace(dir) < size + SPACE_MARGIN_BYTES && keepExisting > 0) {
            keepExisting--
            pruneOtherVersions(target, PREMIGRATE_SUFFIX, version, keepExisting)
        }
        if (freeSpace(dir) < size + SPACE_MARGIN_BYTES) return false // no room even after pruning — skip
        try {
            files.copyAndSync(target, tmp)
            val installed = tmp.length() == size && files.atomicRename(tmp, dest)
            if (installed) files.syncDirectory(dir)
            installed
        } finally {
            if (tmp.exists()) files.delete(tmp)
        }
    }.getOrDefault(false)
}

/**
 * Reads the live database for a backup without the pre-open checks, which scan the whole file twice and have already
 * passed in this process. Every call opens the file again, so it sees the last commit.
 *
 * Android's default error handler deletes a corrupt database; this read must not, so its handler does nothing.
 * Corruption is recorded here instead, because Android does not call the handler for every corrupt read.
 */
internal fun <T> readLiveCatalog(context: Context, read: (SQLiteDatabase) -> T): T = try {
    readThenClose(
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(EntityCatalogStore.DATABASE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            DatabaseErrorHandler { },
        ),
        { it.close() },
        read,
    )
} catch (failure: SQLiteDatabaseCorruptException) {
    EntityCatalogStorePreOpen.keepDamageForNextStart(context)
    StorageHealthRuntime.recordDatabaseFailure("backup-read", failure)
    throw failure
}

/** Everything that runs before [EntityCatalogStore] opens the database, and the vault that survives it. */
internal object EntityCatalogStorePreOpen {
    /** Mirrors RuntimeProfileRegistry's imported catalog; these live outside the database. */
    private const val IMPORTED_PROFILE_DIRECTORY = "device-profiles/imported"

    /** A profile is a small YAML document; anything larger is not one and is not worth vaulting. */
    private const val MAX_VAULTED_PROFILE_BYTES = 256L * 1024

    /** Beside the generations; [ConfigVault] reads only its own `config-*.vault` names. */
    private const val PROFILE_RESTORE_PENDING = "profile-restore-pending"

    private const val SELECT_STATE_ROWS = "SELECT namespace,state_key,value_type,value_text,updated_at FROM app_state"

    /** SQLite needs a few pages for the log's index; with this much free, an I/O error is not for lack of space. */
    private const val LOG_INDEX_BYTES = 1L * 1024 * 1024

    private const val REPEATED_DAMAGE_RESTART_MS = 10 * 60 * 1000L

    // ---- Schema downgrade safety net (Tier-2). See reconcilePreOpen() below. ----
    internal val DATABASE_RESTORE_OPEN_LEASE = DatabaseRestoreOpenLease()

    private fun retainDatabaseFailure(operation: String, failure: Throwable) {
        if (failure is SQLException) StorageHealthRuntime.recordDatabaseFailure(operation, failure)
    }

    /**
     * Databases, by path, that a store of this process has been cleared to open. From then on a connection may exist,
     * so a corrupt file is refused and left where it is. Read and written under the open lease.
     */
    internal val clearedToOpen = mutableSetOf<String>()

    /** Outcome of the most recent pre-open schema reconciliation, for health reporting. */
    @Volatile
    internal var lastSchemaReconcile: SchemaReconcile? = null

    /**
     * Set when configuration was recovered from the vault into a freshly created database. Read by
     * health so the schema warning can say what actually happened: "settings may have reset" is
     * untrue once they have been restored, and telling an owner to re-enter working configuration is
     * its own kind of damage.
     */
    internal var lastConfigRestore: ConfigRestore? = null
        private set

    /** Runs the authoritative pre-open decision; refusal must prevent SQLiteOpenHelper from opening. */
    internal fun reconcileSchema(context: Context): SchemaReconcile {
        val target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME)
        return try {
            val boundary = EntityCatalogSchema.DATABASE_COMPATIBILITY
            val restore = DatabaseRestoreTransaction(target)
            val resumed = restore.reconcile()
            if (resumed is DatabaseRestoreResult.Hold) {
                throw DatabaseRestoreHoldException(resumed.reason)
            }
            // After a restore this app began, and ahead of everything below, which repairs, copies or replaces files.
            if (target.path !in clearedToOpen) SettingsBeforeVersion1.refuseStored(context)
            val unattended = resumed is DatabaseRestoreResult.Absent && !guardDbSessionPresent(context)
            val damaged = damagedFiles(context)
            fun withVault(found: DatabaseCompatibilityObservation) = try {
                if (
                    found.primary == PrimaryDatabaseObservation.Missing && unattended && damaged.present() &&
                    ConfigVault.newestValid(File(context.filesDir, ConfigVault.VAULT_DIRECTORY)) != null
                ) found.copy(settingsInVault = true) else found
            } catch (failure: ConfigVault.NotReadableNow) {
                found.copy(primary = PrimaryDatabaseObservation.Unreadable(failure.message))
            }
            val observation = withVault(
                if (unattended && target.path !in clearedToOpen) {
                    damaged.observeKeepingDamage { DatabaseCompatibility.observe(context, boundary) }
                } else {
                    DatabaseCompatibility.observe(context, boundary)
                },
            )
            (observation.primary as? PrimaryDatabaseObservation.Unreadable)?.let { unreadable ->
                val failure = SQLException(unreadable.detail ?: "database observation unreadable")
                if (unreadable.reportedCorrupt && target.path in clearedToOpen) keepDamageForNextStart(context)
                retainDatabaseFailure("database-version-read", failure)
            }
            val outcome = reconcilePreOpen(
                target,
                boundary,
                observation,
                checkpoint = ::checkpointDatabaseFile,
                vaultConfig = { database -> vaultConfiguration(context, database) },
                revalidateObservation = { withVault(DatabaseCompatibility.observe(context, boundary)) },
                stageRecovery = { recovery -> stageValidatedRecovery(recovery, context.cacheDir) },
                restoreTransaction = restore,
            )
            lastSchemaReconcile = retainFirstSchemaReconcile(lastSchemaReconcile, outcome)
            clearedToOpen += target.path
            outcome
        } catch (failure: Throwable) {
            retainDatabaseFailure("database-preopen-reconcile", failure)
            throw failure
        }
    }

    /**
     * The running app met damage. Its connections go on saving into the file, so only a start may put it aside: this
     * marks the file for the next one, and the service restarts for that ([damageRestartDelay]). While Guard or a
     * restore may be working on the file, a start leaves it alone, so it gets no mark.
     */
    internal fun keepDamageForNextStart(context: Context) {
        synchronized(damageLock) {
            val damaged = damagedFiles(context)
            val restore = DatabaseRestoreTransaction(context.getDatabasePath(EntityCatalogStore.DATABASE_NAME))
            if (damaged.marked() || guardDbSessionPresent(context) || restore.hasRestoreEvidence()) return
            markedByThisProcess = mark(context, damaged)
        }
        StorageHealthRuntime.recordDatabaseFailure("database-damaged", SQLiteDatabaseCorruptException())
    }

    /** Saves may fail from the mark on, or be lost with the file, so every change after it is copied too. */
    internal fun keepLastSettings(context: Context) {
        synchronized(damageLock) {
            val damaged = damagedFiles(context)
            if (damaged.marked()) mark(context, damaged)
        }
    }

    /** Failing to copy the memory is no reason to stay on a damaged file; failing to mark it is. */
    private fun mark(context: Context, damaged: DamagedDatabaseFiles): Boolean {
        fun <T> logged(step: () -> T) = runCatching(step).onFailure { Log.e("EntityCatalogStore", "damaged database", it) }
        val settings = logged { AppState.inMemory(context, damaged.markedSettings()?.let(SettingsInMemory::decode)).encode() }
        return listOfNotNull(settings.getOrNull(), "".takeUnless { damaged.marked() }).any { logged { damaged.mark(it) }.isSuccess }
    }

    private val damageLock = Any()

    @Volatile
    internal var markedByThisProcess = false

    /**
     * How long to wait before a restart restores the settings of a damaged database, or null when none is marked. Two
     * cases mean that the storage is failing, and wait until the process has run for a while, so that the panel does
     * not spend its time restarting: this start found the mark but could not put the file aside, or the database is
     * damaged that replaced a damaged one and has not been through a second start.
     */
    internal fun damageRestartDelay(context: Context, processAgeMs: Long): Long? = damagedFiles(context).let {
        when {
            !it.marked() -> null
            // The next start would leave the file alone.
            guardDbSessionPresent(context) -> REPEATED_DAMAGE_RESTART_MS
            markedByThisProcess && !it.present() -> 0
            else -> (REPEATED_DAMAGE_RESTART_MS - processAgeMs).coerceAtLeast(0)
        }
    }

    private fun damagedFiles(context: Context) = DamagedDatabaseFiles(
        context.getDatabasePath(EntityCatalogStore.DATABASE_NAME),
        saveSettings = { file, marked -> saveSettingsOf(file, context.filesDir, memory = marked?.let(SettingsInMemory::decode)) },
        copyReadable = { ConfigVault.newest(File(context.filesDir, ConfigVault.VAULT_DIRECTORY)) != null },
        checkpoint = ::checkpointDatabaseFile,
        clearCache = { context.cacheDir.listFiles()?.forEach { it.deleteRecursively() } },
    ) { StorageHealthRuntime.recordDatabaseFailure("database-preopen-reconcile", it) }

    /** The rows of a database nobody has open. Only reads: Android's default handler would delete a corrupt file. */
    private fun readAppStateRows(database: File): List<ConfigVault.StateRow> =
        openForReading(database).use { db -> readAppStateRows(db) }

    private fun openForReading(database: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
        database.path,
        null,
        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
    ) { }

    /** Every `app_state` row as the vault and the backup archive store it. */
    internal fun readAppStateRows(db: SQLiteDatabase): List<ConfigVault.StateRow> = db.rawQuery(
        SELECT_STATE_ROWS,
        emptyArray(),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(stateRow(cursor)) } }

    private fun stateRow(cursor: Cursor) = ConfigVault.StateRow(
        namespace = cursor.getString(0),
        key = cursor.getString(1),
        type = cursor.getString(2),
        valueText = if (cursor.isNull(3)) null else cursor.getString(3),
        updatedAt = cursor.getLong(4),
    )

    /**
     * Copies configuration and imported device profiles into the vault before the structure changes.
     *
     * Reads the database directly rather than going through [AppState] so it does not depend on the
     * app's object model or on the schema version, and opens read-only so a failure here can never
     * damage the database it is protecting. Best-effort by design: an unreadable database yields no
     * rows, and [ConfigVault.write] refuses an empty export rather than overwriting good generations.
     */
    private fun vaultConfiguration(context: Context, database: File) {
        if (!database.isFile) return
        val rows = runCatching { readAppStateRows(database) }
            .onFailure { retainDatabaseFailure("database-vault-read", it) }.getOrDefault(emptyList())

        vaultGeneration(context.filesDir, rows, System.currentTimeMillis())
    }

    /**
     * A copy from before 1.0 no longer fills a new database, so a panel whose newest one is that old gets a
     * current one. Best-effort: a later start tries again.
     */
    internal fun replaceCopyFromBeforeVersion1(context: Context) {
        runCatching {
            val newest = ConfigVault.newest(File(context.filesDir, ConfigVault.VAULT_DIRECTORY))
            if (newest?.beforeVersion1 == true) {
                vaultGeneration(context.filesDir, readLiveCatalog(context, ::readAppStateRows), System.currentTimeMillis())
            }
        }.onFailure { retainDatabaseFailure("database-vault-replace", it) }
    }

    /**
     * Writes one vault generation of [rows] with the imported profiles. A profile read that fails writes
     * none: a generation without the profiles would become the newest and mask a complete one.
     */
    internal fun vaultGeneration(
        filesDir: File,
        rows: List<ConfigVault.StateRow>,
        now: Long,
        attributes: (Path) -> BasicFileAttributes = ::profileEntryKind,
    ): File? {
        val profiles = runCatching { owedProfiles(filesDir) + vaultedProfiles(filesDir, attributes) }
            .onFailure { retainDatabaseFailure("database-vault-profiles", it) }
            .getOrElse { return null }
        return ConfigVault.write(File(filesDir, ConfigVault.VAULT_DIRECTORY), ConfigVault.Export(rows, profiles), now)
    }

    /**
     * What a damaged database still gives. [lost] names the settings that only its index still knows. It is null when
     * rows are missing and the index cannot say which.
     */
    internal class DamagedSettings(val rows: List<ConfigVault.StateRow>, val lost: Set<Pair<String, String>>? = emptySet())

    /** False when the file does not give its settings. Throws when that is not certain, or the storage refuses the copy. */
    internal fun saveSettingsOf(
        damaged: File,
        filesDir: File,
        freeSpace: Long = damaged.usableSpace,
        memory: SettingsInMemory? = null,
        read: (File, (Throwable) -> Boolean) -> DamagedSettings = ::readDamagedSettings,
    ): Boolean {
        val passing = { failure: Throwable -> mayPass(failure, freeSpace) }
        val settings = runCatching { read(damaged, passing) }.getOrElse {
            if (passing(it)) throw it
            if (memory == null) return false
            DamagedSettings(emptyList(), lost = null)
        }
        return saveDamagedSettings(filesDir, settings.rows, System.currentTimeMillis(), lost = settings.lost, memory = memory)
    }

    /**
     * Whether a later start may read what this one could not. The file is deleted once a new database works, so only
     * damage may count as unreadable. SQLite also reports an I/O error for a full disk, where it cannot grow the log's
     * index. With space left it is a bad place in the flash, and waiting for it would keep the panel off for good.
     */
    private fun mayPass(failure: Throwable, freeSpace: Long): Boolean = when (failure) {
        is SQLiteDiskIOException -> freeSpace < LOG_INDEX_BYTES
        is OutOfMemoryError, is SQLiteOutOfMemoryException, is SQLiteFullException, is SQLiteCantOpenDatabaseException,
        is SQLiteDatabaseLockedException, is SQLiteTableLockedException,
        -> true
        // By name: Android had this class from the start, but apps may only name it from Android 13.
        else -> failure.javaClass.name == "android.database.CursorWindowAllocationException"
    }

    /**
     * Row by row when the table cannot be read in one go: one bad page or value must not cost the settings beside it.
     * An index only says where to look, since it can be damaged too: a row names itself.
     */
    internal fun readDamagedSettings(database: File, passing: (Throwable) -> Boolean): DamagedSettings = openForReading(database).use { db ->
        fun <T> unlessPassing(read: () -> T): Result<T> = runCatching(read).onFailure { if (passing(it)) throw it }
        unlessPassing { DamagedSettings(readAppStateRows(db)) }.getOrElse {
            val names = unlessPassing {
                db.rawQuery("SELECT rowid,namespace,state_key FROM app_state ORDER BY namespace,state_key", emptyArray()).use { index ->
                    buildList { while (index.moveToNext()) add(index.getLong(0) to (index.getString(1) to index.getString(2))) }
                }
            }.getOrNull()
            // The index in this order had another name before schema 14, so the order selects it.
            val byTime = unlessPassing {
                db.rawQuery("SELECT rowid FROM app_state ORDER BY namespace,updated_at", emptyArray())
                    .use { index -> buildList { while (index.moveToNext()) add(index.getLong(0)) } }
            }.getOrDefault(emptyList())
            val places = names.orEmpty().map { (place, _) -> place }.union(byTime)
            val rows = places.mapNotNull { place -> unlessPassing { readRow(db, place) }.getOrNull() }
                .distinctBy { it.namespace to it.key }
            DamagedSettings(rows, names?.let { all -> all.map { (_, name) -> name }.toSet() - rows.map { it.namespace to it.key }.toSet() })
        }
    }

    private fun readRow(db: SQLiteDatabase, place: Long): ConfigVault.StateRow? =
        db.rawQuery("$SELECT_STATE_ROWS NOT INDEXED WHERE rowid=$place", emptyArray()).use { if (it.moveToFirst()) stateRow(it) else null }

    /**
     * Makes the rows of a damaged database the newest vault generation, which fills the new database. A value that does
     * not parse would stop the panel from reading its whole group, so it counts as lost, and a lost setting takes its
     * value from the last generation. When [lost] is null, every setting of that generation that [rows] lacks does.
     *
     * The [memory] of the app that met the damage wins over the file, where saves failed or were lost.
     * False when nothing is left, or when only the last generation names a Home Assistant. Throws when the storage
     * refuses the copy, because a database created now would be filled with older settings.
     */
    internal fun saveDamagedSettings(
        filesDir: File,
        rows: List<ConfigVault.StateRow>,
        now: Long,
        files: DurableFiles = DeviceFiles,
        lost: Set<Pair<String, String>>? = emptySet(),
        memory: SettingsInMemory? = null,
    ): Boolean {
        val vaultDir = File(filesDir, ConfigVault.VAULT_DIRECTORY)
        val newest = ConfigVault.newestValid(vaultDir)
        val held = memory?.values.orEmpty()
        val removed = memory?.removed.orEmpty()
        val (decoded, garbled) = rows.filter { it.name !in removed }
            .partition { runCatching { decodeStateValue(it.type, it.valueText) }.isSuccess }
        // With a damaged index a save can add a second row for a setting. The later one is the newer.
        val usable = (held + decoded.asReversed()).distinctBy { it.name }
        // The app read the groups it holds, so what an older copy has beside them was removed long ago.
        val heldGroups = held.map { it.namespace }.toSet()
        val inOlder = newest?.rows.orEmpty().filter { it.namespace !in heldGroups }.map { it.name }
        val missing = (lost ?: inOlder) + garbled.map { it.name } - usable.map { it.name }.toSet() - removed
        val older = newest?.rows.orEmpty().filter { usable.isNotEmpty() && it.name in missing }
        val lasting = lasting(usable + older)
        fun connected(settings: List<ConfigVault.StateRow>) =
            settings.any { it.namespace == "config" && it.key == "ha_url" && !it.valueText.isNullOrBlank() }
        // An address the owner cleared is an empty setting that memory holds, not one that is missing.
        val known = removed + held.map { it.name }
        if (lasting.isEmpty() || (!connected(lasting) && connected(newest?.rows.orEmpty().filter { it.name !in known }))) return false
        // The same storage may refuse to read a profile. The files stay where they are, so the last copy will do.
        val profiles = runCatching { owedProfiles(filesDir) + vaultedProfiles(filesDir) }
            .getOrElse { newest?.profiles.orEmpty() }
        ConfigVault.write(vaultDir, ConfigVault.Export(lasting, profiles), now, files = files)
            ?: throw IOException("could not copy the settings of a damaged database")
        return true
    }

    /** Without what must start clean: start counters, and commands that a newer choice of the owner has replaced. */
    private fun lasting(rows: List<ConfigVault.StateRow>) =
        rows.filter { StateBackupPolicy.disposition(it.namespace) != StateBackupPolicy.Disposition.TRANSIENT }

    /**
     * What a new database is filled from: the newest copy that verifies, or null without one. With [copied], the newest
     * copy holds what a damaged database gave, and an older one or none would lose that, so it throws instead.
     */
    internal fun settingsForNewDatabase(filesDir: File, copied: Boolean): ConfigVault.Export? {
        val vaultDir = File(filesDir, ConfigVault.VAULT_DIRECTORY)
        val export = if (copied) {
            ConfigVault.newest(vaultDir) ?: throw IOException("the settings of a damaged database cannot be read back")
        } else ConfigVault.newestValid(vaultDir) ?: return null
        return export.copy(rows = lasting(export.rows))
    }

    /** Imported device profiles, which live outside the database, as the vault carries them. */
    internal fun vaultedProfiles(context: Context): Map<String, String> = vaultedProfiles(context.filesDir)

    /**
     * Keyed by path under the imported directory: `<id>/<revision>.yaml` as the registry writes revisions, and
     * a bare file name for a flat file an older build left there. A directory that exists but cannot be
     * listed, a lookup that cannot tell whether it exists, or a profile that cannot be read, throws: a partial
     * map must never be verified as the backup.
     * Links are not followed (a link is neither a file nor a directory to a no-follow lookup); nothing the
     * registry writes is one. Every entry is classified by a no-follow
     * lookup that throws when it fails, so an entry that cannot be classified fails the capture instead of
     * being left out as if it were neither a file nor a directory.
     */
    internal fun vaultedProfiles(
        filesDir: File,
        attributes: (Path) -> BasicFileAttributes = ::profileEntryKind,
    ): Map<String, String> {
        val importedDir = File(filesDir, IMPORTED_PROFILE_DIRECTORY)
        if (Files.notExists(importedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyMap()
        fun list(dir: File) = (dir.listFiles() ?: throw IOException("cannot list ${dir.name}"))
            .map { it to attributes(it.toPath()) }
        val entries = list(importedDir)
        val flat = entries.filter { (_, kind) -> kind.isRegularFile }.map { (file, kind) -> Triple(file.name, file, kind) }
        val revisions = entries.filter { (_, kind) -> kind.isDirectory }.flatMap { (id, _) ->
            list(id).filter { (file, kind) -> kind.isRegularFile && file.extension == "yaml" }
                .map { (file, kind) -> Triple("${id.name}/${file.name}", file, kind) }
        }
        return (flat + revisions)
            .filter { (name, _, kind) -> vaultedName(name) && kind.size() <= MAX_VAULTED_PROFILE_BYTES }
            .associate { (name, file, _) -> name to file.readText() }
    }

    private fun profileEntryKind(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    /** One or two plain path segments, none hidden (staging files are): nothing a restore could resolve
     *  outside the imported directory. */
    private fun vaultedName(name: String): Boolean {
        val segments = name.split('/')
        return segments.size in 1..2 && segments.all { it.isNotEmpty() && !it.startsWith('.') && '\\' !in it }
    }

    /**
     * Puts vaulted profiles back where nothing occupies the name; an existing profile is always more current.
     * Each is staged and synced beside its destination, then renamed into place by a move that refuses rather
     * than replaces when the name is taken, so an interrupted restore leaves no torn profile to block the next.
     * Not a hard link: Android refuses apps a link in their own data from Android 9 on, which failed every
     * restore there.
     * The destination's directory must really be the imported directory or one of its own subdirectories:
     * every level from the files directory down is checked before anything is created, and each directory it
     * creates is synced into its parent. Returns the names it could not restore.
     */
    internal fun restoreVaultedProfiles(
        filesDir: File,
        profiles: Map<String, String>,
        persistence: DurableFiles = DeviceFiles,
    ): List<String> {
        val importedDir = File(filesDir, IMPORTED_PROFILE_DIRECTORY)
        return profiles.mapNotNull { (name, content) ->
            name.takeUnless { runCatching { restoreVaultedProfile(importedDir, name, content, persistence) }.getOrDefault(false) }
        }
    }

    private fun restoreVaultedProfile(
        importedDir: File,
        name: String,
        content: String,
        persistence: DurableFiles,
    ): Boolean {
        if (!vaultedName(name)) return false
        val destination = File(importedDir, name)
        val parent = destination.parentFile ?: return false
        val filesDir = importedDir.parentFile?.parentFile ?: return false
        // Each level that exists must be a directory, not a link; the first missing one ends the walk.
        for (level in generateSequence(parent) { it.parentFile }.takeWhile { it != filesDir }.toList().asReversed()) {
            val path = level.toPath()
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) break
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
        }
        if (!createDirectoriesDurably(parent, persistence)) return false
        // The check and the rename hold the placement lock the profile import holds, so an import cannot land between
        // them and be replaced by these vaulted bytes.
        synchronized(PROFILE_PLACEMENT) {
            // A profile already on disk is kept, never replaced; anything else at its name (a directory, a link) is
            // kept too, but the profile is still owed, so it is not counted as restored.
            if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) return usableProfile(destination)
            val staging = File(parent, ".${destination.name}.${System.nanoTime()}.tmp")
            try {
                persistence.writeAndSync(staging, content.toByteArray(Charsets.UTF_8))
                if (!persistence.atomicRename(staging, destination)) return false
                persistence.syncDirectory(parent)
                return true
            } finally {
                if (staging.exists()) persistence.delete(staging)
            }
        }
    }

    private fun usableProfile(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /**
     * Restores vaulted configuration and imported profiles into a freshly created database.
     *
     * Only ever called from [EntityCatalogStore.onCreate], so `app_state` is empty by construction; the emptiness check
     * is kept anyway because restoring *over* live configuration is the one genuinely dangerous
     * direction and must be impossible rather than merely unreachable. Only a generation whose digest
     * verifies is considered, and a failure leaves the fresh database untouched rather than
     * half-populated — losing a recovery is recoverable, corrupting one is not. Three failures are thrown: a
     * profile that can neither be put back nor recorded as owed ([restoreProfilesAroundRows]), a vault that cannot be
     * read just now, and any failure while the settings of a damaged database wait in it. The creation then fails and
     * rolls back, so the next open restores again.
     *
     * On first install the vault is absent and this is a no-op. Clearing app data removes the vault
     * along with the database, so a deliberate reset stays a reset.
     */
    internal fun restoreConfigurationInto(db: SQLiteDatabase, context: Context) {
        val copied = damagedFiles(context).settingsCopied()
        runCatching {
            val export = settingsForNewDatabase(context.filesDir, copied) ?: return
            if (countRows(db, "app_state") != 0) return

            val unrestored = restoreProfilesAroundRows(context.filesDir, export.profiles) {
                db.beginTransaction()
                try {
                    db.execSQL(
                        "INSERT INTO app_state_revision(committed_at,namespace,source) VALUES(?,?,?)",
                        arrayOf<Any?>(System.currentTimeMillis(), "config", "config-vault"),
                    )
                    val revision = countRows(db, "app_state_revision").toLong()
                    export.rows.map { it.namespace }.distinct().forEach { namespace ->
                        db.execSQL(
                            "INSERT OR IGNORE INTO app_state_namespace(namespace,imported_at,legacy_name) VALUES(?,?,'')",
                            arrayOf<Any?>(namespace, System.currentTimeMillis()),
                        )
                    }
                    export.rows.forEach { row ->
                        db.execSQL(
                            "INSERT OR REPLACE INTO app_state(namespace,state_key,value_type,value_text,updated_at,revision) " +
                                "VALUES(?,?,?,?,?,?)",
                            arrayOf<Any?>(row.namespace, row.key, row.type, row.valueText, row.updatedAt, revision),
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }

            lastConfigRestore = ConfigRestore(export.rows.size, export.profiles.size - unrestored.size)
        }.onFailure {
            if (copied || it is ConfigVault.NotReadableNow || it is ProfileRecoveryUnrecorded) throw it
            retainDatabaseFailure("database-vault-restore", it)
        }
    }

    /**
     * Commits a restore's rows with [commitRows] only once every vaulted profile is either back on disk or recorded as
     * owed: once the rows commit, this database is never created again, so the record is what makes a later open
     * retry a profile this restore could not put back. Without the record the profiles go back first, and if one
     * cannot, this throws before the rows commit, failing and rolling back the database creation so the next open
     * creates it and restores again, rather than committing a selection whose profile nothing would put back.
     * Returns the profiles still owed.
     */
    internal fun restoreProfilesAroundRows(
        filesDir: File,
        profiles: Map<String, String>,
        persistence: DurableFiles = DeviceFiles,
        commitRows: () -> Unit,
    ): List<String> {
        var restoredFirst: List<String>? = null
        if (profiles.isNotEmpty() && !markProfileRestorePending(filesDir, profiles.keys, persistence)) {
            restoredFirst = restoreVaultedProfiles(filesDir, profiles, persistence)
            if (restoredFirst.isNotEmpty()) throw ProfileRecoveryUnrecorded(restoredFirst.size)
        }
        commitRows()
        // Profiles are files, so they are restored only where nothing occupies the name.
        val unrestored = restoredFirst ?: restoreVaultedProfiles(filesDir, profiles, persistence)
        if (unrestored.isNotEmpty()) {
            retainDatabaseFailure("database-vault-profile-restore", IOException("${unrestored.size} profile(s) not restored"))
        }
        settleProfileRestorePending(filesDir, unrestored, persistence)
        return unrestored
    }

    /** Fails a database creation whose restore could neither put a profile back nor record that it owes one. */
    internal class ProfileRecoveryUnrecorded(count: Int) :
        IllegalStateException("$count profile(s) neither restored nor recorded as owed")

    private fun pendingProfileRestore(filesDir: File) =
        File(File(filesDir, ConfigVault.VAULT_DIRECTORY), PROFILE_RESTORE_PENDING)

    /** A vault restore still owes profiles to the imported directory. */
    internal fun profileRestorePending(filesDir: File): Boolean = pendingProfileRestore(filesDir).exists()

    /**
     * The profiles a vault restore still owes, as the newest generation holds them. A capture carries them
     * under what is on disk, so a generation written while they are owed never drops one, and a restore that
     * keeps failing never stops backups.
     */
    internal fun owedProfiles(filesDir: File): Map<String, String> {
        val marker = pendingProfileRestore(filesDir)
        if (!marker.isFile) return emptyMap()
        val names = marker.readLines().filter { it.isNotEmpty() }.toSet()
        return ConfigVault.newestValid(File(filesDir, ConfigVault.VAULT_DIRECTORY))?.profiles.orEmpty().filterKeys { it in names }
    }

    internal fun markProfileRestorePending(
        filesDir: File,
        names: Collection<String>,
        persistence: DurableFiles = DeviceFiles,
    ): Boolean = runCatching {
        val marker = pendingProfileRestore(filesDir)
        val parent = marker.parentFile ?: return false
        if (!createDirectoriesDurably(parent, persistence)) return false
        val staging = File(parent, ".${marker.name}.${System.nanoTime()}.tmp")
        try {
            persistence.writeAndSync(staging, names.joinToString("\n").toByteArray(Charsets.UTF_8))
            if (!persistence.atomicRename(staging, marker)) return false
            persistence.syncDirectory(parent)
        } finally {
            if (staging.exists()) persistence.delete(staging)
        }
        true
    }.getOrDefault(false)

    /** Narrows the record to [unrestored] after an attempt, or clears it: a profile already put back is no
     *  longer owed, so an owner deleting it later is not undone by the next open or carried by a capture. */
    private fun settleProfileRestorePending(
        filesDir: File,
        unrestored: List<String>,
        persistence: DurableFiles = DeviceFiles,
    ) {
        val marker = pendingProfileRestore(filesDir)
        if (unrestored.isNotEmpty()) {
            if (!markProfileRestorePending(filesDir, unrestored, persistence)) {
                retainDatabaseFailure("database-vault-profile-pending", IOException("pending profile restore not narrowed"))
            }
        } else if (marker.exists() && persistence.delete(marker)) {
            marker.parentFile?.let(persistence::syncDirectory)
        }
    }

    /**
     * Called on every open: puts back the profiles a vault restore recorded as owed and could not restore then,
     * from the newest generation, which carries them while the record stands ([owedProfiles]). Names the
     * generation no longer holds cannot be restored and are given up, with the failure retained.
     */
    internal fun retryPendingProfileRestore(
        filesDir: File,
        persistence: DurableFiles = DeviceFiles,
    ) {
        runCatching {
            val marker = pendingProfileRestore(filesDir)
            if (!marker.isFile) return
            val names = marker.readLines().filter { it.isNotEmpty() }.toSet()
            val owed = owedProfiles(filesDir)
            if (owed.size < names.size) {
                retainDatabaseFailure("database-vault-profile-restore", IOException("${names.size - owed.size} owed profile(s) not in the vault"))
            }
            val unrestored = restoreVaultedProfiles(filesDir, owed, persistence)
            if (unrestored.isNotEmpty()) {
                retainDatabaseFailure("database-vault-profile-restore", IOException("${unrestored.size} profile(s) not restored"))
            }
            settleProfileRestorePending(filesDir, unrestored, persistence)
        }.onFailure { retainDatabaseFailure("database-vault-profile-restore", it) }
    }

    private fun countRows(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT count(*) FROM $table", emptyArray()).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    /**
     * Flushes WAL into the main file so a single-file pre-migration copy is complete.
     *
     * The checkpoint opens its own raw connection, so a concurrent instance's routine write makes
     * it report busy — the app's own concurrency, not a storage fault (Issue #91). A busy result
     * or a BUSY-classified throw is re-attempted within one bounded budget before latching.
     */
    private fun checkpointDatabaseFile(database: File): Boolean {
        val retry = DatabaseBusyRetry().begin()
        while (true) {
            try {
                val completed = SQLiteDatabase.openDatabase(
                    database.path,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS or
                        SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
                    DatabaseErrorHandler { },
                ).use { opened ->
                    opened.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                        cursor.moveToFirst() && cursor.columnCount == 3 &&
                            cursor.getLong(0) == 0L && cursor.getLong(1) == 0L &&
                            cursor.getLong(2) == 0L && !cursor.moveToNext()
                    }
                }
                if (completed) {
                    StorageHealthRuntime.recordDatabaseWriteSuccess()
                    return true
                }
                val busy = IllegalStateException("database is busy")
                if (!retry.admitRetry(busy)) {
                    StorageHealthRuntime.recordDatabaseFailure("database-checkpoint", busy)
                    return false
                }
            } catch (failure: Throwable) {
                if (failure is SQLException && retry.admitRetry(failure)) continue
                StorageHealthRuntime.recordDatabaseFailure("database-checkpoint", failure)
                return false
            }
        }
    }
}
