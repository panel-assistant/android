package io.panelassistant.android.dashboard

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.guardDbPreparedArmStore
import io.panelassistant.android.util.guardDbSentinelStore
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** The database owner is the only writer that can release a settled superseded image. */
internal class SupersededDatabaseBackups(
    private val target: File,
    private val fileState: (File) -> FileState? = ::ownedFileState,
    private val unlink: (File) -> Int? = ::unlinkFile,
    private val inspectRecovery: (File) -> DatabaseFileInspection?,
    private val observe: () -> DatabaseCompatibilityObservation,
    private val guardActive: () -> Boolean,
    private val lease: DatabaseRestoreOpenLease,
) {
    constructor(context: Context) : this(
        target = context.getDatabasePath(EntityCatalogStore.DATABASE_NAME),
        inspectRecovery = { inspectRecoveryDatabaseIsolated(it, context.cacheDir)?.inspection },
        observe = { DatabaseCompatibility.observe(context, EntityCatalogSchema.DATABASE_COMPATIBILITY) },
        guardActive = { guardDbPreparedArmStore(context).present() || guardDbSentinelStore(context).present() },
        lease = EntityCatalogStorePreOpen.DATABASE_RESTORE_OPEN_LEASE,
    )

    data class FileState(val device: Long, val inode: Long, val modified: Long, val changed: Long, val size: Long)

    @ConsistentCopyVisibility
    data class Artifact private constructor(val id: String, val sha256: String, val size: Long, val schema: Int) {
        companion object {
            fun checked(id: String, sha256: String, size: Long): Artifact? {
                val schema = ID.matchEntire(id)?.groupValues?.get(1)?.toIntOrNull() ?: return null
                return Artifact(id, sha256, size, schema).takeIf { SHA256.matches(sha256) && size > 0 }
            }
        }
    }

    private data class Inspected(val artifact: Artifact, val state: FileState)

    data class Inventory(val artifacts: List<Artifact>, val reason: String? = null)
    data class Result(val status: String, val bytes: Long = 0L, val reason: String? = null)
    data class Opened(val input: FileInputStream?, val reason: String? = null)

    private val transaction = DatabaseRestoreTransaction(target)

    fun inventory(): Inventory = lease.whileIdle {
        // Most panels have no superseded copy. Avoid inspecting their live SQLite on every central backup.
        val directory = target.parentFile ?: return@whileIdle Inventory(emptyList(), "ambiguous")
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return@whileIdle Inventory(emptyList(), "ambiguous")
        }
        val entries = directory.list() ?: return@whileIdle Inventory(emptyList(), "ambiguous")
        if (entries.none(::looksSuperseded) &&
            !transaction.hasRestoreEvidence() && !guardActive()
        ) return@whileIdle Inventory(emptyList())
        owned { observation, reason ->
            if (observation == null) return@owned Inventory(emptyList(), reason)
            val copies = observation.recoveries.filter { it.kind == RecoveryDatabaseKind.SUPERSEDED }
            if (copies.isEmpty()) return@owned Inventory(emptyList())
            if (!hasOtherRecovery(observation)) return@owned Inventory(emptyList(), "local-recovery-required")
            val artifacts = copies.mapNotNull { copy ->
                val schema = copy.namedSchema ?: return@mapNotNull null
                if (copy.file != supersededFile(target, schema)) return@mapNotNull null
                inspectExact(copy.file, schema)?.artifact
            }
            Inventory(artifacts, "ambiguous".takeIf { artifacts.size != copies.size })
        }
    } ?: Inventory(emptyList(), "busy")

    fun open(expected: Artifact): Opened = lease.whileIdle {
        owned { observation, reason ->
            if (observation == null) return@owned Opened(null, reason)
            val file = supersededFile(target, expected.schema)
            if (!hasOtherRecovery(observation)) return@owned Opened(null, "local-recovery-required")
            if (inspectExact(file, expected.schema)?.artifact != expected) return@owned Opened(null, "changed")
            runCatching { Opened(FileInputStream(file)) }.getOrElse { Opened(null, "changed") }
        }
    } ?: Opened(null, "busy")

    fun reclaim(expected: Artifact, admit: () -> String?): Result = lease.whileIdle {
        owned { observation, reason ->
            if (observation == null) return@owned Result("retained", reason = reason)
            val file = supersededFile(target, expected.schema)
            if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val incomplete = observation.recoveries.any { it.file == file }
                return@owned if (incomplete) Result("retained", reason = "ambiguous") else Result("absent")
            }
            val inspected = inspectExact(file, expected.schema)
            if (inspected?.artifact != expected) return@owned Result("retained", reason = "changed")
            val recovery = recoveryCandidates(observation).firstNotNullOfOrNull { copy ->
                val before = fileState(copy.file) ?: return@firstNotNullOfOrNull null
                val inspection = inspectRecovery(copy.file) ?: return@firstNotNullOfOrNull null
                if (!inspection.integrityValid || inspection.schema != copy.namedSchema ||
                    fileState(copy.file) != before || !recoveryCompanionsAbsent(copy.file)
                ) return@firstNotNullOfOrNull null
                copy.file to before
            } ?: return@owned Result("retained", reason = "local-recovery-required")
            val removed = RemoteDebugSecurityTransitionGate.withLock {
                InstallProgress.whileIdle commit@{
                    if (guardActive() || transaction.hasRestoreEvidence()) return@commit "busy"
                    if (fileState(file) != inspected.state || !recoveryCompanionsAbsent(file)) return@commit "changed"
                    if (fileState(recovery.first) != recovery.second || !recoveryCompanionsAbsent(recovery.first)) {
                        return@commit "local-recovery-required"
                    }
                    admit()?.let { return@commit it }
                    when (unlink(file)) {
                        null -> if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) "reclaimed" else "ambiguous"
                        OsConstants.EROFS -> "read-only-storage"
                        else -> "delete-failed"
                    }
                } ?: "busy"
            }
            if (removed != "reclaimed") return@owned Result("retained", reason = removed)
            val durable = runCatching {
                FileChannel.open(file.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
            }.isSuccess
            if (durable) Result("reclaimed", expected.size) else Result("retained", reason = "ambiguous")
        }
    } ?: Result("retained", reason = "busy")

    private fun <T> owned(action: (DatabaseCompatibilityObservation?, String?) -> T): T {
        if (guardActive() || transaction.hasRestoreEvidence()) return action(null, "busy")
        if (!Files.isDirectory(target.parentFile?.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return action(null, "ambiguous")
        }
        val entries = target.parentFile?.list() ?: return action(null, "ambiguous")
        if (entries.any { looksSuperseded(it) && !supersededName.matches(it) }) {
            return action(null, "ambiguous")
        }
        val observation = observe()
        val primary = observation.primary as? PrimaryDatabaseObservation.Readable
        if (primary == null || primary.schema != EntityCatalogSchema.DATABASE_COMPATIBILITY.maximumSchema ||
            !observation.recoveryInventoryComplete
        ) return action(null, "ambiguous")
        if (observation.retainedStateFiles.isNotEmpty()) return action(null, "ambiguous")
        return action(observation, null)
    }

    private val supersededName = Regex(Regex.escape(target.name) + """\.v[1-9][0-9]{0,9}\.superseded""")
    private fun looksSuperseded(name: String): Boolean =
        name.startsWith("${target.name}.v") && name.contains(".superseded")

    // A missing primary must still look like data loss. This command leaves the other recovery evidence local.
    private fun hasOtherRecovery(observation: DatabaseCompatibilityObservation): Boolean =
        recoveryCandidates(observation).any()

    private fun recoveryCandidates(observation: DatabaseCompatibilityObservation) =
        observation.recoveries.asSequence().filter {
            it.kind == RecoveryDatabaseKind.PREMIGRATE && it.regularFile && it.standalone &&
                !it.incompleteClaim && it.namedSchema != null &&
                it.namedSchema in 1..EntityCatalogSchema.DATABASE_COMPATIBILITY.maximumSchema &&
                it.file.name == "${target.name}.v${it.namedSchema}.premigrate"
        }

    private fun inspectExact(file: File, schema: Int): Inspected? = runCatching {
        val before = fileState(file) ?: return null
        if (!recoveryCompanionsAbsent(file)) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val size = FileInputStream(file).use { input ->
            val header = ByteArray(SQLITE_HEADER.size)
            DataInputStream(input).readFully(header)
            if (!header.contentEquals(SQLITE_HEADER)) return null
            digest.update(header)
            val buffer = ByteArray(64 * 1024)
            var total = header.size.toLong()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > before.size) return null
                digest.update(buffer, 0, count)
            }
            total
        }
        if (size != before.size || fileState(file) != before || !recoveryCompanionsAbsent(file)) return null
        val sha256 = hex(digest.digest())
        val generation = hex(digest.digest("$before:$sha256".toByteArray(Charsets.UTF_8)))
        Artifact.checked("$PREFIX$schema-$generation", sha256, size)?.let { Inspected(it, before) }
    }.getOrNull()

    companion object {
        private const val PREFIX = "superseded-v"
        private val ID = Regex("${PREFIX}([1-9][0-9]{0,9})-[0-9a-f]{64}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        private fun unlinkFile(file: File): Int? = try {
            Os.remove(file.path)
            null
        } catch (failure: ErrnoException) {
            failure.errno
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        private fun ownedFileState(file: File): FileState? = runCatching {
            val stat = Os.lstat(file.path)
            val uid = Process.myUid()
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
                stat.st_uid != uid || stat.st_gid != uid || stat.st_size < SQLITE_HEADER.size
            ) return null
            FileState(stat.st_dev, stat.st_ino, stat.st_mtime, stat.st_ctime, stat.st_size)
        }.getOrNull()
    }
}
