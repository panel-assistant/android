package io.panelassistant.android.panelassistant

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Append and sync before publishing a mutation. The last incomplete journal line is recoverable.
 * Not thread-safe: [PanelAssistantLogs] calls it only under its spool lock.
 */
internal class PanelLogSpool(
    private val directory: File? = null,
    /** Makes a journal write durable; tests pass a slow one to prove that capture does not wait on it. */
    private val sync: (FileOutputStream) -> Unit = { it.fd.sync() },
) {
    /** One captured record waiting for its group commit, and whether a session was open when it was captured. */
    class Admission(val record: JSONObject, val live: Boolean)
    private data class Entry(val id: Long, val record: JSONObject, val bytes: Int, var live: Boolean)
    private val entries = ArrayDeque<Entry>()
    private var metadata = fresh("")
    private var nextId = 1L
    private var backfillAt = 0L
    private val journal get() = File(requireNotNull(directory), "journal")
    var healthy = true
        private set
    val stream: String get() = metadata.getString("stream")
    val grant: Map<String, Int> get() = metadata.getJSONObject("grant").let { obj -> obj.keys().asSequence().associateWith { obj.getInt(it) } }
    val hasPending: Boolean get() = metadata.optJSONObject("pending") != null

    init {
        if (directory != null) try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("spool directory unavailable")
            File(directory, "compact").delete()
            if (journal.exists()) {
                val bytes = journal.readBytes() // bounded by FILE_LIMIT
                var start = 0
                while (start < bytes.size) {
                    var end = start
                    while (end < bytes.size && bytes[end] != NEWLINE) end++
                    if (end == bytes.size) { RandomAccessFile(journal, "rw").use { it.setLength(start.toLong()) }; break }
                    apply(JSONObject(String(bytes, start, end - start, Charsets.UTF_8)))
                    start = end + 1
                }
                // 1.1.0-rc1 kept tags as captured. Ids and sequence stay, so a selected batch is still the same batch.
                entries.forEach { it.record.put("tag", PanelAssistantLogs.sendableTag(it.record.getString("tag"))) }
            }
        } catch (_: Exception) { healthy = false }
    }

    fun authority(key: String): Boolean {
        if (metadata.getString("authority") == key) return healthy
        return commit(fresh(key), entries.map { it.id })
    }

    fun policy(sources: Map<String, Int>): Boolean {
        val removed = entries.filter { it.record.getInt("priority") < (sources[it.record.getString("source")] ?: Int.MAX_VALUE) }.map { it.id }
        val next = copyMeta().put("grant", JSONObject(sources))
        // A tightened policy cancels a pending batch before selecting any replay.
        if (sources.isEmpty() || removed.any { id -> pendingIds().contains(id) }) next.remove("pending")
        if (sources.isEmpty()) { next.put("dropped", 0L); next.put("overflow", 0L) }
        return commit(next, removed)
    }

    /**
     * A live change of floors in the session (protocol section 25.3), unlike [policy]'s replacement at hello:
     * the selected batch stays exactly as sent, so its acknowledgement still clears it and nothing it holds is
     * selected again under a new sequence. Queued records below the new floors are removed.
     */
    fun narrow(sources: Map<String, Int>): Boolean {
        val selected = pendingIds().toSet()
        val removed = entries.filter {
            it.id !in selected && it.record.getInt("priority") < (sources[it.record.getString("source")] ?: Int.MAX_VALUE)
        }.map { it.id }
        return commit(copyMeta().put("grant", JSONObject(sources)), removed)
    }

    fun disconnected() { entries.forEach { it.live = false }; backfillAt = 0L }

    fun append(record: JSONObject, live: Boolean): Boolean = append(listOf(Admission(record, live)))

    /**
     * Admit [admissions] in order with one journal write and one sync. Each is admitted exactly as a single
     * append would be: the oldest unselected records make room, and a record that cannot fit is refused.
     * [invalid] malformed records and [lost] records refused before reaching the spool are counted too.
     */
    fun append(admissions: List<Admission>, invalid: Int = 0, lost: Long = 0): Boolean {
        if (admissions.isEmpty() && invalid == 0 && lost == 0L) return true
        val protected = pendingIds().toSet()
        val resident = ArrayDeque(entries.map { it.id to it.bytes })
        var bytes = resident.sumOf { it.second }
        val remove = mutableListOf<Long>()
        val add = JSONArray()
        val live = mutableListOf<Boolean>()
        var overflow = lost
        var id = nextId
        for (admission in admissions) {
            val size = admission.record.toString().toByteArray(Charsets.UTF_8).size
            val kept = ArrayDeque<Pair<Long, Int>>()
            while (resident.isNotEmpty() && (bytes + size > PAYLOAD_BYTES || resident.size + kept.size >= COUNT_LIMIT)) {
                val entry = resident.removeFirst()
                if (entry.first in protected) { kept.addLast(entry); continue }
                remove += entry.first; bytes -= entry.second; overflow++
            }
            while (kept.isNotEmpty()) resident.addFirst(kept.removeLast())
            if (bytes + size > PAYLOAD_BYTES || resident.size >= COUNT_LIMIT) { overflow++; continue }
            add.put(JSONObject().put("id", id).put("record", admission.record))
            live += admission.live
            resident.addLast(id++ to size)
            bytes += size
        }
        // A record admitted and evicted within this group never reaches the journal.
        val evictedNew = remove.filter { it >= nextId }.toSet()
        val additions = JSONArray()
        val liveAdded = mutableListOf<Boolean>()
        for (index in 0 until add.length()) {
            val item = add.getJSONObject(index)
            if (item.getLong("id") in evictedNew) continue
            additions.put(item); liveAdded += live[index]
        }
        val meta = copyMeta().put("overflow", metadata.getLong("overflow") + overflow)
            .put("dropped", metadata.getLong("dropped") + invalid)
        return commit(meta, remove.filter { it !in evictedNew }, additions.takeIf { it.length() > 0 }, liveAdded)
    }

    fun invalid(): Boolean = append(emptyList(), invalid = 1)

    fun select(now: Long): JSONObject? {
        if (!healthy) return null
        metadata.optJSONObject("pending")?.let { return batch(it) }
        val live = entries.any { it.live }
        if (!live && now < backfillAt) return null
        val selected = JSONArray()
        var bytes = 2
        for (entry in entries) {
            if (entry.live != live) continue
            if (selected.length() >= PanelAssistantLogs.BATCH_RECORDS || bytes + entry.bytes + 1 > PanelAssistantLogs.BATCH_BYTES) break
            selected.put(entry.id); bytes += entry.bytes + 1
        }
        if (selected.length() == 0 && metadata.getLong("dropped") == 0L && metadata.getLong("overflow") == 0L) return null
        if (metadata.getLong("sequence") > MAX_SEQUENCE) {
            // Every earlier selected batch is acknowledged here. Queued events keep their timestamps.
            if (!commit(copyMeta().put("stream", newStream()).put("sequence", 1L))) return null
            return null // renegotiate this stream at the next hello
        }
        val pending = JSONObject().put("ids", selected).put("sequence", metadata.getLong("sequence"))
            .put("dropped", metadata.getLong("dropped")).put("overflow", metadata.getLong("overflow"))
        if (!commit(copyMeta().put("pending", pending).put("sequence", metadata.getLong("sequence") + 1))) return null
        if (!live) backfillAt = now + 1_000
        return batch(pending)
    }

    fun acknowledge(echoStream: Any?, echoSequence: Any?): Boolean {
        val pending = metadata.optJSONObject("pending") ?: return false
        if (echoStream != stream || echoSequence !is Number || echoSequence is Double || echoSequence is Float ||
            echoSequence.toLong() != pending.getLong("sequence")) return false
        val next = copyMeta().put("dropped", metadata.getLong("dropped") - pending.getLong("dropped"))
            .put("overflow", metadata.getLong("overflow") - pending.getLong("overflow"))
        next.remove("pending")
        return commit(next, pendingIds())
    }

    fun nextDeadline(now: Long): Long? = if (entries.isNotEmpty() && entries.none { it.live } && backfillAt > now) backfillAt else null
    private fun pendingIds(): List<Long> = metadata.optJSONObject("pending")?.getJSONArray("ids")?.let { ids -> (0 until ids.length()).map { ids.getLong(it) } }.orEmpty()
    private fun copyMeta() = JSONObject(metadata.toString())
    private fun batch(pending: JSONObject) = JSONObject().put("stream", stream).put("sequence", pending.getLong("sequence"))
        .put("records", pendingIds().toSet().let { ids -> JSONArray(entries.filter { it.id in ids }.map { it.record }) })
        .put("dropped", pending.getLong("dropped") + pending.getLong("overflow"))
        .put("drops", JSONObject().put("spool_overflow", pending.getLong("overflow")))

    private fun commit(meta: JSONObject, remove: List<Long> = emptyList(), add: JSONArray? = null, live: List<Boolean> = emptyList()): Boolean {
        if (!healthy) return false
        val operation = JSONObject().put("meta", meta).put("remove", JSONArray(remove)).apply { if (add != null) put("add", add) }
        try {
            if (directory != null) {
                val encoded = (operation.toString() + "\n").toByteArray(Charsets.UTF_8)
                if (journal.length() + encoded.size > FILE_LIMIT) compact()
                if (journal.length() + encoded.size > FILE_LIMIT) throw IOException("spool journal budget exceeded")
                FileOutputStream(journal, true).use { it.write(encoded); sync(it) }
            }
            apply(operation, live)
            return true
        } catch (_: Exception) {
            // Do not publish an admission or delete an unacknowledged batch after failed persistence.
            healthy = false
            return false
        }
    }

    private fun compact() {
        val snapshot = JSONObject().put("meta", metadata).put("remove", JSONArray())
            .put("add", JSONArray(entries.map { JSONObject().put("id", it.id).put("record", it.record) }))
        val encoded = (snapshot.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (encoded.size > FILE_LIMIT) throw IOException("spool snapshot budget exceeded")
        val temporary = File(requireNotNull(directory), "compact")
        FileOutputStream(temporary).use { it.write(encoded); sync(it) }
        Files.move(temporary.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun apply(operation: JSONObject, live: List<Boolean> = emptyList()) {
        metadata = operation.getJSONObject("meta")
        val removed = operation.getJSONArray("remove").let { ids -> (0 until ids.length()).map { ids.getLong(it) }.toSet() }
        entries.removeAll { it.id in removed }
        operation.optJSONArray("add")?.let { additions -> repeat(additions.length()) { index ->
            val item = additions.getJSONObject(index)
            val record = item.getJSONObject("record")
            val id = item.getLong("id")
            entries.addLast(Entry(id, record, record.toString().toByteArray(Charsets.UTF_8).size, live.getOrElse(index) { false }))
            nextId = maxOf(nextId, id + 1)
        } }
    }

    companion object {
        // Hard storage and memory bound (always enforced at any rate): <= 2 MiB resident payload, <= 8,192 records,
        // <= 4 MiB journal (<= 8 MiB temporary peak during atomic compaction), protected pending batch, newest records
        // kept and every eviction reported in spool_overflow.
        //
        // Zero-overflow retention envelope: covers 90-120 minute outages on a healthy panel under the default policy
        // (app WARNING+, system off: 6.6-32.5 KiB / 90 min measured across seven panels, >100 h headroom) and under
        // quiet diagnostic VERBOSE/VERBOSE (0.08-1.31 MiB, 414-5,863 records / 90 min; 0.11-1.75 MiB / 2 h) once
        // repeated outage reconnect/route-proof logs are suppressed. Excludes multi-hour collector delivery stalls
        // (>2 h) and unbounded third-party or OS DEBUG/VERBOSE storms, where eviction + spool_overflow is the bound
        // operating as designed. The journal holds one snapshot (payload plus ~30 B framing/record, <= ~2.25 MiB)
        // and leaves ~1.75 MiB of appends between compactions.
        const val PAYLOAD_BYTES = 2_097_152
        const val COUNT_LIMIT = 8_192
        private const val FILE_LIMIT = 4_194_304L
        private const val NEWLINE = '\n'.code.toByte()
        private const val MAX_SEQUENCE = 9_007_199_254_740_991L
        private fun newStream(): String = UUID.randomUUID().toString().replace("-", "")
        private fun fresh(authority: String) = JSONObject().put("authority", authority).put("stream", newStream())
            .put("grant", JSONObject()).put("sequence", 1L).put("dropped", 0L).put("overflow", 0L)
    }
}
