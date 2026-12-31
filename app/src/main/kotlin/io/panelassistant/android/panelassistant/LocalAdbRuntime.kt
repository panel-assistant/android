package io.panelassistant.android.panelassistant

import android.content.Context
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.LegacyAdbHoldAdoption
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.control.Su
import io.panelassistant.android.control.suSearchPath
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.helperBuildIdentitySupported
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

internal data class LocalAdbState(val managed: Boolean, val recoveryHold: Boolean, val securityUnverified: Boolean = false, val buildId: String = BuildConfig.HELPER_BUILD_ID) {
    /** Panel Assistant holds network ADB off, with no recovery reopen and a verified security state. */
    val managedOff: Boolean get() = managed && !recoveryHold && !securityUnverified
}
internal interface LocalAdbEndpoint {
    fun state(): LocalAdbState?
    fun arm(nonce: String): Boolean
    fun beat(nonce: String): Boolean
    fun arm(nonce: String, submit: (() -> Unit) -> Boolean): Boolean {
        var armed = false
        return submit { armed = arm(nonce) } && armed
    }
    fun beat(nonce: String, submit: (() -> Unit) -> Boolean): Boolean {
        var renewed = false
        return submit { renewed = beat(nonce) } && renewed
    }
    /** Extends an existing, closed lease without changing adbd or the network listener. */
    fun renew(nonce: String, submit: (() -> Unit) -> Boolean): Boolean = false
    fun recover(nonce: String, submit: (() -> Unit) -> Boolean = { it(); true }): Boolean?
    fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject?
    /** One typed helper command; null when [submit] declined to send it. */
    fun command(verb: String, args: List<String>, submit: (() -> Unit) -> Boolean): LocalAdbCommandReply? =
        error("typed commands unsupported")
}

/** The helper's answer to a typed command: its fields, a refusal code, or a held lock. */
internal sealed interface LocalAdbCommandReply {
    data class Fields(val fields: Map<String, String>) : LocalAdbCommandReply
    data class Refused(val code: String) : LocalAdbCommandReply
    data object Busy : LocalAdbCommandReply
}

/**
 * Session authority stays here; the root daemon only trusts this app's UID, never a remote token.
 *
 * The lease holds ADB off while the owner asks for it through [keepOff] (the Keep ADB off setting).
 * An obsolete lease is returned when a session starts and the owner's settings allow it. Panel Assistant's
 * own work uses this channel either way.
 */
internal class LocalAdbRuntime(
    private val scope: CoroutineScope,
    private val endpoint: LocalAdbEndpoint,
    private val prepare: () -> JSONObject,
    private val bootstrap: () -> Boolean,
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val securityTransition: (() -> Boolean) -> Boolean = { RemoteDebugSecurityTransitionGate.mutate(it) },
    private val healthy: suspend () -> Boolean = { true },
    private val rootKnownUnusable: () -> Boolean = { false },
    private val daemon: Daemon = HelperClient,
    private val leaseDiagnostics: LocalAdbLeaseDiagnostics = LocalAdbLeaseDiagnostics(),
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    // The owner's Keep ADB off setting ([create] reads it). Off, as on a panel whose owner never chose it.
    private val keepOff: () -> Boolean = { false },
    // Whether ADB is open because this app's helper reopened it: true just before the reopen is asked for (inside
    // the same gate), false when that reopen failed or a lease has closed ADB again. The Network ADB switch reads
    // on while it is true, and its OFF closes the port. Never an owner setting.
    private val helperOpened: (Boolean) -> Unit = {},
    // ADB choices the owner has stored in this process: the one migration never runs after one.
    private val ownerChoices: () -> Long = { 0L },
    // True while an optional upgrade give-back is still due and no durable OFF instruction supersedes it.
    private val migrationDue: () -> Boolean = { true },
    private val migrationComplete: () -> Unit = {},
    private val adoptLegacyHold: () -> LegacyAdbHoldAdoption = { LegacyAdbHoldAdoption.INELIGIBLE },
    private val ownerOff: () -> Boolean = { false },
    private val leaseCustody: AdbLeaseCustody? = null,
    // How long an owner's press made while the helper is answering waits for its own result.
    private val pressWaitMs: Long = 5_000L,
    private val recoveryAsset: LocalAdbAsset? = null,
    private val hasExecutableSu: () -> Boolean = { true },
    private val beforePrepare: () -> Unit = {},
    /** Clear PA-managed WebView launch options after confirmed handback/restore; returns false on cleanup failure. */
    private val onHandbackOrRestore: () -> Boolean = { true },
) : PanelAssistantLocalAdb, ManagedNetworkAdb.Owner {
    private val generation = AtomicLong()
    // One queue for everything that changes ADB: the lease's own requests and the owner's presses. Nothing decides
    // from the published state while a helper request it would race is in flight.
    private val effects = Mutex()
    /** Owner presses made while a helper request held [effects], in the order they were made. */
    private val waitingPresses = java.util.concurrent.ConcurrentLinkedQueue<Waiting<*>>()
    /** Owner presses waiting for a helper request in flight; a test reads it to know a press arrived during one. */
    internal val pressesWaiting: Int get() = waitingPresses.size
    private val shells = Mutex()
    @Volatile private var nonce = ""
    @Volatile private var granted = false
    @Volatile private var compatibleHistory = false
    @Volatile private var recoveryOwnerSeen = false
    // Only accessed under effects. STATUS does not disclose the nonce required for renewal.
    private var armedNonce: String? = null
    private var armPending = false
    private var loadedCustody = false
    @Volatile private var acceptedSession: String? = null
    @Volatile private var sessionEndedAt: Long? = null
    private var certificateRecoveryOpen = false

    init {
        if (leaseCustody != null && ownerOff() && !keepOff()) scope.launch(dispatcher) {
            // A healthy service can take over before a Panel Assistant session is available.
            val startupGeneration = 0L
            while (generation.get() == startupGeneration && ownerOff() && !keepOff()) {
                if (healthy()) {
                    val held = withEffects {
                        if (generation.get() != startupGeneration || ownerLeaseNonce() == null) return@withEffects false
                        runCatching {
                            maintainOwnerOffLocked(startupGeneration, readOwnerState()) {}
                            publish()
                        }
                        armedNonce != null
                    }
                    if (!held) break
                }
                delay(30_000)
            }
        }
    }

    // A structural su refusal need not hide a compatible running ordinary helper (current or older).
    // This short read-only capability check runs per PA hello; the eventual action independently
    // admits its carrying socket.
    override fun offered(): Boolean = !rootKnownUnusable() || readOwnerState() != null ||
        daemon.supportsAdbRecovery().also { if (it) recoveryOwnerSeen = true } ||
        daemon.available()

    override fun session(token: String, granted: Boolean) {
        val (current, fresh, retainExistingLease) = RemoteDebugSecurityTransitionGate.withLock {
            val current = generation.incrementAndGet()
            this.granted = granted
            acceptedSession = token
            sessionEndedAt = null
            val retain = !granted && compatibleHistory && nonce.isNotEmpty()
            if (granted) compatibleHistory = true
            // A recovery an earlier session asked for is over once Panel Assistant has a new one.
            if (granted) ManagedNetworkAdb.panelAssistantHold = false
            val fresh = if (retain) nonce else newNonce()
            nonce = fresh
            Triple(current, fresh, retain)
        }
        scope.launch(dispatcher) {
            var leaseOperation = "state"
            var heldOwnerOffLease = false
            try { withEffects {
                if (generation.get() != current) return@withEffects
                if (!retainExistingLease) armPending = false
                if (!granted) {
                    // A session that does not grant local ADB cannot arm; a lease the owner wants kept is kept.
                    if (ownerOff() && !keepOff()) {
                        heldOwnerOffLease = ownerLeaseNonce() != null
                        if (heldOwnerOffLease && healthy()) maintainOwnerOffLocked(current, readOwnerState()) { leaseOperation = it }
                    } else returnLegacyLease(current, state = readOwnerState())
                    publish()
                    return@withEffects
                }
                // A compatible session can retry closure once the helper and network are ready.
                certificateRecoveryOpen = false
                val state = currentDaemon()
                if (generation.get() == current && !keepOff()) {
                    if (state == null) leaseDiagnostics.skip("state_unavailable", "startup")
                    if (ownerOff()) {
                        if (ownerLeaseNonce() != null && healthy()) maintainOwnerOffLocked(current, state) { leaseOperation = it }
                    } else returnLegacyLease(current, state = state, fresh = fresh, canArm = healthy())
                    publish()
                } else if (generation.get() == current) {
                    if (!retainExistingLease && (state == null || state.managed)) armPending = true
                    when {
                        state != null && healthy() -> {
                            leaseOperation = "arm"
                            armLocked(current, fresh)
                            leaseOperation = "publish"
                            publish()
                        }
                        state == null -> leaseDiagnostics.skip("state_unavailable", "startup")
                        else -> leaseDiagnostics.skip("unhealthy", "startup")
                    }
                }
            } } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
              catch (_: Exception) {
                  if (leaseOperation != "publish") leaseDiagnostics.skip("socket_error", leaseOperation)
                  publish()
              }
            if ((granted || heldOwnerOffLease || (retainExistingLease && (keepOff() || ownerOff()))) && generation.get() == current) {
                while (scope.isActive && generation.get() == current) {
                    delay(30_000)
                    if (!healthy()) { leaseDiagnostics.skip("unhealthy"); continue }
                    val waitingSince = leaseDiagnostics.now()
                    leaseOperation = "state"
                    try { withEffects {
                        leaseDiagnostics.lockWait(waitingSince)
                        if (generation.get() == current) {
                            if (!certificateRecoveryOpen) {
                                reconcileLocked(current, fresh, periodic = true) { leaseOperation = it }
                            }
                            leaseOperation = "publish"
                            publish()
                        }
                    } } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                      catch (_: Exception) {
                          if (leaseOperation != "publish") leaseDiagnostics.skip("socket_error", leaseOperation)
                          publish()
                      }
                }
            }
        }
    }

    /**
     * The renewal step, under the effects queue: renew a lease that holds, or arm one the owner wants and this
     * session may arm. An interrupted upgrade give-back can retry while no newer owner choice has taken
     * precedence. The owner's choices and certificate recovery use separate operations in the same queue.
     * The helper refuses to arm over a recovery hold made by this session.
     */
    private fun reconcileLocked(current: Long, fresh: String, periodic: Boolean, operation: (String) -> Unit) {
        val state = if (granted) currentDaemon() else readOwnerState()
        when {
            !keepOff() && ownerOff() -> maintainOwnerOffLocked(current, state, operation)
            state == null -> {
                if (!keepOff()) returnLegacyLease(current, state = null)
                // Structural su failure can coexist with an installed helper. A helper that has answered
                // in this runtime can become temporarily unavailable, and its outages still matter.
                val noRecoveryOwner = periodic && !recoveryOwnerSeen &&
                    (rootKnownUnusable() || !hasExecutableSu())
                leaseDiagnostics.skip("state_unavailable", record = !noRecoveryOwner)
            }
            !keepOff() -> returnLegacyLease(current, state = state, fresh = if (granted) fresh else null, canArm = granted)
            !state.managed || armPending -> if (granted) {
                operation("arm")
                armLocked(current, fresh)
                operation("publish")
                publish()
            }
            else -> {
                operation("beat")
                beatLocked(current, fresh) { nonce == fresh && keepOff() }
            }
        }
    }

    private fun maintainOwnerOffLocked(current: Long, state: LocalAdbState?, operation: (String) -> Unit) {
        // A failed adbd or listener observation can also report managed=false. RENEW checks the
        // nonce of our acknowledged ARM and the live lease without changing the listener.
        val lease = ownerLeaseNonce() ?: return
        if (state == null || state.securityUnverified) return
        if (state.recoveryHold) {
            forgetLeaseNonce()
            return
        }
        operation("renew")
        val renewed = endpoint.renew(lease) { write -> RemoteDebugSecurityTransitionGate.withLock {
            if (generation.get() != current || armedNonce != lease || keepOff() || !ownerOff() ||
                ManagedNetworkAdb.panelAssistantHold) return@withLock false
            write()
            true
        } }
        if (renewed) leaseDiagnostics.beat() else leaseDiagnostics.skip("renew_false", "renew")
    }

    private fun ownerLeaseNonce(): String? {
        if (!loadedCustody) {
            armedNonce = leaseCustody?.read()
            loadedCustody = true
        }
        return armedNonce
    }

    private fun forgetLeaseNonce() {
        loadedCustody = true
        armedNonce = null
        armPending = false
        leaseCustody?.clear()
    }

    private fun armLocked(current: Long, fresh: String) {
        val armed = endpoint.arm(fresh) { write ->
            RemoteDebugSecurityTransitionGate.withLock {
                generation.get() == current && granted && keepOff() && transition { write(); true }
            }
        }
        if (armed) {
            loadedCustody = true
            armedNonce = fresh
            armPending = false
            leaseCustody?.remember(fresh)
            leaseDiagnostics.arm()
            runCatching { helperOpened(false) }
        } else leaseDiagnostics.skip("arm_false", "arm")
    }

    private fun beatLocked(current: Long, fresh: String, desired: () -> Boolean) {
        val renewed = endpoint.beat(fresh) { write -> RemoteDebugSecurityTransitionGate.withLock {
            if (generation.get() != current || !desired()) return@withLock false
            write()
            true
        } }
        // An absent acknowledgement cannot distinguish a rejected nonce from a connection loss.
        if (renewed) leaseDiagnostics.beat() else {
            if (armedNonce != fresh) armPending = true
            leaseDiagnostics.skip("beat_false", "beat")
        }
    }

    private fun returnLegacyLease(
        current: Long,
        state: LocalAdbState?,
        fresh: String? = null,
        canArm: Boolean = false,
    ) {
        fun stillDue() = generation.get() == current && ownerChoices() == 0L && !keepOff() && !ownerOff() && migrationDue()
        if (!stillDue()) return
        val heldPre104 = if (state != null) state.managed && !state.recoveryHold
        else daemon.incumbentAdbLeaseManaged() == true
        if (heldPre104) {
            val adoption = RemoteDebugSecurityTransitionGate.withLock {
                if (!stillDue()) null else adoptLegacyHold()
            } ?: return
            when (adoption) {
                LegacyAdbHoldAdoption.ADOPTED -> {
                    armPending = true
                    if (state != null && fresh != null && canArm && keepOff()) armLocked(current, fresh)
                    return
                }
                LegacyAdbHoldAdoption.PERSIST_FAILED -> return
                LegacyAdbHoldAdoption.INELIGIBLE -> Unit
            }
        }
        if (state != null && giveBackLocked(::stillDue) && stillDue()) migrationComplete()
    }

    /**
     * Ends a lease the helper holds and the owner no longer wants, so ADB reopens now. Never asks a helper that
     * holds nothing: recovery opens port 5555, and a panel whose ADB was off must stay so. The request carries a
     * nonce of its own, so the hold recovery leaves is not this session's and a later Keep ADB off can arm again.
     * The answer is the helper's own state afterwards, never the reply alone.
     */
    private fun giveBackLocked(stillCurrent: () -> Boolean): Boolean {
        val state = readOwnerState() ?: return false
        if (!state.managed) return true
        val answer = endpoint.recover(newNonce()) { write ->
            RemoteDebugSecurityTransitionGate.withLock {
                stillCurrent() && !keepOff() && transition {
                    forgetLeaseNonce()
                    helperOpened(true); write(); true
                }
            }
        }
        val after = runCatching { readOwnerState() }.getOrNull()
        val reopened = if (after != null) !after.managed else answer == true
        // A refusal clears the mark only when the helper says the lease still holds ADB off: a port an earlier
        // reopen opened, one the helper keeps retrying after a failed reopen, or one an unreadable helper leaves in
        // doubt, stays this app's to close.
        if (reopened) ManagedNetworkAdb.panelAssistantHold = false else if (after?.managed == true) runCatching { helperOpened(false) }
        return reopened
    }

    /** Panel Assistant's recovery hold lasts only for the session that asked for it. */
    override fun sessionEnded(token: String) {
        RemoteDebugSecurityTransitionGate.withLock {
            if (acceptedSession == token) {
                sessionEndedAt = monotonicMs()
                acceptedSession = null
                ManagedNetworkAdb.panelAssistantHold = false
            }
        }
    }

    override fun certificateRecoveryWaitMs(): Long? {
        val ended = sessionEndedAt ?: return null
        if (!granted || !keepOff() || !ManagedNetworkAdb.managed) return null
        return (CERTIFICATE_RECOVERY_AFTER_MS - (monotonicMs() - ended)).coerceAtLeast(0L)
    }

    /**
     * Gives up a lease that is preventing certificate delivery. Renewal keeps that lease open until
     * the owner closes it or the next compatible session arms a fresh lease.
     */
    override suspend fun recoverCertificate(admit: () -> Boolean) {
        withContext(dispatcher) { withEffects {
            val current = generation.get()
            fun stillCurrent() = generation.get() == current && certificateRecoveryWaitMs() == 0L && admit()
            if (!stillCurrent()) return@withEffects
            val held = runCatching { readOwnerState() }.getOrNull() ?: return@withEffects
            if (!held.managed || held.recoveryHold || held.securityUnverified || held.buildId != BuildConfig.HELPER_BUILD_ID) {
                return@withEffects
            }

            var submitted = false
            val answer = runCatching {
                endpoint.recover(newNonce()) { write ->
                    RemoteDebugSecurityTransitionGate.withLock {
                        stillCurrent() && transition {
                            if (!stillCurrent()) false else {
                                helperOpened(true)
                                submitted = true
                                write()
                                true
                            }
                        }
                    }
                }
            }.getOrNull()
            if (!submitted) return@withEffects
            val after = runCatching { readOwnerState() }.getOrNull()
            val released = if (after != null) !after.managed else answer == true
            RemoteDebugSecurityTransitionGate.withLock {
                if (released && generation.get() == current) {
                    sessionEndedAt = null
                    certificateRecoveryOpen = true
                }
                if (after?.managed == true) runCatching { helperOpened(false) }
            }
            if (after != null) {
                ManagedNetworkAdb.managed = after.managed
                ManagedNetworkAdb.recoveryHold = after.recoveryHold
            }
        } }
    }

    /** The owner's Network ADB press, after Keep ADB off has been switched off: ADB reopens now. Only inside the
     *  owner's turn ([turn]), which holds the effects queue. */
    override fun release(): Boolean {
        check(effects.isLocked) { "the lease is released only in an owner's turn" }
        val released = runCatching { giveBackLocked { true } }.getOrDefault(false)
        runCatching { publish() }
        return released
    }

    /** The owner turned Keep ADB off on: arm now rather than at the next renewal. Never ends a lease. Only inside
     *  the owner's turn. */
    override fun reconcile() {
        check(effects.isLocked) { "the lease is armed for the owner only in an owner's turn" }
        val (current, fresh) = RemoteDebugSecurityTransitionGate.withLock { generation.get() to nonce }
        if (fresh.isNotEmpty() && keepOff()) {
            certificateRecoveryOpen = false
            runCatching { reconcileLocked(current, fresh, periodic = false) {} }
        }
        runCatching { publish() }
    }

    /**
     * The owner's press, in its turn on the effects queue. With nothing in flight it runs now, on state read
     * from the helper just before. A press made while a helper request is in flight runs straight after that
     * request, before the queue is let go, in the order presses were made, and this call waits for its result.
     * When [pressWaitMs] passes before it starts, a press with [refuseIfLate] (one that opens ADB and whose answer
     * the owner reads) is withdrawn unrun and answered [waiting]; any other is answered [waiting] and still runs
     * straight after. A press already running is waited for until it ends, so its answer never
     * claims an effect it did not have.
     */
    override fun <T> turn(refuseIfLate: Boolean, waiting: T, press: () -> T): T {
        if (effects.tryLock()) {
            try {
                drainLocked()
                beforePress()
                return press()
            } finally {
                letGo()
            }
        }
        val entry = Waiting(press)
        waitingPresses.add(entry)
        kick()
        val waited = try {
            entry.answer.get(pressWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            true
        } catch (_: java.util.concurrent.TimeoutException) {
            false
        } catch (_: java.util.concurrent.ExecutionException) {
            true
        }
        if (!waited && (!refuseIfLate || entry.withdraw())) return waiting
        // Answered, or already running on the queue's own thread: it ends within the helper's and the controller's
        // own budgets, and the thread running it never waits for this one.
        return try {
            entry.answer.get()
        } catch (failure: java.util.concurrent.ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    /** One press waiting for the queue: run once by whoever drains it, or withdrawn unrun by its caller. */
    private class Waiting<T>(private val press: () -> T) {
        private val state = java.util.concurrent.atomic.AtomicInteger()
        val answer = java.util.concurrent.CompletableFuture<T>()
        fun run() {
            if (!state.compareAndSet(0, 1)) return
            try { answer.complete(press()) } catch (failure: Throwable) { answer.completeExceptionally(failure) }
        }
        fun withdraw(): Boolean = state.compareAndSet(0, 2)
    }

    /** Holds the effects queue for a lease request, then lets it go through [letGo]. */
    private suspend inline fun <T> withEffects(block: () -> T): T {
        effects.lock()
        try {
            return block()
        } finally {
            letGo()
        }
    }

    /** Presses that waited run before the queue is let go, each on state read from the helper just before it;
     *  any that arrived as it was let go run straight after. */
    private fun letGo() {
        try {
            drainLocked()
        } finally {
            effects.unlock()
        }
        kick()
    }

    private fun drainLocked() {
        while (true) {
            val entry = waitingPresses.poll() ?: return
            beforePress()
            entry.run()
        }
    }

    /**
     * Straight before an owner's press: the helper's state is read again, and a helper that cannot be read leaves
     * the last state it gave, never "no lease", so a press never skips giving a held lease back on one failed
     * read.
     */
    private fun beforePress() {
        runCatching { readOwnerState() }.getOrNull()?.let {
            ManagedNetworkAdb.managed = it.managed
            ManagedNetworkAdb.recoveryHold = it.recoveryHold
        }
    }

    private fun kick() {
        while (waitingPresses.isNotEmpty() && effects.tryLock()) {
            try {
                drainLocked()
            } finally {
                effects.unlock()
            }
        }
    }

    private fun newNonce(): String =
        MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().toByteArray()).joinToString("") { "%02x".format(it) }

    private fun readOwnerState(): LocalAdbState? = endpoint.state()?.also { recoveryOwnerSeen = true }

    /** Main recovery becomes available only after the canonical helper passes capability admission. */
    private fun currentDaemon(): LocalAdbState? {
        var state = readOwnerState()
        if (state == null || state.buildId != BuildConfig.HELPER_BUILD_ID) {
            if (bootstrap()) recoveryOwnerSeen = true
            state = readOwnerState()
        }
        // A failed bootstrap must never ARM or renew the stale owner as if replacement succeeded.
        return state?.takeIf { it.buildId == BuildConfig.HELPER_BUILD_ID }
    }

    private fun transition(action: () -> Boolean): Boolean = securityTransition(action)
    private fun publish(): LocalAdbState? = readOwnerState().also {
        ManagedNetworkAdb.managed = it?.managed == true
        ManagedNetworkAdb.recoveryHold = it?.recoveryHold == true
    }

    override suspend fun request(op: String, args: JSONObject, admit: () -> Boolean): PanelAssistantManageReply {
        fun refused(code: String = "invalid_value") = PanelAssistantManageReply("refused", code, null)
        // A held helper lock clears by itself, so Panel Assistant may send the same command again.
        // The wire code must be one the transport contract lists; the helper reason rides in the result.
        fun busy() = PanelAssistantManageReply("failed", "failed", JSONObject().put("code", "busy"))
        fun unavailable() = PanelAssistantManageReply("failed", "failed", JSONObject().put("code", "local_adb_unavailable"))
        val (current, requestNonce) = RemoteDebugSecurityTransitionGate.withLock { generation.get() to nonce }
        val command = if (op == "adb.shell") (args.opt("command") as? String)?.toByteArray(Charsets.UTF_8) else null
        val rawTimeout = args.opt("timeout_ms")
        val timeout = if (rawTimeout is Int || rawTimeout is Long) (rawTimeout as Number).toLong() else null
        if (op == "adb.shell" && (command == null || command.isEmpty() || command.size > 65_536 || command.contains(0) || timeout == null || timeout !in 1..180_000)) return refused()
        val typed = if (op == "adb.cmd") typedCommand(args) ?: return refused() else null
        fun currentRequest() = granted && generation.get() == current && nonce == requestNonce && admit()
        if (!currentRequest()) return refused("expired")
        val release = if (op == "adb.release") LocalAdbAssetRelease.parse(args) ?: return refused() else null
        val leasedPrepare = op == "adb.prepare" && args.length() == 1 && args.opt("leased") == true
        val validReadyArgs = op == "adb.ready" && args.length() in 1..2 &&
            args.keys().asSequence().all {
                (it == "include_build_id" || it == "include_bundled_build_id") && args.opt(it) is Boolean
            }
        if (op != "adb.shell" && op != "adb.cmd" && args.length() != 0 && !leasedPrepare && release == null &&
            !validReadyArgs) return refused()
        return withContext(dispatcher) {
            if (op == "adb.shell" || op == "adb.recover" || typed != null) {
                // Shell execution has its own queue. Recheck session authority at the helper write boundary.
                fun execute(): PanelAssistantManageReply {
                    if (!currentRequest()) return refused("expired")
                    val submit: (() -> Unit) -> Boolean = { write ->
                        RemoteDebugSecurityTransitionGate.withLock {
                            when {
                                !currentRequest() -> false
                                op == "adb.recover" -> transition {
                                    forgetLeaseNonce()
                                    helperOpened(true); write(); true
                                }
                                else -> { write(); true }
                            }
                        }
                    }
                    return try {
                        when {
                            typed != null -> when (val answer = endpoint.command(typed.first, typed.second, submit)) {
                                is LocalAdbCommandReply.Fields -> {
                                    if (shouldClearLaunchOptionsAfterCommand(typed.first, answer.fields)) {
                                        val cleared = runCatching { onHandbackOrRestore() }.getOrDefault(false)
                                        if (!cleared) {
                                            return PanelAssistantManageReply(
                                                "failed",
                                                "failed",
                                                JSONObject().put("code", "webview_launch_options_unrestored"),
                                            )
                                        }
                                    }
                                    PanelAssistantManageReply("applied", null,
                                        JSONObject().put("ok", true).put("fields", JSONObject(answer.fields as Map<*, *>)))
                                }
                                LocalAdbCommandReply.Busy -> busy()
                                is LocalAdbCommandReply.Refused ->
                                    if (answer.code == "busy") busy()
                                    else PanelAssistantManageReply("refused", "failed", JSONObject().put("code", answer.code))
                                null -> refused("expired")
                            }
                            op == "adb.shell" -> {
                                val result = endpoint.shell(requireNotNull(command), requireNotNull(timeout).toInt(), submit)
                                if (result != null) PanelAssistantManageReply("applied", null, result) else refused("expired")
                            }
                            else -> when (endpoint.recover(requestNonce, submit)) {
                                true -> {
                                    // Panel Assistant's own recovery (a removal) changes no owner setting.
                                    ManagedNetworkAdb.panelAssistantHold = true
                                    publish()
                                    PanelAssistantManageReply("applied", null, JSONObject().put("enabled", true))
                                }
                                false -> {
                                    if (runCatching { readOwnerState()?.managed }.getOrNull() == true) runCatching { helperOpened(false) }
                                    unavailable()
                                }
                                null -> refused("expired")
                            }
                        }
                    } catch (_: Exception) {
                        unavailable()
                    }
                }
                return@withContext if (op == "adb.recover") withEffects { execute() } else shells.withLock { execute() }
            }
            withEffects {
                if (!currentRequest()) return@withEffects refused("expired")
                try {
                    val result = when (op) {
                        "adb.prepare" -> if (leasedPrepare) {
                            val asset = recoveryAsset ?: return@withEffects refused("unknown_command")
                            beforePrepare()
                            asset.prepareLeased() ?: return@withEffects refused()
                        } else {
                            beforePrepare()
                            prepare()
                        }
                        "adb.release" -> {
                            val asset = recoveryAsset ?: return@withEffects refused("unknown_command")
                            asset.release(requireNotNull(release)) {
                                readOwnerState()?.buildId?.takeIf { currentRequest() }
                            }
                            JSONObject().put("released", true)
                        }
                        "adb.ready" -> {
                            val state = publish()
                            val includeBundled = args.opt("include_bundled_build_id") == true
                            val liveHelper = includeBundled && (state != null || daemon.available())
                            val buildMatches = if (state != null) {
                                state.buildId == BuildConfig.HELPER_BUILD_ID
                            } else {
                                liveHelper && helperBuildIdentitySupported(daemon.send("BUILDID"), BuildConfig.HELPER_BUILD_ID)
                            }
                            val helperNeedsUpgrade = includeBundled && liveHelper && !buildMatches
                            // HelperClient rejects mismatched builds before STATUS; preserve Keep ADB off
                            // intent on the opt-in upgrade probe without weakening socket admission.
                            val managed = state?.managed == true || (helperNeedsUpgrade && keepOff())
                            JSONObject().put("ready", state != null).put("managed", managed).put("recovery_hold", state?.recoveryHold == true).put("security_unverified", state?.securityUnverified == true).also {
                                if (args.opt("include_build_id") == true) it.put("build_id", state?.buildId ?: JSONObject.NULL)
                                if (includeBundled) {
                                    it.put("bundled_build_id", BuildConfig.HELPER_BUILD_ID)
                                    it.put("helper_needs_upgrade", helperNeedsUpgrade)
                                }
                            }
                        }
                        else -> return@withEffects refused("unknown_command")
                    }
                    PanelAssistantManageReply("applied", null, result)
                } catch (_: Exception) {
                    if (leasedPrepare || release != null) PanelAssistantManageReply("failed", "failed", null) else unavailable()
                }
            }
        }
    }

    /** The grammar only: allowlist membership of each argument is the helper's single definition. */
    private fun typedCommand(args: JSONObject): Pair<String, List<String>>? {
        if (args.length() != 2) return null
        val verb = args.opt("verb") as? String ?: return null
        val array = args.opt("args") as? org.json.JSONArray ?: return null
        if (verb !in TYPED_COMMAND_TIMEOUT_MS || array.length() > 3) return null
        val values = (0 until array.length()).map { array.opt(it) as? String ?: return null }
        if (values.any { value -> value.isEmpty() || value.length > 159 || value.any { it.code !in 0x21..0x7e } }) return null
        // The helper reads one header line of at most 159 bytes.
        if ((listOf(verb) + values).joinToString(" ").length > 159) return null
        return verb to values
    }

    companion object {
        const val CERTIFICATE_RECOVERY_AFTER_MS = 300_000L

        /** Fixed per-verb helper budgets; Panel Assistant never chooses them. HOME waits on the chooser. */
        val TYPED_COMMAND_TIMEOUT_MS: Map<String, Int> = mapOf(
            "PA_IDENTITY" to 15_000,
            "PA_REPAIR" to 30_000,
            "PA_HOME" to 60_000,
            "PA_ADMIN" to 20_000,
            "PA_VENDOR" to 30_000,
            "PA_RESTORE" to 30_000,
            "PA_OBSERVE" to 20_000,
            "PA_HANDBACK" to 20_000,
        )

        fun create(context: Context, scope: CoroutineScope, config: Config, daemon: Daemon = HelperClient, dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO): LocalAdbRuntime {
            val staging = LocalAdbAsset(context)
            val adb = io.panelassistant.android.control.AdbController(context, config)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val leaseDiagnostics = LocalAdbLeaseDiagnostics()
            LocalAdbLeaseDiagnosticHolder.install(leaseDiagnostics)
            // Stock firmware can report EACCES from PATH lookup even when no su is executable.
            val hasExecutableSu = { suSearchPath().any { File(it, "su").canExecute() } }
            return LocalAdbRuntime(scope, RootLocalAdbEndpoint(daemon, leaseDiagnostics::custody), staging::prepare, {
                refreshBundledHelperForKeepOff(
                    keepOff = { config.adbKeepOff },
                    canInstallBundledHelper = { !Su.rootKnownUnusable() && hasExecutableSu() },
                    incumbentManaged = { daemon.incumbentAdbLeaseManaged() },
                    incumbentListening = { daemon.adbState()?.listener },
                    ensureBundledHelper = { io.panelassistant.android.util.BundledHelperInstaller.ensureCurrent(context) },
                    currentHelperServing = { daemon.supportsAdbRecovery() },
                )
            }, dispatcher = dispatcher, healthy = {
                kotlinx.coroutines.withTimeoutOrNull(1_000L) {
                    kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { acknowledgement ->
                        main.post { if (acknowledgement.isActive) acknowledgement.resume(true) }
                    }
                } == true
            }, rootKnownUnusable = { Su.rootKnownUnusable() }, daemon = daemon, leaseDiagnostics = leaseDiagnostics,
                keepOff = { config.adbKeepOff },
                helperOpened = { open -> io.panelassistant.android.control.adbOpenedByHelper(config, open) },
                ownerChoices = { Config.adbOwnerChoiceEpoch.get() },
                migrationDue = { config.adbLeaseMigrationDue() && !adb.hasPendingDisable() },
                migrationComplete = { config.completeAdbLeaseMigration() },
                adoptLegacyHold = { config.adoptPre104AdbHoldIfEligible() },
                ownerOff = { config.networkAdbExplicitOff },
                leaseCustody = context.applicationContext.let { appContext ->
                    AdbLeaseCustody(appContext.noBackupFilesDir) { io.panelassistant.android.panelBootIdentity(appContext) }
                },
                recoveryAsset = staging,
                hasExecutableSu = hasExecutableSu,
                beforePrepare = {
                    refreshDirectRootHelperBeforePrepare(
                        currentHelperServing = { daemon.supportsAdbRecovery() },
                        ensureBundledHelper = { io.panelassistant.android.util.BundledHelperInstaller.ensureCurrent(context) },
                    )
                },
                onHandbackOrRestore = {
                    io.panelassistant.android.util.WebViewLaunchOptions.clearIfManaged(context) !=
                        io.panelassistant.android.util.WebViewLaunchOptionsCleanup.FAILED
                })
                .also { ManagedNetworkAdb.owner = it }
        }
    }
}

/** Clear PA-managed WebView launch options only on confirmed handback or restore outcomes. */
internal fun shouldClearLaunchOptionsAfterCommand(verb: String, fields: Map<String, String>): Boolean = when (verb) {
    "PA_HANDBACK" -> fields["handed"] == "1"
    "PA_RESTORE" -> fields["result"] == "restored"
    else -> false
}

/** Refresh a direct-root app helper before staging recovery when the current build is not yet serving. */
internal fun refreshDirectRootHelperBeforePrepare(
    currentHelperServing: () -> Boolean,
    ensureBundledHelper: () -> Unit,
) {
    if (!currentHelperServing()) runCatching { ensureBundledHelper() }
}

/**
 * Once a deferred released helper's lease has lapsed (so port 5555 is open and
 * [io.panelassistant.android.util.BundledHelperInstaller.ensureCurrent] is no longer deferred),
 * replace it on a direct-root panel so Keep ADB off can arm the bundled helper.
 */
internal fun refreshBundledHelperForKeepOff(
    keepOff: () -> Boolean,
    canInstallBundledHelper: () -> Boolean,
    incumbentManaged: () -> Boolean?,
    incumbentListening: () -> Boolean?,
    ensureBundledHelper: () -> Unit,
    currentHelperServing: () -> Boolean,
): Boolean {
    if (keepOff() && canInstallBundledHelper() && incumbentManaged() == false && incumbentListening() != false) {
        runCatching { ensureBundledHelper() }
    }
    return currentHelperServing()
}

/**
 * Preserve a pre-1.0.4 automatic hold before helper replacement or before a session arrives,
 * reading only the incumbent helper's read-only STATUS.
 */
internal fun adoptPre104AdbHoldFromIncumbent(
    config: Config,
    daemon: Daemon = HelperClient,
    hasOwnerChoice: () -> Boolean = { false },
): LegacyAdbHoldAdoption {
    if (hasOwnerChoice() || !config.isPre104AdbHoldEligible()) return LegacyAdbHoldAdoption.INELIGIBLE
    if (daemon.incumbentAdbLeaseManaged() != true) return LegacyAdbHoldAdoption.INELIGIBLE
    return RemoteDebugSecurityTransitionGate.withLock {
        if (hasOwnerChoice()) LegacyAdbHoldAdoption.INELIGIBLE else config.adoptPre104AdbHoldIfEligible()
    }
}

private val UNAVAILABLE = Regex("UNAVAILABLE ([a-z][a-z_]{0,31})")

/**
 * [custody] hears, after every STATUS, why the helper's ADB recovery is not ready: the helper's own fixed code
 * (`UNAVAILABLE <code>`), or this side's `helper_unreachable`, `helper_refused`, `reply_malformed` or
 * `exchange_failed`; null once it answers ready. Observation only, for diagnostics and status.
 */
internal class RootLocalAdbEndpoint(
    private val daemon: Daemon = HelperClient,
    private val custody: (String?) -> Unit = {},
) : LocalAdbEndpoint {
    private fun exchange(header: String, payload: ByteArray = byteArrayOf(), timeoutMs: Int = 20_000,
                         submit: (() -> Unit) -> Boolean = { it(); true }): java.io.InputStream? =
        daemon.adbRecoveryExchange(header, payload, timeoutMs, submit)?.inputStream()
    private fun line(input: java.io.InputStream): String {
        val result = StringBuilder()
        repeat(160) {
            val value = input.read()
            check(value >= 0)
            if (value == 10) return result.toString()
            check(value in 32..126)
            result.append(value.toChar())
        }
        error("local adb header too long")
    }
    private fun command(text: String, submit: (() -> Unit) -> Boolean = { it(); true }): Boolean? =
        exchange(text, submit = submit)?.let { line(it) == "OK" }

    override fun state(): LocalAdbState? {
        val (reason, state) = runCatching<Pair<String?, LocalAdbState?>> {
            val input = try { exchange("STATUS") } catch (_: io.panelassistant.android.util.HelperRecoveryUnavailable) { null }
                ?: return@runCatching "helper_unreachable" to null
            val text = line(input)
            UNAVAILABLE.matchEntire(text)?.let { return@runCatching it.groupValues[1] to null }
            if (text == "ERR") return@runCatching "helper_refused" to null
            val fields = text.split(' ')
            if (!(fields.size == 6 && fields[0] == "READY" && fields[1] == "1" && fields[2].matches(Regex("[0-9a-f]{64}")) && fields[3] in listOf("0", "1") && fields[4] in listOf("0", "1") && fields[5] in listOf("0", "1")))
                return@runCatching "reply_malformed" to null
            null to LocalAdbState(fields[3] == "1", fields[4] == "1", fields[5] == "1", fields[2])
        }.getOrElse { "exchange_failed" to null }
        runCatching { custody(reason) }
        return state
    }
    override fun arm(nonce: String): Boolean = command("ARM $nonce") == true
    override fun beat(nonce: String): Boolean = command("BEAT $nonce") == true
    override fun arm(nonce: String, submit: (() -> Unit) -> Boolean): Boolean = command("ARM $nonce", submit) == true
    override fun beat(nonce: String, submit: (() -> Unit) -> Boolean): Boolean = command("BEAT $nonce", submit) == true
    override fun renew(nonce: String, submit: (() -> Unit) -> Boolean): Boolean = command("RENEW $nonce", submit) == true
    override fun recover(nonce: String, submit: (() -> Unit) -> Boolean): Boolean? = command("RECOVER $nonce", submit)
    override fun command(verb: String, args: List<String>, submit: (() -> Unit) -> Boolean): LocalAdbCommandReply? {
        val budget = requireNotNull(LocalAdbRuntime.TYPED_COMMAND_TIMEOUT_MS[verb])
        val reply = daemon.adbRecoveryExchange((listOf(verb) + args).joinToString(" "), byteArrayOf(), budget + 5_000, submit) ?: return null
        val end = reply.indexOf(10)
        check(end > 0)
        val head = String(reply, 0, end, Charsets.US_ASCII)
        if (head == "BUSY" && reply.size == end + 1) return LocalAdbCommandReply.Busy
        Regex("ERR ([a-z][a-z-]{0,31})").matchEntire(head)?.let { check(reply.size == end + 1); return LocalAdbCommandReply.Refused(it.groupValues[1]) }
        val count = Regex("OK (0|[1-9][0-9]{0,3})").matchEntire(head)?.groupValues?.get(1)?.toInt()
        check(count != null && count <= 4096 && reply.size == end + 1 + count) { "invalid typed command reply" }
        val body = String(reply, end + 1, count, Charsets.US_ASCII)
        check(body.isEmpty() || body.endsWith("\n"))
        val fields = LinkedHashMap<String, String>()
        body.split('\n').dropLast(1).forEach { entry ->
            val match = Regex("([A-Za-z][A-Za-z0-9_.]{0,63})=([\\x20-\\x3c\\x3e-\\x7e]{0,255})").matchEntire(entry)
            check(match != null && fields.put(match.groupValues[1], match.groupValues[2]) == null) { "invalid typed command field" }
        }
        return LocalAdbCommandReply.Fields(fields)
    }
    override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? = exchange("SHELL $timeoutMs ${command.size}", command, timeoutMs + 5_000, submit)?.let { input ->
        val fields = line(input).split(' ')
        check(fields.size == 5 && fields[0] == "RESULT")
        val exit = fields[1].toInt(); val count = fields[4].toInt()
        check(exit in -1..255 && fields[2] in listOf("0", "1") && fields[3] in listOf("0", "1") && count in 0..32_768)
        val bytes = ByteArray(count); var at = 0
        while (at < count) { val read = input.read(bytes, at, count - at); check(read > 0); at += read }
        JSONObject().put("stdout_b64", Base64.getEncoder().encodeToString(bytes)).put("exit_code", if (exit < 0) JSONObject.NULL else exit)
            .put("timed_out", fields[2] == "1").put("truncated", fields[3] == "1")
    }
}
