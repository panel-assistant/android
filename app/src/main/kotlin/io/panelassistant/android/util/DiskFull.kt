package io.panelassistant.android.util

import android.system.ErrnoException
import android.system.OsConstants

/** Whether a failed write says the disk is full, by its errno: Android keeps the [ErrnoException] as a cause. */
internal fun Throwable.isDiskFull(): Boolean =
    generateSequence(this) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }
