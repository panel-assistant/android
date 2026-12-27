package io.panelassistant.android.http

import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.RevisionRing
import io.panelassistant.android.config.withoutRevisionHaConnection
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.replace
import java.io.File

/**
 * On-panel config revision history: a ring buffer of timestamped config snapshots under
 * `filesDir/config-revisions/`, one `<id>.json` per revision. A snapshot is written on every
 * successful apply (single-field, bulk import, or restore) so a bad change can be rolled back
 * locally — even when the panel is isolated from fleet tooling. Eviction policy is the pure
 * [RevisionRing]; I/O failures are swallowed (history is best-effort, never blocks a config write).
 */
class RevisionStore internal constructor(filesDir: File, private val files: DurableFiles) {

    constructor(filesDir: File) : this(filesDir, DeviceFiles)

    private companion object {
        // The HTTP server and installer open independent stores for the same directory.
        val writeLock = Any()
    }

    private val dir = File(filesDir, "config-revisions")

    private fun ids(): List<Long> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { it.name.removeSuffix(".json").toLongOrNull() }
            ?: emptyList()).sorted()

    /** Publish a revision and return its id, or return null if it could not be written. */
    fun snapshot(bundle: ConfigBundle): Long? = snapshot { bundle }

    internal fun snapshot(bundle: (Long) -> ConfigBundle): Long? = synchronized(writeLock) {
        runCatching {
            val existing = ids()
            val id = maxOf(System.currentTimeMillis(), (existing.lastOrNull() ?: 0L) + 1)
            val revision = bundle(id)
            // A process that ended mid-write left its hidden staging file; under this lock none is still being written.
            dir.listFiles { f -> f.name.startsWith(".") }?.forEach { runCatching { files.delete(it) } }
            val snapshot = revision.copy(values = revision.values.withoutRevisionHaConnection())
            files.replace(File(dir, "$id.json"), snapshot.serialize().toByteArray())
            RevisionRing.toEvict(existing).forEach { files.delete(File(dir, "$it.json")) }
            id
        }.getOrNull()
    }

    /** All revisions, newest first. */
    fun list(): List<Pair<Long, ConfigBundle>> =
        ids().sortedDescending().mapNotNull { id ->
            runCatching { ConfigBundle.parse(File(dir, "$id.json").readText())?.let { id to it } }.getOrNull()
        }

    fun get(id: Long): ConfigBundle? =
        runCatching { ConfigBundle.parse(File(dir, "$id.json").readText()) }.getOrNull()
}
