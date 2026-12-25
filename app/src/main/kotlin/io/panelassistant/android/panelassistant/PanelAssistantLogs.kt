package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.stableOwner
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.logship.LogCaptureRecord
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Capture policy outlives a reliable session; the transport loop alone selects and acknowledges batches.
 *
 * Locks: this monitor guards session state and the legacy queue; [spoolLock] guards the spool and its
 * disk I/O. A capture thread on the durable path takes neither, since a save may hold the spool: it stages its
 * record and returns, and the one [writer] queues everything staged and saves the spool. The transport loop never
 * waits for that either: [next], [result] and [deadline] try [spoolLock] and leave the work to the writer, which wakes them.
 * Control calls take [spoolLock] for their whole run and this monitor only around session state, never across disk
 * work or capture subscriptions; the sender and the legacy capture path take this monitor and only try [spoolLock]; the writer takes
 * [spoolLock] alone. No thread waits for [spoolLock], or writes the spool for another thread, while holding this monitor.
 */
internal class PanelAssistantLogs(
    private val captures: Map<String, LogCapture>,
    private val savedSink: () -> JSONObject?,
    private val capacity: Int = 1_000,
    spoolDirectory: File? = null,
    spoolSync: (FileOutputStream) -> Unit = { it.fd.sync() },
    /** Runs the spool writer; one task at a time. Tests that need no concurrency pass a direct executor. */
    private val writer: Executor = spoolWriter(),
) {
    constructor(config: Config, app: LogCapture, system: LogCapture, spoolDirectory: File? = null) :
        this(mapOf("app" to app, "system" to system), config::legacyLogSink, spoolDirectory = spoolDirectory) {
        // Loading a full spool takes seconds on a slow panel, so the service's start does not wait for it.
        writer.execute { spoolLock.withLock { if (!owned) authority(config.haAuthSnapshot().stableOwner()) } }
    }

    private data class Entry(val source: String, val priority: Int, val json: JSONObject, val bytes: Int)
    private data class Pending(val id: Long, val records: Int, val deadline: Long)
    /** A captured record waiting for the spool; null [record] is a malformed one, counted as dropped. */
    private class Staged(val generation: Any, val record: JSONObject?, val live: Boolean, val bytes: Int)
    private class Acknowledgement(val stream: Any?, val sequence: Any?)
    /** Fair, so a control call waiting on it gets it after the writer's current group. */
    private val spoolLock = ReentrantLock(true)
    /** Read from disk at its first use; use it only under [spoolLock]. */
    private val spool by lazy(LazyThreadSafetyMode.NONE) { PanelLogSpool(spoolDirectory, spoolSync) }
    /** Whether [authority] has named the owner; the start-up default must not undo a later one. */
    private var owned = false
    @Volatile private var reliable = false
    @Volatile private var connected = false
    /** Whether captures go to the spool, which outlives a session; recomputed under [spoolLock] with the grant or [reliable]. */
    @Volatile private var durableCapture = false
    private val staged = ArrayDeque<Staged>()
    private val writing = AtomicBoolean(false)
    private var stagedBytes = 0
    private var stagedLost = 0L
    /** An acknowledgement received while [spoolLock] was busy; applied before the next selection. */
    private var acknowledgement: Acknowledgement? = null
    private var retryAt = 0L
    private var lastNow = 0L
    private val queue = ArrayDeque<Entry>()
    private var bytes = 0
    private var dropped = 0
    private var pending: Pending? = null
    @Volatile private var generation: Any? = null
    private var subscriptions = emptyList<AutoCloseable>()
    /** The live session's grant and its identity; [regrant] changes only the session it was leased for. */
    private var grant = emptyMap<String, Int>()
    private var lease: Any? = null
    val wake = Channel<Unit>(Channel.CONFLATED)

    init { require(capacity > 0) }

    // Control calls hold the spool lock for their whole run, so they never interleave with each other or the writer,
    // and take this monitor only around session state: their disk work and their capture subscriptions, which wait
    // for a capture's own lock, never hold the monitor the sender takes. Subscriptions change under the spool lock.

    fun hello(): JSONObject = spoolLock.withLock {
        JSONObject().apply {
            savedSink()?.let { put("saved_sink", it) }
            put("reliable", 1)
            put("stream", spool.stream)
        }
    }

    fun authority(owner: HaAuthOwner?) {
        val key = owner?.let {
            val values = listOf(it.url.trim().trimEnd('/'), it.refreshToken, it.clientId, it.staticAccessToken)
            MessageDigest.getInstance("SHA-256").digest(JSONArray(values).toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
        }.orEmpty()
        spoolLock.withLock {
            owned = true
            flushStaged()
            stopCaptures()
            synchronized(this) {
                connected = false
                pending = null
                acknowledgement = null
                queue.clear()
                bytes = 0
                dropped = 0
            }
            spool.authority(key)
            refreshDurable()
            subscribe(spool.grant)
        }
    }

    fun open(grant: Map<String, Int>, stream: String? = null): Unit = spoolLock.withLock {
        disconnect()
        stopCaptures()
        synchronized(this) {
            connected = true
            lease = Any()
            this.grant = grant
            reliable = stream != null && stream == spool.stream
        }
        if (reliable) {
            // Before the first record can arrive, so none goes to the legacy queue.
            spool.policy(grant)
            refreshDurable()
            subscribe(grant)
            wake.trySend(Unit)
            return@withLock
        }
        spool.policy(emptyMap())
        refreshDurable()
        synchronized(this) {
            if (grant.isEmpty()) {
                queue.clear()
                bytes = 0
                dropped = 0
                return@withLock
            }
            // A replacement policy cannot send records admitted by a broader previous grant.
            val retained = queue.filter { it.priority >= (grant[it.source] ?: Int.MAX_VALUE) }
            queue.clear()
            queue.addAll(retained)
            bytes = retained.sumOf { it.bytes }
        }
        subscribe(grant)
        wake.trySend(Unit)
        Unit
    }

    /** The live session's identity for [regrant]; null while none is open. */
    @Synchronized fun lease(): Any? = lease

    /**
     * Replace the live grant of the session [leased] in place (protocol section 25.3), with no reconnect: equal
     * sources change nothing, and the batch in flight stays this session's, so its answer is still taken. A
     * reliable spool keeps that batch as sent and prunes only queued records. False when that session has ended,
     * or when a restart would forget the new floors because they could not be saved; a repeat tries that again.
     */
    fun regrant(leased: Any?, grant: Map<String, Int>): Boolean = spoolLock.withLock {
        val same = synchronized(this) {
            if (leased == null || leased !== lease) return false
            grant == this.grant
        }
        if (same) return !reliable || spool.savePolicy()
        flushStaged()
        var saved = true
        if (reliable) {
            saved = spool.narrow(grant)
            resubscribe(grant)
        } else if (grant.isEmpty()) {
            stopCaptures()
            synchronized(this) {
                queue.clear()
                bytes = 0
                dropped = 0
            }
        } else {
            synchronized(this) {
                // A replacement policy cannot send records admitted by a broader previous grant.
                val retained = queue.filter { it.priority >= (grant[it.source] ?: Int.MAX_VALUE) }
                queue.clear()
                queue.addAll(retained)
                bytes = retained.sumOf { it.bytes }
            }
            resubscribe(grant)
        }
        synchronized(this) { this.grant = grant }
        refreshDurable()
        wake.trySend(Unit)
        return saved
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

    fun disconnect(): Unit = spoolLock.withLock {
        flushStaged()
        if (!durableCapture) stopCaptures()
        val ack = synchronized(this) {
            lease = null
            grant = emptyMap()
            connected = false
            if (!reliable) pending?.let { drop(it.records) }
            pending = null
            acknowledgement.also { acknowledgement = null }
        }
        // An acknowledgement the busy spool deferred is still applied, so the next session does not resend it.
        ack?.let { spool.acknowledge(it.stream, it.sequence) }
        spool.disconnected()
        synchronized(this) { retryAt = 0L }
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

    fun close() = spoolLock.withLock { disconnect(); stopCaptures(); spool.save(connected = false) }

    /** Every [SAVE_MS]. */
    fun save() = saving { flushStaged(); spool.save(connected) }

    /** Disk work on the [writer], after which the transport loop is woken in case it found the spool busy. */
    private fun saving(work: () -> Unit) = writer.execute { spoolLock.withLock { work() }; wake.trySend(Unit) }

    /** Runs on capture threads. The durable path takes neither lock, so a save never holds it up. */
    private fun enqueue(current: Any, source: String, minimum: Int, record: LogCaptureRecord) {
        if (generation !== current || record.priority < minimum) return
        val json = if (record.pid < 0 || record.priority !in 2..7 || record.tag.length > TAG_CHARS ||
            record.message.toByteArray(Charsets.UTF_8).size > MESSAGE_BYTES) null
        else JSONObject().put("timestamp", record.timestamp).put("source", source)
            .put("priority", record.priority).put("tag", sendableTag(record.tag)).put("pid", record.pid)
            .put("message", record.message)
        val size = json?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (!durableCapture && enqueueLegacy(current, source, record.priority, json, size)) return
        stage(Staged(current, json, connected, size))
        if (writing.compareAndSet(false, true)) writer.execute(::write)
    }

    /** The in-memory queue for a Panel Assistant without the reliable stream; false when capture became durable. */
    @Synchronized private fun enqueueLegacy(current: Any, source: String, priority: Int, json: JSONObject?, size: Int): Boolean {
        if (durableCapture) return false
        if (generation !== current) return true
        if (json == null) drop(1) else {
            val entry = Entry(source, priority, json, size)
            while (queue.isNotEmpty() && (queue.size >= capacity || bytes + entry.bytes > QUEUE_BYTES)) {
                bytes -= queue.removeFirst().bytes
                drop(1)
            }
            queue.addLast(entry)
            bytes += entry.bytes
        }
        wake.trySend(Unit)
        return true
    }

    /** Bounded like the spool; a record pushed out here is counted as spool overflow with the next group. */
    private fun stage(item: Staged) = synchronized(staged) {
        staged.addLast(item)
        stagedBytes += item.bytes
        while (staged.size > PanelLogSpool.COUNT_LIMIT || stagedBytes > PanelLogSpool.PAYLOAD_BYTES) {
            stagedBytes -= staged.removeFirst().bytes
            stagedLost++
        }
    }

    /**
     * On the writer: everything staged, in order, a bounded group at a time. Records staged while a group is
     * queued form the next group. A record staged after [writing] is cleared starts another task.
     */
    private fun write() {
        writing.set(false)
        // One group a turn of the lock: a control call never waits behind a capture burst.
        while (spoolLock.withLock { flushStaged(groups = 1) }) wake.trySend(Unit)
        wake.trySend(Unit)
    }

    /**
     * Under [spoolLock]: at most [groups] groups of the records staged when it was called, so a capture that keeps
     * staging cannot hold its caller. True when records remain staged. A record staged for a capture generation that
     * has since ended is not queued.
     */
    private fun flushStaged(groups: Int = Int.MAX_VALUE): Boolean {
        check(spoolLock.isHeldByCurrentThread)
        var remaining = synchronized(staged) { staged.size }
        var written = 0
        while (written < groups) {
            val group = ArrayList<Staged>()
            val lost = synchronized(staged) {
                var groupBytes = 0
                while (remaining > 0 && staged.isNotEmpty() && group.size < GROUP_RECORDS &&
                    (group.isEmpty() || groupBytes + staged.first().bytes <= GROUP_BYTES)) {
                    val item = staged.removeFirst()
                    stagedBytes -= item.bytes
                    groupBytes += item.bytes
                    group += item
                    remaining--
                }
                stagedLost.also { stagedLost = 0L }
            }
            if (group.isEmpty() && lost == 0L) break
            written++
            val current = generation
            val admitted = group.filter { it.generation === current }
            spool.append(
                admitted.mapNotNull { item -> item.record?.let { PanelLogSpool.Admission(it, item.live) } },
                invalid = admitted.count { it.record == null },
                lost = lost,
            )
        }
        refreshDurable()
        return synchronized(staged) { staged.isNotEmpty() || stagedLost > 0L }
    }

    private fun refreshDurable() {
        durableCapture = reliable || spool.grant.isNotEmpty()
    }

    /**
     * Reliable selection stays queued until an exact acknowledgement; legacy selection transfers ownership.
     * A late answer never ends the session: the ping decides whether the connection is dead.
     */
    @Synchronized fun next(id: Long, now: Long, session: String): JSONObject? {
        lastNow = now
        val waiting = pending
        if (!connected || generation == null || (waiting != null && now < waiting.deadline)) return null
        if (reliable) {
            // The spool writer wakes this loop when it is done.
            if (!spoolLock.tryLock()) return null
            val selected = try {
                acknowledgement?.let { acknowledge(it) }
                if (now < retryAt) return null
                val offeredStream = spool.stream
                spool.select(now).also {
                    if (spool.stream != offeredStream) throw PanelAssistantProtocolException("log stream exhausted")
                }
            } finally {
                spoolLock.unlock()
            }
            val frame = selected ?: return null
            frame.put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_REPORT_LOG).put("session", session)
            // An unanswered batch is selected again as it was, and Panel Assistant stores a sequence only once.
            pending = Pending(id, frame.getJSONArray("records").length(), now + ANSWER_WAIT_MS)
            return frame
        }
        // Without a sequence a repeat would be stored twice, so an unanswered batch is given up and counted.
        waiting?.let { drop(it.records); pending = null }
        if (queue.isEmpty() && dropped == 0) return null
        val records = JSONArray()
        var batchBytes = 2
        while (queue.isNotEmpty() && records.length() < BATCH_RECORDS) {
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
        pending = Pending(id, records.length(), now + ANSWER_WAIT_MS)
        return frame
    }

    @Synchronized fun result(id: Long, delivered: Boolean = true, result: JSONObject? = null): Boolean {
        val request = pending?.takeIf { it.id == id } ?: return false
        if (reliable) {
            if (!delivered) retryAt = lastNow + 1_000 else {
                acknowledgement = Acknowledgement(result?.opt("stream"), result?.opt("sequence"))
                // Busy: the next selection applies it first, so the acknowledged batch is never sent again.
                if (spoolLock.tryLock()) try { acknowledgement?.let { acknowledge(it) } } finally { spoolLock.unlock() }
            }
        } else if (!delivered) drop(request.records)
        pending = null
        wake.trySend(Unit)
        return true
    }

    @Synchronized fun deadline(): Long? {
        // Already due but not sent: whatever held [next] up wakes this loop.
        pending?.let { batch -> return batch.deadline.takeIf { it > lastNow } }
        if (!connected || !reliable) return null
        if (retryAt > lastNow) return retryAt
        // A busy spool wakes this loop when its writer is done.
        if (!spoolLock.tryLock()) return null
        return try { spool.nextDeadline(lastNow) } finally { spoolLock.unlock() }
    }

    private fun acknowledge(ack: Acknowledgement) {
        acknowledgement = null
        retryAt = if (spool.acknowledge(ack.stream, ack.sequence)) 0L else lastNow + 1_000
    }

    private fun drop(count: Int) { dropped = (dropped.toLong() + count).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }

    companion object {
        /** Panel Assistant refuses a batch over any of these. */
        const val BATCH_RECORDS = 200
        const val BATCH_BYTES = 262_144
        const val MESSAGE_BYTES = 8_192
        const val TAG_CHARS = 128
        /** What a power cut may lose while Panel Assistant is away. */
        const val SAVE_MS = 300_000L

        /** One daemon thread, started on demand and ended after 30 s idle. */
        private fun spoolWriter(): Executor = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "panel-log-spool").apply { isDaemon = true }
        }
        /** Released Panel Assistant refuses a batch whose tag has one, and a reliable batch would then be sent for ever. */
        private val TAG_CONTROL = Regex("[\\x00-\\x1f\\x7f]")
        fun sendableTag(tag: String): String = tag.replace(TAG_CONTROL, " ")
        private const val QUEUE_BYTES = 1_048_576
        /** Longer than the ping takes to end a dead session (45 s) plus a delivery (10 s), so no answer is still due. */
        private const val ANSWER_WAIT_MS = 60_000L
        /** One turn of the spool lock: about a select's batch. */
        private const val GROUP_RECORDS = 200
        private const val GROUP_BYTES = 262_144
    }
}
