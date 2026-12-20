package io.panelassistant.android.http

import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.RevisionRing
import io.panelassistant.android.config.withoutRevisionHaConnection
import java.io.File

/**
 * On-panel config revision history: a ring buffer of timestamped config snapshots under
 * `filesDir/config-revisions/`, one `<id>.json` per revision. A snapshot is written on every
 * successful apply (single-field, bulk import, or restore) so a bad change can be rolled back
 * locally — even when the panel is isolated from fleet tooling. Eviction policy is the pure
 * [RevisionRing]; I/O failures are swallowed (history is best-effort, never blocks a config write).
 */
class RevisionStore(filesDir: File) {

    private companion object {
        // The HTTP server and installer open independent stores for the same directory.
        val writeLock = Any()
    }

    private val dir = File(filesDir, "config-revisions").apply { runCatching { mkdirs() } }

    private fun ids(): List<Long> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { it.name.removeSuffix(".json").toLongOrNull() }
            ?: emptyList()).sorted()

    /** Publish a revision and return its id, or return null if it could not be written. */
    fun snapshot(bundle: ConfigBundle): Long? = snapshot { bundle }

    internal fun snapshot(bundle: (Long) -> ConfigBundle): Long? = synchronized(writeLock) {
        runCatching {
            check(dir.isDirectory || dir.mkdirs())
            val existing = ids()
            val id = maxOf(System.currentTimeMillis(), (existing.lastOrNull() ?: 0L) + 1)
            val revision = bundle(id)
            val snapshot = revision.copy(values = revision.values.withoutRevisionHaConnection())
            val temporary = File.createTempFile(".$id.", ".partial", dir)
            try {
                temporary.writeText(snapshot.serialize())
                check(temporary.renameTo(File(dir, "$id.json")))
            } finally {
                temporary.delete()
            }
            RevisionRing.toEvict(existing).forEach { File(dir, "$it.json").delete() }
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
