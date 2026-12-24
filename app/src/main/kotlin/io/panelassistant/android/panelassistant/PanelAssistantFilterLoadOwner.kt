package io.panelassistant.android.panelassistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/**
 * Owns a prospective fresh Core load on the accepted native connection and seals its source capture.
 * A server-selected read policy can bind a mounted-card cohort to that same capture.
 */
internal class PanelAssistantFilterLoadOwner(
    val reporter: PanelAssistantFilterReporter,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val nonce: () -> String = { UUID.randomUUID().toString() },
) {
    class Handle internal constructor()

    data class SourceIdentity(val version: String, val hash: String) {
        init { require(version == SOURCE_VERSION && SOURCE_HASH.matches(hash)) }
    }

    data class Context(
        val token: String,
        val dashboard: String,
        val view: String,
        val incarnation: String,
        val source: SourceIdentity,
        val revision: Long,
        val generation: Long,
        val auditEligible: Boolean,
        val readPolicy: String? = null,
    )

    class MountedCohort(val slot: String, val generation: Long, val library: String, ids: List<String>) {
        val ids: List<String> = ids.toList()

        init {
            require(slot == MOUNTED_CARD_SLOT && generation in 1..MAX_SAFE && SOURCE_HASH.matches(library))
            require(this.ids.size in 1..MAX_COHORT_IDS && this.ids.toSet().size == this.ids.size &&
                this.ids.all { it.length <= 255 && ENTITY.matches(it) })
        }
    }

    data class Receipt(val handle: Handle, val nonce: String, val context: Context, val life: String)
    data class Snapshot(val active: Boolean, val waiting: Boolean, val bound: Boolean, val lost: Long, val ready: Boolean)
    enum class Result { UNCLAIMED, ANSWERED, SESSION_REFUSED, EXPIRED, MALFORMED }

    val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var session: String? = null
    private val lifetimePrefix = UUID.randomUUID().toString()
    private var lifetimeSequence = 0L
    private var life: String? = null
    // The life of a grant whose session ended while its demand stayed: the successor session resumes it.
    private var resumable: String? = null
    private var current: Attempt? = null
    private var pending: Attempt? = null
    private var lost = 0L

    private class Attempt(
        val handle: Handle,
        val dashboard: String,
        val view: String,
        val nonce: String,
        val life: String,
        val applied: PanelAssistantFilterReporter.Applied,
        val deadline: Long,
    ) {
        val ready = CompletableDeferred<Receipt?>()
        var id: Long? = null
        var valid = true
        var context: Context? = null
        var load: PanelAssistantFilterReporter.Load? = null
        var captured = false
        var qualificationLost = false
    }

    /** Called only by the transport owner after an accepted hello grants entity_filter. */
    fun open(session: String) = synchronized(lock) {
        require(session.length in 1..128 && scalarString(session))
        closeLocked()
        check(lifetimeSequence < MAX_SAFE)
        life = resumable ?: "$lifetimePrefix-${++lifetimeSequence}"
        resumable = null
        this.session = session
    }

    fun close() {
        retireGrant()
    }

    /**
     * Returns whether this call ended an admitted grant. [sessionEnded] keeps the life for the next
     * [open], so documents captured under it are admitted again instead of needing a new navigation;
     * every other end retires it for good.
     */
    fun retireGrant(sessionEnded: Boolean = false): Boolean = synchronized(lock) {
        val wasGranted = life != null
        resumable = if (sessionEnded) life ?: resumable else null
        closeLocked()
        wasGranted
    }

    fun grantLife(): String? = synchronized(lock) { life }

    private fun closeLocked() {
        current?.let(::invalidate)
        pending?.let(::invalidate)
        pending = null
        current = null
        session = null
        life = null
        wake.trySend(Unit)
    }

    /**
     * Reserve before the first suspension. An overlapping attempt invalidates the old attempt, even
     * when its emitted request must keep the sole typed slot until an answer or transport timeout.
     * The waiter is bounded independently of a socket send; this does not interrupt a blocked writer.
     */
    suspend fun begin(
        dashboard: String,
        view: String,
        applied: PanelAssistantFilterReporter.Applied,
        expectedLife: String? = null,
    ): Receipt? {
        val attempt = synchronized(lock) {
            if (expectedLife != null && expectedLife != life) return null
            current?.let(::invalidate)
            current = null
            if (session == null || !DASHBOARD.matches(dashboard) || view.length > 255 || !scalarString(view)) return null
            if (pending != null) return null
            val renderNonce = nonce()
            if (!NONCE.matches(renderNonce)) return null
            Attempt(Handle(), dashboard, view, renderNonce, life ?: return null, applied, monotonicMillis() + BEGIN_TIMEOUT_MS).also {
                current = it
                pending = it
                wake.trySend(Unit)
            }
        }
        try {
            val receipt = withTimeoutOrNull(BEGIN_TIMEOUT_MS) { attempt.ready.await() }
            return synchronized(lock) {
                if (receipt != null && current === attempt && attempt.valid && session != null && monotonicMillis() < attempt.deadline) {
                    receipt
                } else {
                    abandon(attempt)
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            abandon(attempt)
            throw cancelled
        }
    }

    private fun abandon(attempt: Attempt) = synchronized(lock) {
        invalidate(attempt)
        if (current === attempt) current = null
        if (pending === attempt && attempt.id == null) pending = null
        wake.trySend(Unit)
    }

    /** Borrow the native owner's next id. Only its session loop may call this method. */
    fun next(id: Long, now: Long): String? = synchronized(lock) {
        val token = session ?: return null
        val attempt = pending ?: return null
        if (attempt.id != null || !attempt.valid || now >= attempt.deadline) return null
        require(id in 1..MAX_SAFE)
        attempt.id = id
        JSONObject().put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_FILTER_CONTEXT).put("session", token)
            .put("dashboard", attempt.dashboard).put("view", attempt.view).put("render_nonce", attempt.nonce).toString()
    }

    /** Claims a matching result before generic state parsing, even after its caller was cancelled. */
    fun onResult(frame: JSONObject, now: Long): Result = synchronized(lock) {
        val attempt = pending ?: return Result.UNCLAIMED
        val id = attempt.id ?: return Result.UNCLAIMED
        if (integer(frame.opt("id")) != id) return Result.UNCLAIMED
        pending = null
        if (now >= attempt.deadline) {
            invalidate(attempt)
            return Result.EXPIRED
        }
        if (frame.opt("type") != "result" || frame.opt("success") !is Boolean) return malformed(attempt)
        if (frame.opt("success") == false) {
            val error = frame.opt("error") as? JSONObject ?: return malformed(attempt)
            if (error.opt("code") !is String) return malformed(attempt)
            invalidate(attempt)
            if (error.opt("code") == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN) return Result.SESSION_REFUSED
        } else {
            val context = context(frame.opt("result"), attempt) ?: return malformed(attempt)
            if (attempt.valid && current === attempt && session != null && now < attempt.deadline) {
                attempt.context = context
                attempt.ready.complete(Receipt(attempt.handle, attempt.nonce, context, attempt.life))
            } else {
                invalidate(attempt)
            }
        }
        wake.trySend(Unit)
        Result.ANSWERED
    }

    private fun malformed(attempt: Attempt): Result {
        invalidate(attempt)
        wake.trySend(Unit)
        return Result.MALFORMED
    }

    /** The hash must come from the actual fresh response, before strategy, never from begin itself. */
    fun capture(handle: Handle, source: SourceIdentity): Boolean = synchronized(lock) {
        val attempt = current?.takeIf { it.handle === handle && it.valid } ?: return false
        val context = attempt.context ?: return false
        if (attempt.captured || context.source != source) {
            invalidate(attempt)
            return false
        }
        attempt.captured = true
        val qualifiedSource = context.readPolicy?.takeUnless { attempt.qualificationLost }?.let {
            PanelAssistantFilterReporter.QualifiedSource(context.token, source, attempt.nonce, it)
        }
        val load = reporter.beginObservedLoad(attempt.dashboard, attempt.view, attempt.applied, qualifiedSource)
        if (load == null) {
            invalidate(attempt)
            return false
        }
        attempt.load = load
        true
    }

    /** Remember incompatible status even before capture, while retaining the original diagnostic snapshot. */
    fun updateApplied(handle: Handle, applied: PanelAssistantFilterReporter.Applied?): Boolean = synchronized(lock) {
        val attempt = current?.takeIf { it.handle === handle && it.valid && session != null } ?: return false
        if (applied?.qualifiesMountedCohort != true) attempt.qualificationLost = true
        val load = attempt.load ?: return false
        reporter.updateApplied(load, applied)
    }

    /** Typed ingress preserves the owner captured at each read; there is no latest-route fallback. */
    fun record(handle: Handle, read: Collection<String>, missing: Collection<String> = emptyList(), dropped: Long = 0): Boolean = synchronized(lock) {
        withLoad(handle, read.size.toLong() + missing.size, dropped) { reporter.record(it, read, missing, dropped) }
    }

    /** Counts are activity, not additional retained memberships or an allocation-sized read list. */
    fun recordCounts(handle: Handle, accessed: Map<String, Long>, missing: Collection<String> = emptyList(), dropped: Long = 0): Boolean = synchronized(lock) {
        var activity = missing.size.toLong()
        for (count in accessed.values) {
            require(count > 0 && count <= MAX_SAFE - activity)
            activity += count
        }
        withLoad(handle, activity, dropped) { reporter.recordCounts(it, accessed, missing, dropped) }
    }

    /** Preserve the distinct source of mounted prerequisites alongside ordinary raw diagnostics. */
    fun recordCallback(handle: Handle, batch: PanelAssistantFilterCallback.Batch): Boolean = synchronized(lock) {
        val activity = batch.missing.size + batch.accessed.values.sum()
        withLoad(handle, activity, 0) {
            reporter.recordCounts(it, batch.accessed, batch.missing, fromCallback = true)
        }
    }

    fun cohort(handle: Handle, selection: MountedCohort): String? = synchronized(lock) {
        val attempt = current?.takeIf { it.handle === handle && it.valid && session != null } ?: return null
        val load = attempt.load ?: return null
        reporter.queueCohort(load, selection)
    }

    /** Invoke only the final bounded commit while holding this cohort's retirement boundary. */
    fun <T : Any> withConsumed(id: String, action: () -> T): T? = reporter.withConsumed(id, action)

    private fun withLoad(handle: Handle, activity: Long, dropped: Long, record: (PanelAssistantFilterReporter.Load) -> Boolean): Boolean {
        require(dropped in 0..MAX_SAFE)
        val attempt = current?.takeIf { it.handle === handle && it.valid }
        val load = attempt?.load
        if (session == null || load == null) {
            lost = if (activity >= MAX_SAFE - lost) MAX_SAFE else lost + activity
            lost = if (dropped >= MAX_SAFE - lost) MAX_SAFE else lost + dropped
            return false
        }
        return record(load)
    }

    fun isCurrent(handle: Handle): Boolean = synchronized(lock) {
        session != null && current?.let { it.handle === handle && it.valid } == true
    }

    /** Retire exactly this attempt, preserving evidence already captured under its original scope. */
    fun sourceError(handle: Handle): Boolean = synchronized(lock) {
        val attempt = current?.takeIf { it.handle === handle && it.valid } ?: return false
        invalidate(attempt)
        current = null
        wake.trySend(Unit)
        true
    }

    private fun invalidate(attempt: Attempt) {
        attempt.valid = false
        attempt.load?.let(reporter::retireObservedLoad)
        attempt.ready.complete(null)
        if (pending === attempt && attempt.id == null) pending = null
    }

    /** The loop reconnects an expired emitted slot; the independent waiter already refuses ownership. */
    fun expire(now: Long): Boolean = synchronized(lock) {
        val attempt = pending ?: return false
        if (now < attempt.deadline) return false
        invalidate(attempt)
        true
    }

    fun nextDeadline(): Long? = synchronized(lock) { pending?.deadline }
    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(session != null, pending != null, current?.load != null && current?.valid == true, lost,
            current?.let { it.valid && it.context != null } == true)
    }

    private fun context(raw: Any?, attempt: Attempt): Context? {
        val value = raw as? JSONObject ?: return null
        val token = value.opt("context") as? String ?: return null
        val incarnation = value.opt("incarnation") as? String ?: return null
        if (!opaque(token) || !opaque(incarnation) || value.opt("dashboard") != attempt.dashboard || value.opt("view") != attempt.view) return null
        val source = value.opt("source") as? JSONObject ?: return null
        if (source.opt("version") != SOURCE_VERSION) return null
        val hash = source.opt("hash") as? String ?: return null
        if (!SOURCE_HASH.matches(hash)) return null
        val revision = integer(source.opt("revision")) ?: return null
        val generation = integer(value.opt("generation")) ?: return null
        val eligible = value.opt("audit_eligible") as? Boolean ?: return null
        val readPolicy = if (value.has("read_policy")) {
            (value.opt("read_policy") as? String)?.takeIf { it == MOUNTED_READ_POLICY } ?: return null
        } else null
        return Context(token, attempt.dashboard, attempt.view, incarnation, SourceIdentity(SOURCE_VERSION, hash), revision, generation, eligible, readPolicy)
    }

    companion object {
        const val BEGIN_TIMEOUT_MS = 15_000L
        const val SOURCE_VERSION = "pa-lovelace-source-v1"
        const val MOUNTED_READ_POLICY = "mounted_auto_entities_v1"
        const val MOUNTED_CARD_SLOT = "/views/0/cards/0"
        const val MAX_COHORT_IDS = 250
        private const val MAX_SAFE = 9_007_199_254_740_991L
        private val DASHBOARD = Regex("^[a-z0-9_-]{1,64}$")
        private val NONCE = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val SOURCE_HASH = Regex("^[a-f0-9]{64}$")
        private val ENTITY = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")
        private fun opaque(value: String): Boolean = value.length in 1..128 && value.all { it.code <= 127 }
        private fun integer(value: Any?): Long? = when (value) {
            is Int -> value.toLong().takeIf { it >= 0 }
            is Long -> value.takeIf { it in 0..MAX_SAFE }
            else -> null
        }
        private fun scalarString(value: String): Boolean {
            var at = 0
            while (at < value.length) {
                val ch = value[at++]
                if (ch.isHighSurrogate()) {
                    if (at == value.length || !value[at++].isLowSurrogate()) return false
                } else if (ch.isLowSurrogate()) return false
            }
            return true
        }
    }
}
