package io.panelassistant.android.sensors

import io.panelassistant.android.haLifecycleClock
import org.json.JSONArray

/** Panel Assistant is the only reporter of Home Assistant lifecycle intent. */
internal enum class HaLifecyclePhase { SHUTTING_DOWN, STARTING, READY }
internal enum class HaLifecycleReason(val wireValue: String) {
    RESTART("restart"), HOST_REBOOT("host_reboot"), CORE_UPDATE("core_update"), UNKNOWN("unknown")
}
internal data class HaLifecycleNotice(
    val phase: HaLifecyclePhase,
    val reason: HaLifecycleReason,
    val elapsedMs: Long?,
    val expectedMs: Long?,
    val startingIntegrations: List<String> = emptyList(),
    /** The connected panels' usual time for each step of this restart, from Panel Assistant; null when it sent none. */
    val usualPhasesMs: List<Long>? = null,
)

/** One restart's stopping, starting and reloading time, or null unless all three are there and add up to a plausible one. */
internal fun restartPhases(times: List<Long?>): List<Long>? =
    times.filterNotNull().takeIf { times.size == 3 && it.size == 3 && it.all { t -> t in 0..3_600_000 } && it.sum() in 1..3_600_000 }

/** The integrations a sender says are still starting: at most three, each fit to show. Null when it sent no list. */
internal fun startingIntegrationNames(names: JSONArray?): List<String>? = names?.let {
    (0 until minOf(3, it.length())).mapNotNull { index ->
        (it.opt(index) as? String)?.trim()?.takeIf { name ->
            name.isNotEmpty() && name.codePointCount(0, name.length) <= 64 && name.none(Char::isISOControl)
        }
    }
}

/** What the panel is currently entitled to claim about its Home Assistant server. */
internal enum class HaLifecycleState(val wireValue: String) {
    /** Nothing to report. */
    NORMAL("normal"),

    /** Home Assistant told us it is going away. Deliberate, so say so. */
    SHUTTING_DOWN("shutting_down"),

    /** Home Assistant is coming up but is NOT usable yet. `homeassistant_start` means this, not "back". */
    STARTING("starting"),

    /** Recovery proven; announce briefly, then decay to [NORMAL]. */
    BACK_ONLINE("back_online"),

    /** The socket dropped with no lifecycle event. Cause unknown — never call this a shutdown. */
    CONNECTION_LOST("connection_lost"),
}

/**
 * Bounded, deduplicating, process-local tracker for Home Assistant's lifecycle.
 *
 * Pure and time-injected — every observation carries its own `now`, so this owns no timer, thread or
 * connection and is unit-tested without Android in `HaLifecycleTest`. Only the current notice is retained.
 *
 * The distinction it exists to protect: a deliberate Home Assistant shutdown and an ordinary LAN drop
 * look identical at the socket, and calling the second one a shutdown would be a lie the user acts on.
 */
internal class HaLifecycle(
    private val backOnlineWindowMs: Long = DEFAULT_BACK_ONLINE_WINDOW_MS,
) {
    init {
        require(backOnlineWindowMs > 0L) { "back-online window must be positive" }
    }

    private val lock = Any()
    private var current = HaLifecycleState.NORMAL
    private var backOnlineSinceMs = 0L

    /**
     * Which OUTAGE this is, incremented when one opens. The machine's only other memory of "which
     * outage am I in" is the live state, and that is erased the moment a recovery notice decays to
     * NORMAL — which is what let a second, independent clearer announce the same recovery again.
     * An episode number outlives the state, so a recovery can be announced once per outage.
     */
    private var episode = 0L

    /** The episode whose recovery has already been announced, so a later clearer cannot repeat it. */
    private var recoveryAnnouncedEpisode = -1L

    /** Bumped under [lock] on visible changes so a publisher cannot go backwards. */
    private var revision = 0L
    private var lostSinceMs = 0L
    private var notice: HaLifecycleNotice? = null
    private var noticeReceivedMs = 0L
    private var stoppingMs: Long? = null
    private var expiredStartup = false

    /** When Panel Assistant's ready notice last ended a restart or outage, on this machine's clock, or null. */
    private var readyAtMs: Long? = null

    /**
     * Everything a consumer's rendering can depend on, captured under ONE lock acquisition, with the
     * revision that produced it. Reading the parts separately allows a torn tuple — a state from one
     * moment paired with a reason from another — so this is the ONLY read the machine's owners expose;
     * the revision additionally lets a publisher reject an older snapshot instead of letting it
     * overwrite a newer one.
     *
     * [backOnlineRemainingMs] rides along because a view timing out a recovery notice otherwise pairs
     * a state from one read with a lifetime from another. It is NOT part of the publish-dedup identity:
     * it varies within one [HaLifecycleState.BACK_ONLINE] episode without being a new fact.
     */
    data class Snapshot(
        val state: HaLifecycleState,
        val revision: Long,
        val backOnlineRemainingMs: Long,
        val offlineGraceRemainingMs: Long = 0L,
        val reason: HaLifecycleReason = HaLifecycleReason.UNKNOWN,
        val elapsedMs: Long? = null,
        val expectedMs: Long? = null,
        /**
         * How long ago Panel Assistant's ready notice last ended a restart or outage, or null if none has. A
         * duration rather than a time, because the dashboard stamps its own drops on another clock: a
         * dashboard drop older than this happened before Home Assistant was ready, so the restart explains it.
         * Every hello also carries a ready notice; only one that ends an outage counts here.
         */
        val readyAgoMs: Long? = null,
        val episode: Long = 0L,
        val stoppingMs: Long? = null,
        val startingIntegrations: List<String> = emptyList(),
        val usualPhasesMs: List<Long>? = null,
    )

    fun snapshot(nowMs: Long): Snapshot = synchronized(lock) {
        Snapshot(stateLocked(nowMs), revision, remainingLocked(nowMs),
            if (current == HaLifecycleState.CONNECTION_LOST) (OFFLINE_GRACE_MS - (nowMs - lostSinceMs).coerceAtLeast(0L)).coerceAtLeast(0L) else 0L,
            notice?.reason ?: HaLifecycleReason.UNKNOWN,
            notice?.elapsedMs?.let { elapsed ->
                val advance = (nowMs - noticeReceivedMs).coerceAtLeast(0L)
                if (advance > Long.MAX_VALUE - elapsed) Long.MAX_VALUE else elapsed + advance
            },
            notice?.expectedMs,
            readyAtMs?.let { (nowMs - it).coerceAtLeast(0L) },
            episode,
            if (notice != null) stoppingMs else null,
            if (current == HaLifecycleState.STARTING) notice?.startingIntegrations.orEmpty() else emptyList(),
            notice?.usualPhasesMs)
    }

    private fun remainingLocked(nowMs: Long): Long {
        // No clamp: reaching the arithmetic means the state IS BACK_ONLINE, which stateLocked only
        // reports while elapsed is inside the window — so the result is already within (0, window].
        if (stateLocked(nowMs) != HaLifecycleState.BACK_ONLINE) return 0L
        return backOnlineSinceMs + backOnlineWindowMs - nowMs
    }

    /**
     * The state to render now. Reading is what retires [HaLifecycleState.BACK_ONLINE] — a decay
     * checked on read rather than fired by a timer, matching `ProximityReportGate`'s no-timer idiom.
     */
    fun state(nowMs: Long): HaLifecycleState = synchronized(lock) { stateLocked(nowMs) }

    private fun stateLocked(nowMs: Long): HaLifecycleState {
        if (current == HaLifecycleState.SHUTTING_DOWN || current == HaLifecycleState.STARTING) {
            // No READY may ever come (PA gone or never reloaded); give up the claim rather than hold it forever.
            val age = nowMs - noticeReceivedMs
            if (age >= NOTICE_LIMIT_MS || age < 0L) {
                expiredStartup = current == HaLifecycleState.STARTING
                current = HaLifecycleState.NORMAL
                notice = null
                revision++
            }
            return current
        }
        if (current != HaLifecycleState.BACK_ONLINE) return current
        // An injected or monotonic clock can move backwards; expire rather than extend the window.
        val elapsed = nowMs - backOnlineSinceMs
        if (elapsed >= backOnlineWindowMs || elapsed < 0L) {
            // The notice outlives READY only for the recovery card's "restarted in"; NORMAL has nothing to report.
            current = HaLifecycleState.NORMAL
            notice = null
            revision++
        }
        return current
    }

    /**
     * The socket dropped. Only meaningful when we have no lifecycle explanation: an outage we already
     * attribute to Home Assistant survives the disconnect that follows it, which is why the PA notice
     * survives the socket that carried it.
     */
    fun onDisconnected(nowMs: Long) {
        synchronized(lock) {
            when (stateLocked(nowMs)) {
                HaLifecycleState.SHUTTING_DOWN, HaLifecycleState.STARTING, HaLifecycleState.CONNECTION_LOST -> Unit
                else -> {
                    bumpEpisodeLocked()
                    current = HaLifecycleState.CONNECTION_LOST
                    lostSinceMs = nowMs
                    notice = null
                    revision++
                }
            }
        }
    }

    /** Panel Assistant reports Core readiness independently of socket authentication. */
    fun onNativeNotice(next: HaLifecycleNotice, nowMs: Long) = synchronized(lock) {
        val observed = stateLocked(nowMs)
        // Bootstrap updates can continue beyond expiry. Require a new shutdown or READY before rearming.
        if (expiredStartup && next.phase == HaLifecyclePhase.STARTING) return@synchronized
        expiredStartup = false
        if (next.phase == HaLifecyclePhase.READY) {
            if (observed == HaLifecycleState.SHUTTING_DOWN || observed == HaLifecycleState.STARTING ||
                (observed == HaLifecycleState.CONNECTION_LOST && nowMs - lostSinceMs >= OFFLINE_GRACE_MS)) {
                enterBackOnlineLocked(nowMs)
            } else if (observed == HaLifecycleState.CONNECTION_LOST) {
                current = HaLifecycleState.NORMAL
                recoveryAnnouncedEpisode = episode
                revision++
            }
            return@synchronized
        }
        val starting = next.phase == HaLifecyclePhase.STARTING
        if (observed == HaLifecycleState.SHUTTING_DOWN || (starting && observed == HaLifecycleState.STARTING)) {
            // Keep the original elapsed clock and expiry even if a subsequent hello resets elapsed_ms.
            val age = nowMs - noticeReceivedMs
            if (starting && observed == HaLifecycleState.SHUTTING_DOWN) stoppingMs = age
            val elapsed = notice?.elapsedMs
            val reported = next.elapsedMs?.let { (it - age).coerceAtLeast(0L) }
            // Without a local shutdown, PA may correct our elapsed time forwards.
            val baseline = when {
                elapsed == null -> reported
                stoppingMs == null && starting && reported != null -> maxOf(elapsed, reported)
                else -> elapsed
            }
            // The first estimate stays: later notices know only the panels that are already back.
            val estimate = notice?.takeIf { it.expectedMs != null || it.usualPhasesMs != null } ?: next
            notice = next.copy(elapsedMs = baseline, expectedMs = estimate.expectedMs, usualPhasesMs = estimate.usualPhasesMs)
        } else {
            if (observed != HaLifecycleState.CONNECTION_LOST) bumpEpisodeLocked()
            notice = next
            noticeReceivedMs = nowMs
            stoppingMs = null
        }
        current = if (starting) HaLifecycleState.STARTING else HaLifecycleState.SHUTTING_DOWN
        revision++
    }

    /** A fresh auth_ok proves Core is answering again, before Panel Assistant can accept a hello. */
    fun onSocketAuthenticated(nowMs: Long) = synchronized(lock) {
        if (stateLocked(nowMs) == HaLifecycleState.SHUTTING_DOWN) {
            current = HaLifecycleState.STARTING
            stoppingMs = nowMs - noticeReceivedMs
            revision++
        }
    }

    /** A replaced native endpoint retires its predecessor's outage. */
    fun onNativeRetired(nowMs: Long) = synchronized(lock) {
        if (stateLocked(nowMs) != HaLifecycleState.NORMAL) revision++
        expiredStartup = false
        current = HaLifecycleState.NORMAL
        notice = null
    }

    /** Authentication can clear an unexplained connection loss, never a PA-reported startup. */
    fun onAuthenticatedRunning(nowMs: Long) = synchronized(lock) {
        if (stateLocked(nowMs) == HaLifecycleState.CONNECTION_LOST) {
            current = HaLifecycleState.NORMAL
            recoveryAnnouncedEpisode = episode
            revision++
        }
    }

    /**
     * Mark this as a distinct outage, so a recovery announced for an earlier one cannot suppress it.
     *
     * Unconditional by proof, not by accident. A guard skipping re-entry into an outage already showing
     * was written first and then DELETED: mutating it away killed nothing, because the number is only
     * ever compared against itself, so bumping it inside one outage is unobservable. An unprovable
     * guard is worse than no guard, since it reads as protection nobody has tested.
     */
    private fun bumpEpisodeLocked() {
        episode++
    }

    /** Announce one recovery per outage without restarting an existing notice's window. */
    private fun enterBackOnlineLocked(nowMs: Long) {
        if (episode == recoveryAnnouncedEpisode) {
            // Already told the user this outage ended. Land on NORMAL without re-announcing.
            if (current != HaLifecycleState.NORMAL) {
                current = HaLifecycleState.NORMAL
                revision++
            }
            return
        }
        recoveryAnnouncedEpisode = episode
        current = HaLifecycleState.BACK_ONLINE
        backOnlineSinceMs = nowMs
        readyAtMs = nowMs
        revision++
    }

    companion object {
        const val DEFAULT_BACK_ONLINE_WINDOW_MS = 8_000L

        /**
         * How long a Stopping/Starting claim outlives its first Panel Assistant notice: 1.5x the worst
         * measured production startup (395 s on 2026-10-09, usual 113 s). Measured from receipt, not
         * from a hello, because refused hellos are normal throughout a restart.
         */
        const val NOTICE_LIMIT_MS = 600_000L

        /** How long a connection may stay down before the panel calls it an outage: long enough for an ordinary reconnect. */
        const val OFFLINE_GRACE_MS = 10_000L

        /**
         * How long after a restart's ready notice its dashboard drop stays explained: one handshake watchdog
         * retry (a 25 s handshake, then the reload it starts gets 25 s more). A dashboard still not connected
         * after that is an outage again.
         */
        const val RESTART_RELOAD_MS = 60_000L
    }
}

/**
 * The user-facing copy for each state, kept beside the machine so the wording is unit-testable and
 * cannot drift between the renderer bar and the web UI.
 *
 * Pure — unit-tested in `HaLifecycleTest`.
 */
internal object HaLifecycleMessage {
    fun text(snap: HaLifecycle.Snapshot): String? {
        if (snap.state == HaLifecycleState.NORMAL ||
            (snap.state == HaLifecycleState.CONNECTION_LOST && snap.offlineGraceRemainingMs > 0L)) return null
        if (snap.state == HaLifecycleState.BACK_ONLINE) return "Home Assistant is back online."
        val expected = snap.expectedMs
        val elapsed = snap.elapsedMs
        val overdue = expected != null && elapsed != null && elapsed > expected
        val headline = if (overdue) "Taking longer than usual"
        else text(snap.state)
            ?: ("This panel is not connected to Home Assistant, so controls may not work. It keeps trying by itself. " +
                "If this lasts, check that Home Assistant is running and the network is up.")
        val reason = when (snap.reason) {
            HaLifecycleReason.RESTART -> "Home Assistant restart"
            HaLifecycleReason.HOST_REBOOT -> "Host reboot"
            HaLifecycleReason.CORE_UPDATE -> "Home Assistant Core update"
            HaLifecycleReason.UNKNOWN -> "Reason unknown"
        }
        val forecast = if (expected == null || elapsed == null) "Your dashboard will come back by itself"
        else {
            val clock = haLifecycleClock(kotlin.math.abs(expected - elapsed))
            if (overdue) "$clock past the estimate" else "Expected back in $clock"
        }
        return "$headline · $reason · $forecast"
    }

    fun text(state: HaLifecycleState): String? = when (state) {
        // Only a Panel Assistant notice enters SHUTTING_DOWN, so it always proves lifecycle intent.
        HaLifecycleState.SHUTTING_DOWN ->
            "Home Assistant is shutting down — controls may be temporarily unavailable."
        HaLifecycleState.STARTING ->
            "Home Assistant is starting."
        HaLifecycleState.BACK_ONLINE ->
            "Home Assistant is back online."
        HaLifecycleState.NORMAL, HaLifecycleState.CONNECTION_LOST -> null
    }
}
