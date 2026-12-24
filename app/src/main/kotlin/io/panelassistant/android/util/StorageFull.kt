package io.panelassistant.android.util

import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException

/**
 * Whether a full disk caused this failure. A failed write keeps the errno in its cause chain. `File.createTempFile`
 * keeps none: its IOException carries only the C library's text for the errno, which is never translated.
 */
internal fun Throwable.isStorageFull(): Boolean = generateSequence(this) { it.cause }.any {
    (it is ErrnoException && it.errno == OsConstants.ENOSPC) || (it is IOException && it.message == NO_SPACE_TEXT)
}

private const val NO_SPACE_TEXT = "No space left on device"

/** What [read] makes of untrusted input, or null when it is invalid. A full disk says nothing about the input, so it is thrown. */
internal inline fun <T : Any> nullIfInvalid(read: () -> T?): T? = try {
    read()
} catch (error: Throwable) {
    if (error.isStorageFull()) throw error
    null
}
