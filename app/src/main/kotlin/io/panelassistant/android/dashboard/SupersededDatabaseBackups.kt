package io.panelassistant.android.dashboard

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.panelassistant.BackupReclaimAdmission
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.guardDbPreparedArmStore
import io.panelassistant.android.util.guardDbSentinelStore
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** The database owner is the only writer that can release a settled superseded image. */
internal class SupersededDatabaseBackups(
    private val target: File,
    private val fileState: (File) -> FileState? = ::ownedFileState,
    private val unlink: (File) -> Int? = ::unlinkFile,
    private val syncDirectory: (File) -> Boolean = ::forceDirectory,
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
        val objects = transaction.supersededObjects() ?: return@whileIdle Inventory(emptyList(), "ambiguous")
        if (objects.isEmpty() && !transaction.hasRestoreEvidence() && !guardActive()) {
            return@whileIdle Inventory(emptyList())
        }
        owned { observation, reason ->
            if (observation == null) return@owned Inventory(emptyList(), reason)
            val copy = objects.singleOrNull() ?: return@owned Inventory(emptyList(), "ambiguous")
            val proof = settledProof() ?: return@owned Inventory(emptyList(), "ambiguous")
            if (copy != supersededFile(target.absoluteFile.normalize(), proof.schema) ||
                inspectExact(copy, proof.schema, fileState)?.artifact != proof
            ) return@owned Inventory(emptyList(), "ambiguous")
            if (rollbackCandidate(observation) == null) {
                return@owned Inventory(emptyList(), "local-recovery-required")
            }
            Inventory(listOf(proof))
        }
    } ?: Inventory(emptyList(), "busy")

    fun open(expected: Artifact): Opened = lease.whileIdle {
        owned { observation, reason ->
            if (observation == null) return@owned Opened(null, reason)
            val file = supersededFile(target.absoluteFile.normalize(), expected.schema)
            if (settledProof() != expected || inspectExact(file, expected.schema, fileState)?.artifact != expected) {
                return@owned Opened(null, "changed")
            }
            if (rollbackCandidate(observation) == null) return@owned Opened(null, "local-recovery-required")
            runCatching { Opened(FileInputStream(file)) }.getOrElse { Opened(null, "changed") }
        }
    } ?: Opened(null, "busy")

    fun reclaim(expected: Artifact, admit: BackupReclaimAdmission): Result = lease.whileIdle {
        owned { observation, reason ->
            if (observation == null) return@owned Result("retained", reason = reason)
            val file = supersededFile(target.absoluteFile.normalize(), expected.schema)
            if (settledProof() != expected) return@owned Result("retained", reason = "changed")
            if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return@owned confirmAbsence(file, expected, admit)
            }
            val inspected = inspectExact(file, expected.schema, fileState)
            if (inspected?.artifact != expected) return@owned Result("retained", reason = "changed")
            val recovery = rollbackCandidate(observation)
                ?: return@owned Result("retained", reason = "local-recovery-required")
            val recoveryState = fileState(recovery.file)
                ?: return@owned Result("retained", reason = "local-recovery-required")
            val inspection = inspectRecovery(recovery.file)
            val validated = DatabaseCompatibility.decideRecovery(
                EntityCatalogSchema.DATABASE_COMPATIBILITY,
                recovery.copy(
                    actualSchema = inspection?.schema,
                    integrityValid = inspection?.integrityValid == true,
                    standalone = recoveryCompanionsAbsent(recovery.file),
                ),
            )
            if (validated !is DatabaseCompatibilityDecision.Recover) {
                return@owned Result("retained", reason = "local-recovery-required")
            }
            val removed = RemoteDebugSecurityTransitionGate.withLock {
                InstallProgress.whileIdle commit@{
                    if (guardActive() || transaction.hasRestoreEvidence()) return@commit "busy"
                    if (transaction.supersededObjects()?.singleOrNull() != file ||
                        settledProof() != expected || fileState(file) != inspected.state || !recoveryCompanionsAbsent(file)
                    ) return@commit "changed"
                    if (fileState(recovery.file) != recoveryState || !recoveryCompanionsAbsent(recovery.file)) {
                        return@commit "local-recovery-required"
                    }
                    // Only the still-live managing session that requested this exact generation may unlink it.
                    checkNotNull(admit.run {
                        when (unlink(file)) {
                            null -> if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) "reclaimed" else "ambiguous"
                            OsConstants.EROFS -> "read-only-storage"
                            else -> "delete-failed"
                        }
                    })
                } ?: "busy"
            }
            if (removed != "reclaimed") return@owned Result("retained", reason = removed)
            if (syncDirectory(file.parentFile!!)) Result("reclaimed", expected.size)
            else Result("retained", reason = "ambiguous")
        }
    } ?: Result("retained", reason = "busy")

    private fun confirmAbsence(file: File, expected: Artifact, admit: BackupReclaimAdmission): Result =
        RemoteDebugSecurityTransitionGate.withLock {
            InstallProgress.whileIdle confirm@{
                if (guardActive() || transaction.hasRestoreEvidence()) return@confirm Result("retained", reason = "busy")
                if (transaction.supersededObjects()?.isEmpty() != true || settledProof() != expected ||
                    !Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                ) return@confirm Result("retained", reason = "ambiguous")
                val result = if (syncDirectory(file.parentFile!!)) Result("absent") else Result("retained", reason = "ambiguous")
                val refusal = admit.run { null }
                if (refusal == null) result else Result("retained", reason = refusal)
            } ?: Result("retained", reason = "busy")
        }

    private fun <T> owned(action: (DatabaseCompatibilityObservation?, String?) -> T): T {
        if (guardActive() || transaction.hasRestoreEvidence()) return action(null, "busy")
        if (!Files.isDirectory(target.parentFile?.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return action(null, "ambiguous")
        }
        val objects = transaction.supersededObjects() ?: return action(null, "ambiguous")
        if (objects.size > 1 || objects.any { !supersededName.matches(it.name) }) {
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
    // Preserve the same newest candidate and schema floor that startup uses for rollback.
    private fun rollbackCandidate(observation: DatabaseCompatibilityObservation): RecoveryDatabaseObservation? {
        val boundary = EntityCatalogSchema.DATABASE_COMPATIBILITY
        val recovery = newestEligibleRecovery(observation.recoveries, boundary) ?: return null
        val schema = recovery.namedSchema ?: return null
        return recovery.takeIf {
            boundary.contains(schema) && it.regularFile && it.standalone && !it.incompleteClaim &&
                it.file.name == "${target.name}.v$schema.premigrate"
        }
    }

    private fun settledProof(): Artifact? = runCatching {
        val file = proofFile(target)
        val before = fileState(file) ?: return null
        if (before.size !in 1..160) return null
        val value = FileInputStream(file).use { BoundedStreams.readBytes(it, before.size) }
            .toString(Charsets.US_ASCII)
        if (!value.endsWith('\n') || fileState(file) != before) return null
        val fields = value.dropLast(1).split(' ')
        if (fields.size != 3) return null
        val size = fields[2].toLongOrNull()?.takeIf { it.toString() == fields[2] } ?: return null
        Artifact.checked(fields[0], fields[1], size)
    }.getOrNull()

    companion object {
        private const val PREFIX = "superseded-v"
        private val ID = Regex("${PREFIX}([1-9][0-9]{0,9})-[0-9a-f]{64}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        internal fun recordSettled(
            target: File,
            record: DatabaseRestoreRecord,
            fileState: (File) -> FileState?,
        ) {
            val directory = target.parentFile ?: return
            val file = supersededFile(target, record.sourceSchema)
            val artifact = inspectExact(file, record.sourceSchema, fileState)?.artifact ?: return
            if (record.state != DatabaseRestoreState.RESTORED || artifact.sha256 != record.sourceSha256 ||
                artifact.size != record.sourceBytes
            ) return
            runCatching {
                val temporary = Files.createTempFile(directory.toPath(), ".${target.name}.reclaim-", ".tmp")
                try {
                    FileOutputStream(temporary.toFile()).use {
                        it.write("${artifact.id} ${artifact.sha256} ${artifact.size}\n".toByteArray(Charsets.US_ASCII))
                        it.fd.sync()
                    }
                    Files.move(
                        temporary, proofFile(target).toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                    )
                    forceDirectory(directory)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            }
        }

        private fun proofFile(target: File): File =
            File(target.absoluteFile.parentFile, ".${target.name}.superseded-reclaim.v1")

        private fun forceDirectory(directory: File): Boolean = runCatching {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            true
        }.getOrDefault(false)

        private fun inspectExact(file: File, schema: Int, fileState: (File) -> FileState?): Inspected? = runCatching {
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

        private fun unlinkFile(file: File): Int? = try {
            Os.remove(file.path)
            null
        } catch (failure: ErrnoException) {
            failure.errno
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        internal fun ownedFileState(file: File): FileState? = runCatching {
            val stat = Os.lstat(file.path)
            val uid = Process.myUid()
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
                stat.st_uid != uid || stat.st_gid != uid || stat.st_size < SQLITE_HEADER.size
            ) return null
            FileState(stat.st_dev, stat.st_ino, stat.st_mtime, stat.st_ctime, stat.st_size)
        }.getOrNull()
    }
}
