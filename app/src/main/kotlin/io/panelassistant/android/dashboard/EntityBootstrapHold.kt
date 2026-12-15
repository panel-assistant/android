package io.panelassistant.android.dashboard

internal enum class DashboardProbeOutcome { UNCHANGED, CHANGED }

/**
 * Whether a held dashboard changed in a way that gives a new scan something to say.
 *
 * A different resolved dashboard is a change even when both revisions match, because the scope the
 * catalogue is bound to no longer describes what the panel would open. A blank stored revision means no
 * scan ever committed; a live revision is always a hash, so the comparison owes a scan there too.
 */
internal fun dashboardProbeOutcome(
    configuredHomeDashboard: String,
    resolvedPath: String,
    boundPath: String,
    liveRevision: String,
    storedRevision: String,
): DashboardProbeOutcome = when {
    resolvedScopeRequiresRebind(configuredHomeDashboard, boundPath, resolvedPath) -> DashboardProbeOutcome.CHANGED
    liveRevision != storedRevision -> DashboardProbeOutcome.CHANGED
    else -> DashboardProbeOutcome.UNCHANGED
}

/** A probe failure is transient unless it is the one fault a person has to repair. */
internal fun probeFailureSurfacesProblem(message: String?): Boolean =
    classifyEntityBootstrapProblem("degraded", message.orEmpty()) == EntityBootstrapProblem.AUTHENTICATION

internal enum class PeriodicMaintenanceAction { NONE, SYNC, PROBE }

/**
 * What the daily maintenance tick owes a catalogue. A catalogue synced within the day owes nothing. One
 * held only on a person's decision is settled: resyncing it cannot change the answer, so the tick asks
 * whether the dashboard changed instead and lets the answer decide whether a scan follows.
 */
internal fun periodicMaintenanceAction(
    sinceLastSyncMs: Long,
    dailyMs: Long,
    heldOnDecision: Boolean,
): PeriodicMaintenanceAction = when {
    sinceLastSyncMs < dailyMs -> PeriodicMaintenanceAction.NONE
    heldOnDecision -> PeriodicMaintenanceAction.PROBE
    else -> PeriodicMaintenanceAction.SYNC
}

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
 * each waits [debounceMs] (the promotion debounce) so one page load's reads make one sync.
 */
internal class UnknownEntityReadRefresh(
    private val recheckMs: Long,
    private val spacingMs: Long,
    private val debounceMs: Long,
    private val capacity: Int,
    val elapsedMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    // The learner owns mutations. Adoption also holds the accumulator lock so its reads of
    // canonical() see the same mapping without taking the learner lock.
    private val lookedFor = LinkedHashMap<String, Long>()
    private val pending = mutableSetOf<String>()
    private var target: EntityTelemetryTarget? = null
    private var scheduled = false
    private var lastSyncAt: Long? = null

    private var adoption: Pair<EntityTelemetryTarget, EntityTelemetryTarget>? = null

    // A flush or timer can still carry the URL key after the authenticated scan verified its UUID.
    fun adopt(legacy: EntityTelemetryTarget, stableKey: String) {
        val stable = legacy.copy(instance = stableKey)
        adoption = legacy to stable
        if (target == legacy) target = stable
    }

    fun canonical(read: EntityTelemetryTarget) = adoption?.takeIf { it.first == read }?.second ?: read

    fun admit(read: EntityTelemetryTarget, current: EntityTelemetryTarget?, ids: Set<String>, now: Long = elapsedMs()): Long? {
        if (canonical(read) != current) return null
        if (target != current) {
            target = current
            lookedFor.clear()
            pending.clear()
            scheduled = false
        }
        var fresh = false
        for (id in ids) {
            if (lookedFor[id]?.let { now - it < recheckMs } == true) continue
            fresh = true
            lookedFor.remove(id)
            lookedFor[id] = now
            pending.add(id)
            if (lookedFor.size > capacity) {
                val oldest = lookedFor.keys.first()
                lookedFor.remove(oldest)
                pending.remove(oldest)
            }
        }
        if (!fresh || scheduled) return null
        scheduled = true
        return maxOf(debounceMs, (lastSyncAt ?: Long.MIN_VALUE / 2) + spacingMs - now)
    }

    fun start(read: EntityTelemetryTarget, current: EntityTelemetryTarget?, now: Long = elapsedMs()): Boolean {
        if (!scheduled || current != target || canonical(read) != current) return false
        scheduled = false
        lastSyncAt = now
        return true
    }

    fun confirmed(scan: EntityTelemetryTarget, catalog: Set<String>, scanStartedAt: Long): Map<String, Long> {
        if (scan != target) return emptyMap()
        val votes = pending.filter { it in catalog }.associateWith { 1L }
        // A scan that fetched states before the read cannot disprove it. Keep it for the queued rerun.
        pending.removeAll { it in votes || lookedFor.getValue(it) < scanStartedAt }
        return votes
    }
}

/** Why the renderer is held, for the status surface and the person reading it off-panel. */
enum class EntityBootstrapHoldReason(val wireName: String) {
    /** The scan answered and a flagged rule awaits a person's decision; catalogue resync is suspended. */
    DECISION("decision"),
    /** Home Assistant rejected the panel's credential; the sign-in needs repair. */
    AUTHENTICATION("authentication"),
    /** The scan did not finish; the watchdog keeps retrying it. */
    SYNCHRONIZATION("synchronization"),
    /** The first scan has not answered yet. */
    SYNCHRONIZING("synchronizing"),
}

internal fun entityBootstrapHoldReason(
    held: Boolean,
    blockingIssues: Int,
    problem: EntityBootstrapProblem?,
): EntityBootstrapHoldReason? = when {
    !held -> null
    problem == EntityBootstrapProblem.AUTHENTICATION -> EntityBootstrapHoldReason.AUTHENTICATION
    problem == EntityBootstrapProblem.SYNCHRONIZATION -> EntityBootstrapHoldReason.SYNCHRONIZATION
    blockingIssues > 0 -> EntityBootstrapHoldReason.DECISION
    else -> EntityBootstrapHoldReason.SYNCHRONIZING
}

enum class EntityBootstrapProblem { AUTHENTICATION, SYNCHRONIZATION }

/** A scan's failure when Home Assistant gave it no session and did not reject the credential. */
internal const val TOKEN_UNAVAILABLE = "Home Assistant token unavailable"

internal fun classifyEntityBootstrapProblem(state: String, error: String): EntityBootstrapProblem? {
    if (state != "degraded" || error.isBlank()) return null
    val normalized = error.lowercase()
    // No session yet is not a refusal: during first-run sign-in the credential changes under a running scan,
    // which then reports no token. The hold keeps its progress screen and the watchdog retries the scan.
    if (TOKEN_UNAVAILABLE.lowercase() in normalized) return null
    return if (
        "http 401" in normalized || "http 403" in normalized || "credential rejected" in normalized
    ) EntityBootstrapProblem.AUTHENTICATION else EntityBootstrapProblem.SYNCHRONIZATION
}
