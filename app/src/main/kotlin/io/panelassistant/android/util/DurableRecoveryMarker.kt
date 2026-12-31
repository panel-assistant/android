package io.panelassistant.android.util

import java.io.File

/** Small no-backup marker for a platform mutation that must be retried after process death. */
internal class DurableRecoveryMarker(
    private val file: File,
    private val files: DurableFiles = DeviceFiles,
) {
    private val parent: File = requireNotNull(file.parentFile) { "recovery marker needs a parent" }

    fun isArmed(): Boolean = file.isFile

    /**
     * Publish only after the marker contents are stable, then make the directory entry durable.
     *
     * An existing marker is already fail-safe. Syncing its directory closes the small window where a
     * prior process completed the atomic rename but died before syncing that rename.
     */
    @Synchronized
    fun arm(): Boolean = runCatching {
        if (isArmed()) files.syncDirectory(parent) else files.replace(file, MARKER_CONTENTS)
    }.isSuccess

    /**
     * Clearing is complete only once both the unlink and its containing directory are durable.
     *
     * If the directory sync fails after unlink, reporting failure is intentional: a power loss may
     * resurrect the marker, which safely causes the platform recovery to be retried.
     */
    @Synchronized
    fun clear(): Boolean = runCatching {
        if (!isArmed()) return@runCatching true
        if (!files.delete(file)) return@runCatching false
        files.syncDirectory(parent)
        true
    }.getOrDefault(false)

    /** Clear only after [recover] proves the platform state was restored. */
    @Synchronized
    fun recoverIfArmed(recover: () -> Boolean): Boolean {
        if (!isArmed()) return true
        if (!recover()) return false
        return clear()
    }

    private companion object {
        val MARKER_CONTENTS = byteArrayOf(1)
    }
}
