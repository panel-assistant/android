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

/** Append and sync before publishing a mutation. The last incomplete journal line is recoverable. */
internal class PanelLogSpool(private val directory: File? = null) {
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
            if (journal.exists()) RandomAccessFile(journal, "rw").use { input ->
                var committed = 0L
                while (input.filePointer < input.length()) {
                    val line = input.readLine() ?: break
                    if (input.filePointer == input.length() && !endsWithNewline(input)) { input.setLength(committed); break }
                    apply(JSONObject(String(line.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)))
                    committed = input.filePointer
                }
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

    fun append(record: JSONObject, live: Boolean): Boolean {
        val size = record.toString().toByteArray(Charsets.UTF_8).size
        val protected = pendingIds().toSet()
        var bytes = entries.sumOf { it.bytes }
        var count = entries.size
        val remove = mutableListOf<Long>()
        for (entry in entries) {
            if (bytes + size <= PAYLOAD_BYTES && count < COUNT_LIMIT) break
            if (entry.id in protected) continue
            remove += entry.id; bytes -= entry.bytes; count--
        }
        val rejected = bytes + size > PAYLOAD_BYTES || count >= COUNT_LIMIT
        val lost = remove.size + if (rejected) 1 else 0
        val meta = copyMeta().put("overflow", metadata.getLong("overflow") + lost)
        return commit(meta, remove, if (rejected) null else JSONObject().put("id", nextId).put("record", record), live)
    }

    fun invalid(): Boolean = commit(copyMeta().put("dropped", metadata.getLong("dropped") + 1))

    fun select(now: Long): JSONObject? {
        if (!healthy) return null
        metadata.optJSONObject("pending")?.let { return batch(it) }
        val live = entries.any { it.live }
        if (!live && now < backfillAt) return null
        val selected = JSONArray()
        var bytes = 2
        for (entry in entries) {
            if (entry.live != live) continue
            if (selected.length() >= 200 || bytes + entry.bytes + 1 > 262_144) break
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
        .put("records", JSONArray(entries.filter { it.id in pendingIds() }.map { it.record }))
        .put("dropped", pending.getLong("dropped") + pending.getLong("overflow"))
        .put("drops", JSONObject().put("spool_overflow", pending.getLong("overflow")))

    private fun commit(meta: JSONObject, remove: List<Long> = emptyList(), add: JSONObject? = null, live: Boolean = false): Boolean {
        if (!healthy) return false
        val operation = JSONObject().put("meta", meta).put("remove", JSONArray(remove)).apply { if (add != null) put("add", JSONArray().put(add)) }
        try {
            if (directory != null) {
                val encoded = (operation.toString() + "\n").toByteArray(Charsets.UTF_8)
                if (journal.length() + encoded.size > FILE_LIMIT) compact()
                if (journal.length() + encoded.size > FILE_LIMIT) throw IOException("spool journal budget exceeded")
                FileOutputStream(journal, true).use { it.write(encoded); it.fd.sync() }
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
        FileOutputStream(temporary).use { it.write(encoded); it.fd.sync() }
        Files.move(temporary.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun apply(operation: JSONObject, live: Boolean = false) {
        metadata = operation.getJSONObject("meta")
        val removed = operation.getJSONArray("remove").let { ids -> (0 until ids.length()).map { ids.getLong(it) }.toSet() }
        entries.removeAll { it.id in removed }
        operation.optJSONArray("add")?.let { additions -> repeat(additions.length()) { index ->
            val item = additions.getJSONObject(index)
            val record = item.getJSONObject("record")
            val id = item.getLong("id")
            entries.addLast(Entry(id, record, record.toString().toByteArray(Charsets.UTF_8).size, live))
            nextId = maxOf(nextId, id + 1)
        } }
    }

    private fun endsWithNewline(input: RandomAccessFile): Boolean {
        val position = input.filePointer
        input.seek(position - 1)
        val last = input.read()
        input.seek(position)
        return last == 10
    }

    private companion object {
        const val PAYLOAD_BYTES = 1_048_576
        const val COUNT_LIMIT = 4_096
        const val FILE_LIMIT = 1_572_864L
        const val MAX_SEQUENCE = 9_007_199_254_740_991L
        fun newStream(): String = UUID.randomUUID().toString().replace("-", "")
        fun fresh(authority: String) = JSONObject().put("authority", authority).put("stream", newStream())
            .put("grant", JSONObject()).put("sequence", 1L).put("dropped", 0L).put("overflow", 0L)
    }
}
