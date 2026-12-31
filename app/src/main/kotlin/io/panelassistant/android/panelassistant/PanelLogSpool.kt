package io.panelassistant.android.panelassistant

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * The queue of records waiting for Panel Assistant. It lives in memory; [directory] holds a copy for a restart, which
 * changes only when the owner or the grant does, or when [PanelAssistantLogs] asks. Nothing is written per record,
 * batch or acknowledgement, because each forced write wears the panel's flash. A process that ends without a save
 * loses what it had not sent. A write that fails keeps the queue working and is made good by the next one.
 * Not thread-safe: [PanelAssistantLogs] calls it only under its spool lock.
 */
internal class PanelLogSpool(
    private val directory: File? = null,
    /** Makes a write durable; tests pass a slow one to prove that capture does not wait on it. */
    private val sync: (FileOutputStream) -> Unit = { it.fd.sync() },
) {
    /** One captured record waiting to be admitted, and whether a session was open when it was captured. */
    class Admission(val record: JSONObject, val live: Boolean)
    private data class Entry(val id: Long, val record: JSONObject, val bytes: Int, var live: Boolean)
    private val entries = ArrayDeque<Entry>()
    private var metadata = fresh("")
    private var nextId = 1L
    private var backfillAt = 0L
    private val journal get() = File(requireNotNull(directory), "journal")
    /** The records, the owner and grant, and the losses of each kind to report that the file holds. */
    private var savedIds = emptySet<Long>()
    private var savedPolicy = "" to emptyMap<String, Int>()
    private var savedLosses = listOf(0L, 0L)
    /** The file may end in part of a line, or be unreadable, so the next save replaces it. */
    private var damaged = false
    /** Records with a lower id had already been queued at the previous [save]. */
    private var savePoint = 0L
    val stream: String get() = metadata.getString("stream")
    val grant: Map<String, Int> get() = metadata.getJSONObject("grant").let { obj -> obj.keys().asSequence().associateWith { obj.getInt(it) } }
    val hasPending: Boolean get() = metadata.optJSONObject("pending") != null

    init {
        if (directory != null) {
            try {
                if (!directory.isDirectory) directory.mkdirs()
                File(directory, "compact").delete()
                if (journal.exists()) {
                    val lines = String(journal.readBytes(), Charsets.UTF_8).split('\n') // bounded by FILE_LIMIT
                    damaged = lines.last().isNotEmpty() // cut short by a power loss
                    lines.dropLast(1).forEach { apply(checked(JSONObject(it))) }
                }
            } catch (_: Exception) {
                damaged = true // what was read before the fault is kept
            }
            // 1.1.0-rc1 kept tags as captured.
            entries.forEach { it.record.put("tag", PanelAssistantLogs.sendableTag(it.record.optString("tag"))) }
            // Sequences used since the save are unknown here, so what was saved is sent on a new stream.
            metadata = renewed()
        }
        savedIds = ids()
        savedPolicy = policy()
        savedLosses = losses()
    }

    /** Another owner's records and grant go at once, from memory and from the file. */
    fun authority(key: String) {
        if (metadata.getString("authority") == key) return
        commit(fresh(key), entries.map { it.id })
        savePolicy()
    }

    fun policy(sources: Map<String, Int>) {
        val removed = entries.filter { it.record.getInt("priority") < (sources[it.record.getString("source")] ?: Int.MAX_VALUE) }.map { it.id }
        val next = copyMeta().put("grant", JSONObject(sources))
        // A tightened policy cancels a pending batch before selecting any replay.
        if (sources.isEmpty() || removed.any { id -> pendingIds().contains(id) }) next.remove("pending")
        if (sources.isEmpty()) { next.put("dropped", 0L); next.put("overflow", 0L) }
        commit(next, removed)
        savePolicy()
    }

    /**
     * A live change of floors in the session (protocol section 25.3), unlike [policy]'s replacement at hello:
     * the selected batch stays exactly as sent, so its acknowledgement still clears it and nothing it holds is
     * selected again under a new sequence. Queued records below the new floors are removed.
     * False when the file does not hold the new floors, which apply all the same.
     */
    fun narrow(sources: Map<String, Int>): Boolean {
        val selected = pendingIds().toSet()
        val removed = entries.filter {
            it.id !in selected && it.record.getInt("priority") < (sources[it.record.getString("source")] ?: Int.MAX_VALUE)
        }.map { it.id }
        commit(copyMeta().put("grant", JSONObject(sources)), removed)
        return savePolicy()
    }

    fun disconnected() { entries.forEach { it.live = false }; backfillAt = 0L }

    /**
     * Admit [admissions] in order: the oldest unselected records make room, and a record that cannot fit is refused.
     * [invalid] malformed records and [lost] records refused before reaching the spool are counted too.
     */
    fun append(admissions: List<Admission>, invalid: Int = 0, lost: Long = 0) {
        if (admissions.isEmpty() && invalid == 0 && lost == 0L) return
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
        // A record admitted and evicted within this group is never queued.
        val evictedNew = remove.filter { it >= nextId }.toSet()
        val additions = JSONArray()
        val liveAdded = mutableListOf<Boolean>()
        for (index in 0 until add.length()) {
            val item = add.getJSONObject(index)
            if (item.getLong("id") in evictedNew) continue
            additions.put(item); liveAdded += live[index]
        }
        val meta = copyMeta().put("overflow", (metadata.getLong("overflow") + overflow).coerceAtMost(LOSS_LIMIT))
            .put("dropped", (metadata.getLong("dropped") + invalid).coerceAtMost(LOSS_LIMIT))
        commit(meta, remove.filter { it !in evictedNew }, additions.takeIf { it.length() > 0 }, liveAdded)
    }

    fun select(now: Long): JSONObject? {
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
            commit(copyMeta().put("stream", newStream()).put("sequence", 1L))
            return null // renegotiate this stream at the next hello
        }
        val pending = JSONObject().put("ids", selected).put("sequence", metadata.getLong("sequence"))
            .put("dropped", metadata.getLong("dropped")).put("overflow", metadata.getLong("overflow"))
        commit(copyMeta().put("pending", pending).put("sequence", metadata.getLong("sequence") + 1))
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
        commit(next, pendingIds())
        return true
    }

    /**
     * The regular save, which also takes what has been delivered out of the file. While [connected], only records that
     * were already waiting at the previous one count: a panel whose records are delivered as they come writes nothing.
     */
    fun save(connected: Boolean) {
        val added = entries.filter { it.id !in savedIds }
        val waiting = added.any { !connected || it.id < savePoint }
        savePoint = nextId
        if (waiting) write(added) else if (outdated()) write(emptyList())
    }

    /**
     * Save the owner and the grant if the file does not hold them; true when it does. What has been delivered since
     * the last save is left to the regular one, so a link that comes and goes writes nothing.
     */
    fun savePolicy(): Boolean = policySaved() || write(emptyList())

    fun nextDeadline(now: Long): Long? = if (entries.isNotEmpty() && entries.none { it.live } && backfillAt > now) backfillAt else null
    private fun pendingIds(): List<Long> = metadata.optJSONObject("pending")?.getJSONArray("ids")?.let { ids -> (0 until ids.length()).map { ids.getLong(it) } }.orEmpty()
    private fun copyMeta() = JSONObject(metadata.toString())
    private fun batch(pending: JSONObject) = JSONObject().put("stream", stream).put("sequence", pending.getLong("sequence"))
        .put("records", pendingIds().toSet().let { ids -> JSONArray(entries.filter { it.id in ids }.map { it.record }) })
        .put("dropped", pending.getLong("dropped") + pending.getLong("overflow"))
        .put("drops", JSONObject().put("spool_overflow", pending.getLong("overflow")))

    private fun ids(): Set<Long> = entries.mapTo(HashSet()) { it.id }
    private fun policy() = metadata.getString("authority") to grant
    private fun policySaved() = !damaged && savedPolicy == policy()
    /** Whether the file holds a record that is gone, more losses of a kind than are left to report, or another owner or grant. */
    private fun outdated() = !policySaved() || losses().zip(savedLosses).any { (now, saved) -> now < saved } || entries.count { it.id in savedIds } < savedIds.size
    private fun losses() = listOf(metadata.getLong("dropped"), metadata.getLong("overflow"))
    /** The queue's state for a process that cannot know which sequences this one used. */
    private fun renewed() = fresh(metadata.optString("authority")).put("grant", metadata.optJSONObject("grant") ?: JSONObject())
        // An older version of the app could save more than [LOSS_LIMIT].
        .put("dropped", metadata.optLong("dropped").coerceAtMost(LOSS_LIMIT))
        .put("overflow", metadata.optLong("overflow").coerceAtMost(LOSS_LIMIT))

    private fun commit(meta: JSONObject, remove: List<Long> = emptyList(), add: JSONArray? = null, live: List<Boolean> = emptyList()) =
        apply(operation(meta, remove, add), live)

    private fun operation(meta: JSONObject, remove: Collection<Long>, add: JSONArray?) =
        JSONObject().put("meta", meta).put("remove", JSONArray(remove)).apply { if (add != null) put("add", add) }

    /** One write, and one sync, however much changed. False when it failed, though it may still have reached the file. */
    private fun write(added: List<Entry>): Boolean {
        if (directory == null) return true
        val held = entries.filter { it.id in savedIds }
        return try {
            val line = encode(savedIds - held.map { it.id }.toSet(), added)
            if (damaged || held.isEmpty() || journal.length() + line.size > FILE_LIMIT) {
                val temporary = File(directory, "compact")
                FileOutputStream(temporary).use { it.write(encode(emptySet(), held + added)); sync(it) }
                Files.move(temporary.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } else FileOutputStream(journal, true).use { it.write(line); sync(it) }
            savedIds = (held + added).mapTo(HashSet()) { it.id }
            savedPolicy = policy()
            savedLosses = losses()
            damaged = false
            true
        } catch (_: Exception) {
            damaged = true
            false
        }
    }

    private fun encode(gone: Set<Long>, added: List<Entry>): ByteArray =
        (operation(renewed(), gone, JSONArray(added.map { JSONObject().put("id", it.id).put("record", it.record) })).toString() + "\n")
            .toByteArray(Charsets.UTF_8)

    /** A line of the file, if it has every field needed later: Panel Assistant refuses a batch for one bad record. */
    private fun checked(line: JSONObject): JSONObject {
        line.getJSONObject("meta").run { getString("authority"); getJSONObject("grant") }.let { grant -> grant.keys().forEach { grant.getInt(it) } }
        line.optJSONArray("add")?.let { added -> repeat(added.length()) { index ->
            val record = added.getJSONObject(index).getJSONObject("record")
            for (field in listOf("timestamp", "source", "tag", "message")) record.getString(field)
            record.getInt("priority"); record.getInt("pid")
        } }
        return line
    }

    private fun apply(operation: JSONObject, live: List<Boolean> = emptyList()) {
        // Read in full before anything changes, so a malformed line in the file costs nothing read before it.
        val meta = operation.getJSONObject("meta")
        val removed = operation.getJSONArray("remove").let { ids -> (0 until ids.length()).map { ids.getLong(it) }.toSet() }
        val added = operation.optJSONArray("add")?.let { additions -> List(additions.length()) { index ->
            val item = additions.getJSONObject(index)
            val record = item.getJSONObject("record")
            Entry(item.getLong("id"), record, record.toString().toByteArray(Charsets.UTF_8).size, live.getOrElse(index) { false })
        } }.orEmpty()
        metadata = meta
        entries.removeAll { it.id in removed }
        entries.addAll(added)
        added.forEach { nextId = maxOf(nextId, it.id + 1) }
    }

    companion object {
        // Hard storage and memory bound (always enforced at any rate): <= 2 MiB resident payload, <= 8,192 records,
        // <= 4 MiB journal (<= 8 MiB temporary peak while it is replaced), protected pending batch, newest records
        // kept and every eviction reported in spool_overflow.
        //
        // Zero-overflow retention envelope: covers 90-120 minute outages on a healthy panel under the default policy
        // (app WARNING+, system off: 6.6-32.5 KiB / 90 min measured across seven panels, >100 h headroom) and under
        // quiet diagnostic VERBOSE/VERBOSE (0.08-1.31 MiB, 414-5,863 records / 90 min; 0.11-1.75 MiB / 2 h) once
        // repeated outage reconnect/route-proof logs are suppressed. Excludes multi-hour collector delivery stalls
        // (>2 h) and unbounded third-party or OS DEBUG/VERBOSE storms, where eviction + spool_overflow is the bound
        // operating as designed. A replaced journal holds the queue (payload plus ~30 B framing/record, <= ~2.25 MiB)
        // and leaves ~1.75 MiB for later saves.
        const val PAYLOAD_BYTES = 2_097_152
        const val COUNT_LIMIT = 8_192
        private const val FILE_LIMIT = 4_194_304L
        /** Panel Assistant refuses a batch whose losses, both kinds together, pass a 32-bit integer; it would be sent for ever. */
        private const val LOSS_LIMIT = Int.MAX_VALUE / 2L
        private const val MAX_SEQUENCE = 9_007_199_254_740_991L
        private fun newStream(): String = UUID.randomUUID().toString().replace("-", "")
        private fun fresh(authority: String) = JSONObject().put("authority", authority).put("stream", newStream())
            .put("grant", JSONObject()).put("sequence", 1L).put("dropped", 0L).put("overflow", 0L)
    }
}
