package io.panelassistant.android.panelassistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import java.util.UUID

/**
 * Exposes a document-local handle for native capture, raw diagnostics and an optional card cohort.
 * Each operation uses the receipt reserved for that exact handle.
 */
internal class PanelAssistantFilterObserverPort(
    private val owner: PanelAssistantFilterLoadOwner,
    private val expectedLife: String?,
    private val applied: () -> PanelAssistantFilterReporter.Applied?,
) {
    constructor(owner: PanelAssistantFilterLoadOwner, applied: () -> PanelAssistantFilterReporter.Applied?) :
        this(owner, null, applied)

    private class Ticket {
        var waiter: Deferred<PanelAssistantFilterLoadOwner.Receipt?>? = null
        var acquired: PanelAssistantFilterLoadOwner.Receipt? = null
        var entry: Entry? = null
        var qualificationLost = false
    }
    private data class Entry(val token: String, val receipt: PanelAssistantFilterLoadOwner.Receipt)
    private data class Refresh(val ticket: Ticket, val revision: Long)

    private val lock = Any()
    private val prefix = UUID.randomUUID().toString()
    private var sequence = 0L
    private var refreshRevision = 0L
    private var current: Ticket? = null
    private var closed = false

    /** Reserve the real native begin before another caller can replace this port's ticket. */
    suspend fun begin(request: String, dashboard: String, view: String): JSONObject? {
        var begun: Ticket? = null
        try {
            return coroutineScope {
                val ticket = synchronized(lock) {
                    if (closed) return@synchronized null
                    retireLocked()
                    val ticket = Ticket().also { current = it; begun = it }
                    if (request.length !in 1..128 || request.any { it.code !in 32..126 } || sequence >= MAX_SAFE) {
                        current = null
                        return@synchronized null
                    }
                    val status = try { applied() } catch (cancelled: CancellationException) {
                        if (current === ticket) current = null
                        throw cancelled
                    } catch (_: Exception) { null }
                    if (current !== ticket || closed || status == null) {
                        if (current === ticket) current = null
                        return@synchronized null
                    }
                    // UNDISPATCHED executes native reservation synchronously, before the first suspension.
                    // The child is cancelled with this caller; it adds no sender, allocator or socket.
                    ticket.waiter = async(start = CoroutineStart.UNDISPATCHED) {
                        val ready = owner.begin(dashboard, view, status, expectedLife)
                        synchronized(lock) {
                            if (closed || current !== ticket) {
                                ready?.let { owner.sourceError(it.handle) }
                                null
                            } else {
                                // Parent await is promptly cancellable even after the child completed.
                                // Keep exact custody before publishing completion to that parent.
                                ticket.acquired = ready
                                if (ready != null && ticket.qualificationLost) owner.updateApplied(ready.handle, null)
                                ready
                            }
                        }
                    }
                    ticket
                } ?: return@coroutineScope null

                try {
                    val ready = ticket.waiter!!.await() ?: return@coroutineScope null
                    synchronized(lock) {
                        if (closed || current !== ticket || !owner.isCurrent(ready.handle)) {
                            owner.sourceError(ready.handle)
                            return@synchronized null
                        }
                        val token = "$prefix-${++sequence}"
                        ticket.entry = Entry(token, ready)
                        JSONObject().put("request", request).put("handle", token).put("nonce", ready.nonce)
                            .put("life", ready.life).put("context", ready.context.token)
                            .apply { ready.context.readPolicy?.let { put("read_policy", it) } }
                    }
                } finally {
                    synchronized(lock) {
                        if (current === ticket && ticket.entry == null) retireLocked()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                begun?.acquired?.let { owner.sourceError(it.handle) }
                if (begun != null && current === begun) retireLocked()
            }
            throw cancelled
        }
    }

    fun capture(handle: String, source: PanelAssistantFilterLoadOwner.SourceIdentity): JSONObject = synchronized(lock) {
        val entry = entry(handle)
        val accepted = entry != null && owner.capture(entry.receipt.handle, source)
        if (entry != null && !accepted) retireLocked()
        result(handle, accepted)
    }

    /** Local intake only: neither parser success nor accepted=true is a server acknowledgement. */
    fun callback(handle: String, raw: String): JSONObject = synchronized(lock) {
        // A delayed or unknown callback cannot invalidate the successor, even if its raw is malformed.
        val entry = entry(handle) ?: return@synchronized result(handle, false)
        val batch = PanelAssistantFilterCallback.parse(raw)
        val accepted = batch != null && owner.recordCallback(entry.receipt.handle, batch)
        if (!accepted) retireLocked()
        result(handle, accepted)
    }

    /** The returned identity is a local receipt. Server acceptance arrives on the native socket. */
    fun cohort(handle: String, selection: PanelAssistantFilterLoadOwner.MountedCohort): JSONObject = synchronized(lock) {
        val entry = entry(handle) ?: return@synchronized result(handle, false)
        val id = owner.cohort(entry.receipt.handle, selection)
        result(handle, id != null).apply { id?.let { put("consumption", it) } }
    }

    /** Present multiplicities are exact; missing[] provides unique memberships, not repeat counts. */
    fun record(handle: String, accessed: Map<String, Long>, missing: Collection<String> = emptyList(), dropped: Long = 0): JSONObject = synchronized(lock) {
        val entry = entry(handle) ?: return@synchronized result(handle, false)
        if (accessed.size > 1024 || missing.size > 1024 || dropped !in 0..MAX_SAFE ||
            accessed.any { (id, count) -> !validId(id) || count !in 1..50_000_000L } ||
            missing.any { !validId(it) } || missing.toSet().size != missing.size) {
            retireLocked()
            return@synchronized result(handle, false)
        }
        val accepted = owner.recordCounts(entry.receipt.handle, accessed, missing, dropped)
        if (!accepted) retireLocked()
        result(handle, accepted)
    }

    fun sourceError(handle: String): JSONObject = synchronized(lock) {
        val entry = entry(handle) ?: return@synchronized result(handle, false)
        val accepted = owner.sourceError(entry.receipt.handle)
        retireLocked()
        result(handle, accepted)
    }

    /** Resample this port's captured supplier without following a reentrant replacement. */
    fun refreshApplied(): Boolean {
        val retained = synchronized(lock) {
            val ticket = current?.takeIf { !closed && it.waiter != null } ?: return false
            if (ticket.acquired?.let { !owner.isCurrent(it.handle) } == true) return false
            Refresh(ticket, ++refreshRevision)
        }
        val status = try { applied() } catch (_: Exception) { null }
        return synchronized(lock) {
            val ticket = retained.ticket
            if (current !== ticket || closed) return false
            val lost = status?.qualifiesMountedCohort != true
            val handle = ticket.acquired?.handle
            if (handle == null) {
                if (lost) ticket.qualificationLost = true
                return false
            }
            // A newer sample wins diagnostic status. An incompatible sample still revokes this ticket.
            if (refreshRevision == retained.revision) owner.updateApplied(handle, status)
            else if (lost) owner.updateApplied(handle, null)
            else false
        }
    }

    /** Disposes this port, never the accepted native connection or a successor port's load. */
    fun close() = synchronized(lock) {
        closed = true
        retireLocked()
    }

    private fun entry(handle: String): Entry? =
        if (closed) null else current?.entry?.takeIf { it.token == handle }

    private fun retireLocked() {
        val ticket = current ?: return
        current = null
        ticket.acquired?.let { owner.sourceError(it.handle) }
        ticket.waiter?.cancel()
    }

    private fun result(handle: String, accepted: Boolean): JSONObject =
        JSONObject().put("handle", handle).put("accepted", accepted)

    private fun validId(id: String): Boolean = id.length in 1..255 && ENTITY.matches(id)

    companion object {
        private const val MAX_SAFE = 9_007_199_254_740_991L
        private val ENTITY = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")
    }
}
