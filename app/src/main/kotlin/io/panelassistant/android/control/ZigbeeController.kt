package io.panelassistant.android.control

import android.util.Log
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.platform.HELPER_ZIGBEE_DIRECTORY
import io.panelassistant.android.platform.HelperEzspJoinState
import io.panelassistant.android.platform.HelperEzspState
import io.panelassistant.android.platform.HelperEzspStatus
import io.panelassistant.android.platform.HelperEzspStatusRead
import io.panelassistant.android.platform.ezspStatus
import io.panelassistant.android.platform.zigbeeContain
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.HelperClient
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One self-consistent, request-scoped view of the Zigbee radio. */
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
 * Vendor-independent, zero-flash native ASHv2/EZSP Zigbee router controller for Silicon Labs EFR32
 * panels (`/dev/ttyS5` via helper protocol 1.20+ `EZSP*` verbs).
 *
 * Replaces stock Sonoff `zgateway` and local `mosquitto` control directly:
 *   - Never launches vendor `zgateway`, `guard_process.sh`, `run.sh`, `mosquitto`, or scrapes logs.
 *   - Never touches an unconfigured vendor gateway or a third-party Termux bridge holding `/dev/ttyS5`.
 *   - On dual-capable panels ([DeviceProfile.zigbeeGatewayDir] != null, e.g. NSPanel Pro Gen 1), an
 *     explicit ON contains any boot-started vendor `zgateway` first so `/dev/ttyS5` is free before
 *     calling `EZSPSTART`; an explicit OFF calls `EZSPSTOP` and contains any running vendor gateway.
 */
class ZigbeeController(
    profile: DeviceProfile,
    private val root: RootShell = Su,
    private val daemon: Daemon = HelperClient,
    private val clock: ZigbeeJoinClock = ZigbeeJoinClock.SYSTEM,
    /** Runs the bounded wait for the native join result off the Zigbee worker so an OFF never queues behind it. */
    private val observeLater: (Runnable) -> Unit = ::observeOnBackground,
) {

    private val dir: String? = profile.zigbeeGatewayDir
    private val ezspMode: EzspSerialMode? = profile.ezspMode
    private val hasExternalVendorWatchdog: Boolean = profile.id == "nspanel-pro-gen2" || profile.id == "tpa10"
    private val isNspanelProGen1: Boolean = profile.id == "nspanel-pro"
    @Volatile private var watchdogQuiesced = false

    private fun hasTermuxWatchdog(vendor: HelperZigbeeState?): Boolean =
        hasExternalVendorWatchdog || (isNspanelProGen1 && vendor != null && vendor.files.isEmpty())

    /** The last explicit Request join, for the diagnostics line and the Radio page. */
    @Volatile var lastJoin: ZigbeeJoinAttempt? = null
        private set

    /** Each Request join's generation; only the newest one writes [lastJoin], checked and written under [joinLock]. */
    private val joinLock = Any()
    private var joinGeneration = 0L

    private fun newJoin(): Long = synchronized(joinLock) { ++joinGeneration }

    private fun isNewest(generation: Long): Boolean = synchronized(joinLock) { generation == joinGeneration }

    /**
     * An OFF or a containment stops the router, so it ends any open look for good: the generation moves on,
     * a later ON cannot revive that look, and a search or wait still open is closed here.
     */
    internal fun endJoinLook() = synchronized(joinLock) {
        joinGeneration++
        val open = lastJoin ?: return@synchronized
        lastJoin = when (open.outcome) {
            ZigbeeJoinOutcome.SEARCHING -> open.copy(outcome = ZigbeeJoinOutcome.SEARCH_ENDED)
            ZigbeeJoinOutcome.WAITING -> open.copy(outcome = ZigbeeJoinOutcome.UNOBSERVED)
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
    internal fun observe(includeRole: Boolean): ZigbeeObservation {
        val mode = ezspMode
        if (mode != null) {
            return when (val read = daemon.ezspStatusRead()) {
                is HelperEzspStatusRead.Read -> observeNative(read.status, includeRole)
                is HelperEzspStatusRead.Unavailable -> {
                    // On a retained/older helper (e.g. 1.20.0 before protocol 1.21) on a dual-capable panel,
                    // preserve full passive vendor observation (stopped or running) to match ZigbeeHealthMonitor.
                    if (dir == HELPER_ZIGBEE_DIRECTORY) {
                        val vendor = legacyStateRead()
                        if (vendor is HelperZigbeeStateRead.Read) {
                            return observation(vendor.state, if (includeRole && vendor.state.running) daemon.zigbeeRole() else null)
                        }
                    }
                    UNKNOWN_OBSERVATION.copy(unavailableReason = read.reason)
                }
            }
        }
        return when (val read = legacyStateRead()) {
            is HelperZigbeeStateRead.Unavailable -> UNKNOWN_OBSERVATION.copy(unavailableReason = read.reason)
            is HelperZigbeeStateRead.Read ->
                observation(read.state, if (includeRole && read.state.running) role() else null)
        }
    }

    /** Passive observation only: derives state and capability from `EZSPSTATUS` without opening `/dev/ttyS5`. */
    private fun observeNative(status: HelperEzspStatus, includeRole: Boolean): ZigbeeObservation {
        if (status.running) {
            return ZigbeeObservation(
                probeSucceeded = true,
                present = true,
                layout = ZigbeeGatewayLayout.NATIVE_EZSP,
                running = true,
                driver = nativeDriverLabel(status),
                role = if (includeRole) status.displayRole else null,
            )
        }
        // Unconfigured dual-capable panel: if stock vendor zgateway is running (passive EZSPSTATUS
        // may report stopped or busy while zgateway holds /dev/ttyS5), report it read-only.
        if ((status.state == HelperEzspState.STOPPED || status.state == HelperEzspState.BUSY) &&
            dir == HELPER_ZIGBEE_DIRECTORY
        ) {
            val vendor = (legacyStateRead() as? HelperZigbeeStateRead.Read)?.state
            if (vendor != null && vendor.running) {
                return observation(vendor, if (includeRole) daemon.zigbeeRole() else null)
            }
        }
        val present = status.isHardwarePresent
        return ZigbeeObservation(
            probeSucceeded = true,
            present = present,
            layout = ZigbeeGatewayLayout.NATIVE_EZSP,
            running = false,
            driver = if (present) nativeDriverLabel(status) else null,
            role = null,
        )
    }

    internal fun state(): HelperZigbeeState? = (legacyStateRead() as? HelperZigbeeStateRead.Read)?.state

    private fun legacyStateRead(): HelperZigbeeStateRead = when (dir) {
        null -> HelperZigbeeStateRead.Read(HelperZigbeeState(emptySet(), false, false, null))
        HELPER_ZIGBEE_DIRECTORY -> daemon.zigbeeStateRead()
        else -> HelperZigbeeStateRead.Unavailable()
    }

    /** Unreachable metadata cannot establish capability; a declared profile remains separately known. */
    fun present(): Boolean = observe(includeRole = false).let { it.probeSucceeded && it.present }

    /** Null is unavailable, and must never be reported or reconciled as a stopped router. */
    fun running(): Boolean? {
        if (ezspMode != null) {
            val status = daemon.ezspStatus()
            if (status == null) {
                return if (dir == HELPER_ZIGBEE_DIRECTORY) state()?.running else null
            }
            if (status.running) return true
            if (dir == HELPER_ZIGBEE_DIRECTORY) {
                val vendor = (legacyStateRead() as? HelperZigbeeStateRead.Read)?.state ?: return null
                if (vendor.running) return true
            }
            return false
        }
        return state()?.running
    }

    private fun HelperEzspStatus.runningInDesiredMode(mode: EzspSerialMode): Boolean =
        running && (mode == EzspSerialMode.AUTO || this.mode == mode.wireValue)

    /**
     * Read current native + vendor state off-lock and return a matcher against a desired ON/OFF.
     * Ensures a rebooted dual-capable panel whose stock `zgateway` boot-started still cuts over to
     * native EZSP when desired ON, switches a retained worker whose UART flow-control mode differs
     * from the active profile, and still contains the vendor gateway/guard when desired OFF
     * (including when a retained pre-1.21 helper is active). Returns null when neither native nor
     * legacy state can be read (never mistaken for OFF).
     */
    internal fun readDesiredMatcher(): ((Boolean) -> Boolean)? {
        val mode = ezspMode
        if (mode != null) {
            return when (val nativeRead = daemon.ezspStatusRead()) {
                is HelperEzspStatusRead.Read -> {
                    val status = nativeRead.status
                    val vendor = if (!status.running && dir == HELPER_ZIGBEE_DIRECTORY) {
                        (legacyStateRead() as? HelperZigbeeStateRead.Read)?.state ?: return null
                    } else {
                        null
                    }
                    val vendorActive = vendor != null && (vendor.running || vendor.guardRunning)
                    val busyHolder = status.state == HelperEzspState.BUSY
                    val needsWatchdogQuiesce = !watchdogQuiesced && hasTermuxWatchdog(vendor);
                    { want ->
                        if (want) status.runningInDesiredMode(mode)
                        else (!status.running && !vendorActive && !busyHolder && !needsWatchdogQuiesce)
                    }
                }
                is HelperEzspStatusRead.Unavailable -> {
                    val tooOld = nativeRead.reason as? HelperZigbeeStateRead.Reason.HelperTooOld ?: return null
                    // A retained 1.20.x helper can have an active native EZSP worker while vendor zgateway
                    // is stopped, and still accepts EZSPSTOP; never treat stopped vendor as native OFF.
                    if (!isPreEzspHelperVersion(tooOld.helperVersion)) return { false }
                    if (dir != HELPER_ZIGBEE_DIRECTORY) return null
                    val vendor = (legacyStateRead() as? HelperZigbeeStateRead.Read)?.state ?: return null
                    val vendorActive = vendor.running || vendor.guardRunning
                    { want -> if (want) false else !vendorActive }
                }
            }
        }
        val running = state()?.running ?: return null
        return { want -> want == running }
    }

    fun role(): String? {
        if (ezspMode != null) {
            val status = daemon.ezspStatus()
            if (status != null && status.running) return status.displayRole
        }
        return if (dir == HELPER_ZIGBEE_DIRECTORY) daemon.zigbeeRole() else null
    }

    /** Start the native zero-flash EZSP router (containing any running stock vendor gateway first). */
    fun enable(): Boolean = enable(join = null) { true }

    private fun enable(join: JoinRun?, joinStillWanted: () -> Boolean): Boolean {
        val mode = ezspMode ?: return false.also { join?.let { joinNotSent(it, "native EZSP mode is not declared") } }
        val current = daemon.ezspStatus()
        if (current == null) {
            join?.let { joinNotSent(it, "the helper did not answer EZSPSTATUS") }
            return false
        }
        if (!current.runningInDesiredMode(mode)) {
            var contained = false
            var vendorState: HelperZigbeeState? = null
            if (!current.running && dir == HELPER_ZIGBEE_DIRECTORY) {
                val vendorRead = legacyStateRead()
                if (vendorRead !is HelperZigbeeStateRead.Read) {
                    join?.let { joinNotSent(it, "the legacy gateway state could not be read") }
                    return false
                }
                vendorState = vendorRead.state
                if (vendorRead.state.running || vendorRead.state.guardRunning) {
                    if (!stopVendorGateway(vendorRead.state)) {
                        join?.let { joinNotSent(it, "the legacy vendor gateway could not be stopped") }
                        return false
                    }
                    contained = true
                }
            }
            val needsWatchdogQuiesce = !watchdogQuiesced && hasTermuxWatchdog(vendorState)
            if (!current.running && !contained && (current.state == HelperEzspState.BUSY || needsWatchdogQuiesce)) {
                if (daemon.zigbeeContain() != "OK") {
                    join?.let { joinNotSent(it, "the vendor gateway could not be stopped") }
                    return false
                }
                if (current.state == HelperEzspState.BUSY) {
                    val after = daemon.ezspStatus()
                    if (after == null || after.state == HelperEzspState.BUSY) {
                        join?.let { joinNotSent(it, after?.state?.wireValue ?: "the helper did not answer EZSPSTATUS") }
                        return false
                    }
                }
                watchdogQuiesced = true
            }
            val started = daemon.ezspStart(mode)
            if (started == null || !started.runningInDesiredMode(mode)) {
                val reason = started?.state?.wireValue ?: "the helper did not start the radio"
                join?.let { joinNotSent(it, reason) }
                return false
            }
            watchdogQuiesced = false
        }
        if (join != null) return nativeJoin(join, joinStillWanted)
        return true
    }

    private fun nativeJoin(join: JoinRun, stillWanted: () -> Boolean): Boolean {
        val (generation, requestedAt) = join
        if (!stillWanted()) {
            Log.i(TAG, "zigbee join: cancelled before EZSPJOIN (router off or app stopping)")
            record(generation, ZigbeeJoinAttempt(requestedAt, ZigbeeJoinOutcome.CANCELLED))
            return true
        }
        val reply = daemon.ezspJoin()
        if (reply == null || !reply.searching) {
            Log.w(TAG, "zigbee join: EZSPJOIN rejected (${reply?.state ?: "no helper reply"})")
            record(generation, ZigbeeJoinAttempt(requestedAt, ZigbeeJoinOutcome.SEND_FAILED, gatewayReady = false))
            return false
        }
        Log.i(TAG, "zigbee join: native EZSP search started (seq=${reply.seq})")
        val attempt = ZigbeeJoinAttempt(
            requestedAtMs = requestedAt,
            outcome = ZigbeeJoinOutcome.SEARCHING,
            gatewayReady = true,
            received = true,
        )
        if (!record(generation, attempt)) return true
        observeLater(Runnable { observeNativeJoin(attempt, generation, reply.seq, stillWanted) })
        return true
    }

    private fun observeNativeJoin(
        attempt: ZigbeeJoinAttempt,
        generation: Long,
        expectedSeq: Long,
        stillWanted: () -> Boolean,
    ) {
        val start = clock.nowMs()
        val deadline = start + NATIVE_JOIN_WAIT_MS
        var lastStatus: HelperEzspStatus? = null
        while (isNewest(generation) && stillWanted()) {
            val st = daemon.ezspStatus()
            if (!isNewest(generation) || !stillWanted()) break
            if (st != null) {
                lastStatus = st
                val driverExited = st.state == HelperEzspState.UNSUPPORTED_NCP ||
                    st.state == HelperEzspState.RADIO_UNRESPONSIVE ||
                    st.state == HelperEzspState.STOPPED ||
                    st.state == HelperEzspState.ERROR
                if (driverExited || st.joinSeq > expectedSeq) break
                if (st.joinSeq == expectedSeq && st.joinState in TERMINAL_JOIN_STATES) break
            }
            if (clock.nowMs() >= deadline) break
            clock.sleep(NATIVE_JOIN_POLL_MS)
        }
        val st = lastStatus
        val outcome = when {
            st == null -> ZigbeeJoinOutcome.UNOBSERVED
            st.joinSeq == expectedSeq && st.joinState == HelperEzspJoinState.JOINED -> ZigbeeJoinOutcome.JOINED
            (st.joinSeq == expectedSeq && (
                st.joinState == HelperEzspJoinState.NO_NETWORK ||
                    st.joinState == HelperEzspJoinState.UNSUPPORTED_NCP ||
                    st.joinState == HelperEzspJoinState.FAILED
                )) ||
                st.state == HelperEzspState.UNSUPPORTED_NCP ||
                st.state == HelperEzspState.RADIO_UNRESPONSIVE ||
                st.state == HelperEzspState.STOPPED ||
                st.state == HelperEzspState.ERROR -> ZigbeeJoinOutcome.SEARCH_ENDED
            else -> ZigbeeJoinOutcome.UNOBSERVED
        }
        val network = if (outcome == ZigbeeJoinOutcome.JOINED) st?.networkLabel else null
        val closed = attempt.copy(outcome = outcome, network = network)
        if (!record(generation, closed)) return
        Log.i(
            TAG,
            "zigbee join: ${outcome.wireValue} after ${clock.nowMs() - start}ms " +
                "seq=$expectedSeq ezsp_state=${st?.state?.wireValue ?: "-"} " +
                "ezsp_join=${st?.joinState?.wireValue ?: "-"}(seq=${st?.joinSeq ?: 0L}) " +
                "network=${network ?: "-"}",
        )
    }

    /** Stop the native EZSP router and any boot-started vendor gateway, freeing `/dev/ttyS5`. */
    fun disable(): Boolean {
        if (ezspMode == null && dir != HELPER_ZIGBEE_DIRECTORY) return false
        endJoinLook()
        var ok = true
        var nativeBusy = false
        if (ezspMode != null) {
            val nativeRead = daemon.ezspStatusRead()
            val predatesEzsp = nativeRead is HelperEzspStatusRead.Unavailable &&
                (nativeRead.reason as? HelperZigbeeStateRead.Reason.HelperTooOld)?.let {
                    isPreEzspHelperVersion(it.helperVersion)
                } == true
            if (nativeRead is HelperEzspStatusRead.Read && nativeRead.status.state == HelperEzspState.BUSY) {
                nativeBusy = true
            }
            if (!predatesEzsp) {
                ok = daemon.ezspStop()
            }
        }
        var contained = false
        var legacyVendor: HelperZigbeeState? = null
        if (dir == HELPER_ZIGBEE_DIRECTORY) {
            val vendor = (legacyStateRead() as? HelperZigbeeStateRead.Read)?.state ?: return false
            legacyVendor = vendor
            if (vendor.running || vendor.guardRunning) {
                ok = stopVendorGateway(vendor) && ok
                contained = true
            } else if (ezspMode == null && ZigbeeGatewayLayout.fromFiles(vendor.files) == ZigbeeGatewayLayout.UNKNOWN) {
                return false
            }
        }
        val needsWatchdogQuiesce = hasTermuxWatchdog(legacyVendor)
        if (!contained && (nativeBusy || needsWatchdogQuiesce)) {
            val containOk = daemon.zigbeeContain() == "OK"
            val released = containOk && (!nativeBusy || daemon.ezspStatus()?.let { it.state != HelperEzspState.BUSY } == true)
            ok = released && ok
            if (ok && needsWatchdogQuiesce) watchdogQuiesced = true
        }
        return ok
    }

    private fun stopVendorGateway(state: HelperZigbeeState): Boolean {
        if (dir != HELPER_ZIGBEE_DIRECTORY) return false
        return when (ZigbeeGatewayLayout.fromFiles(state.files)) {
            ZigbeeGatewayLayout.MANAGED,
            ZigbeeGatewayLayout.VENDOR_NATIVE,
            ZigbeeGatewayLayout.VENDOR_4X -> daemon.zigbeeContain() == "OK"
            ZigbeeGatewayLayout.NATIVE_EZSP,
            ZigbeeGatewayLayout.UNKNOWN -> false
        }
    }

    /**
     * Drive the Zigbee router to [desiredOn]. Caller gates this on the user having EXPLICITLY
     * configured the switch — we never stop a vendor-started gateway by default. [requestJoin] is
     * the owner's explicit Request join; it never comes from a boot or switch reconcile.
     */
    fun reconcile(desiredOn: Boolean, requestJoin: Boolean = false, joinStillWanted: () -> Boolean = { true }): Boolean {
        val join = if (requestJoin && desiredOn) JoinRun(newJoin(), clock.wallMs()) else null
        return if (desiredOn) {
            enable(join, joinStillWanted)
        } else {
            disable()
        }
    }

    /** One accepted Request join: its generation and wall timestamp. */
    private data class JoinRun(val generation: Long, val requestedAtMs: Long)

    private fun joinNotSent(join: JoinRun, why: String) {
        Log.w(TAG, "zigbee join: not sent, $why")
        record(join.generation, ZigbeeJoinAttempt(join.requestedAtMs, ZigbeeJoinOutcome.SEND_FAILED))
    }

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
        private val TERMINAL_JOIN_STATES = setOf(
            HelperEzspJoinState.JOINED,
            HelperEzspJoinState.NO_NETWORK,
            HelperEzspJoinState.UNSUPPORTED_NCP,
            HelperEzspJoinState.FAILED,
        )
        private const val TAG = "ha-paneld/zigbee"
        /** Bounded wait covering one helper scan + up to eight per-candidate join attempts. */
        internal const val NATIVE_JOIN_WAIT_MS = 120_000L
        internal const val NATIVE_JOIN_POLL_MS = 500L

        internal fun nativeDriverLabel(status: HelperEzspStatus): String {
            val base = if (status.ezspVersion > 0) "native-ezsp v${status.ezspVersion}" else "native-ezsp"
            return when (status.state) {
                HelperEzspState.BUSY,
                HelperEzspState.UNSUPPORTED_NCP,
                HelperEzspState.RADIO_UNRESPONSIVE,
                HelperEzspState.ERROR -> "$base (${status.state.wireValue})"
                else -> base
            }
        }

        internal fun observation(state: HelperZigbeeState, role: String? = null): ZigbeeObservation {
            val layout = ZigbeeGatewayLayout.fromFiles(state.files)
            val driver = if (!state.present) null else when (layout) {
                ZigbeeGatewayLayout.MANAGED -> state.packageVersion?.let(::driverLabel) ?: "nspaneltools-managed"
                ZigbeeGatewayLayout.VENDOR_NATIVE -> "vendor-native"
                ZigbeeGatewayLayout.VENDOR_4X -> "vendor-native 4.x"
                ZigbeeGatewayLayout.NATIVE_EZSP -> "native-ezsp"
                ZigbeeGatewayLayout.UNKNOWN -> (state.files + if (state.running) setOf("running zgateway") else emptySet())
                    .sorted().joinToString(", ")
            }
            return ZigbeeObservation(true, state.present, layout, state.running, driver, role)
        }

        private fun isPreEzspHelperVersion(version: String): Boolean {
            val parts = version.split('.')
            val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
            return major == 1 && minor < 20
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
