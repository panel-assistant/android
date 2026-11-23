package io.panelassistant.android.http

import io.panelassistant.android.panelassistant.LOCAL_ADB_CACHE_DIRECTORY
import io.panelassistant.android.panelassistant.LOCAL_ADB_PUBLICATION_STAGE
import io.panelassistant.android.panelassistant.LocalAdbAsset
import io.panelassistant.android.panelassistant.managedHelperName
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

private val retainedHelperName = Regex("helper-[0-9a-f]{64}")
private const val recoveryCacheLabel = "[adb recovery cache]"

internal fun localAdbRecoveryCacheLine(cacheDirectory: () -> File?, stateDirectory: () -> File): String = try {
    cacheDirectory()?.let { cache ->
        val leases = runCatching { LocalAdbAsset.outstandingLeases(stateDirectory()).toString() }.getOrDefault("unknown")
        readRecoveryCache(cache.toPath().resolve(LOCAL_ADB_CACHE_DIRECTORY), leases)
    } ?: "$recoveryCacheLabel state=unknown"
} catch (_: AccessDeniedException) {
    "$recoveryCacheLabel state=inaccessible"
} catch (_: SecurityException) {
    "$recoveryCacheLabel state=inaccessible"
} catch (failure: DirectoryIteratorException) {
    "$recoveryCacheLabel state=${if (failure.cause is AccessDeniedException) "inaccessible" else "unknown"}"
} catch (_: IOException) {
    "$recoveryCacheLabel state=unknown"
} catch (_: RuntimeException) {
    "$recoveryCacheLabel state=unknown"
}

private fun readRecoveryCache(directory: Path, leases: String): String {
    val attributes = try {
        Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return "$recoveryCacheLabel state=absent retained_count=0 retained_bytes=0 staging_count=0 staging_bytes=0 " +
            "managed_count=0 managed_bytes=0 outstanding_leases=$leases"
    }
    if (!attributes.isDirectory) return "$recoveryCacheLabel state=unknown"
    var retainedCount = 0
    var retainedBytes = 0L
    var managedCount = 0
    var managedBytes = 0L
    var stagingCount = 0
    var stagingBytes = 0L
    Files.newDirectoryStream(directory).use { entries ->
        for (entry in entries) {
            val name = entry.fileName.toString()
            val retained = retainedHelperName.matches(name)
            val managed = managedHelperName.matches(name)
            val staging = name == LOCAL_ADB_PUBLICATION_STAGE
            if (!retained && !managed && !staging) continue
            val attributes = try {
                Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                // A publisher can rename a staging file while the report is enumerating entries.
                if (staging) continue
                return "$recoveryCacheLabel state=unknown"
            }
            if (!attributes.isRegularFile) continue
            if (retained) {
                retainedCount++
                retainedBytes += attributes.size()
            } else if (managed) {
                managedCount++
                managedBytes += attributes.size()
            } else {
                stagingCount++
                stagingBytes += attributes.size()
            }
        }
    }
    return "$recoveryCacheLabel state=present retained_count=$retainedCount retained_bytes=$retainedBytes " +
        "staging_count=$stagingCount staging_bytes=$stagingBytes " +
        "managed_count=$managedCount managed_bytes=$managedBytes outstanding_leases=$leases"
}
