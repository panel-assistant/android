package io.panelassistant.android.storage

import android.content.Context
import android.os.storage.StorageManager
import java.io.File

/**
 * The largest APK Android can still install, whatever is in it.
 *
 * [allocatableBytes] is what Android may still hand out before the upload starts, its low-storage reserve
 * already taken off. The install route then holds [apkCopies] copies of the APK at once, and before Android
 * commits its session it demands room above that reserve for one more APK plus the APK's native libraries
 * (`PackageHelper.resolveInstallLocation`), though it writes neither. The next build's libraries are not known
 * here, but this app stores them uncompressed, so they are never larger than its APK: one more copy covers
 * them. [pendingUploadBytes] is an earlier upload nobody committed, which the next upload deletes first.
 */
internal fun largestAppUpdateBytes(allocatableBytes: Long, apkCopies: Int, pendingUploadBytes: Long = 0L): Long =
    (allocatableBytes + pendingUploadBytes) / (apkCopies + 2)

/** Android's own answer for the volume holding [directory], or null when it gives none. */
internal fun allocatableBytes(context: Context, directory: File): Long? = runCatching {
    val storage = context.getSystemService(StorageManager::class.java)
    storage.getAllocatableBytes(storage.getUuidForPath(directory))
}.getOrNull()
