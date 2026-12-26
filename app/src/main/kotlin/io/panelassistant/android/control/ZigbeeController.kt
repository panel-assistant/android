package io.panelassistant.android.control

import android.util.Log
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.platform.HELPER_ZIGBEE_DIRECTORY
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import io.panelassistant.android.platform.HelperZigbeeSupervisionCommand as SupervisionCommand
import io.panelassistant.android.platform.HelperZigbeeSupervisionState as SupervisionState
import io.panelassistant.android.platform.HelperEzspState
import io.panelassistant.android.platform.HelperEzspStatusRead
import io.panelassistant.android.platform.zigbeeContain
import io.panelassistant.android.util.MonotonicDeadline
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One self-consistent, request-scoped view of the Zigbee gateway. */
internal data class ZigbeeObservation(
    val probeSucceeded: Boolean,
    val present: Boolean,
    val layout: ZigbeeGatewayLayout,
    val running: Boolean,
    val driver: String?,
    val role: String?,
    val unavailableReason: HelperZigbeeStateRead.Reason? = null,
) {
    val status: String
        get() {
            if (!probeSucceeded) return "gateway · status unavailable" + when (unavailableReason) {
                null -> ""
                is HelperZigbeeStateRead.Reason.HelperTooOld ->
                    " · helper ${unavailableReason.helperVersion} predates Zigbee reads"
                is HelperZigbeeStateRead.Reason.Refused ->
                    " · helper ${unavailableReason.helperVersion} refused the read"
            }
            if (!present) return "none"
            if (layout == ZigbeeGatewayLayout.UNKNOWN) return "gateway · unknown layout: ${driver.orEmpty()}"
            val roleSuffix = role?.let { " · $it" }.orEmpty()
            return "${driver ?: "gateway"} · ${if (running) "running" else "stopped"}$roleSuffix"
        }
}

/**
 * Zigbee gateway control for panels that ship a Sonoff-style gateway (currently the NSPanel Pro — a
 * Silicon Labs EFR32 EZSP NCP on `/dev/ttyS5`). The gateway dir comes from [DeviceProfile.zigbeeGatewayDir]
 * (`/vendor/bin/siliconlabs_host` on NSPanel Pro); a profile with no dir makes this controller inert.
 *
 * Three gateway layouts were captured on NSPanel Pro panels:
 *   - **NSPanelTools-managed** — NSPPT side-loaded a Sonoff package: `run_guard_process.sh` launchers +
 *     a `package_version` marker (e.g. `sonoff-v3.5.4:sonoff-3.5.0`). The footprint PERSISTS after NSPPT
 *     is uninstalled. Start/stop via `run_guard_process.sh [stop]`.
 *   - **vendor-native** — stock firmware ships `guard_process.sh` (a while-true supervisor), no
 *     managed launcher or `package_version`. Boot-started by a vendor hook (reparented to init). It has
 *     **no stop argument**, so the helper stops the guard and gateway.
 *     (Note: on 120P/3.7.1 the vendor guard has a CPU-spin defect — disabling it is a real win.)
 *   - **vendor-native 4.x** — `run.sh` starts a broker and gateway without a persistent guard. The
 *     script has no stop argument. Stop uses the helper's exact-path process containment.
 *
 * zgateway is controlled over a LOCAL anonymous mosquitto broker on `127.0.0.1:1883`:
 *   - role status:  `zigbee/system/network-role/information`  →  `{"role":"Repeater"|"Coordinator"}`
 *   - role switch:  `zigbee/system/network-role/switch`        ←  `{"role":"Repeater"}`
 *   - network search: `zigbee/system/pair`                       ←  `{"pair":true}` (vendor-native 4.x; the role
 *     switch alone never makes that gateway look for a network, so a join request sends this as well)
 *   - started:      `zigbee/system/availability` (retained)      →  `{"online":true,"reason":"zigbee app start",…}`
 * Process control needs root through [Su] or the bundled helper.
 */
class ZigbeeController(
    profile: DeviceProfile,
    private val root: RootShell = Su,
    private val daemon: Daemon = HelperClient,
    private val clock: ZigbeeJoinClock = ZigbeeJoinClock.SYSTEM,
    /** Runs the bounded wait for the gateway's answer, off the Zigbee worker so an OFF never queues behind it. */
    private val observeLater: (Runnable) -> Unit = ::observeOnBackground,
) {

    private val dir: String? = profile.zigbeeGatewayDir
    private val actuator = Any()
    // A request can reach the helper even when its reply is lost.
    private var leaseMayBeActive = false
    // ZIGBEESUPERVISE OFF commits an irreversible SHUT_DOWN in the helper that stops guard_process.sh
    // without touching zgateway or mosquitto; track both in-flight drain and post-OFF guard loss.
    private var supervisionOffInFlight = false
    private var guardQuiescedByOff = false

    internal fun supervisionAvailable(observation: ZigbeeObservation = observe(includeRole = false)): Boolean =
        observation.layout.hasGuard() && daemon.zigbeeSupervision(SupervisionCommand.STATUS)?.eligible == true

    internal fun reconcileSupervision(routerOn: () -> Boolean, optedIn: () -> Boolean, open: () -> Boolean) {
        synchronized(actuator) {
            if (!open()) return
            if (!routerOn()) {
                if (leaseMayBeActive || supervisionOffInFlight || guardQuiescedByOff) {
                    reconcile(false, current = { open() && !routerOn() })
                }
                return
            }
            if (supervisionOffInFlight || guardQuiescedByOff) {
                if (!reconcile(true, current = { open() && routerOn() })) return
            }
            if (!optedIn()) {
                if (leaseMayBeActive) settleSupervision(SupervisionCommand.RELEASE) { open() && routerOn() && !optedIn() }
                return
            }
            if (dir != HELPER_ZIGBEE_DIRECTORY || (!leaseMayBeActive && !supervisionAvailable())) return
            if (!open() || !routerOn() || !optedIn()) return
            leaseMayBeActive = true
            when (daemon.zigbeeSupervision(SupervisionCommand.RENEW)) {
                SupervisionState.UNSUPPORTED, SupervisionState.IDLE -> leaseMayBeActive = false
                else -> Unit
            }
        }
    }

    internal fun finishSupervision(routerOn: () -> Boolean, open: () -> Boolean): Boolean = synchronized(actuator) {
        if (!leaseMayBeActive && !supervisionOffInFlight) return@synchronized true
        val command = if (routerOn() && !supervisionOffInFlight) SupervisionCommand.RELEASE else SupervisionCommand.OFF
        settleSupervision(command, open)
    }

    /** Wait for native recovery to acknowledge its terminal intent before using a legacy stop route. */
    private fun settleSupervision(command: SupervisionCommand, current: () -> Boolean): Boolean {
        // Quiescing Sonoff 2.3.0's foreground sleep guard escalates to SIGKILL after 1.5 s.
        val deadline = MonotonicDeadline(if (command == SupervisionCommand.OFF) 5_000L else 2_000L)
        while (current() && deadline.remainingMs() > 0L) {
            when (daemon.zigbeeSupervision(command)) {
                SupervisionState.IDLE, SupervisionState.UNSUPPORTED -> {
                    leaseMayBeActive = false
                    if (command == SupervisionCommand.OFF) supervisionOffInFlight = false
                    return true
                }
                SupervisionState.ACTIVE, SupervisionState.ERROR, null -> {
                    leaseMayBeActive = true
                    if (command == SupervisionCommand.OFF) {
                        supervisionOffInFlight = true
                        guardQuiescedByOff = true
                    }
                    Thread.sleep(100L)
                }
                else -> return false
            }
        }
        return false
    }

    private fun ZigbeeGatewayLayout.hasGuard(): Boolean =
        this == ZigbeeGatewayLayout.MANAGED || this == ZigbeeGatewayLayout.VENDOR_NATIVE

    private fun mayHaveOrphanBroker(layout: ZigbeeGatewayLayout, files: Set<String>): Boolean =
        (layout == ZigbeeGatewayLayout.VENDOR_NATIVE || layout == ZigbeeGatewayLayout.VENDOR_4X) &&
            "mosquitto" in files

    internal fun supervisionBootStatus(state: HelperZigbeeState): SupervisionState? {
        if (dir != HELPER_ZIGBEE_DIRECTORY) return null
        val layout = ZigbeeGatewayLayout.fromFiles(state.files)
        return if (layout.hasGuard()) daemon.zigbeeSupervision(SupervisionCommand.STATUS) else null
    }

    internal fun bootNeedsReconcile(
        want: Boolean,
        state: HelperZigbeeState,
        supervisionStatus: SupervisionState? = null,
    ): Boolean {
        val layout = ZigbeeGatewayLayout.fromFiles(state.files)
        if (want) {
            if (!state.running || supervisionStatus == SupervisionState.ERROR) return true
            return layout.hasGuard() && !state.guardRunning &&
                (guardQuiescedByOff ||
                    supervisionStatus == SupervisionState.UNSUPPORTED ||
                    supervisionStatus == SupervisionState.IDLE)
        }
        return state.running || state.guardRunning ||
            guardQuiescedByOff || leaseMayBeActive || supervisionOffInFlight ||
            mayHaveOrphanBroker(layout, state.files) ||
            supervisionStatus == SupervisionState.ACTIVE || supervisionStatus == SupervisionState.ERROR
    }

    /** Wait for a previous app process's in-flight custody transition (ERROR/RECOVERING) to settle. */
    private fun waitForCustodySettled(
        initialStatus: SupervisionState?,
        current: () -> Boolean,
    ): SupervisionState? {
        var status = initialStatus
        if (status != SupervisionState.ERROR) return status
        val deadline = MonotonicDeadline(5_000L)
        while (current() && deadline.remainingMs() > 0L && status == SupervisionState.ERROR) {
            Thread.sleep(100L)
            status = daemon.zigbeeSupervision(SupervisionCommand.STATUS)
        }
        return status
    }

    private fun disarmSupervision(layout: ZigbeeGatewayLayout, current: () -> Boolean): Boolean {
        if (!leaseMayBeActive && !layout.hasGuard()) return true
        // Include leases created by the previous app process, and keep retrying an unacknowledged OFF.
        leaseMayBeActive = true
        return settleSupervision(SupervisionCommand.OFF, current)
    }

    /** The last explicit Request join on a stock 4.x gateway, for the diagnostics line and the Radio page. */
    @Volatile var lastJoin: ZigbeeJoinAttempt? = null
        private set

    /** Each Request join's generation; only the newest one writes [lastJoin], checked and written under [joinLock]. */
    private val joinLock = Any()
    private var joinGeneration = 0L

    private fun newJoin(): Long = synchronized(joinLock) { ++joinGeneration }

    private fun isNewest(generation: Long): Boolean = synchronized(joinLock) { generation == joinGeneration }

    /**
     * An OFF or a containment stops the gateway, so it ends any open look for good: the generation moves on,
     * a later ON cannot revive that look, and a search or wait still open is closed here.
     */
    internal fun endJoinLook() = synchronized(joinLock) {
        joinGeneration++
        val open = lastJoin ?: return@synchronized
        lastJoin = when (open.outcome) {
            ZigbeeJoinOutcome.SEARCHING, ZigbeeJoinOutcome.WAITING -> open.copy(outcome = ZigbeeJoinOutcome.CANCELLED)
            else -> open
        }
    }

    /** Record [attempt] unless a newer Request join has begun since [generation] did. */
    private fun record(generation: Long, attempt: ZigbeeJoinAttempt): Boolean = synchronized(joinLock) {
        if (generation != joinGeneration) return false
        lastJoin = attempt
        true
    }

    /** One bounded, complete helper observation. Direct su readiness does not gate the helper. */
    internal fun observe(includeRole: Boolean): ZigbeeObservation = when (val read = stateRead()) {
        is HelperZigbeeStateRead.Unavailable -> UNKNOWN_OBSERVATION.copy(unavailableReason = read.reason)
        is HelperZigbeeStateRead.Read ->
            observation(read.state, if (includeRole && read.state.running) role() else null)
    }

    internal fun state(): HelperZigbeeState? = (stateRead() as? HelperZigbeeStateRead.Read)?.state

    private fun stateRead(): HelperZigbeeStateRead = when (dir) {
        null -> HelperZigbeeStateRead.Read(HelperZigbeeState(emptySet(), false, false, null))
        HELPER_ZIGBEE_DIRECTORY -> daemon.zigbeeStateRead()
        else -> HelperZigbeeStateRead.Unavailable()
    }

    /** Unreachable metadata cannot establish capability; a declared profile remains separately known. */
    fun present(): Boolean = state()?.present == true

    /** Null is unavailable, and must never be reported or reconciled as a stopped gateway. */
    fun running(): Boolean? = state()?.running

    fun role(): String? = if (dir == HELPER_ZIGBEE_DIRECTORY) daemon.zigbeeRole() else null

    /**
     * Start the gateway. **Idempotent** — if the radio or a guard is ALREADY running (e.g. the vendor
     * boot-started it), do nothing: starting a second guard makes both fight over the gateway's fixed MQTT
     * client-id (`rkguardsh_zigbee`), thrashing the connection into a CPU spin (root cause of the 120P hog).
     * NSPPT-managed: `run_guard_process.sh`. Vendor-native: launch `guard_process.sh` DETACHED (it's a
     * while-true watchdog — must not block the su call). Then best-effort nudge the role to Repeater.
     */
    fun enable(): Boolean = synchronized(actuator) { state()?.let { enable(it, join = null) { true } } ?: false }

    private fun enable(
        state: HelperZigbeeState,
        join: JoinRun?,
        supervisionStatus: SupervisionState? = null,
        joinStillWanted: () -> Boolean,
    ): Boolean {
        val dir = dir ?: return false
        val layout = ZigbeeGatewayLayout.fromFiles(state.files)
        if (layout == ZigbeeGatewayLayout.UNKNOWN) return false
        val alreadyRunning = state.running
        // The native supervisor owns child recovery while a lease may be live.
        if (!alreadyRunning && leaseMayBeActive) {
            when (supervisionStatus ?: daemon.zigbeeSupervision(SupervisionCommand.STATUS)) {
                SupervisionState.IDLE, SupervisionState.UNSUPPORTED -> leaseMayBeActive = false
                else -> return true
            }
        }
        val needGuard = layout.hasGuard() && !state.guardRunning &&
            (guardQuiescedByOff ||
                supervisionStatus == SupervisionState.UNSUPPORTED ||
                supervisionStatus == SupervisionState.IDLE)
        if (!alreadyRunning && layout != ZigbeeGatewayLayout.VENDOR_4X && state.guardRunning) {
            guardQuiescedByOff = false
            return true // startup already in flight — never duplicate it
        }
        val ok = (alreadyRunning && !needGuard) || when (layout) {
            ZigbeeGatewayLayout.MANAGED -> root.run("sh $dir/run_guard_process.sh")
            ZigbeeGatewayLayout.VENDOR_NATIVE -> root.runSingleAttempt("nohup sh $dir/guard_process.sh >/dev/null 2>&1 &")
            // run.sh sleeps while it starts the broker and gateway; wait for it once before role control.
            // Its console output is the only record of what the radio does: keep it in a bounded file in memory,
            // appended so it can be cut, and start the gateway without it when that file cannot be made.
            ZigbeeGatewayLayout.VENDOR_4X -> root.runSingleAttempt(startCommand(dir), 12_000L)
            ZigbeeGatewayLayout.UNKNOWN -> false
        }
        if (!ok) {
            if (join != null && layout == ZigbeeGatewayLayout.VENDOR_4X) joinNotSent(join, "the gateway did not start")
            return false
        }
        guardQuiescedByOff = false
        runCatching {
            val r = role()
            if (!r.equals(ROLE_REPEATER, ignoreCase = true)) setRole(ROLE_REPEATER)
        }
        // Stock 4.x firmware only searches for a coordinator's network when asked to; the owner has
        // opened permit join for this request, so ask once, and only for an explicit join.
        if (join != null && layout == ZigbeeGatewayLayout.VENDOR_4X) return search(dir, join, joinStillWanted)
        return ok
    }

    /**
     * Ask a stock 4.x gateway to search, in the vendor app's MQTT v5 envelope, and record what it logs.
     *
     * zgateway 2.9.0 logs every `pair` it receives but answers only one that carries the vendor app's
     * `reqClientId`/`reqSequence` user properties (stock 4.0.12, 2026-12-13): the property-less form
     * 1.0.8 sent was ignored before and after the gateway started, while the v5 form was answered `pairing`
     * with a 180 s countdown, and one sent while the gateway was still starting was answered when it
     * started. So no wait and no repeat: one search, then a bounded look at the gateway's own log.
     */
    private fun search(dir: String, join: JoinRun, stillWanted: () -> Boolean): Boolean {
        val (generation, requestedAt) = join
        if (!isNewest(generation) || !stillWanted()) {
            Log.i(TAG, "zigbee join: cancelled before the search (router off or app stopping)")
            record(generation, ZigbeeJoinAttempt(requestedAt, ZigbeeJoinOutcome.CANCELLED))
            return true
        }
        // Whether the gateway had started: its retained availability on the broker run.sh restarts.
        val ready = root.runOutputIsolatedBounded(retainedRead(dir, TOPIC_AVAILABILITY), READ_MAX_BYTES, READ_TIMEOUT_MS)
            ?.contains(AVAILABILITY_ONLINE)
        val offsets = root.runOutputIsolatedBounded(offsetsCommand(), READ_MAX_BYTES, READ_TIMEOUT_MS)?.lines()
        val offset = offsets?.getOrNull(0)?.trim()?.toLongOrNull()
        val capture = Capture.parse(offsets?.getOrNull(1))
        // Both reads block; an OFF (even followed by ON), a stop or a newer runtime during them still cancels the search.
        if (!isNewest(generation) || !stillWanted()) {
            Log.i(TAG, "zigbee join: cancelled before the search (router off or app stopping)")
            record(generation, ZigbeeJoinAttempt(requestedAt, ZigbeeJoinOutcome.CANCELLED, ready))
            return true
        }
        // The single attempt never replays the publish after an ambiguous completion, as run() may.
        val sent = root.runSingleAttempt(searchCommand(dir, requestedAt))
        if (!sent) {
            Log.w(TAG, "zigbee join: search publish failed")
            record(generation, ZigbeeJoinAttempt(requestedAt, ZigbeeJoinOutcome.SEND_FAILED, ready))
            return false
        }
        Log.i(TAG, "zigbee join: search sent reqSequence=$requestedAt gateway_started=${ready ?: "unknown"}")
        val attempt = ZigbeeJoinAttempt(requestedAt, ZigbeeJoinOutcome.WAITING, ready)
        if (!record(generation, attempt)) return true
        observeLater(Runnable { observe(attempt, generation, offset, capture, stillWanted) })
        return true
    }

    /**
     * Follow the gateway's log for [attempt]: its receipt and `pairing` answer within [REPLY_WAIT_MS], then
     * a joined network until the gateway's countdown ends. The gateway announces no end to a search, so a
     * countdown that runs out without a network is the search ending. An OFF or an app stop ends the look.
     * A log unreadable at the send ([offset] null) is read as failing throughout: the answer ends unobserved,
     * but only after the reply wait, with what the radio did.
     */
    private fun observe(
        attempt: ZigbeeJoinAttempt,
        generation: Long,
        offset: Long?,
        capture: Capture?,
        stillWanted: () -> Boolean,
    ) {
        // A newer Request join replaces this one's record; this look then ends without writing.
        val start = clock.nowMs()
        var reading = ZigbeeJoinLog.Reading(false, null, null, null)
        var deadline = start + REPLY_WAIT_MS
        var searching = false
        var expired = false
        // A failed log read proves nothing: only a read that succeeded can say the gateway did not answer.
        var anyRead = false
        var lastReadOk = false
        while (isNewest(generation) && stillWanted()) {
            val text = offset?.let { root.runOutputIsolatedBounded(logSince(it), LOG_MAX_BYTES, READ_TIMEOUT_MS) }
            // The read blocks: an OFF, a stop or a newer request during it ends the look, and what it saw is dropped.
            if (!isNewest(generation) || !stillWanted()) break
            lastReadOk = text != null
            if (text != null) {
                anyRead = true
                reading = ZigbeeJoinLog.read(text, attempt.requestedAtMs)
            }
            if (reading.network != null || reading.pairing == false) break
            if (reading.pairing == true && !searching) {
                searching = true
                val window = (reading.countdown?.toLong()?.times(1000L) ?: SEARCH_WAIT_MS).coerceAtMost(SEARCH_WAIT_MS)
                deadline = clock.nowMs() + window
                val answered = attempt.copy(outcome = ZigbeeJoinOutcome.SEARCHING, received = true, countdown = reading.countdown)
                if (!record(generation, answered)) return
                Log.i(TAG, "zigbee join: gateway searching countdown=${reading.countdown ?: "-"}")
            }
            if (clock.nowMs() >= deadline) { expired = true; break }
            clock.sleep(if (searching) SEARCH_POLL_MS else REPLY_POLL_MS)
        }
        val outcome = when {
            reading.network != null -> ZigbeeJoinOutcome.JOINED
            reading.pairing == false -> ZigbeeJoinOutcome.SEARCH_ENDED
            !expired -> ZigbeeJoinOutcome.CANCELLED // the look stopped early: router off or app stopping
            reading.pairing == true -> ZigbeeJoinOutcome.SEARCH_ENDED // its countdown ran out
            !lastReadOk -> ZigbeeJoinOutcome.UNOBSERVED // the log could not be read at the end of the wait
            reading.received -> ZigbeeJoinOutcome.NO_REPLY
            else -> ZigbeeJoinOutcome.NOT_RECEIVED
        }
        val received = if (anyRead) reading.received || reading.pairing != null else null
        val radio = radioDuring(capture)
        val closed = attempt.copy(
            outcome = outcome, received = received, countdown = reading.countdown, network = reading.network,
            radio = radio.radio,
        )
        if (!record(generation, closed)) return
        radio.lines.forEach { Log.i(TAG, "zigbee join: gateway output: $it") }
        Log.i(TAG, "zigbee join: ${outcome.wireValue} after ${clock.nowMs() - start}ms " +
            "received=${received ?: "unknown"} countdown=${reading.countdown ?: "-"} network=${reading.network ?: "-"} " +
            "radio=${radio.radio.wireValue}")
    }

    /**
     * What the radio did since the search was sent: the raw console output of the gateways that were writing
     * it then, read once and whole. No kept output at the send, or a read that fails, overflows or finds
     * another gateway, is [ZigbeeJoinRadio.NOT_CAPTURED].
     */
    private fun radioDuring(capture: Capture?): ZigbeeGatewayOutput.Reading {
        val window = capture?.let { root.runOutputIsolatedBounded(outputSince(it), WINDOW_MAX_BYTES, READ_TIMEOUT_MS) }
            ?: return ZigbeeGatewayOutput.Reading(ZigbeeJoinRadio.NOT_CAPTURED, emptyList())
        return ZigbeeGatewayOutput.read(window, capture.silentAtStart)
    }

    /**
     * The output at the send, as offsetsCommand prints it: its size, the gateways writing it (`pid,` each),
     * and whether it already showed a radio that never answered (1) or not (0).
     */
    internal data class Capture(val offset: Long, val gateways: String, val silentAtStart: Boolean) {
        companion object {
            private val LINE = Regex("""(\d+) ((?:\d+,)+) ([01])""")
            fun parse(line: String?): Capture? {
                val (size, gateways, silent) = line?.trim()?.let(LINE::matchEntire)?.destructured ?: return null
                return Capture(size.toLongOrNull() ?: return null, gateways, silent == "1")
            }
        }
    }

    /**
     * Stop the gateway, freeing the radio (and, on the buggy vendor guard, the CPU). NSPPT-managed:
     * `run_guard_process.sh stop`. Stock firmware's shell cannot always signal the gateway,
     * so both vendor layouts require confirmed helper containment.
     */
    fun disable(): Boolean = synchronized(actuator) {
        val layout = state()?.let { ZigbeeGatewayLayout.fromFiles(it.files) } ?: return@synchronized false
        disarmSupervision(layout) { true } && disable(layout)
    }

    private fun disable(layout: ZigbeeGatewayLayout): Boolean {
        val dir = dir ?: return false
        if (layout == ZigbeeGatewayLayout.UNKNOWN) return false
        endJoinLook()
        val stopped = when (layout) {
            ZigbeeGatewayLayout.MANAGED -> root.run("sh $dir/run_guard_process.sh stop")
            ZigbeeGatewayLayout.VENDOR_NATIVE,
            ZigbeeGatewayLayout.VENDOR_4X -> daemon.zigbeeContain() == "OK"
            ZigbeeGatewayLayout.UNKNOWN -> false
        }
        if (stopped) guardQuiescedByOff = false
        return stopped
    }

    /**
     * Remove the output an earlier build kept on flash, unless a process still writes there. An OFF leaves the
     * broker writing it, so the app's next start after a reboot, or the next gateway start, takes it away.
     */
    fun removeOldOutput() {
        if (dir != null) root.run(removeOldOutputCommand())
    }

    /**
     * Drive the gateway to [desiredOn], whoever started it. Vendor firmware boot-starts the gateway
     * independently, so persisting an explicit "off" means actively stopping it; "on" starts it if down.
     * Caller gates this on the user having EXPLICITLY configured the switch — we must never disable a
     * vendor-started gateway a user relies on just because our default is off. [requestJoin] is the
     * owner's explicit Request join; it never comes from a boot or switch reconcile.
     */
    fun reconcile(
        desiredOn: Boolean,
        requestJoin: Boolean = false,
        joinStillWanted: () -> Boolean = { true },
        current: () -> Boolean = { true },
    ): Boolean = synchronized(actuator) {
        if (!desiredOn && !current()) return@synchronized false
        // The vendor gateway cannot open the radio while a native router an earlier build left holds it.
        if (desiredOn) releaseNativeRouter()
        // An accepted join starts its record here, so a run that fails before the search never leaves the
        // previous attempt standing as if it were this one.
        val join = if (requestJoin && desiredOn) JoinRun(newJoin(), clock.wallMs()) else null
        if (desiredOn && supervisionOffInFlight && !settleSupervision(SupervisionCommand.OFF, current)) {
            return@synchronized false.also { join?.let { joinNotSent(it, "previous Zigbee shutdown did not settle") } }
        }
        val hadLease = !desiredOn && (leaseMayBeActive || supervisionOffInFlight)
        if (hadLease && !settleSupervision(SupervisionCommand.OFF, current)) return@synchronized false
        var state = state() ?: return@synchronized false.also { join?.let { joinNotSent(it, "the gateway state could not be read") } }
        var layout = ZigbeeGatewayLayout.fromFiles(state.files)
        if (layout == ZigbeeGatewayLayout.UNKNOWN || (!desiredOn && !current())) {
            return@synchronized false.also { join?.let { joinNotSent(it, "no gateway layout") } }
        }
        if (desiredOn) {
            var status: SupervisionState? = null
            if (dir == HELPER_ZIGBEE_DIRECTORY && layout.hasGuard()) {
                val initial = daemon.zigbeeSupervision(SupervisionCommand.STATUS)
                status = waitForCustodySettled(initial, current)
                if (status == SupervisionState.ERROR) {
                    return@synchronized false.also { join?.let { joinNotSent(it, "previous Zigbee shutdown did not settle") } }
                }
                // If native SHUT_DOWN finished between ZIGBEESTATE and STATUS, guard_process.sh may now be gone.
                if (initial == SupervisionState.ERROR ||
                    (state.guardRunning && (status == SupervisionState.UNSUPPORTED || status == SupervisionState.IDLE))
                ) {
                    state = state() ?: return@synchronized false.also { join?.let { joinNotSent(it, "the gateway state could not be read") } }
                    layout = ZigbeeGatewayLayout.fromFiles(state.files)
                    if (layout == ZigbeeGatewayLayout.UNKNOWN) {
                        return@synchronized false.also { join?.let { joinNotSent(it, "no gateway layout") } }
                    }
                }
            }
            return@synchronized enable(state, join, status, joinStillWanted)
        }
        endJoinLook()
        if (!hadLease && !disarmSupervision(layout, current)) return@synchronized false
        // The stock guard could have returned just before OFF acquired the native actuator.
        val stoppedState = if (!hadLease && layout.hasGuard()) state() ?: return@synchronized false else state
        if (!current()) return@synchronized false
        val stoppedLayout = ZigbeeGatewayLayout.fromFiles(stoppedState.files)
        // ZIGBEESTATE reports only gateway and guard, not mosquitto; after supervision OFF or on a
        // broker-bearing vendor layout, run idempotent containment so an orphan broker is never left on 1883.
        if (stoppedState.running || stoppedState.guardRunning || guardQuiescedByOff ||
            (hadLease && stoppedLayout != ZigbeeGatewayLayout.UNKNOWN) ||
            mayHaveOrphanBroker(stoppedLayout, stoppedState.files)
        ) {
            disable(stoppedLayout)
        } else {
            true
        }
    }

    internal fun contain(layout: ZigbeeGatewayLayout, current: () -> Boolean): ZigbeeContainmentResult = synchronized(actuator) {
        if (layout == ZigbeeGatewayLayout.UNKNOWN || !current() || !disarmSupervision(layout, current) || !current()) {
            return@synchronized ZigbeeContainmentResult.FAILED
        }
        endJoinLook()
        val result = when (layout) {
            ZigbeeGatewayLayout.VENDOR_NATIVE, ZigbeeGatewayLayout.VENDOR_4X -> when (daemon.zigbeeContain()) {
                "OK" -> ZigbeeContainmentResult.COMPLETE
                "PARTIAL" -> ZigbeeContainmentResult.PARTIAL
                else -> ZigbeeContainmentResult.FAILED
            }
            ZigbeeGatewayLayout.MANAGED -> {
                val liveLayout = state()?.let { ZigbeeGatewayLayout.fromFiles(it.files) }
                if (liveLayout == layout && current() && disable(layout) &&
                    state()?.let { !it.running && !it.guardRunning } == true
                ) {
                    ZigbeeContainmentResult.COMPLETE
                } else ZigbeeContainmentResult.FAILED
            }
            ZigbeeGatewayLayout.UNKNOWN -> ZigbeeContainmentResult.FAILED
        }
        if (result == ZigbeeContainmentResult.COMPLETE) guardQuiescedByOff = false
        result
    }

    /**
     * Stop a native EZSP router that an earlier build left running in the helper, so the vendor gateway can
     * open the radio again. This build never starts one. A vendor gateway holding the radio reads as busy and
     * is left alone; a helper that predates the native router is never asked, and a 1.20 helper, which cannot
     * say whether one runs, is asked to stop, which is harmless when none does.
     */
    fun releaseNativeRouter() {
        val running = when (val read = daemon.ezspStatusRead()) {
            is HelperEzspStatusRead.Read ->
                read.status.state == HelperEzspState.RUNNING || read.status.state == HelperEzspState.STARTING
            is HelperEzspStatusRead.Unavailable ->
                (read.reason as? HelperZigbeeStateRead.Reason.HelperTooOld)?.helperVersion?.startsWith("1.20.") == true
        }
        if (!running) return
        Log.i(TAG, "zigbee: stopping a native EZSP router an earlier build left running")
        if (!daemon.ezspStop()) Log.w(TAG, "zigbee: the helper did not confirm the native EZSP router stopped")
    }

    /** One accepted Request join: its generation and the wall time that is also its reqSequence. */
    private data class JoinRun(val generation: Long, val requestedAtMs: Long)

    private fun joinNotSent(join: JoinRun, why: String) {
        Log.w(TAG, "zigbee join: not sent, $why")
        record(join.generation, ZigbeeJoinAttempt(join.requestedAtMs, ZigbeeJoinOutcome.SEND_FAILED))
    }

    /** Publish a role switch to the local broker. Allowlist the role so an arbitrary string can never
     *  be interpolated into the shell command. */
    private fun setRole(role: String) {
        val r = when (role.lowercase()) {
            "coordinator" -> "Coordinator"
            "repeater" -> "Repeater"
            else -> return
        }
        val dir = dir ?: return
        root.run(publishCommand(dir, TOPIC_ROLE_SWITCH, "{\"role\":\"$r\"}"))
    }

    /** One message to the gateway's local broker. Topics and payloads are this file's constants only. */
    private fun publishCommand(dir: String, topic: String, payload: String): String =
        "export LD_LIBRARY_PATH=$dir; $dir/mosquitto_pub -h 127.0.0.1 -p 1883 -i hapaneld_zp " +
            "-t $topic -m '$payload'"

    /** The search in the vendor app's envelope; [sequence] is a number, so nothing else reaches the shell. */
    private fun searchCommand(dir: String, sequence: Long): String =
        "export LD_LIBRARY_PATH=$dir; $dir/mosquitto_pub -h 127.0.0.1 -p 1883 -i $CLIENT_PUBLISH -V 5 " +
            "-D publish user-property reqClientId $CLIENT_PUBLISH -D publish user-property reqSequence $sequence " +
            "-t $TOPIC_PAIR -m '$PAIR_START'"

    /** A retained message on [topic], or nothing; a timed-out read still exits 0 so its empty answer counts. */
    private fun retainedRead(dir: String, topic: String): String =
        "export LD_LIBRARY_PATH=$dir; $dir/mosquitto_sub -h 127.0.0.1 -p 1883 -i hapaneld_zw -t $topic -C 1 -W 1 " +
            "2>/dev/null; true"

    /**
     * The gateway's search lines logged since [offset]; a log that was rotated meanwhile is read whole. A
     * missing or unreadable log fails the read, so it can never pass for a log that holds no answer.
     */
    internal fun logSince(offset: Long, log: String = GATEWAY_LOG): String =
        "f=$log; [ -r \$f ] || exit 1; if [ \$(wc -c < \$f) -lt $offset ]; then cat \$f; else tail -c +${offset + 1} \$f; fi | " +
            "grep -E 'mqtt_(sub|pub) : topic: zigbee/system/(pair|pairing|paired|pair-information),' | tail -n 40; true"

    /**
     * run.sh with its output kept in memory, or without it when that cannot be set up. The file is on a tmpfs
     * of its own whose size limit is the bound: once it is full the gateway's writes fail until a search cuts
     * it. The tmpfs is mounted on a fresh directory only root can enter and detached as soon as the file is
     * open, so nothing else can reach it by path and the kernel frees it when the gateway and its broker end.
     */
    internal fun startCommand(dir: String, mountPoint: String = OUTPUT_MOUNT_POINT, oldDir: String = OLD_OUTPUT_DIR): String =
        "d=$mountPoint; f=\$d$GATEWAY_OUTPUT; clean() { umount -l \$d 2>/dev/null; rm -rf \$d; }; clean; rm -rf $oldDir; " +
            "if (umask 077; mkdir \$d && mount -t tmpfs -o size=$OUTPUT_LIMIT_BYTES,mode=700 tmpfs \$d && : > \$f) 2>/dev/null; " +
            "then { clean; sh $dir/run.sh; } >> \$f 2>&1; else clean; sh $dir/run.sh >/dev/null 2>&1; fi"

    internal fun removeOldOutputCommand(oldDir: String = OLD_OUTPUT_DIR): String =
        "[ ! -e $oldDir ] || ls -l /proc/[0-9]*/fd/1 2>/dev/null | grep -q -F -e '-> $oldDir/' || rm -rf $oldDir"

    /**
     * The raw output since the capture's offset, only while the gateways writing the file are still the ones
     * that wrote it at the send and it has not been cut below that offset; the exit status is tail's.
     */
    internal fun outputSince(
        capture: Capture,
        output: String = GATEWAY_OUTPUT,
        process: String = GATEWAY_PROCESS,
        oldOutput: String = OLD_OUTPUT,
    ): String =
        "${ours(output, process, oldOutput)} [ -n \"\$f\" ] && [ \"\$ids\" = '${capture.gateways}' ] && " +
            "[ \$(wc -c < \$f) -ge ${capture.offset} ] || exit 3; tail -c +${capture.offset + 1} \$f"

    companion object {
        private val ABSENT_OBSERVATION = ZigbeeObservation(
            probeSucceeded = true,
            present = false,
            layout = ZigbeeGatewayLayout.UNKNOWN,
            running = false,
            driver = null,
            role = null,
        )
        private val UNKNOWN_OBSERVATION = ABSENT_OBSERVATION.copy(probeSucceeded = false)
        private const val ROLE_REPEATER = "Repeater"
        private const val TOPIC_ROLE_SWITCH = "zigbee/system/network-role/switch"
        private const val TOPIC_PAIR = "zigbee/system/pair"
        private const val PAIR_START = "{\"pair\":true}"
        private const val TOPIC_AVAILABILITY = "zigbee/system/availability"
        private const val AVAILABILITY_ONLINE = "\"online\":true"
        internal const val CLIENT_PUBLISH = "hapaneld_zp"
        private const val TAG = "ha-paneld/zigbee"
        /** The 4.x gateway's own log (its retained `log/information` names this path). */
        internal const val GATEWAY_LOG = "/data/vendor/siliconlabs_host/zgateway.log"
        /** Where the memory file system for the gateway's output is mounted for the moment it takes to open the file. */
        private const val OUTPUT_MOUNT_POINT = "/dev/hapaneld-zgateway"
        /**
         * The 4.x gateway's console output, kept from the start this app makes: the path the kernel gives a file
         * whose file system is detached, so it is read and cut through the gateway's own `/proc/<pid>/fd/1`.
         */
        internal const val GATEWAY_OUTPUT = "/hapaneld-zgateway.txt"
        /**
         * Builds from 1.0.10 to the first 1.1.0 release candidates kept the output here, on flash. A gateway one of
         * them started still writes it, so a search still reads it. Drop both once updating straight from one of
         * them is no longer supported.
         */
        private const val OLD_OUTPUT_DIR = "/data/local/hapaneld-zgateway"
        private const val OLD_OUTPUT = "$OLD_OUTPUT_DIR/output.txt"
        /**
         * The log's size, then the output's [Capture], or `-` unless every running [process] writes its console
         * output to one such file: an output left from an earlier gateway proves nothing. The size is taken before the
         * search for the silent-radio line, so a line printed in between is in the window if the search missed it.
         * A too-large output is emptied and that line written back, since the gateway prints it only at start-up;
         * a grep that fails prints -1, which [Capture.parse] refuses.
         */
        internal fun offsetsCommand(
            output: String = GATEWAY_OUTPUT,
            process: String = GATEWAY_PROCESS,
            maxBytes: Long = OUTPUT_MAX_BYTES,
            oldOutput: String = OLD_OUTPUT,
        ): String =
            "{ wc -c < $GATEWAY_LOG; } 2>/dev/null || echo -; ${ours(output, process, oldOutput)} " +
                "if [ -n \"\$f\" ]; then o=\$(wc -c < \$f); grep -q -F '${ZigbeeGatewayOutput.DEAD}' \$f; d=\$?; " +
                "if [ \$o -gt $maxBytes ]; then : > \$f; [ \$d -ne 0 ] || echo '${ZigbeeGatewayOutput.DEAD}' >> \$f; o=\$(wc -c < \$f); fi; " +
                "echo \"\$o \$ids \$((1 - d))\"; else echo -; fi; true"

        /**
         * Sets `f` to the console output of [process] when it runs and every instance writes that one file, which
         * is [output] or [oldOutput], and `ids` to their pids; otherwise `f` is empty.
         */
        private fun ours(output: String, process: String, oldOutput: String) =
            "f=; ids=; for p in \$(pidof $process); do g=/proc/\$p/fd/1; f=\${f:-\$g}; ids=\"\$ids\$p,\"; " +
                "case \"\$(readlink \$g)\" in '$output'|'$oldOutput') [ \$g -ef \$f ];; *) false;; esac || { f=; break; }; done;"
        private const val GATEWAY_PROCESS = "zgateway"
        /** A started gateway answered in the same second; a starting one answers when it starts, which took
         *  5 to 9 s after zgateway's launch on working radios (19 starts on two 2.8.0 gateways). */
        internal const val REPLY_WAIT_MS = 15_000L
        internal const val REPLY_POLL_MS = 2_000L
        /** Without a countdown, Zigbee2MQTT's own permit join window (254 s) bounds the wait for `paired`. */
        internal const val SEARCH_WAIT_MS = 254_000L
        internal const val SEARCH_POLL_MS = 5_000L
        private const val READ_MAX_BYTES = 4_096L
        private const val LOG_MAX_BYTES = 16_384L
        /** The search window's raw output: a stock 4.x gateway and its broker wrote 921 bytes in a search's
         *  first 30 s (2026-12-15); past this cap the read fails and the search is not captured, never read in part. */
        private const val WINDOW_MAX_BYTES = 262_144L
        /**
         * The most memory the output can take, and the size past which a search cuts it first. A search then
         * always has room for more than the window it may read, so a full file never passes for a whole window.
         * A joined 2.8.0 gateway wrote 14 KB in its first 30 minutes (2026-12-15).
         */
        internal const val OUTPUT_LIMIT_BYTES = 2 * WINDOW_MAX_BYTES
        private const val OUTPUT_MAX_BYTES = WINDOW_MAX_BYTES / 2
        private const val READ_TIMEOUT_MS = 5_000L

        internal fun observation(state: HelperZigbeeState, role: String? = null): ZigbeeObservation {
            val layout = ZigbeeGatewayLayout.fromFiles(state.files)
            val driver = if (!state.present) null else when (layout) {
                ZigbeeGatewayLayout.MANAGED -> state.packageVersion?.let(::driverLabel) ?: "nspaneltools-managed"
                ZigbeeGatewayLayout.VENDOR_NATIVE -> "vendor-native"
                ZigbeeGatewayLayout.VENDOR_4X -> "vendor-native 4.x"
                ZigbeeGatewayLayout.UNKNOWN -> (state.files + if (state.running) setOf("running zgateway") else emptySet())
                    .sorted().joinToString(", ")
            }
            return ZigbeeObservation(true, state.present, layout, state.running, driver, role)
        }

        private fun driverLabel(version: String): String {
            val tail = version.substringAfter(':', version)
            val type = tail.substringBefore('-', tail)
            val release = tail.substringAfter('-', "")
            return if (release.isEmpty()) type else "$type $release"
        }
    }
}

/** Monotonic and wall time, and sleeping, for the join's bounded waits; tests advance it by hand. */
interface ZigbeeJoinClock {
    fun nowMs(): Long
    fun wallMs(): Long
    fun sleep(ms: Long)

    companion object {
        val SYSTEM = object : ZigbeeJoinClock {
            override fun nowMs() = System.nanoTime() / 1_000_000L
            override fun wallMs() = System.currentTimeMillis()
            override fun sleep(ms: Long) = Thread.sleep(ms)
        }
    }
}

/** One daemon thread, started on demand and gone when idle, for the join's answer wait. */
private val joinObserver = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
    Thread(r, "zigbee-join-observer").apply { isDaemon = true }
}

private fun observeOnBackground(task: Runnable) {
    runCatching { joinObserver.execute(task) }
}
