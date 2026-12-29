package io.panelassistant.android.panelassistant

import android.content.Context
import android.os.Process
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.util.helperAssetName
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

internal const val LOCAL_ADB_CACHE_DIRECTORY = "adb-recovery"
internal const val LOCAL_ADB_PUBLICATION_STAGE = ".helper-publish.tmp"
private val helperDigest = Regex("[0-9a-f]{64}")
private val leaseToken = Regex("[0-9a-f]{32}")
internal val managedHelperName = Regex("managed-[0-9a-f]{64}")

internal class LocalAdbAssetRelease private constructor(val sha256: String, val lease: String) {
    companion object {
        fun parse(args: JSONObject): LocalAdbAssetRelease? {
            if (args.length() != 2) return null
            val digest = args.opt("sha256") as? String ?: return null
            val token = args.opt("lease") as? String ?: return null
            if (!helperDigest.matches(digest) || !leaseToken.matches(token)) return null
            return LocalAdbAssetRelease(digest, token)
        }
    }
}

internal class LocalAdbAsset(
    private val cacheDirectory: () -> File,
    private val readAsset: () -> ByteArray,
    private val stateDirectory: () -> File = cacheDirectory,
    private val buildId: String = BuildConfig.HELPER_BUILD_ID,
    private val ownerUid: () -> Int = { Files.getAttribute(cacheDirectory().toPath(), "unix:uid", NOFOLLOW_LINKS) as Int },
    private val chmod: (File, Int) -> Unit,
) {
    constructor(context: Context) : this({ context.cacheDir }, {
        val name = requireNotNull(helperAssetName(android.os.Build.SUPPORTED_ABIS.asIterable()))
        context.assets.open(name).use { it.readBytes() }
    }, { context.noBackupFilesDir }, ownerUid = Process::myUid, chmod = { file, mode -> android.system.Os.chmod(file.absolutePath, mode) })

    private data class Bundled(val bytes: ByteArray, val digest: String)
    private data class Ownership(val buildId: String, val leases: Set<String>)

    private var bundledDigest: String? = null

    private fun readBundled(): Bundled {
        val bytes = readAsset()
        require(bytes.isNotEmpty() && bytes.size <= MAX_HELPER_BYTES)
        return Bundled(bytes, sha256(bytes))
    }

    /** The name [prepare] publishes under; a file with another digest is an earlier build's. */
    fun publishedName(): String = synchronized(publicationLock) { "helper-${currentDigest()}" }

    private fun currentDigest(): String = bundledDigest ?: readBundled().digest.also { bundledDigest = it }

    fun prepare(): JSONObject = synchronized(publicationLock) {
        val asset = readBundled()
        val directory = publicationDirectory()
        val path = File(directory, "helper-${asset.digest}")
        val published = attributes(path.toPath())
        check(published == null || published.isRegularFile)
        if (!reusable(path, published, asset.digest)) publish(directory, path, asset.bytes)
        prepared(path, asset.digest)
    }

    fun prepareLeased(): JSONObject? = synchronized(publicationLock) {
        val initialAsset = if (bundledDigest == null) readBundled() else null
        val digest = bundledDigest ?: checkNotNull(initialAsset).digest.also { bundledDigest = it }
        val directory = publicationDirectory()
        val path = File(directory, "managed-$digest")
        val store = leaseDirectory(stateDirectory())
        val storeAttributes = attributes(store)
        check(storeAttributes == null || storeAttributes.isDirectory)
        val record = store.resolve(path.name)
        val previous = readOwnership(record)
        val published = attributes(path.toPath())
        if (published != null) {
            check(previous != null && reusable(path, published, digest))
        }
        check(previous == null || previous.buildId == buildId)

        val leases = previous?.leases.orEmpty()
        val lease = generateSequence { UUID.randomUUID().toString().replace("-", "") }.first { it !in leases }
        try {
            if (published == null) {
                val asset = initialAsset ?: readBundled()
                check(asset.digest == digest)
                publish(directory, path, asset.bytes) {
                    if (previous == null) {
                        // Establish durable custody before the staged helper gets its managed name.
                        Files.createDirectories(store)
                        syncDirectory(store.parent)
                        writeOwnership(record, Ownership(buildId, emptySet()))
                    } else {
                        // A previous prepare may have failed to sync the newly installed record.
                        syncDirectory(store)
                    }
                }
            }
            // Persist the managed entry and the cache subdirectory, including on first use.
            syncDirectory(directory.toPath())
            syncDirectory(directory.toPath().parent)
            // No path is returned until its reference and the published bytes are durable.
            writeOwnership(record, Ownership(buildId, leases + lease))
            prepared(path, digest).put("lease", lease)
        } catch (failure: IOException) {
            // Panel Assistant retries the legacy prepare on an explicit refusal. Existing
            // managed receipts still protect their path while the legacy file serves this caller.
            val legacy = File(directory, "helper-$digest")
            if (!reusable(legacy, attributes(legacy.toPath()), digest)) throw failure
            null
        }
    }

    fun release(request: LocalAdbAssetRelease, runningBuild: () -> String?) = synchronized(publicationLock) {
        val store = leaseDirectory(stateDirectory())
        val storeAttributes = attributes(store)
        check(storeAttributes == null || storeAttributes.isDirectory)
        val record = store.resolve("managed-${request.sha256}")
        val previous = readOwnership(record)
        check(runningBuild() == buildId)
        if (previous == null || request.lease !in previous.leases) return@synchronized

        val current = currentDigest()
        val directory = File(cacheDirectory(), LOCAL_ADB_CACHE_DIRECTORY)
        val directoryAttributes = attributes(directory.toPath())
        check(directoryAttributes == null || directoryAttributes.isDirectory)
        val remaining = previous.copy(leases = previous.leases - request.lease)
        writeOwnership(record, remaining)
        val candidates = Files.newDirectoryStream(store).use { records ->
            records.filter { managedHelperName.matches(it.fileName.toString()) }
        }
        for (ownedPath in candidates) {
            val ownership = runCatching { readOwnership(ownedPath) }.getOrNull()
            val digest = ownedPath.fileName.toString().removePrefix("managed-")
            if (digest == current || ownership == null || ownership.buildId == buildId || ownership.leases.isNotEmpty()) continue
            val path = File(directory, ownedPath.fileName.toString())
            val published = attributes(path.toPath())
            if (published != null) {
                if (!matchesDigest(path, published, digest)) continue
                // Delete the verified cache file first. A crash before forgetting ownership leaves
                // enough information to fail closed on a different file at this path.
                Files.deleteIfExists(path.toPath())
            }
            if (directoryAttributes != null) syncDirectory(directory.toPath())
            Files.delete(ownedPath)
            syncDirectory(store)
        }
    }

    private fun reusable(path: File, published: BasicFileAttributes?, digest: String): Boolean {
        if (published?.isRegularFile != true) return false
        val stat = Files.readAttributes(path.toPath(), "unix:uid,mode,nlink", NOFOLLOW_LINKS)
        // Match the root bootstrap's app-owned 0600, single-link source contract.
        return stat["uid"] == ownerUid() && (stat["mode"] as Int) and 0xfff == 0x180 &&
            stat["nlink"] == 1 && matchesDigest(path, published, digest)
    }

    private fun publicationDirectory(): File {
        val directory = File(cacheDirectory(), LOCAL_ADB_CACHE_DIRECTORY)
        check(directory.mkdirs() || directory.isDirectory)
        check(!Files.isSymbolicLink(directory.toPath()))
        // cache directories may inherit setgid; the bootstrap contract requires exact 0700.
        chmod(directory, 0x1c0)
        return directory
    }

    private fun prepared(path: File, digest: String): JSONObject =
        JSONObject().put("path", path.absolutePath).put("sha256", digest).put("build_id", buildId)

    private fun publish(directory: File, path: File, bytes: ByteArray, beforeMove: () -> Unit = {}) {
        val staged = File(directory, LOCAL_ADB_PUBLICATION_STAGE)
        replace(staged.toPath(), path.toPath(), beforeMove) { output ->
            output.write(bytes)
            chmod(staged, 0x180)
        }
    }

    companion object {
        fun outstandingLeases(stateRoot: File): Long = synchronized(publicationLock) {
            val store = leaseDirectory(stateRoot)
            val storeAttributes = attributes(store) ?: return@synchronized 0L
            check(storeAttributes.isDirectory)
            Files.newDirectoryStream(store).use { records ->
                records.filter { managedHelperName.matches(it.fileName.toString()) }
                    .sumOf { checkNotNull(readOwnership(it)).leases.size.toLong() }
            }
        }

        private const val MAX_HELPER_BYTES = 8 * 1024 * 1024
        // Service restarts can leave more than one runtime instance in the app process.
        private val publicationLock = Any()

        private fun matchesDigest(path: File, attributes: BasicFileAttributes, expected: String): Boolean {
            if (!attributes.isRegularFile) return false
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            Files.newInputStream(path.toPath(), NOFOLLOW_LINKS).use { input ->
                var count = input.read(buffer)
                while (count != -1) {
                    digest.update(buffer, 0, count)
                    count = input.read(buffer)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) } == expected
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun syncDirectory(path: Path) {
            FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
        }

        private fun attributes(path: Path): BasicFileAttributes? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }

        private fun readOwnership(path: Path): Ownership? {
            val attributes = attributes(path) ?: return null
            check(attributes.isRegularFile)
            val lines = Files.readAllLines(path)
            val identity = lines.firstOrNull()
            val count = lines.getOrNull(1)?.toIntOrNull()
            val leases = lines.drop(2).toSet()
            check(identity != null && helperDigest.matches(identity))
            check(count == lines.size - 2 && leases.size == count && leases.all(leaseToken::matches))
            return Ownership(identity, leases)
        }

        private fun writeOwnership(path: Path, ownership: Ownership) {
            replace(path.parent.resolve(".managed-leases.tmp"), path) { output ->
                output.write((listOf(ownership.buildId, ownership.leases.size.toString()) + ownership.leases).joinToString("\n", postfix = "\n").toByteArray())
            }
            syncDirectory(path.parent)
        }

        private fun replace(
            staged: Path,
            target: Path,
            beforeMove: () -> Unit = {},
            write: (FileOutputStream) -> Unit,
        ) {
            attributes(staged)?.let {
                if (!it.isRegularFile) throw IOException("Publication stage is unavailable")
                Files.delete(staged)
            }
            Files.createFile(staged)
            try {
                FileOutputStream(staged.toFile()).use { output ->
                    write(output)
                    output.fd.sync()
                }
                beforeMove()
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                staged.toFile().delete()
            }
        }
    }
}

private fun leaseDirectory(stateRoot: File): Path = stateRoot.toPath().resolve("adb-recovery-leases")
