package io.panelassistant.android.util

import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A failed file write as Android raises it: an [IOException] caused by the errno. */
internal fun failedWrite(errno: Int): IOException = IOException(
    "write failed",
    ErrnoException("write", errno).also {
        // android.jar's host constructor is a no-op; keep the real platform errno field.
        ErrnoException::class.java.getDeclaredField("errno").apply { isAccessible = true }.setInt(it, errno)
    },
)

internal val DISK_FULL_ERRNO = OsConstants.ENOSPC
internal val OTHER_ERRNO = OsConstants.ENOSPC + 5

class StorageFullTest {
    @Test fun onlyTheErrnoSaysTheDiskIsFull() {
        assertTrue(failedWrite(DISK_FULL_ERRNO).isStorageFull())
        assertTrue(IllegalStateException("staging", failedWrite(DISK_FULL_ERRNO)).isStorageFull())
        assertFalse(failedWrite(OTHER_ERRNO).isStorageFull())
        assertFalse(IOException("write failed: ENOSPC (No space left on device)").isStorageFull())
        assertEquals("no_space", AppInstaller.failureCause(failedWrite(DISK_FULL_ERRNO), responded = true))
    }
}
