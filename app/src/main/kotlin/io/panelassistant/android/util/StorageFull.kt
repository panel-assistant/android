package io.panelassistant.android.util

import android.system.ErrnoException
import android.system.OsConstants

/** Whether a full disk caused this failure, by the errno Android keeps in the cause chain of a failed write. */
internal fun Throwable.isStorageFull(): Boolean =
    generateSequence(this) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }

/** What [read] makes of untrusted input, or null when it is invalid. A full disk says nothing about the input, so it is thrown. */
internal inline fun <T : Any> nullIfInvalid(read: () -> T?): T? = try {
    read()
} catch (error: Throwable) {
    if (error.isStorageFull()) throw error
    null
}
