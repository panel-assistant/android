package io.panelassistant.android.panelassistant

import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Volatile, bounded filter evidence for the transport owner's sole sender. This does not observe a
 * WebView, acquire source provenance, request completion, or enable the entity-filter capability.
 * A caller may create a load only after it has observed the corresponding fresh Core config load.
 * [next] borrows an id from that sender; it owns neither a socket nor an id allocator.
 */
internal class PanelAssistantFilterReporter(
    private val limits: Limits = Limits(),
    private val utcDay: () -> Long = { Math.floorDiv(System.currentTimeMillis(), 86_400_000L) },
) {
    data class Limits(
        val maxTrackedIds: Int = 8_192,
        val maxTrackedBytes: Int = 2_097_152,
        val maxLoads: Int = 16,
        val frameBytes: Int = MAX_FRAME_BYTES,
    ) {
        init {
            require(maxTrackedIds in 1..8_192 && maxTrackedBytes in 1..2_097_152)
            require(maxLoads in 1..16 && frameBytes in 512..MAX_FRAME_BYTES)
        }
    }

    data class Applied(
        val hash: String = "",
        val count: Int = 0,
        val authority: String = "panel",
        val stream: String = "unfiltered",
        val pending: String? = null,
    ) {
        init {
            require(hash.isEmpty() || HASH.matches(hash))
            require(count in 0..50_000 && authority in setOf("panel", "server", "manual"))
            require(stream in setOf("unfiltered", "filtered", "held"))
            require(pending == null || HASH.matches(pending))
            require(stream != "unfiltered" || hash.isEmpty() && count == 0)
        }

        internal val qualifiesMountedCohort: Boolean
            get() = stream == "unfiltered" && authority == "panel" && pending == null

        internal fun json(): JSONObject = JSONObject().put("hash", hash).put("count", count)
            .put("authority", authority).put("stream", stream).put("pending", pending ?: JSONObject.NULL)
    }

    /** Identity, never a source hash or a route string. Old handles cannot be retargeted. */
    class Load internal constructor()

    data class QualifiedSource(
        val context: String,
        val loaded: PanelAssistantFilterLoadOwner.SourceIdentity,
        val renderNonce: String,
        val policy: String,
    )

    enum class Result { UNCLAIMED, ACKNOWLEDGED, REFUSED, MALFORMED }

    data class Snapshot(
        val trackedIds: Int,
        val trackedBytes: Int,
        val outstanding: Boolean,
        val lost: Long,
        val active: Boolean,
        val currentActivity: Long,
    )

    val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var session: String? = null
    private val loads = LinkedHashMap<Load, Scope>()
    private var current: Load? = null
    private var outstanding: Batch? = null
    private var lastOrdinary: Long? = null
    private var trackedIds = 0
    private var trackedBytes = 0
    private var lost = 0L
    private var lastId = 0L
    private var acknowledgedDay: Long? = null

    private data class Key(val id: String, val missing: Boolean)
    private class Cohort(val id: String, val selection: PanelAssistantFilterLoadOwner.MountedCohort) {
        var queued = true
        var accepted = false
    }
    private class Qualification(val source: QualifiedSource) {
        val rawAccessed = HashSet<String>()
        var cohort: Cohort? = null
    }
    private class Scope(val dashboard: String, val view: String, var applied: Applied, var qualification: Qualification?) {
        val entries = LinkedHashMap<Key, Boolean>()
        val urgent = HashSet<Key>()
        var epoch = 0L
        var activity = 0L
        var acknowledgedActivity = 0L
        var dropped = 0L
        var acknowledgedDrops = 0L
        var status = true
        var statusRevision = 0L
        fun dirty(): Boolean = status || activity != acknowledgedActivity || dropped != acknowledgedDrops ||
            qualification?.cohort?.queued == true || entries.values.any { !it }
    }

    private data class Batch(
        val id: Long,
        val load: Load,
        val keys: List<Key>,
        val epoch: Long,
        val activity: Long,
        val dropped: Long,
        val statusRevision: Long,
        val deadline: Long,
        val cohort: Cohort? = null,
    )

    /** Accepted native session only; any previous socket's handles/results are invalidated. */
    fun open(session: String) = synchronized(lock) {
        require(session.length in 1..128 && scalarString(session))
        closeLocked()
        this.session = session
        lastId = 0L
        lastOrdinary = null
        acknowledgedDay = utcDay()
    }

    fun close() = synchronized(lock) { closeLocked() }

    private fun closeLocked() {
        for (scope in loads.values) {
            lost = add(lost, scope.entries.values.count { !it }.toLong())
        }
        session = null
        loads.clear()
        current = null
        outstanding = null
        trackedIds = 0
        trackedBytes = 0
        acknowledgedDay = null
    }

    /** A genuinely fresh observed load starts suppression anew, even for an identical source. */
    fun beginObservedLoad(dashboard: String, view: String, applied: Applied, source: QualifiedSource? = null): Load? = synchronized(lock) {
        if (session == null) return null
        loads[current]?.qualification = null
        current = null // Even refused navigation cannot leave the old document's callback active.
        if (!DASHBOARD.matches(dashboard) || view.length > 255 || !scalarString(view)) return null
        discardDrainedLoads()
        if (loads.size >= limits.maxLoads) return null
        val load = Load()
        loads[load] = Scope(dashboard, view, applied, source?.takeIf { applied.qualifiesMountedCohort }?.let(::Qualification))
        current = load
        discardDrainedLoads()
        wake.trySend(Unit)
        load
    }

    /** Stop new reads for this exact load without discarding its already captured evidence. */
    fun retireObservedLoad(load: Load): Boolean = synchronized(lock) {
        if (session == null || current !== load) return false
        loads[load]?.qualification = null
        current = null
        discardDrainedLoads()
        wake.trySend(Unit)
        true
    }

    /** Loss of qualifying status retires the cohort. Keep the prior diagnostic snapshot on loss. */
    fun updateApplied(load: Load, applied: Applied?): Boolean = synchronized(lock) {
        val scope = loads[load]
        if (session == null || current !== load || scope == null) return false
        if (applied?.qualifiesMountedCohort != true && scope.qualification != null) {
            scope.qualification = null
            wake.trySend(Unit)
        }
        if (applied == null) return false
        if (scope.applied == applied) return true
        scope.applied = applied
        scope.statusRevision++
        scope.status = true
        wake.trySend(Unit)
        true
    }

    /** Repeats remain activity; only newly admitted missing memberships acquire urgency. */
    fun record(load: Load, read: Collection<String>, missing: Collection<String> = emptyList(), dropped: Long = 0): Boolean =
        recordBatch(load, read.size.toLong() + missing.size, dropped, fromCallback = false) { retain ->
            read.forEach { retain(it, false, 1) }
            missing.forEach { retain(it, true, 1) }
        }

    /** Retains one membership per id while accounting for every captured present-read count. */
    fun recordCounts(
        load: Load,
        accessed: Map<String, Long>,
        missing: Collection<String> = emptyList(),
        dropped: Long = 0,
        fromCallback: Boolean = false,
    ): Boolean {
        var activity = missing.size.toLong()
        for (count in accessed.values) {
            require(count > 0 && count <= MAX_SAFE - activity)
            activity += count
        }
        return recordBatch(load, activity, dropped, fromCallback) { retain ->
            accessed.forEach { (id, count) -> retain(id, false, count) }
            missing.forEach { retain(it, true, 1) }
        }
    }

    private fun recordBatch(
        load: Load,
        activity: Long,
        dropped: Long,
        fromCallback: Boolean,
        entries: ((String, Boolean, Long) -> Unit) -> Unit,
    ): Boolean = synchronized(lock) {
        require(dropped in 0..MAX_SAFE)
        val scope = loads[load]
        if (session == null || load !== current || scope == null) {
            lost = add(lost, add(activity, dropped))
            return false
        }
        // Clear suppression before retaining the first read of a later UTC day. A clock rollback
        // cannot repeatedly refresh membership, and an old batch keeps its original ACK epoch.
        val day = utcDay()
        if (day > acknowledgedDay!!) {
            resetDayLocked()
            acknowledgedDay = day
        }
        if (activity > MAX_SAFE - scope.activity || dropped > MAX_SAFE - scope.dropped) {
            lost = add(lost, dropped)
            closeLocked()
            return false
        }
        scope.activity += activity
        scope.dropped = add(scope.dropped, dropped)
        lost = add(lost, dropped)
        if (dropped > 0) scope.qualification = null
        fun witness(id: String, absent: Boolean) {
            if (!fromCallback || absent) return
            val rawAccessed = scope.qualification?.rawAccessed ?: return
            if (id in rawAccessed) return
            if (rawAccessed.size >= limits.maxTrackedIds) scope.qualification = null
            else rawAccessed += id
        }
        fun retain(id: String, absent: Boolean, count: Long) {
            val key = Key(id, absent)
            if (key in scope.entries) {
                witness(id, absent)
                return
            }
            val bytes = id.length + 2 // Valid ids are ASCII; count JSON quotes as retained payload.
            if (id.length !in 1..255 || !ENTITY.matches(id) || trackedIds >= limits.maxTrackedIds || bytes > limits.maxTrackedBytes - trackedBytes) {
                scope.dropped = add(scope.dropped, count)
                lost = add(lost, count)
                scope.qualification = null
                return
            }
            scope.entries[key] = false
            if (absent) scope.urgent += key
            trackedIds++
            trackedBytes += bytes
            witness(id, absent)
        }
        entries(::retain)
        wake.trySend(Unit)
        true
    }

    fun queueCohort(load: Load, selection: PanelAssistantFilterLoadOwner.MountedCohort): String? = synchronized(lock) {
        val token = session ?: return null
        val scope = loads[load]?.takeIf { load === current } ?: return null
        val qualification = scope.qualification ?: return null
        if (selection.generation <= (qualification.cohort?.selection?.generation ?: 0) ||
            !qualification.rawAccessed.containsAll(selection.ids)) return null
        val cohort = Cohort(UUID.randomUUID().toString(), selection)
        // Future sender ids and activity can grow before the ordinary send slot becomes available.
        if (!fits(cohortFrame(MAX_SAFE, token, scope, qualification.source, cohort, MAX_SAFE))) return null
        qualification.cohort = cohort
        wake.trySend(Unit)
        cohort.id
    }

    fun <T : Any> withConsumed(id: String, action: () -> T): T? = synchronized(lock) {
        val cohort = loads[current]?.qualification?.cohort ?: return null
        if (cohort.id == id && cohort.accepted) action() else null
    }

    /** The old batch may finish, but its ACK cannot suppress the new day's evidence. */
    fun resetDay() = synchronized(lock) {
        resetDayLocked()
        wake.trySend(Unit)
    }

    private fun resetDayLocked() {
        for (scope in loads.values) {
            scope.epoch++
            val iterator = scope.entries.iterator()
            while (iterator.hasNext()) {
                val (key, acknowledged) = iterator.next()
                if (!acknowledged) continue
                trackedIds--
                trackedBytes -= key.id.length + 2
                iterator.remove()
            }
            scope.urgent.clear() // A reset/retry never manufactures a new waiting miss.
        }
    }

    /**
     * One immutable batch at a time. Call only from the sole connection sender and send immediately.
     * The entire final UTF-8 frame, including caller id and session, is bounded before any dequeue.
     */
    fun next(id: Long, now: Long): String? = synchronized(lock) {
        val token = session ?: return null
        if (outstanding != null) return null
        require(id in 1..MAX_SAFE && id > lastId && now >= 0)
        discardDrainedLoads()
        val ordinaryDue = lastOrdinary?.let { now >= it && now - it >= ORDINARY_INTERVAL_MS } ?: true
        if (ordinaryDue) nextCohort(id, now, token)?.let { return it }
        val scopeEntry = if (ordinaryDue) loads.entries.firstOrNull { it.value.dirty() } else {
            loads.entries.firstOrNull { (_, scope) -> scope.urgent.any { scope.entries[it] == false } }
                ?: loads.entries.firstOrNull { it.value.status }
                ?: loads.entries.firstOrNull { it.value.dirty() }
        }
        val (load, scope) = scopeEntry ?: return null
        val urgent = scope.urgent.any { scope.entries[it] == false }
        val onlyStatus = scope.entries.values.none { !it } && scope.activity == scope.acknowledgedActivity && scope.dropped == scope.acknowledgedDrops
        val statusOnly = scope.status && (onlyStatus || !ordinaryDue && !urgent)
        if (!ordinaryDue && !urgent && !statusOnly) return null
        val keys = if (statusOnly) emptyList() else scope.entries
            .filter { (key, acknowledged) -> !acknowledged && (ordinaryDue || key in scope.urgent) }.keys.toList()
        val read = JSONArray()
        val missing = JSONArray()
        val frame = reportFrame(id, token, scope).put("read", read).put("missing", missing)
            .put("dropped", if (statusOnly) 0 else scope.dropped - scope.acknowledgedDrops)
        fun encoded(): String = frame.toString()
        if (!fits(encoded())) {
            closeLocked() // Even framing cannot fit; there is no valid prefix to send.
            return null
        }
        val carried = ArrayList<Key>()
        for (key in keys) {
            val array = if (key.missing) missing else read
            if (array.length() == MAX_IDS_PER_ARRAY) continue
            array.put(key.id)
            if (!fits(encoded())) {
                array.remove(array.length() - 1)
                break
            }
            carried += key
        }
        if (keys.isNotEmpty() && carried.isEmpty()) {
            closeLocked() // A bounded frame must carry a real prefix rather than loop on empty ACKs.
            return null
        }
        val pureStatus = statusOnly
        val activity = if (pureStatus) scope.acknowledgedActivity else scope.activity
        val drops = if (pureStatus) scope.acknowledgedDrops else scope.dropped
        outstanding = Batch(id, load, carried.toList(), scope.epoch, activity, drops, scope.statusRevision, add(now, RESULT_TIMEOUT_MS))
        carried.forEach { scope.urgent.remove(it) }
        lastId = id
        if (!pureStatus && ordinaryDue) lastOrdinary = now
        encoded()
    }

    private fun nextCohort(id: Long, now: Long, token: String): String? {
        val load = current ?: return null
        val scope = loads[load] ?: return null
        val qualification = scope.qualification ?: return null
        val cohort = qualification.cohort?.takeIf { it.queued } ?: return null
        cohort.queued = false
        val message = cohortFrame(id, token, scope, qualification.source, cohort, scope.activity)
        if (!fits(message)) return null
        outstanding = Batch(id, load, emptyList(), scope.epoch, 0, 0, 0, add(now, RESULT_TIMEOUT_MS), cohort)
        lastId = id
        lastOrdinary = now
        return message
    }

    private fun reportFrame(id: Long, token: String, scope: Scope) =
        JSONObject().put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_FILTER_REPORT)
            .put("session", token).put("dashboard", scope.dashboard).put("view", scope.view)
            .put("applied", scope.applied.json()).put("complete", false)

    private fun cohortFrame(id: Long, token: String, scope: Scope, source: QualifiedSource, cohort: Cohort, activity: Long): String =
        reportFrame(id, token, scope).put("read", JSONArray(cohort.selection.ids)).put("missing", JSONArray()).put("dropped", 0)
            .put("context", source.context).put("loaded_source", JSONObject()
                .put("version", source.loaded.version).put("hash", source.loaded.hash))
            .put("lifecycle", JSONObject().put("render_nonce", source.renderNonce).put("qualified_start", true)
                .put("clean", true).put("activity_seq", activity).put("quiet_ms", 0))
            .put("consumption", JSONObject().put("id", cohort.id).put("policy", source.policy).put("slot", cohort.selection.slot)
                .put("generation", cohort.selection.generation).put("library", cohort.selection.library)).toString()

    private fun fits(message: String): Boolean = message.toByteArray(Charsets.UTF_8).size <= limits.frameBytes

    /** Claims only the outstanding filter id; permissive generic state ACK parsing is never used. */
    fun onResult(frame: JSONObject): Result = synchronized(lock) {
        val batch = outstanding ?: return Result.UNCLAIMED
        if (integer(frame.opt("id")) != batch.id) return Result.UNCLAIMED
        if (frame.opt("type") != "result" || frame.opt("success") !is Boolean) return fatal(Result.MALFORMED)
        if (frame.opt("success") == false) return fatal(Result.REFUSED)
        val result = frame.opt("result") as? JSONObject ?: return fatal(Result.MALFORMED)
        val accepted = integer(result.opt("accepted")) ?: return fatal(Result.MALFORMED)
        val audit = result.opt("audit") as? JSONObject ?: return fatal(Result.MALFORMED)
        val cohort = batch.cohort
        val idCount = cohort?.selection?.ids?.size ?: batch.keys.distinctBy { it.id }.size
        if (accepted !in 0..idCount.toLong() || audit.opt("status") != "incomplete" || audit.opt("reason") !in INCOMPLETE_REASONS) {
            return fatal(Result.MALFORMED)
        }
        val scope = loads[batch.load] ?: return fatal(Result.MALFORMED)
        val consumptionAccepted = if (result.has("consumption")) {
            val consumption = result.opt("consumption") as? JSONObject ?: return fatal(Result.MALFORMED)
            if (cohort == null || consumption.length() != 2 || consumption.opt("id") != cohort.id) return fatal(Result.MALFORMED)
            (consumption.opt("accepted") as? Boolean) ?: return fatal(Result.MALFORMED)
        } else false
        if (cohort != null) {
            if (consumptionAccepted && audit.opt("reason") != "evidence_only") return fatal(Result.MALFORMED)
            if (batch.load === current && scope.qualification?.cohort === cohort) cohort.accepted = consumptionAccepted
        } else {
            if (scope.epoch == batch.epoch) batch.keys.forEach { scope.entries[it] = true }
            scope.acknowledgedActivity = batch.activity
            scope.acknowledgedDrops = batch.dropped
            scope.status = scope.statusRevision != batch.statusRevision
        }
        outstanding = null
        if (batch.load !== current) current?.let { loads[it]?.status = true }
        discardDrainedLoads()
        wake.trySend(Unit)
        Result.ACKNOWLEDGED
    }

    private fun fatal(result: Result): Result {
        closeLocked()
        return result
    }

    /** An uncertain result ends this reporting lifetime; no unacknowledged batch becomes ACKed. */
    fun expire(now: Long): Boolean = synchronized(lock) {
        if (outstanding?.let { now >= it.deadline } != true) return false
        closeLocked()
        true
    }

    /** The active result deadline only; ordinary report cadence is not a send timeout. */
    fun outstandingDeadline(): Long? = synchronized(lock) { outstanding?.deadline }

    fun nextDeadline(now: Long): Long? = synchronized(lock) {
        outstanding?.let { return it.deadline }
        if (loads.values.none { it.dirty() }) return null
        val deadline = lastOrdinary?.let { add(it, ORDINARY_INTERVAL_MS) } ?: now
        deadline.takeIf { it > now }
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(trackedIds, trackedBytes, outstanding != null, lost, session != null, loads[current]?.activity ?: 0)
    }

    private fun discardDrainedLoads() {
        val iterator = loads.iterator()
        while (iterator.hasNext()) {
            val (load, scope) = iterator.next()
            if (load === current || load === outstanding?.load || scope.dirty()) continue
            trackedIds -= scope.entries.size
            trackedBytes -= scope.entries.keys.sumOf { it.id.length + 2 }
            iterator.remove()
        }
    }

    companion object {
        const val MAX_FRAME_BYTES = 66_560
        const val ORDINARY_INTERVAL_MS = 10_000L
        const val RESULT_TIMEOUT_MS = 15_000L
        const val MAX_IDS_PER_ARRAY = 1_024
        private const val MAX_SAFE = 9_007_199_254_740_991L
        private val DASHBOARD = Regex("^[a-z0-9_-]{1,64}$")
        private val ENTITY = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")
        private val HASH = Regex("^[a-f0-9]{16}$")
        private val INCOMPLETE_REASONS = setOf(
            "evidence_only", "unqualified_adapter", "promotion_unqualified", "unknown_context", "stale_context",
            "source_mismatch", "unclean_render", "invalid_lifecycle", "not_quiet", "analysis_unavailable",
        )
        private fun add(a: Long, b: Long): Long = if (b >= MAX_SAFE - a) MAX_SAFE else a + b
        private fun integer(value: Any?): Long? = when (value) {
            is Int -> value.toLong()
            is Long -> value.takeIf { it in 0..MAX_SAFE }
            else -> null
        }
        private fun scalarString(value: String): Boolean {
            var at = 0
            while (at < value.length) {
                val ch = value[at++]
                if (ch.isHighSurrogate()) {
                    if (at >= value.length || !value[at++].isLowSurrogate()) return false
                } else if (ch.isLowSurrogate()) return false
            }
            return true
        }
    }
}
