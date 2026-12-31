package io.panelassistant.android.control

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.panelassistant.android.setDashboardDebugging
import io.panelassistant.android.Config
import io.panelassistant.android.isValidPanelBootIdentity
import io.panelassistant.android.kernelBootIdentity
import io.panelassistant.android.panelBootIdentity
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HelperAdbState
import io.panelassistant.android.util.GuardDbMaintenance
import io.panelassistant.android.util.GuardDbMaintenanceProtocol
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.HelperReplacementBuild
import io.panelassistant.android.util.HelperReplacementProbe
import io.panelassistant.android.platform.RootRunOutcome
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.AccessDenialMemo
import io.panelassistant.android.util.DurableRecoveryMarker
import io.panelassistant.android.util.SystemProps
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Persistent network-adb control. Network adb (`adb tcpip 5555`) normally resets on reboot; setting
 * `persist.adb.tcp.port` is *supposed* to make it survive — but some panel firmwares strip that prop at
 * boot, so relying on the OS alone is unreliable. Instead ha-paneld records its own **intent** (the
 * switch) in [Config] and **re-asserts** adb-tcp at boot/reconnect ([reassert]) while the switch is on.
 *
 * Two states are distinguished for the UI: adb persisted BY ha-paneld vs adb merely **active** because
 * something else turned it on. On OFF, ha-paneld only tears adb down if it was the one that enabled it —
 * it never disables an adb port another mechanism started.
 *
 * ⚠️ Security: this leaves a standing adb port open on the LAN — opt-in and root-gated ([Su]). Toggling
 * restarts adbd, briefly dropping an existing adb-over-tcp connection (it re-establishes).
 */
class AdbController internal constructor(
    private val config: Config,
    private val disableMarker: NetworkAdbDisableTransitionMarker,
    // Production injects Su; a JVM test injects a fake root boundary.
    private val root: RootShell = Su,
    private val managedOff: () -> Boolean = { false },
    private val daemon: Daemon = HelperClient,
    private val directPropertyRead: (String) -> String? = ::readSystemPropertyDirect,
    private val directListenerRead: (String) -> String? = ::readTcpListenerInventoryDirect,
    private val monotonicMs: () -> Long = SystemClock::elapsedRealtime,
    private val waitMs: (Long) -> Boolean = ::waitForNetworkAdb,
    private val replacementProbe: (ReplacementBuilds) -> HelperReplacementProbe = {
        HelperClient.replacementProbe(it.successor, it.incumbent)
    },
    private val reconcileRetirement: (GuardDbMaintenanceProtocol.AppRetireTicket, String) -> Boolean =
        GuardDbMaintenance.client::fenceAppRetireTicket,
    private val helperOwnsAdb: () -> Boolean = ManagedNetworkAdb::ownsRuntime,
    private val bootIdentity: () -> String? = ::kernelBootIdentity,
) {
    constructor(context: Context, config: Config) : this(
        config = config,
        disableMarker = NetworkAdbDisableTransitionMarker(context.applicationContext.noBackupFilesDir.resolve(NETWORK_ADB_DISABLE_MARKER_FILE)),
        managedOff = { io.panelassistant.android.panelassistant.RootLocalAdbEndpoint().state()?.managedOff == true },
        bootIdentity = { panelBootIdentity(context.applicationContext) },
    )

    /** Root present — required to set the props and restart adbd. */
    fun available(): Boolean = root.available()

    /** ha-paneld's persist intent = the switch state. ha-paneld re-asserts adb-tcp at boot/reconnect
     *  while this is true, so it survives firmwares that drop `persist.adb.tcp.port`. */
    fun isPersisted(managed: Boolean = ManagedNetworkAdb.managed): Boolean = networkAdbPersisted(config, managed)

    private fun owned(): Boolean = networkAdbOwned(config)

    private fun clearOwnership(): Boolean = config.setNetworkAdbEnabled(false) && config.setAdbOpenedByHelper(false)

    /** Guard admission requires a settled durable OFF marker, no ownership, and live state
     * repeatedly proven inactive. Caller composes this under [RemoteDebugSecurityTransitionGate]. */
    internal fun remoteDebugOff(): Boolean = !owned() && disableMarker.isAbsentDurably() &&
        ((ManagedNetworkAdb.managed && managedOff()) || proveInactive())

    internal fun hasPendingDisable(): Boolean = disableMarker.isPending()

    /** App-readable positive observations remain authoritative; unknown reads use one fixed helper
     * observation on its admitted connection. Missing or refused helpers remain unknown. */
    fun activeState(): Boolean? = observeNetworkAdbActiveState(directPropertyRead, directListenerRead, daemon::adbState)

    /** Persisted intent reports the listener alone, rather than its own property writes. */
    fun listenerState(): Boolean? = networkAdbListenerActiveState(directListenerRead) { daemon.adbState()?.listener }

    // Released Guard incumbents may predate ADBSTATE, and Android may hide these tables from apps.
    private fun replacementListener(): Boolean? = listenerState() ?: networkAdbListenerActiveState({ path ->
        root.runOutputIsolatedBounded("cat $path", MAX_TCP_INVENTORY_BYTES.toLong(), 1_000L)
    })

    internal data class ReplacementBuilds(val successor: String, val incumbent: String)
    private enum class RetirementEvidence(val token: String) {
        REQUESTED("requested"),
        HOLD_RESPONSE("hold"),
        INSTALLED("installed"),
    }

    private data class ReplacementObservation(
        val builds: ReplacementBuilds,
        val listener: String,
        val evidence: RetirementEvidence?,
        val boot: String,
        val attempt: String?,
        val ticket: GuardDbMaintenanceProtocol.AppRetireTicket?,
    ) {
        fun canSettleOld(): Boolean = ticket != null || evidence == RetirementEvidence.REQUESTED ||
            evidence == RetirementEvidence.HOLD_RESPONSE

        fun encode(): String {
            val baseline = "$boot ${builds.successor} ${builds.incumbent} $listener"
            return if (attempt == null) baseline + (evidence?.let { " ${it.token}" } ?: "")
            else "$baseline ${evidence?.token ?: "pending"} $attempt" + (ticket?.let { " ${it.permit}" } ?: "")
        }
    }

    private fun replacementBootIdentity(): String? = bootIdentity()?.takeIf(::isValidPanelBootIdentity)

    private fun validUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private fun readReplacement(boot: String? = null): ReplacementObservation? {
        val fields = config.networkAdbReplacement?.split(' ') ?: return null
        if (fields.size !in 4..7 || (boot != null && fields[0] != boot) ||
            fields[3] !in setOf("closed", "owned", "external", "preserved")
        ) return null
        val attempt = fields.getOrNull(5)
        val ticket = fields.getOrNull(6)?.let { permit ->
            if (fields[3] != "preserved" || attempt == null ||
                !listOf(attempt, permit, fields[1], fields[2]).all(GuardDbMaintenanceProtocol::validSha256)
            ) return null
            GuardDbMaintenanceProtocol.AppRetireTicket(attempt, permit)
        }
        if (ticket == null && attempt != null && !validUuid(attempt)) return null
        if (fields[3] == "preserved" && attempt == null) return null
        val evidence = fields.getOrNull(4)?.takeUnless { it == "pending" && attempt != null }?.let { token ->
            RetirementEvidence.entries.firstOrNull { it.token == token } ?: return null
        }
        if (evidence == RetirementEvidence.HOLD_RESPONSE && fields[3] != "preserved") return null
        return ReplacementObservation(ReplacementBuilds(fields[1], fields[2]), fields[3], evidence, fields[0], attempt, ticket)
    }

    internal fun pendingReplacement(): ReplacementBuilds? {
        if (config.networkAdbReplacement == null) return null
        return replacementBootIdentity()?.let(::readReplacement)?.builds
    }

    internal fun replacementOwnershipPending(): Boolean {
        val observation = readReplacement() ?: return false
        return (observation.listener == "closed" || observation.listener == "owned") &&
            replacementBootIdentity() == observation.boot
    }

    /**
     * A released helper's retirement drain (v1.0.5 adb_recovery.c set_network(1)) changes nothing only when
     * init reports adbd running and an every-address 5555 listener appears in /proc/net/tcp, or in tcp6 after
     * a readable tcp with none; anything else restarts adbd with TCP on. This reads the same way, and also
     * refuses while this app holds a lease or an OFF transition is pending: an armed OFF marker, or an owner
     * OFF saved while this app still owns the port (a teardown interrupted before its marker armed).
     */
    internal fun releasedRetirementLeavesAdbAsIs(): Boolean = RemoteDebugSecurityTransitionGate.withLock {
        if (ManagedNetworkAdb.ownsRuntime() || disableMarker.isPending()) return@withLock false
        if (config.networkAdbExplicitOff && owned()) return@withLock false
        val adbd = root.runOutputIsolatedBounded("getprop init.svc.adbd", 64L, 1_000L)?.trim()
        if (adbd != "running") return@withLock false
        for (path in NETWORK_ADB_TCP_INVENTORIES) {
            val inventory = directListenerRead(path)
                ?: root.runOutputIsolatedBounded("cat $path", MAX_TCP_INVENTORY_BYTES.toLong(), 1_000L)
            when (parseTcpListenerInventory(inventory, wildcardOnly = true)) {
                true -> return@withLock true
                false -> continue
                null -> return@withLock false
            }
        }
        false
    }

    /**
     * Sends a released retirement only if [releasedRetirementLeavesAdbAsIs] still holds, and keeps every
     * ADB transition of this app (the owner's switch, a lease) waiting until [settled] reports the drain
     * done, so none can close the listener between this check and the drain.
     */
    internal fun <T> holdingReleasedRetirement(send: () -> T, settled: (T) -> Unit): T? =
        RemoteDebugSecurityTransitionGate.withLock {
            if (!releasedRetirementLeavesAdbAsIs()) return@withLock null
            send().also(settled)
        }

    internal fun beforeReplacement(
        builds: ReplacementBuilds,
        preservesAdb: Boolean = false,
        ticket: GuardDbMaintenanceProtocol.AppRetireTicket? = null,
    ): String? = RemoteDebugSecurityTransitionGate.withLock {
        val boot = replacementBootIdentity() ?: return@withLock null
        if (readReplacement(boot) != null) return@withLock null
        val state = when {
            preservesAdb || ticket != null -> "preserved"
            owned() -> "owned"
            else -> when (replacementListener()) {
                false -> "closed"
                true -> "external"
                null -> return@withLock null
            }
        }
        // RETIRE may outlive this process or time out locally. Keep the first observation until the
        // exact native outcome is known, and never attribute a new boot's listener to its predecessor.
        val attempt = ticket?.nonce ?: UUID.randomUUID().toString()
        val observation = ReplacementObservation(builds, state, null, boot, attempt, ticket)
        attempt.takeIf { config.recordNetworkAdbReplacement(observation.encode()) }
    }

    internal fun cancelReplacement(builds: ReplacementBuilds, attempt: String): Boolean = RemoteDebugSecurityTransitionGate.withLock {
        val boot = replacementBootIdentity() ?: return@withLock false
        val observation = readReplacement(boot) ?: return@withLock true
        observation.builds != builds || observation.attempt != attempt || observation.evidence != null ||
            config.recordNetworkAdbReplacement(null)
    }

    internal fun recordRetirementAcknowledgment(builds: ReplacementBuilds, attempt: String) =
        recordRetirementEvidence(builds, attempt, RetirementEvidence.REQUESTED)

    internal fun recordRetirementHold(builds: ReplacementBuilds, attempt: String) =
        recordRetirementEvidence(builds, attempt, RetirementEvidence.HOLD_RESPONSE)

    private fun recordRetirementEvidence(
        builds: ReplacementBuilds,
        attempt: String,
        evidence: RetirementEvidence,
    ) = RemoteDebugSecurityTransitionGate.withLock {
        val boot = replacementBootIdentity() ?: return@withLock
        val observation = readReplacement(boot) ?: return@withLock
        if (observation.builds != builds || observation.attempt != attempt || observation.evidence != null) return@withLock
        if (evidence == RetirementEvidence.HOLD_RESPONSE && observation.listener != "preserved") return@withLock
        if (!config.recordNetworkAdbReplacement(observation.copy(evidence = evidence).encode())) {
            Log.w("ha-paneld/adb", "Could not persist helper retirement response")
        }
    }

    // Either exact helper can settle while its listener remains unreadable.
    internal fun retryPendingReplacement() = settleReplacement(successor = null, probe = replacementProbe)

    internal fun settleReplacement(
        successor: String?,
        probe: (ReplacementBuilds) -> HelperReplacementProbe,
    ) {
        if (config.networkAdbReplacement == null || disableMarker.isPending()) return
        val boot = replacementBootIdentity() ?: return
        val observation = readReplacement(boot) ?: return
        val builds = observation.builds
        if (successor != null && builds.successor != successor) return
        var observed = probe(builds)
        if (observed == HelperReplacementProbe.Settled(HelperReplacementBuild.OLD)) {
            // Match the installer's consecutive OLD observations before acting on a rollback.
            if (!observation.canSettleOld() || !waitMs(HELPER_REPLACEMENT_SETTLEMENT_POLL_MS)) return
            observed = probe(builds)
        }
        if (observed !is HelperReplacementProbe.Settled) return
        settleReplacement(observation, incumbentSettled = observed.build == HelperReplacementBuild.OLD, checkDisableMarker = true)
    }

    internal fun settleReplacement(
        builds: ReplacementBuilds,
        incumbentSettled: Boolean = false,
        attempt: String? = null,
    ): Boolean {
        if (config.networkAdbReplacement == null) return true
        val boot = replacementBootIdentity() ?: return false
        val observation = readReplacement(boot) ?: return true
        if (observation.builds != builds || (attempt != null && observation.attempt != attempt)) return true
        return settleReplacement(observation, incumbentSettled)
    }

    private fun settleReplacement(
        observation: ReplacementObservation,
        incumbentSettled: Boolean,
        checkDisableMarker: Boolean = false,
    ): Boolean {
        val ticket = observation.ticket
        // Exact OLD snapshots alone cannot rule out a request still awaiting delivery. The native
        // incumbent must prove its replacement journal is empty and invalidate this exact ticket.
        if (incumbentSettled && ticket != null && !reconcileRetirement(ticket, observation.builds.incumbent)) return false
        return RemoteDebugSecurityTransitionGate.withLock {
            val current = readReplacement(observation.boot) ?: return@withLock true
            if (current != observation || (checkDisableMarker && disableMarker.isPending())) return@withLock false
            settleRecordedReplacement(observation, incumbentSettled)
        }
    }

    /** Requires the transition gate and an exact, current observation. */
    private fun settleRecordedReplacement(observation: ReplacementObservation, incumbentSettled: Boolean): Boolean {
        val (_, state, evidence) = observation
        if (incumbentSettled && evidence == RetirementEvidence.INSTALLED) return false
        if (state == "preserved") {
            // The safe handoff cannot actuate ADB. A lost reply with exact OLD could still be
            // awaiting delivery. A received HOLD can settle once OLD proves both journals absent.
            return (!incumbentSettled || observation.canSettleOld()) &&
                config.recordNetworkAdbReplacement(null)
        }
        if (state == "external") return config.recordNetworkAdbReplacement(null)
        if (incumbentSettled && evidence == null) {
            // A released incumbent can roll back after a lost reply. Its settled status is also
            // compatible with no submission and an independent firmware listener. Keep the record
            // unless a fresh observation proves that no listener remains to attribute.
            return replacementListener() == false && config.recordNetworkAdbReplacement(null)
        }
        val ownerOff = config.networkAdbExplicitOff
        if (!ownerOff && (state == "owned" || config.networkAdbEnabled)) {
            return config.recordNetworkAdbReplacement(null)
        }
        // Save confirmed installation before a potentially unreadable listener observation so an
        // incumbent probe can never stand in for this successor after process restart.
        if (!incumbentSettled && evidence != RetirementEvidence.INSTALLED &&
            !config.recordNetworkAdbReplacement(observation.copy(evidence = RetirementEvidence.INSTALLED).encode())
        ) return false
        // An initially app-owned listener may have been closed by OFF after this snapshot.
        val listener = replacementListener()
        if (listener == false) return config.recordNetworkAdbReplacement(null)
        if (listener != true) return false
        val recordedOutcome = if (!ownerOff) config.setAdbOpenedByHelper(true)
        else RemoteDebugSecurityTransitionGate.mutate {
            // The old runtime's ManagedNetworkAdb state may still refer to the retired helper.
            // The normal durable OFF marker keeps an interrupted teardown eligible for recovery.
            if (disableMarker.arm()) {
                if (!completeDisableTransition()) Log.w("ha-paneld/adb", "Network ADB disable remains unsettled after helper replacement")
                true
            } else {
                Log.w("ha-paneld/adb", "Could not persist Network ADB disable after helper replacement")
                false
            }
        }
        return recordedOutcome && config.recordNetworkAdbReplacement(null)
    }

    fun isActive(): Boolean = activeState() == true

    /** Every settled sample acquires fresh helper observations; no management cache can prove OFF. */
    fun proveInactive(): Boolean = proveSettledNetworkAdbInactive(
        sample = ::activeState,
        monotonicMs = monotonicMs,
        waitMs = waitMs,
    )

    /**
     * Enable/disable ha-paneld-persistent network adb and apply it now (restarting adbd). ON records the
     * intent + brings adb up. OFF clears the intent, and only tears adb down if ha-paneld was the one
     * persisting it — an adb port another mechanism opened is left running.
     */
    internal fun set(on: Boolean, recordOwnerOff: Boolean = false): ControlApplyOutcome = RemoteDebugSecurityTransitionGate.mutate {
        if (on) {
            // A held lease is given back before this, outside the gate (openForNetworkAdbOn); one that still
            // holds would close ADB again at its next renewal.
            if (ManagedNetworkAdb.ownsRuntime()) return@mutate ControlApplyOutcome.FAILED
            // A marker is a durable OFF instruction, including when its contents are corrupt. Never
            // convert an interrupted teardown into TCP enablement merely because config ownership is
            // still true from the pre-teardown state.
            if (disableMarker.isPending()) return@mutate ControlApplyOutcome.FAILED
            // Without root the app cannot open the port, so recording the intent would leave a switch
            // that reads ON over a port the app never owned (and, before OFF learned the same rule, one
            // it could not turn off). Only a root process that could not even start is a missing path; a
            // root manager that said no can say yes later.
            when (root.runClassified("true")) {
                RootRunOutcome.NO_LAUNCH -> return@mutate ControlApplyOutcome.UNAVAILABLE
                RootRunOutcome.RAN_FAILED -> return@mutate ControlApplyOutcome.FAILED
                RootRunOutcome.RAN_OK -> Unit
            }
            // Persist ownership of an external listener that the owner takes over during RETIRE.
            val replacement = readReplacement()?.takeIf { it.listener == "external" }?.copy(listener = "owned")?.encode()
            if (!config.setNetworkAdbEnabled(true, replacement)) return@mutate ControlApplyOutcome.FAILED
            return@mutate if (apply()) ControlApplyOutcome.APPLIED else ControlApplyOutcome.FAILED
        }
        if (recordOwnerOff && !config.setNetworkAdbExplicitOff(true)) return@mutate ControlApplyOutcome.FAILED
        if (ManagedNetworkAdb.ownsRuntime()) {
            closeWebViewDebugging()
            return@mutate if (config.setNetworkAdbEnabled(false)) ControlApplyOutcome.APPLIED else ControlApplyOutcome.FAILED
        }
        // This switch is also the explicit admission control for the built-in renderer's DevTools
        // socket. Closing the global WebView debugging surface before the potentially slow root teardown
        // prevents a previously-created WebView from remaining debuggable until its next rebuild.
        closeWebViewDebugging()
        if (completeDisableTransition()) ControlApplyOutcome.APPLIED else ControlApplyOutcome.FAILED
    }

    /**
     * Boot/reconnect re-assert: if ha-paneld is persisting network adb but nothing listens on its port (a
     * firmware that stripped or overrode the prop at boot, or adbd restarted without TCP), bring it back.
     * No-op while it listens, when the listener cannot be read (re-asserting restarts adbd and would drop
     * live sessions), when intent is off, or without root.
     */
    fun reassert() {
        retryPendingReplacement()
        // The first su check after a cold start can take seconds. When the plain re-assert path needs it,
        // it is read with the gate released and everything is decided again under the gate from fresh
        // state, so other remote-debug transitions never wait behind it. Interrupted-OFF recovery keeps
        // its check inside the gate: closing debugging, checking root and tearing down stay one section.
        var rootRead: Boolean? = null
        while (true) {
            val decided = RemoteDebugSecurityTransitionGate.withLock {
                if (!disableMarker.isPending() && !helperOwnsAdb() && rootRead == null) return@withLock false
                reassertLocked(rootRead)
            }
            if (decided) return
            rootRead = available()
        }
    }

    /** False when the plain path needs a root read it does not have: the helper gave ADB back after the
     *  first look. The caller reads root with the gate released and decides again. */
    private fun reassertLocked(rootRead: Boolean?): Boolean =
        RemoteDebugSecurityTransitionGate.mutate {
            if (disableMarker.isPending()) {
                // Startup/reconnect recovery always gives an interrupted OFF transition priority over the
                // stale pre-transition ownership bit. The marker remains armed if root or verification is
                // unavailable, so a later reconnect retries instead of enabling TCP.
                closeWebViewDebugging()
                if (available()) completeDisableTransition()
                return@mutate true
            }
            if (helperOwnsAdb()) return@mutate true
            val persisted = config.networkAdbEnabled
            val rootAvailable = rootRead ?: return@mutate false
            if (shouldReassertNetworkAdb(
                    persisted = persisted,
                    disablePending = false,
                    rootAvailable = rootAvailable,
                    listening = if (persisted && rootAvailable) listenerState() else null,
                )
            ) apply()
            true
        }

    /**
     * WebView refuses the debugging toggle off its UI thread ("Toggling of Web Contents Debugging must
     * be done on the UI thread"), and OFF arrives on the command-dispatch thread, so the call threw and
     * the transition never ran. Run it on the main thread and wait briefly; the transition goes on
     * either way, and the renderer reads the setting again on its next rebuild.
     */
    private fun closeWebViewDebugging() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            setDashboardDebugging(false)
            return
        }
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            runCatching { setDashboardDebugging(false) }
            done.countDown()
        }
        done.await(WEBVIEW_DEBUG_TOGGLE_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun completeDisableTransition(): Boolean = completeNetworkAdbDisableTransition(
        owned = ::owned,
        rootAvailable = ::available,
        disablePending = disableMarker::isPending,
        armDisable = disableMarker::arm,
        teardown = { root.run(networkAdbDisableCommand()) },
        inactiveReadback = ::proveInactive,
        clearOwnership = ::clearOwnership,
        clearDisable = disableMarker::clear,
    )

    private fun apply(): Boolean =
        root.run(networkAdbEnableCommand())

    /** UI status — ha-paneld-persisted vs merely externally-active vs off. */
    fun statusText(): String {
        val active = activeState()
        return when {
            ManagedNetworkAdb.managed -> when {
                config.adbKeepOff -> "off (Keep ADB off)"
                else -> "off (held; the Network ADB switch opens it)"
            }
            ManagedNetworkAdb.recoveryHold && ManagedNetworkAdb.panelAssistantHold -> "active (recovery)"
            disableMarker.isPending() -> "disabling (recovery pending)"
            config.networkAdbEnabled -> "persistent (Panel Assistant)"
            config.adbOpenedByHelper -> "open (Panel Assistant's helper reopened it)"
            active == true && replacementOwnershipPending() -> "active (helper replacement attribution pending)"
            active == true -> "active (external — not Panel Assistant)"
            active == null -> "unknown"
            else -> "off"
        }
    }

    companion object {
        internal const val PORT = "5555"
        private const val WEBVIEW_DEBUG_TOGGLE_WAIT_MS = 1_000L

        /** DB-free successor proof: the durable OFF transition is absent and all fixed Android
         * property plus IPv4/IPv6 listener observations remain inactive across restart settling. */
        internal fun proveMaintenanceRemoteDebugOff(
            context: Context,
            daemon: Daemon = HelperClient,
            directPropertyRead: (String) -> String? = ::readSystemPropertyDirect,
            directListenerRead: (String) -> String? = ::readTcpListenerInventoryDirect,
            managedOff: () -> Boolean = {
                io.panelassistant.android.panelassistant.RootLocalAdbEndpoint().state()
                    ?.managedOff == true
            },
            monotonicMs: () -> Long = SystemClock::elapsedRealtime,
            waitMs: (Long) -> Boolean = ::waitForNetworkAdb,
        ): Boolean {
            val marker = NetworkAdbDisableTransitionMarker(
                context.applicationContext.noBackupFilesDir.resolve(NETWORK_ADB_DISABLE_MARKER_FILE),
            )
            if (!marker.isAbsentDurably()) return false
            if (managedOff()) return true
            return proveSettledNetworkAdbInactive(
                sample = { observeNetworkAdbActiveState(directPropertyRead, directListenerRead, daemon::adbState) },
                monotonicMs = monotonicMs,
                waitMs = waitMs,
            )
        }
    }
}

/** One process-wide lock serializes remote-debug proof and authority changes. Callers that
 * compose CdpRelay state, ADB state, or an ARM sentinel must hold this gate for
 * the complete proof-and-commit sequence. JVM monitors are reentrant, so gated compositions may call the
 * AdbController methods above without changing lock order. */
internal object RemoteDebugSecurityTransitionGate {
    private val lock = Any()
    private var epoch = 0L
    private var authorityStore: RemoteDebugSecurityAuthorityStore? = null

    fun install(noBackupFilesDir: File) = synchronized(lock) {
        authorityStore = RemoteDebugSecurityAuthorityStore(noBackupFilesDir)
        epoch = ((authorityStore?.load() as? RemoteDebugSecurityAuthorityLoad.Valid)?.authority?.epoch) ?: 0L
    }

    fun <T> withLock(action: () -> T): T = synchronized(lock, action)

    fun authorityEpoch(): Long = synchronized(lock) { epoch }

    fun debugOffAuthorityEpoch(): Long? = synchronized(lock) {
        val authority = (authorityStore?.load() as? RemoteDebugSecurityAuthorityLoad.Valid)?.authority
        authority?.epoch?.takeIf { authority.state == RemoteDebugSecurityState.HARDENED && it == epoch }
    }

    fun sealDebugOff(): Boolean = synchronized(lock) {
        val store = authorityStore ?: return@synchronized false
        store.publishHardened(epoch) && debugOffAuthorityEpoch() == epoch
    }

    /** Guard may establish authority only with fresh, passive proof that both debug routes are off. */
    fun establishDebugOffAuthority(
        relayAbsent: () -> Boolean,
        remoteDebugOff: () -> Boolean,
        publish: (() -> Boolean) -> Boolean = { it() },
    ): Long? = synchronized(lock) {
        val store = authorityStore ?: return@synchronized null
        val existing = debugOffAuthorityEpoch()
        if (!relayAbsent() || !remoteDebugOff() || !relayAbsent()) return@synchronized null
        if (existing != null) return@synchronized existing.takeIf { debugOffAuthorityEpoch() == it }
        val sealed = publish {
            val transition = store.publishTransition() ?: return@publish false
            epoch = transition.epoch
            sealDebugOff()
        }
        epoch.takeIf { sealed }
    }

    fun <T> mutate(action: () -> T): T = synchronized(lock) {
        val store = authorityStore
        if (store != null) {
            val transition = store.publishTransition()
                ?: throw IllegalStateException("remote-debug security transition was not durable")
            epoch = transition.epoch
        } else {
            epoch = if (epoch == Long.MAX_VALUE) 1L else epoch + 1L
        }
        action()
    }

    fun <T> withEpoch(expected: Long, action: () -> T): RemoteDebugAuthorityResult<T> = synchronized(lock) {
        if (epoch != expected) RemoteDebugAuthorityResult.Changed
        else RemoteDebugAuthorityResult.Value(action())
    }
}

internal sealed interface RemoteDebugAuthorityResult<out T> {
    data object Changed : RemoteDebugAuthorityResult<Nothing>
    data class Value<T>(val value: T) : RemoteDebugAuthorityResult<T>
}

/** A regular marker with unexpected contents is still pending. A directory, symlink, unreadable entry,
 * or any other corruption also fails closed and is preserved until the OFF proof reaches final cleanup. */
internal class NetworkAdbDisableTransitionMarker(private val file: File) {
    private val durable = DurableRecoveryMarker(file)
    private val path = file.toPath()
    private val parent = requireNotNull(file.parentFile).toPath()

    fun isPending(): Boolean = !Files.notExists(path, LinkOption.NOFOLLOW_LINKS)

    fun arm(): Boolean {
        if (!isPending() || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return durable.arm()
        // A corrupt entry still carries the fail-closed OFF meaning. It survived long enough to be
        // observed, and syncing its parent makes that directory entry durable before teardown resumes.
        return runCatching { syncParent(); true }.getOrDefault(false)
    }

    fun clear(): Boolean {
        if (!isPending()) return true
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return durable.clear()
        // Delete the corrupt entry itself (including a symlink), never a target. A non-empty directory
        // refuses deletion and therefore remains a fail-closed recovery instruction.
        return runCatching {
            if (!Files.deleteIfExists(path)) return@runCatching true
            syncParent()
            !isPending()
        }.getOrDefault(false)
    }

    /** Directory fsync makes a prior unlink authoritative even when its original clear call died or
     * reported failure after removing the entry. Guard admission requires this stronger absence. */
    fun isAbsentDurably(): Boolean {
        if (isPending()) return false
        return runCatching {
            syncParent()
            !isPending()
        }.getOrDefault(false)
    }

    private fun syncParent() {
        FileChannel.open(parent, StandardOpenOption.READ).use { it.force(true) }
    }
}

/** A marker-backed OFF transition is a write-ahead state machine. Each false return retains either the
 * durable marker or the already-safe ownership=false state, so the next process can repeat the work. */
internal fun completeNetworkAdbDisableTransition(
    owned: () -> Boolean,
    rootAvailable: () -> Boolean = { true },
    disablePending: () -> Boolean,
    armDisable: () -> Boolean,
    teardown: () -> Boolean,
    inactiveReadback: () -> Boolean,
    clearOwnership: () -> Boolean,
    clearDisable: () -> Boolean,
): Boolean {
    if (!owned() && !disablePending()) return true // externally-active adb — don't kill it
    if (!rootAvailable()) {
        // Without root OFF cannot tear anything down, but it can still stop the app persisting the port.
        // A port proven closed owes nothing, so intent and any old marker both go. A live listener may
        // be one the app opened before it lost root, so the durable OFF marker stays armed and the next
        // reassert with root finishes the teardown; ownership is cleared either way so the switch reads
        // OFF, and the caller's success means the intent is off, not that the port is closed.
        val closed = inactiveReadback()
        if (!closed && !armDisable()) return false
        if (!clearOwnership() || owned()) return false
        if (!closed) return true
        if (disablePending() && !clearDisable()) return false
        return !disablePending()
    }
    if (!armDisable()) return false
    if (!teardown()) return false
    if (!inactiveReadback()) return false
    // The SQLite-backed ownership write has durable visibility before marker removal. A cut after this
    // commit is safe: marker recovery ignores false ownership and repeats OFF rather than enabling TCP.
    if (!clearOwnership() || owned()) return false
    if (!clearDisable()) return false
    return !disablePending()
}

/**
 * The first step of every Network ADB ON, whatever its door (the settings page, Home Assistant's switch, a
 * restore), straight before it is applied: the owner's switch always works, so an ON switches Keep ADB off
 * off and has the helper's lease give ADB back now. True when nothing holds ADB off afterwards.
 * It runs in the owner's turn (ManagedNetworkAdb.turn), blocks briefly
 * on the helper and must not hold the transition gate.
 */
internal fun openForNetworkAdbOn(config: Config): Boolean {
    val keptOff = config.adbKeepOff
    val wasOwn = config.adbKeepOffOwn
    if (keptOff) {
        if (!config.setAdbKeepOff(false)) return false
    } else if (!config.claimAdbKeepOffOff()) {
        // Already Off here, but an All panels On not yet reconciled would close ADB again: this Off is the panel's own.
        return false
    }
    if (ManagedNetworkAdb.releaseForOwner()) return true
    // Refused: the lease still holds, so Keep ADB off goes back as it was and nothing ends the lease later.
    if (keptOff || config.adbKeepOffOwn != wasOwn) config.revertAdbKeepOff(keptOff, wasOwn)
    return false
}

/** Set just before this app asks its root helper to reopen ADB, under the same gate, so an owner's OFF that runs
 *  after the reopen finds the port this app's own and closes it; cleared when that reopen failed or a lease has
 *  closed ADB again. */
/** ADB this app keeps open: the owner's Network ADB intent, or a port this app's helper reopened. */
internal fun networkAdbOwned(config: Config): Boolean = config.networkAdbEnabled || config.adbOpenedByHelper

/** The Network ADB switch's state under one sample of the lease ([managed]): ADB this app keeps open, unless the
 *  lease holds it closed. [AdbController.isPersisted]; the Configure reads pass the lease sample they report. */
internal fun networkAdbPersisted(config: Config, managed: Boolean): Boolean = networkAdbOwned(config) && !managed

internal fun adbOpenedByHelper(config: Config, open: Boolean) {
    config.setAdbOpenedByHelper(open)
}

/**
 * The settings page's door for Keep ADB off OFF, straight before it is applied: the lease gives ADB back in the
 * owner's turn, or the OFF is refused there, so nothing is queued to end a lease later. The page's Network ADB ON
 * is not a door: it is Home Assistant's own live command (pressNetworkAdbOn). Every other request passes.
 */
internal fun liveOwnerDoor(config: Config, key: String, value: String): Boolean =
    if (key == "adb_keep_off" && value == "false") {
        ManagedNetworkAdb.turn(refuseIfLate = true, waiting = false) { openForKeepAdbOffOff(config) }
    } else {
        true
    }

/**
 * The settings page's Keep ADB off OFF, straight before it is applied: the lease gives ADB back now, or the OFF
 * is refused there and never queued. True when nothing holds ADB off afterwards. Blocks briefly on the helper;
 * must not hold the transition gate.
 */
internal fun openForKeepAdbOffOff(config: Config): Boolean {
    if (!ManagedNetworkAdb.managed) return true
    val wasOwn = config.adbKeepOffOwn
    if (!config.setAdbKeepOff(false)) return false
    if (ManagedNetworkAdb.releaseForOwner()) {
        // An explicit successful give-back supersedes a previous switch OFF.
        if (!config.setNetworkAdbExplicitOff(false)) Log.w("ha-paneld/adb", "Could not record the owner's ADB give-back")
        return true
    }
    config.revertAdbKeepOff(true, wasOwn)
    return false
}

/** Android's USB debugging setting says nothing about adbd while the Keep ADB off lease keeps it stopped. */
internal fun usbDebuggingDiagnostic(setting: String, managed: Boolean = ManagedNetworkAdb.managed): String =
    if (managed) "$setting in Android settings; ADB is stopped (Keep ADB off)" else setting

/** The diagnostics line. A persisted intent states whether adbd listens, so it never claims a port
 *  that a firmware or an adbd restart has closed. While the owner's Keep ADB off lease holds, adbd is
 *  stopped whatever the saved intent or Android's own USB debugging setting says. */
internal fun networkAdbDiagnostic(
    persisted: Boolean,
    active: Boolean?,
    managed: Boolean = false,
    replacementOwnershipPending: Boolean = false,
): String = when {
    managed -> "off (Keep ADB off; the Network ADB switch opens it)"
    persisted && active == true -> "persistent (5555) · listening"
    persisted && active == false -> "persistent (5555) · NOT listening; Panel Assistant re-asserts it when it next starts"
    persisted -> "persistent (5555) · listener unreadable"
    active == true && replacementOwnershipPending -> "active (5555) · helper replacement attribution pending"
    active == true -> "active (5555) · external — not persisted by Panel Assistant"
    active == null -> "unknown"
    else -> "off"
}

internal fun shouldReassertNetworkAdb(
    persisted: Boolean,
    disablePending: Boolean,
    rootAvailable: Boolean,
    listening: Boolean?,
): Boolean = persisted && !disablePending && rootAvailable && listening == false

/** A helper aggregate is read lazily once per observation and shared by both fixed read groups. */
internal fun observeNetworkAdbActiveState(
    directPropertyRead: (String) -> String?,
    directListenerRead: (String) -> String?,
    helperRead: () -> HelperAdbState?,
): Boolean? {
    val directProperties = networkAdbActiveState(directPropertyRead)
    val directListener = networkAdbListenerActiveState(directListenerRead)
    if (directProperties == true || directListener == true) return true
    val helper by lazy(helperRead)
    return remoteAdbActiveState(
        directProperties ?: helper?.properties,
        directListener ?: helper?.listener,
    )
}

/** Direct empty properties may be hidden by SELinux, so only the helper can confirm their absence. */
internal fun networkAdbActiveState(
    directRead: (String) -> String?,
    helperRead: () -> Boolean? = { null },
): Boolean? {
    val states = NETWORK_ADB_PROPERTIES.map { it.parse(directRead(it.name)) }
    if (states.any { it == true }) return true
    return if (states.all { it == false }) false else helperRead()
}

/** Properties describe adbd's requested transports; the kernel socket tables prove that the classic
 *  listener they are meant to control has actually disappeared. Either positive wins. Guard maintenance
 *  receives false only when both independent observations are authoritatively inactive. */
internal fun remoteAdbActiveState(propertyState: Boolean?, listenerState: Boolean?): Boolean? = when {
    propertyState == true || listenerState == true -> true
    propertyState == false && listenerState == false -> false
    else -> null
}

/**
 * Require a complete inactive property+listener observation to remain unchanged across adbd's
 * restart-stabilization window. The first sample is delayed, then at least five complete samples span
 * two more seconds. Any active/unknown sample, interrupted wait, backwards/stalled clock or deadline
 * expiry fails closed; there is no transient-zero success window for vendor init to republish into.
 */
internal fun proveSettledNetworkAdbInactive(
    sample: () -> Boolean?,
    monotonicMs: () -> Long,
    waitMs: (Long) -> Boolean,
    initialSettleMs: Long = NETWORK_ADB_INITIAL_SETTLE_MS,
    sampleIntervalMs: Long = NETWORK_ADB_SAMPLE_INTERVAL_MS,
    requiredStableMs: Long = NETWORK_ADB_REQUIRED_STABLE_MS,
    deadlineMs: Long = NETWORK_ADB_SETTLE_DEADLINE_MS,
): Boolean {
    require(initialSettleMs >= 0L && sampleIntervalMs > 0L && requiredStableMs >= 0L)
    require(deadlineMs >= initialSettleMs + requiredStableMs)
    val started = monotonicMs()
    if (!waitMs(initialSettleMs)) return false
    var sampledAt = monotonicMs()
    if (sampledAt < started || sampledAt - started > deadlineMs) return false
    val firstInactiveAt = sampledAt
    var samples = 0
    while (true) {
        if (sample() != false) return false
        samples++
        sampledAt = monotonicMs()
        if (sampledAt < firstInactiveAt || sampledAt - started > deadlineMs) return false
        if (samples >= MIN_SETTLED_INACTIVE_SAMPLES && sampledAt - firstInactiveAt >= requiredStableMs) return true
        val remaining = deadlineMs - (sampledAt - started)
        if (remaining <= 0L) return false
        val delay = minOf(sampleIntervalMs, remaining)
        if (!waitMs(delay)) return false
        val afterWait = monotonicMs()
        if (afterWait <= sampledAt) return false
    }
}

/** Read both IPv4 and IPv6 kernel TCP inventories. A missing, truncated or malformed inventory is
 *  unknown rather than absence; no device-side text processor is required. */
internal fun networkAdbListenerActiveState(
    directRead: (String) -> String?,
    helperRead: () -> Boolean? = { null },
): Boolean? {
    val states = NETWORK_ADB_TCP_INVENTORIES.map { parseTcpListenerInventory(directRead(it)) }
    if (states.any { it == true }) return true
    return if (states.all { it == false }) false else helperRead()
}

/** `/proc/net/tcp*` rows are stable kernel ABI: local address is column 2 and state is column 4. */
/** [wildcardOnly]: only a listener bound to every address, the one a released helper's drain accepts as open. */
internal fun parseTcpListenerInventory(raw: String?, wildcardOnly: Boolean = false): Boolean? {
    if (raw == null || raw.length > MAX_TCP_INVENTORY_BYTES) return null
    val lines = raw.lineSequence().filter(String::isNotBlank).toList()
    if (lines.isEmpty() || !lines.first().contains("local_address") || !lines.first().contains("st")) return null
    for (line in lines.drop(1)) {
        val columns = line.trim().split(Regex("\\s+"))
        if (columns.size < 4) return null
        val local = columns[1]
        val separator = local.lastIndexOf(':')
        if (separator <= 0 || separator == local.lastIndex) return null
        val port = local.substring(separator + 1).toIntOrNull(16) ?: return null
        val state = columns[3].uppercase()
        if (state.length != 2 || state.any { it !in "0123456789ABCDEF" }) return null
        if (state == TCP_LISTEN_STATE && port == AdbController.PORT.toInt() &&
            (!wildcardOnly || local.substring(0, separator).all { it == '0' })
        ) return true
    }
    return false
}

/** A property SELinux hides from the app reads as empty, exactly like an unset one; only the denied
 *  case is remembered, so an unset property is still read on every poll and a later value is seen.
 *  The value is read in process: a `getprop` child runs in the app's own SELinux domain, so it could
 *  never read more than the app itself, and each one was a process start on every poll. */
private fun readSystemPropertyDirect(name: String): String? {
    val fixedName = NETWORK_ADB_PROPERTIES.firstOrNull { it.name == name }?.name ?: return null
    return AccessDenialMemo.app.read(
        key = "property:$fixedName",
        what = "Android property $fixedName",
        suspect = { it.isNullOrEmpty() },
        probeDenied = { systemPropertyAreaDenied(fixedName) },
    ) { NetworkAdbAppReads.property(fixedName) }
}

/** The app opens `/dev/__properties__/<context>` to read a property; EACCES there is the denial. Only
 *  `getprop -Z` names the context, so this probe stays a bounded child; [AccessDenialMemo] runs it once
 *  per empty property per verdict lifetime, not on every poll. */
private fun systemPropertyAreaDenied(fixedName: String): Boolean {
    val context = NetworkAdbAppReads.commands.getprop("-Z", fixedName)?.takeIf { PROPERTY_CONTEXT.matches(it) } ?: return false
    return AccessDenialMemo.openDenied("$PROPERTY_AREA_DIR/$context")
}

/**
 * Where the app's own reads of the fixed ADB facts come from. Properties and the kernel socket tables
 * are read in process on the caller's thread, with the byte cap the child read had. Neither has a wait
 * a timeout could cut short: a property read is a copy from the mapped property area (on Android 8.x it
 * waits only while init is writing that same property), and a socket table is generated by the kernel
 * as it is read. The timeouts guarded process launch and pipe drain, which these reads no longer have.
 * A JVM test points these at fixtures.
 */
internal object NetworkAdbAppReads {
    @Volatile internal var property: (String) -> String? = SystemProps::read
    @Volatile internal var openTable: (String) -> InputStream = ::FileInputStream
    @Volatile internal var commands: DirectAppCommands = DirectAppCommands()
}

private fun readTcpListenerInventoryDirect(path: String): String? {
    val fixedPath = NETWORK_ADB_TCP_INVENTORIES.firstOrNull { it == path } ?: return null
    return AccessDenialMemo.app.read(
        key = "file:$fixedPath",
        what = "Kernel socket table $fixedPath",
        probeDenied = { AccessDenialMemo.openDenied(fixedPath) },
    ) {
        runCatching { NetworkAdbAppReads.openTable(fixedPath).use { readBoundedText(it, MAX_TCP_INVENTORY_BYTES) } }.getOrNull()
    }
}

private const val PROPERTY_AREA_DIR = "/dev/__properties__"
private val PROPERTY_CONTEXT = Regex("u:object_r:[a-z0-9_]+:s0")
internal const val HELPER_REPLACEMENT_SETTLEMENT_POLL_MS = 250L
private const val NETWORK_ADB_DISABLE_MARKER_FILE = "network-adb-disable.v1"
private const val TCP_LISTEN_STATE = "0A"
private val NETWORK_ADB_TCP_INVENTORIES = listOf("/proc/net/tcp", "/proc/net/tcp6")
internal const val NETWORK_ADB_INITIAL_SETTLE_MS = 1_000L
internal const val NETWORK_ADB_SAMPLE_INTERVAL_MS = 500L
internal const val NETWORK_ADB_REQUIRED_STABLE_MS = 2_000L
// Five complete property/socket observations can take about eight seconds on vendor panels.
internal const val NETWORK_ADB_SETTLE_DEADLINE_MS = 10_000L
private const val MIN_SETTLED_INACTIVE_SAMPLES = 5

internal const val SERVICE_ADB_TCP_PORT_PROPERTY = "service.adb.tcp.port"
internal const val PERSIST_ADB_TCP_PORT_PROPERTY = "persist.adb.tcp.port"
internal const val SERVICE_ADB_LISTEN_ADDRS_PROPERTY = "service.adb.listen_addrs"
internal const val SERVICE_ADB_TLS_PORT_PROPERTY = "service.adb.tls.port"
internal const val PERSIST_ADB_TLS_SERVER_ENABLE_PROPERTY = "persist.adb.tls_server.enable"

private enum class NetworkAdbPropertyKind { PORT, ENABLED, LISTEN_ADDRESSES }

private data class NetworkAdbProperty(
    val name: String,
    val kind: NetworkAdbPropertyKind,
) {
    fun parse(raw: String?): Boolean? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty()) return null
        return when (kind) {
            NetworkAdbPropertyKind.PORT -> value.toIntOrNull()?.let { port ->
                when {
                    port in 1..MAX_NETWORK_PORT -> true
                    port <= 0 -> false
                    else -> null
                }
            }
            NetworkAdbPropertyKind.ENABLED -> when (value) {
                "1" -> true
                "0" -> false
                else -> null
            }
            // AOSP gives this property precedence over every port property and passes each comma-
            // separated socket spec directly to adbd. Treat any non-empty value as active: attempting
            // to duplicate every present and future socket-spec grammar here could misclassify an
            // unfamiliar but valid endpoint as off. A malformed value therefore also fails closed.
            NetworkAdbPropertyKind.LISTEN_ADDRESSES -> true
        }
    }
}

private val NETWORK_ADB_PROPERTIES = listOf(
    NetworkAdbProperty(SERVICE_ADB_LISTEN_ADDRS_PROPERTY, NetworkAdbPropertyKind.LISTEN_ADDRESSES),
    NetworkAdbProperty(SERVICE_ADB_TCP_PORT_PROPERTY, NetworkAdbPropertyKind.PORT),
    NetworkAdbProperty(PERSIST_ADB_TCP_PORT_PROPERTY, NetworkAdbPropertyKind.PORT),
    NetworkAdbProperty(SERVICE_ADB_TLS_PORT_PROPERTY, NetworkAdbPropertyKind.PORT),
    NetworkAdbProperty(PERSIST_ADB_TLS_SERVER_ENABLE_PROPERTY, NetworkAdbPropertyKind.ENABLED),
)

private const val MAX_NETWORK_PORT = 65_535

internal fun networkAdbEnableCommand(): String = adbTransitionCommand(
    "setprop persist.adb.tcp.port ${AdbController.PORT}",
    "setprop service.adb.tcp.port ${AdbController.PORT}",
    "setprop ctl.restart adbd",
)

internal fun networkAdbDisableCommand(): String = adbTransitionCommand(
    "setprop service.adb.listen_addrs \"\"",
    "setprop persist.adb.tcp.port \"\"",
    "setprop service.adb.tcp.port \"\"",
    "setprop persist.adb.tls_server.enable 0",
    "setprop service.adb.tls.port \"\"",
    "setprop ctl.restart adbd",
)

/**
 * RootShell reports the exit status of the complete shell expression. A semicolon-separated sequence
 * would therefore report only the final command and could mask an earlier failed property write.
 */
private fun adbTransitionCommand(vararg commands: String): String = commands.joinToString(" && ")

private fun waitForNetworkAdb(delay: Long): Boolean = try {
    Thread.sleep(delay)
    true
} catch (_: InterruptedException) {
    Thread.currentThread().interrupt()
    false
}
