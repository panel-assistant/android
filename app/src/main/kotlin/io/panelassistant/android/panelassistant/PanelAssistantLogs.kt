package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.stableOwner
import java.io.File
import java.security.MessageDigest
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.logship.LogCaptureRecord
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject

/** Capture policy outlives a reliable session; the transport loop alone selects and acknowledges batches. */
internal class PanelAssistantLogs(
    private val captures: Map<String, LogCapture>,
    private val savedSink: () -> JSONObject?,
    private val capacity: Int = 1_000,
    spoolDirectory: File? = null,
) {
    constructor(config: Config, app: LogCapture, system: LogCapture, spoolDirectory: File? = null) :
        this(mapOf("app" to app, "system" to system), config::legacyLogSink, spoolDirectory = spoolDirectory) {
        authority(config.haAuthSnapshot().stableOwner())
    }

    private data class Entry(val source: String, val priority: Int, val json: JSONObject, val bytes: Int)
    private data class Pending(val id: Long, val records: Int, val deadline: Long)
    private val spool = PanelLogSpool(spoolDirectory)
    private var reliable = false
    private var connected = false
    private val durableCapture: Boolean get() = reliable || (spool.healthy && spool.grant.isNotEmpty())
    private var retryAt = 0L
    private var lastNow = 0L
    private val queue = ArrayDeque<Entry>()
    private var bytes = 0
    private var dropped = 0
    private var pending: Pending? = null
    private var generation: Any? = null
    private var subscriptions = emptyList<AutoCloseable>()
    /** The live session's grant and its identity; [regrant] changes only the session it was leased for. */
    private var grant = emptyMap<String, Int>()
    private var lease: Any? = null
    val wake = Channel<Unit>(Channel.CONFLATED)

    init { require(capacity > 0) }

    @Synchronized fun hello(): JSONObject = JSONObject().apply {
        savedSink()?.let { put("saved_sink", it) }
        if (spool.healthy) { put("reliable", 1); put("stream", spool.stream) }
    }

    @Synchronized fun authority(owner: HaAuthOwner?) {
        val key = owner?.let {
            val values = listOf(it.url.trim().trimEnd('/'), it.refreshToken, it.clientId, it.staticAccessToken)
            MessageDigest.getInstance("SHA-256").digest(JSONArray(values).toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
        }.orEmpty()
        stopCaptures()
        connected = false
        pending = null
        queue.clear()
        bytes = 0
        dropped = 0
        if (spool.authority(key)) subscribe(spool.grant)
    }

    @Synchronized fun open(grant: Map<String, Int>, stream: String? = null) {
        disconnect()
        stopCaptures()
        connected = true
        lease = Any()
        this.grant = grant
        reliable = stream != null && stream == spool.stream && spool.healthy
        if (reliable) {
            if (spool.policy(grant)) subscribe(grant)
            wake.trySend(Unit)
            return
        }
        spool.policy(emptyMap())
        if (grant.isEmpty()) {
            queue.clear()
            bytes = 0
            dropped = 0
            return
        }
        // A replacement policy cannot send records admitted by a broader previous grant.
        val retained = queue.filter { it.priority >= (grant[it.source] ?: Int.MAX_VALUE) }
        queue.clear()
        queue.addAll(retained)
        bytes = retained.sumOf { it.bytes }
        subscribe(grant)
        wake.trySend(Unit)
    }

    /** The live session's identity for [regrant]; null while none is open. */
    @Synchronized fun lease(): Any? = lease

    /**
     * Replace the live grant of the session [leased] in place (protocol section 25.3), with no reconnect: equal
     * sources change nothing, and the batch in flight stays this session's, so its answer is still taken. A
     * reliable spool keeps that batch as sent and prunes only queued records. False when that session has ended
     * or the spool could not record the new floors; the grant is then unchanged, so a repeat tries again.
     */
    @Synchronized fun regrant(leased: Any?, grant: Map<String, Int>): Boolean {
        if (leased == null || leased !== lease) return false
        if (grant == this.grant) return true
        if (reliable) {
            if (!spool.narrow(grant)) {
                stopCaptures()
                return false
            }
            resubscribe(grant)
        } else if (grant.isEmpty()) {
            stopCaptures()
            queue.clear()
            bytes = 0
            dropped = 0
        } else {
            // A replacement policy cannot send records admitted by a broader previous grant.
            val retained = queue.filter { it.priority >= (grant[it.source] ?: Int.MAX_VALUE) }
            queue.clear()
            queue.addAll(retained)
            bytes = retained.sumOf { it.bytes }
            resubscribe(grant)
        }
        this.grant = grant
        wake.trySend(Unit)
        return true
    }

    /** Subscribe the new floors before closing the old, so a capture both grants keep never idles out and restarts. */
    private fun resubscribe(grant: Map<String, Int>) {
        val previous = subscriptions
        val current = Any()
        generation = current.takeIf { grant.isNotEmpty() }
        subscriptions = grant.mapNotNull { (source, minimum) ->
            captures[source]?.subscribeRecords { record -> enqueue(current, source, minimum, record) }
        }
        previous.forEach { it.close() }
    }

    @Synchronized fun disconnect() {
        lease = null
        grant = emptyMap()
        connected = false
        if (!durableCapture) stopCaptures()
        if (!reliable) pending?.let { drop(it.records) }
        pending = null
        spool.disconnected()
        retryAt = 0L
    }

    private fun stopCaptures() {
        generation = null
        subscriptions.forEach { it.close() }
        subscriptions = emptyList()
    }

    private fun subscribe(grant: Map<String, Int>) {
        stopCaptures()
        val current = Any()
        generation = current.takeIf { grant.isNotEmpty() }
        subscriptions = grant.mapNotNull { (source, minimum) ->
            captures[source]?.subscribeRecords { record -> enqueue(current, source, minimum, record) }
        }
    }

    @Synchronized fun close() { disconnect(); stopCaptures() }

    @Synchronized private fun enqueue(current: Any, source: String, minimum: Int, record: LogCaptureRecord) {
        if (generation !== current || record.priority < minimum) return
        if (record.pid < 0 || record.priority !in 2..7 || record.tag.length > 128 ||
            record.message.toByteArray(Charsets.UTF_8).size > 8_192) {
            if (durableCapture) spool.invalid() else drop(1)
        } else {
            val json = JSONObject().put("timestamp", record.timestamp).put("source", source)
                .put("priority", record.priority).put("tag", record.tag).put("pid", record.pid)
                .put("message", record.message)
            if (durableCapture) {
                spool.append(json, connected)
                wake.trySend(Unit)
                return
            }
            val entry = Entry(source, record.priority, json, json.toString().toByteArray(Charsets.UTF_8).size)
            while (queue.isNotEmpty() && (queue.size >= capacity || bytes + entry.bytes > QUEUE_BYTES)) {
                bytes -= queue.removeFirst().bytes
                drop(1)
            }
            queue.addLast(entry)
            bytes += entry.bytes
        }
        wake.trySend(Unit)
    }

    /** Reliable selection is durable until an exact acknowledgement; legacy selection transfers ownership. */
    @Synchronized fun next(id: Long, now: Long, session: String): JSONObject? {
        lastNow = now
        if (!connected || generation == null || pending != null) return null
        if (reliable) {
            if (now < retryAt) return null
            val offeredStream = spool.stream
            val selected = spool.select(now)
            if (spool.stream != offeredStream) throw PanelAssistantProtocolException("log stream exhausted")
            val frame = selected ?: return null
            frame.put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_REPORT_LOG).put("session", session)
            pending = Pending(id, frame.getJSONArray("records").length(), now + ACK_TIMEOUT_MS)
            return frame
        }
        if (queue.isEmpty() && dropped == 0) return null
        val records = JSONArray()
        var batchBytes = 2
        while (queue.isNotEmpty() && records.length() < 200) {
            val entry = queue.first()
            if (batchBytes + entry.bytes + 1 > BATCH_BYTES) break
            queue.removeFirst()
            bytes -= entry.bytes
            records.put(entry.json)
            batchBytes += entry.bytes + 1
        }
        val frame = JSONObject().put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_REPORT_LOG)
            .put("session", session).put("records", records).put("dropped", dropped)
        dropped = 0
        pending = Pending(id, records.length(), now + ACK_TIMEOUT_MS)
        return frame
    }

    @Synchronized fun result(id: Long, delivered: Boolean = true, result: JSONObject? = null): Boolean {
        val request = pending?.takeIf { it.id == id } ?: return false
        if (reliable) {
            val acknowledged = delivered && spool.acknowledge(result?.opt("stream"), result?.opt("sequence"))
            retryAt = if (acknowledged) 0L else lastNow + 1_000
        } else if (!delivered) drop(request.records)
        pending = null
        wake.trySend(Unit)
        return true
    }

    @Synchronized fun deadline(): Long? = pending?.deadline ?: if (connected && reliable) {
        if (retryAt > lastNow) retryAt else spool.nextDeadline(lastNow)
    } else null
    @Synchronized fun expire(now: Long): Boolean = pending?.let { now >= it.deadline } ?: false

    private fun drop(count: Int) { dropped = (dropped.toLong() + count).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }

    private companion object {
        const val QUEUE_BYTES = 1_048_576
        const val BATCH_BYTES = 262_144
        const val ACK_TIMEOUT_MS = 15_000L
    }
}
