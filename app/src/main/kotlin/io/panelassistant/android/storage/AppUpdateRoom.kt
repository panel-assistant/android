package io.panelassistant.android.storage

import android.content.Context
import android.os.storage.StorageManager
import java.io.File
import java.util.zip.ZipFile

/**
 * The largest APK Android can still install, the one definition of "an app update fits".
 *
 * [allocatableBytes] is what Android may still hand out before the upload starts, its low-storage reserve
 * already taken off. The install route then holds [apkCopies] copies of the APK at once, and before Android
 * commits its session it demands room above that reserve for one more APK plus the APK's uncompressed native
 * libraries (`PackageHelper.resolveInstallLocation`), though it writes no such copy. The root helper's own
 * check (one copy plus 32 MiB) always asks for less than this. [pendingUploadBytes] is an earlier upload
 * nobody committed, which the next upload deletes first.
 */
internal fun largestAppUpdateBytes(
    allocatableBytes: Long,
    apkCopies: Int,
    nativeLibraryBytes: Long = 0L,
    pendingUploadBytes: Long = 0L,
): Long = ((allocatableBytes + pendingUploadBytes - nativeLibraryBytes) / (apkCopies + 1)).coerceAtLeast(0L)

/** Android's own answer for the volume holding [directory], or null when it gives none. */
internal fun allocatableBytes(context: Context, directory: File): Long? = runCatching {
    val storage = context.getSystemService(StorageManager::class.java)
    storage.getAllocatableBytes(storage.getUuidForPath(directory))
}.getOrNull()

/** Uncompressed native library bytes of [apks] for the first of [supportedAbis] they carry, as Android counts them. */
internal fun nativeLibraryBytes(apks: List<File>, supportedAbis: List<String>): Long {
    val byAbi = mutableMapOf<String, Long>()
    for (apk in apks) ZipFile(apk).use { zip ->
        for (entry in zip.entries()) {
            val parts = entry.name.split('/')
            if (parts.size == 3 && parts[0] == "lib" && parts[2].endsWith(".so")) byAbi.merge(parts[1], entry.size, Long::plus)
        }
    }
    return supportedAbis.firstNotNullOfOrNull(byAbi::get) ?: 0L
}
