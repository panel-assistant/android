package io.panelassistant.android.dashboard

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * When a card reads an entity the catalogue does not hold, one catalogue sync looks for it.
 *
 * Runtime promotion only adds entities the last sync saw, and the daily sync never runs while the screen
 * stays awake, so an entity created after setup (a new integration's calendar, android #229) stayed
 * "not found" on a wall tablet indefinitely. A read of an unknown id now schedules a sync instead.
 *
 * Bounds come from the learner's existing constants: an id is looked for again only after [recheckMs]
 * (the hourly maintenance check), so a card naming an entity that does not exist costs one sync an hour;
 * syncs this starts are at least [spacingMs] apart (the promotion budget's two per ten minutes); and
 * each waits [debounceMs] (the promotion debounce) so one page load's reads make one sync. Times are
 * monotonic (elapsed realtime), so a wall-clock step cannot stretch a wait.
 *
 * A card may read an id only once (a computed id on a quiet dashboard), so the ids a sync was started
 * for are kept until a sync launched after them succeeds, then replayed as reads: the ones it found get
 * the access evidence runtime promotion needs without waiting for the card to read them again. Each read
 * belongs to the telemetry target (generation, instance and dashboard scope) it was observed under, and
 * is replayed only after a sync of that same target, while it is still the panel's target.
 */
internal class UnknownEntityReadRefresh(
    private val recheckMs: Long,
    private val spacingMs: Long,
    private val debounceMs: Long,
    private val capacity: Int,
) {
    private class Replay(val target: EntityTelemetryTarget, val afterLaunch: Long, val ids: Set<String>)

    private val lookedFor = LinkedHashMap<String, Long>()
    private val waiting = LinkedHashSet<String>()
    private val replays = ArrayDeque<Replay>()
    private var lastSyncAt: Long? = null

    /** The wait before the sync these reads need, or null when each id was looked for within [recheckMs]. */
    @Synchronized fun admit(ids: Collection<String>, now: Long): Long? {
        val fresh = ids.filter { id -> lookedFor[id]?.let { now - it >= recheckMs } ?: true }
        if (fresh.isEmpty()) return null
        for (id in fresh) { lookedFor.remove(id); lookedFor[id] = now; waiting.remove(id); waiting.add(id) }
        while (lookedFor.size > capacity) lookedFor.remove(lookedFor.keys.first())
        while (waiting.size > capacity) waiting.remove(waiting.first())
        return maxOf(debounceMs, (lastSyncAt ?: Long.MIN_VALUE / 2) + spacingMs - now)
    }

    /** A sync of [target] for the waiting ids is being requested; [launchesBefore] is the sync count before it. */
    @Synchronized fun started(now: Long, target: EntityTelemetryTarget, launchesBefore: Long) {
        lastSyncAt = now
        if (waiting.isNotEmpty()) replays.addLast(Replay(target, launchesBefore, waiting.toSet()))
        waiting.clear()
        while (replays.sumOf { it.ids.size } > capacity) replays.removeFirst()
    }

    /**
     * Ids to replay now that sync number [launch] of [synced] succeeded; each is returned once. Reads whose
     * target is no longer [current] are dropped, and only reads of the synced target are due, so a sync of
     * one dashboard never replays another's reads, whichever order their syncs finish in.
     */
    @Synchronized fun replayAfter(
        launch: Long,
        synced: EntityTelemetryTarget,
        current: (EntityTelemetryTarget) -> Boolean,
    ): Set<String> {
        val due = LinkedHashSet<String>()
        replays.removeAll { replay ->
            when {
                !current(replay.target) -> true
                replay.target == synced && replay.afterLaunch < launch -> { due += replay.ids; true }
                else -> false
            }
        }
        return due
    }

    /** A sync re-keyed [from] in place (the same HA adopting its UUID): its reads now belong to [to]. */
    @Synchronized fun rekey(from: EntityTelemetryTarget, to: EntityTelemetryTarget) {
        val moved = replays.map { if (it.target == from) Replay(to, it.afterLaunch, it.ids) else it }
        replays.clear()
        replays.addAll(moved)
    }

    /** The target or policy changed before a pending sync ran: nothing was looked for. */
    @Synchronized fun forget() { lookedFor.clear(); waiting.clear(); replays.clear() }
}

/**
 * The lookup's timing and checks, apart from the manager so they run under a test clock and dispatcher.
 *
 * [current] answers whether a lookup armed for a telemetry target may still run: the manager is open, the
 * target (generation, instance and dashboard scope) is the live one and the panel filters locally. Every
 * decision is taken under [lock] (the manager's monitor): arming, at the deadline the check together with
 * [startSync], and after a sync the check together with re-admitting its reads to that same target, so a
 * close or target change cannot land between a check and what it guards. A pending wait keeps its deadline; reports that arrive during
 * it join the sync it starts. A lookup armed for a target that has since changed starts no sync, and the
 * ids it held may be looked for again.
 */
internal class UnknownEntityReadLookup(
    private val policy: UnknownEntityReadRefresh,
    private val scope: CoroutineScope,
    private val lock: Any,
    private val clock: () -> Long,
    private val current: (EntityTelemetryTarget) -> Boolean,
    private val launches: () -> Long,
    private val startSync: () -> Unit,
) {
    private var pending: Job? = null
    private var pendingTarget: EntityTelemetryTarget? = null
    /** The last verified in-place re-key: telemetry queued under its old key arrives after it. */
    private var rekeyed: Pair<EntityTelemetryTarget, EntityTelemetryTarget>? = null

    private fun canonical(target: EntityTelemetryTarget) =
        rekeyed?.takeIf { (from, _) -> from == target }?.second ?: target

    /** A card read [ids] the catalogue lacks, in a batch admitted for [admitted]. */
    fun onUnknownReads(ids: Set<String>, admitted: EntityTelemetryTarget) = synchronized(lock) {
        // A batch admitted before the same HA was re-keyed belongs to it under its new key. After any real
        // target change the new key is no longer current either, so the fence below still refuses it.
        val target = canonical(admitted)
        if (!current(target)) return@synchronized
        if (pendingTarget != target) {
            pending?.cancel()
            pending = null
            policy.forget()
            pendingTarget = target
        }
        val wait = policy.admit(ids, clock()) ?: return@synchronized
        if (pending?.isActive == true) return@synchronized
        pending = scope.launch {
            delay(wait)
            synchronized(lock) {
                if (!isActive) return@launch
                pending = null
                // The armed target, re-keyed if a sync adopted the same HA's UUID during the wait.
                val armed = pendingTarget ?: target
                if (!current(armed)) {
                    policy.forget()
                    return@launch
                }
                policy.started(clock(), armed, launches())
                startSync()
            }
        }
    }

    /**
     * Sync number [launch] succeeded, committing under [committed]: the target it launched for, or the same
     * Home Assistant's UUID key when it adopted one (its reads moved there through [rekey]). Hand the reads
     * it was started for back to [admit] bound to that target, under the lock that checked it is still
     * current. A latched rerun that launched after a scope switch carries the new target, so it replays
     * nothing of the old one.
     */
    fun replayAfter(launch: Long, committed: EntityTelemetryTarget, admit: (EntityTelemetryTarget, Set<String>) -> Unit) =
        synchronized(lock) {
            val ids = policy.replayAfter(launch, committed, current)
            if (ids.isNotEmpty()) admit(committed, ids)
        }

    /**
     * The same Home Assistant was re-keyed in place, [from] its origin key [to] its UUID key: move the
     * armed reads and a pending wait with it. The manager calls this under [lock] in the same block that
     * publishes the new key, so no report or timer can see the new key with the lookup still on the old
     * one. Anything other than an instance change within one generation and dashboard scope is refused,
     * so a real target change keeps its fence.
     */
    fun rekey(from: EntityTelemetryTarget, to: EntityTelemetryTarget) = synchronized(lock) {
        if (from == to || from.generation != to.generation || from.path != to.path) return@synchronized
        rekeyed = from to to
        policy.rekey(from, to)
        if (pendingTarget == from) pendingTarget = to
    }
}
