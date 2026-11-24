package io.panelassistant.android.panelassistant

import android.content.Context
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.control.Su
import io.panelassistant.android.control.suSearchPath
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.util.HelperClient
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

internal data class LocalAdbState(val managed: Boolean, val recoveryHold: Boolean, val securityUnverified: Boolean = false, val buildId: String = BuildConfig.HELPER_BUILD_ID)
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
 * The lease holds ADB off only while the owner asks for it: [keepOff] (the Keep ADB off setting) or
 * Hardened mode. Otherwise a lease the helper still holds (one a 1.0.x app armed by itself, or one the owner
 * has just switched off) is given back, so ADB is as the firmware and the owner have it. Panel Assistant's
 * own work uses this channel either way.
 */
internal class LocalAdbRuntime(
    private val scope: CoroutineScope,
    private val endpoint: LocalAdbEndpoint,
    private val hardened: () -> Boolean,
    private val prepare: () -> JSONObject,
    private val bootstrap: () -> Boolean,
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val securityTransition: (() -> Boolean) -> Boolean = { RemoteDebugSecurityTransitionGate.mutate(it) },
    private val authorize: suspend (String, () -> Unit, () -> Boolean) -> io.panelassistant.android.http.DeferredSessionApproval =
        { _, _, _ -> io.panelassistant.android.http.DeferredSessionApproval("not_commandable") },
    private val onClosed: () -> Unit = {},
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
    // True at the first session after this build is installed, and never again (create() keeps it durably).
    private val migrationDue: () -> Boolean = { true },
    // How long an owner's press made while the helper is answering waits for its own result.
    private val pressWaitMs: Long = 5_000L,
    private val recoveryAsset: LocalAdbAsset? = null,
    private val hasExecutableSu: () -> Boolean = { true },
) : PanelAssistantLocalAdb, ManagedNetworkAdb.Owner {
    private val generation = AtomicLong()
    // One queue for everything that changes ADB: the lease's own requests and the owner's presses. Nothing decides
    // from the published state while a helper request it would race is in flight.
    private val effects = Mutex()
    /** Owner presses made while a helper request held [effects], in the order they were made. */
    private val waitingPresses = java.util.concurrent.ConcurrentLinkedQueue<Waiting<*>>()
    @Volatile private var releaseOwed = false
    /** Owner presses waiting for a helper request in flight; a test reads it to know a press arrived during one. */
    internal val pressesWaiting: Int get() = waitingPresses.size
    private val shells = Mutex()
    @Volatile private var nonce = ""
    @Volatile private var granted = false
    @Volatile private var compatibleHistory = false
    @Volatile private var recoveryOwnerSeen = false
    @Volatile private var acceptedSession: String? = null
    @Volatile private var sessionEndedAt: Long? = null
    private var certificateRecoveryOpen = false

    /** The owner wants ADB held off: Keep ADB off, or Hardened mode. */
    private fun keep(): Boolean = keepOff() || hardened()

    // A structural su refusal need not hide a compatible running ordinary helper. This short read-only
    // capability check runs per PA hello; the eventual action independently admits its carrying socket.
    override fun offered(): Boolean = !rootKnownUnusable() || readOwnerState() != null ||
        daemon.supportsAdbRecovery().also { if (it) recoveryOwnerSeen = true }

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
            try { withEffects {
                if (generation.get() != current) return@withEffects
                // The first session after this build is installed in which the helper answers gives back a lease an
                // earlier version armed by itself, once. Later, only the owner ends a lease (Network ADB on, Keep
                // ADB off off, Relaxed mode).
                if (!granted) {
                    // A session that does not grant local ADB cannot arm; a lease the owner wants kept is kept.
                    if (readOwnerState() != null && !keep() && ownerChoices() == 0L && migrationDue()) {
                        giveBackLocked { generation.get() == current && ownerChoices() == 0L }
                    }
                    publish()
                    return@withEffects
                }
                // A compatible session can retry closure once the helper and network are ready.
                certificateRecoveryOpen = false
                val state = currentDaemon()
                // Taken only when it can run: an owner choice first leaves it for the next process.
                val migration = state != null && ownerChoices() == 0L && migrationDue()
                if (generation.get() == current && state != null && !keep()) {
                    if (migration) giveBackLocked { generation.get() == current && ownerChoices() == 0L }
                    publish()
                } else if (generation.get() == current && state != null && healthy()) {
                    leaseOperation = "arm"
                    endpoint.arm(fresh) { write ->
                        RemoteDebugSecurityTransitionGate.withLock {
                            generation.get() == current && keep() && transition { write(); true }
                        }
                    }.also { if (it) { leaseDiagnostics.arm(); runCatching { helperOpened(false) } } else leaseDiagnostics.skip("arm_false", "arm") }
                    leaseOperation = "publish"
                    publish()
                    onClosed()
                } else if (state == null) leaseDiagnostics.skip("state_unavailable", "startup")
                  else if (generation.get() == current) leaseDiagnostics.skip("unhealthy", "startup")
            } } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
              catch (_: Exception) {
                  if (leaseOperation == "state" || leaseOperation == "arm") leaseDiagnostics.skip("socket_error", leaseOperation)
                  publish()
              }
            if ((granted || (retainExistingLease && keep())) && generation.get() == current) {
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
     * session may arm. The owner's choices and certificate recovery use separate operations in the same
     * queue. The helper refuses to arm over a hold this session's own recovery made, so a removal in
     * progress keeps ADB open.
     */
    private fun reconcileLocked(current: Long, fresh: String, periodic: Boolean, operation: (String) -> Unit) {
        val state = if (granted) currentDaemon() else readOwnerState()
        when {
            state == null -> {
                // Structural su failure can coexist with an installed helper. A helper that has answered
                // in this runtime can become temporarily unavailable, and its outages still matter.
                val noRecoveryOwner = periodic && !recoveryOwnerSeen &&
                    (rootKnownUnusable() || !hasExecutableSu())
                leaseDiagnostics.skip("state_unavailable", record = !noRecoveryOwner)
            }
            !state.managed && !keep() -> Unit
            !state.managed && granted -> {
                operation("arm")
                endpoint.arm(fresh) { write ->
                    RemoteDebugSecurityTransitionGate.withLock {
                        generation.get() == current && keep() && transition { write(); true }
                    }
                }.also { if (it) { leaseDiagnostics.arm(); runCatching { helperOpened(false) } } else leaseDiagnostics.skip("arm_false", "arm") }
                operation("publish")
                publish()
                onClosed()
            }
            // The owner's Relaxed press whose give-back the helper refused, retried; any later press cancelled it.
            releaseOwed && !keep() -> {
                operation("recover")
                if (giveBackLocked { generation.get() == current && releaseOwed && !keep() }) releaseOwed = false
                operation("publish")
                publish()
            }
            else -> {
                operation("beat")
                if (endpoint.beat(fresh) { write -> RemoteDebugSecurityTransitionGate.withLock {
                    if (generation.get() == current && nonce == fresh) { write(); true } else false
                } }) leaseDiagnostics.beat() else leaseDiagnostics.skip("beat_false", "beat")
            }
        }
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
                stillCurrent() && !keep() && transition { helperOpened(true); write(); true }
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

    override fun hardened(): Boolean = hardened.invoke()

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
        if (!granted || hardened() || !keepOff() || !ManagedNetworkAdb.managed) return null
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
        if (fresh.isNotEmpty() && keep()) {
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
     * read. Any press cancels a give-back owed by an earlier one ([oweRelease]).
     */
    private fun beforePress() {
        releaseOwed = false
        runCatching { readOwnerState() }.getOrNull()?.let {
            ManagedNetworkAdb.managed = it.managed
            ManagedNetworkAdb.recoveryHold = it.recoveryHold
        }
    }

    /** The owner switched back to Relaxed mode and the helper refused to give back the lease Hardened mode held:
     *  the renewal asks again, until it is given back or the owner presses anything else about ADB. */
    override fun oweRelease() {
        releaseOwed = true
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

    override suspend fun request(op: String, args: JSONObject, admit: () -> Boolean, onPending: () -> Unit): PanelAssistantManageReply {
        fun refused(code: String = "invalid_value") = PanelAssistantManageReply("refused", code, null)
        // A held helper lock clears by itself, so Panel Assistant may send the same command again.
        // The wire code must be one the transport contract lists; the helper reason rides in the result.
        fun busy() = PanelAssistantManageReply("failed", "failed", JSONObject().put("code", "busy"))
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
        if (op != "adb.shell" && op != "adb.cmd" && args.length() != 0 && !leasedPrepare && release == null &&
            !(op == "adb.ready" && args.length() == 1 && args.opt("include_build_id") is Boolean)) return refused()
        return withContext(dispatcher) {
            if (op == "adb.shell" || op == "adb.recover" || typed != null) {
                fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                // A typed approval binds the verb and its exact arguments, never only the op.
                val payload = if (typed != null) "$op:$requestNonce:${typed.first}:${sha256(typed.second.joinToString("\n").toByteArray(Charsets.US_ASCII))}"
                    else "$op:$requestNonce:$timeout:${sha256(command ?: ByteArray(0))}"
                var approval: io.panelassistant.android.http.DeferredSessionApproval? = null
                var approvalEpoch = 0L
                try {
                    while (true) {
                        var needsApproval = false
                        var refusal = "expired"
                        // Shell execution has its own serial queue. Approval waits and long shell
                        // replies must not hold healthy-app heartbeat or recovery behind this gate.
                        fun attempt(): PanelAssistantManageReply? {
                            if (!currentRequest()) return refused("expired")
                            val submit: (() -> Unit) -> Boolean = { write ->
                                RemoteDebugSecurityTransitionGate.withLock {
                                    when {
                                        !currentRequest() -> false
                                        hardened() && approval == null -> {
                                            needsApproval = true
                                            approvalEpoch = RemoteDebugSecurityTransitionGate.authorityEpoch()
                                            false
                                        }
                                        hardened() && (approvalEpoch != RemoteDebugSecurityTransitionGate.authorityEpoch() || approval?.consume?.invoke() != true) -> {
                                            refusal = "approval_timeout"
                                            false
                                        }
                                        op == "adb.recover" -> transition { helperOpened(true); write(); true }
                                        else -> { write(); true }
                                    }
                                }
                            }
                            return try {
                                if (typed != null) {
                                    when (val answer = endpoint.command(typed.first, typed.second, submit)) {
                                        is LocalAdbCommandReply.Fields -> PanelAssistantManageReply("applied", null,
                                            JSONObject().put("ok", true).put("fields", JSONObject(answer.fields as Map<*, *>)))
                                        LocalAdbCommandReply.Busy -> busy()
                                        is LocalAdbCommandReply.Refused ->
                                            if (answer.code == "busy") busy()
                                            else PanelAssistantManageReply("refused", "failed", JSONObject().put("code", answer.code))
                                        null -> if (needsApproval) null else refused(refusal)
                                    }
                                } else if (op == "adb.shell") {
                                    val result = endpoint.shell(requireNotNull(command), requireNotNull(timeout).toInt(), submit)
                                    if (result != null) PanelAssistantManageReply("applied", null, result)
                                    else if (needsApproval) null else refused(refusal)
                                } else {
                                    when (endpoint.recover(requestNonce, submit)) {
                                        true -> {
                                            // Panel Assistant's own recovery (a removal) changes no owner setting.
                                            ManagedNetworkAdb.panelAssistantHold = true
                                            publish(); PanelAssistantManageReply("applied", null, JSONObject().put("enabled", true))
                                        }
                                        false -> {
                                            if (runCatching { readOwnerState()?.managed }.getOrNull() == true) runCatching { helperOpened(false) }
                                            PanelAssistantManageReply("failed", "local_adb_unavailable", null)
                                        }
                                        null -> if (needsApproval) null else refused(refusal)
                                    }
                                }
                            } catch (_: Exception) {
                                PanelAssistantManageReply("failed", "local_adb_unavailable", null)
                            }
                        }
                        val reply = if (op == "adb.recover") withEffects { attempt() } else shells.withLock { attempt() }
                        if (reply != null) return@withContext reply
                        approval?.cancel?.invoke()
                        approval = authorize(payload, onPending, ::currentRequest)
                        approval.refusal?.let { return@withContext refused(it) }
                    }
                } finally {
                    approval?.cancel?.invoke()
                }
            }
            withEffects {
                if (!currentRequest()) return@withEffects refused("expired")
                try {
                    val result = when (op) {
                        "adb.prepare" -> if (leasedPrepare) {
                            val asset = recoveryAsset ?: return@withEffects refused("unknown_command")
                            asset.prepareLeased() ?: return@withEffects refused()
                        } else prepare()
                        "adb.release" -> {
                            val asset = recoveryAsset ?: return@withEffects refused("unknown_command")
                            asset.release(requireNotNull(release)) {
                                readOwnerState()?.buildId?.takeIf { currentRequest() }
                            }
                            JSONObject().put("released", true)
                        }
                        "adb.ready" -> {
                            val state = publish()
                            JSONObject().put("ready", state != null).put("managed", state?.managed == true).put("recovery_hold", state?.recoveryHold == true).put("security_unverified", state?.securityUnverified == true).also {
                                if (args.opt("include_build_id") == true) it.put("build_id", state?.buildId ?: JSONObject.NULL)
                            }
                        }
                        else -> return@withEffects refused("unknown_command")
                    }
                    PanelAssistantManageReply("applied", null, result)
                } catch (_: Exception) {
                    val code = if (leasedPrepare || release != null) "failed" else "local_adb_unavailable"
                    PanelAssistantManageReply("failed", code, null)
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

        /** What the on-panel approval prompt says each typed command will do. */
        val TYPED_COMMAND_SUMMARY: Map<String, String> = mapOf(
            "PA_IDENTITY" to "Read the panel's identity for Panel Assistant",
            "PA_REPAIR" to "Repair the panel app's permissions",
            "PA_HOME" to "Make the panel app the home screen",
            "PA_ADMIN" to "Make the panel app a device administrator",
            "PA_VENDOR" to "Apply the panel maker's settings for the panel app",
            "PA_RESTORE" to "Restore the panel's saved settings",
            "PA_OBSERVE" to "Read the panel's app and home screen state",
            "PA_HANDBACK" to "Give the home screen back before removal",
        )

        /** The verb of a typed command's approval payload, or null for any other payload. */
        fun approvalSummary(payload: String): String {
            val fields = payload.split(':')
            return fields.takeIf { it.size == 4 && it[0] == "adb.cmd" }?.let { TYPED_COMMAND_SUMMARY[it[2]] }
                ?: "Run Panel Assistant maintenance"
        }

        fun create(context: Context, scope: CoroutineScope, config: Config, daemon: Daemon = HelperClient, dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO): LocalAdbRuntime {
            val staging = LocalAdbAsset(context)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val leaseDiagnostics = LocalAdbLeaseDiagnostics()
            LocalAdbLeaseDiagnosticHolder.install(leaseDiagnostics)
            return LocalAdbRuntime(scope, RootLocalAdbEndpoint(daemon), { config.hardenedSecurityEnabled }, staging::prepare, {
                daemon.supportsAdbRecovery()
            }, dispatcher = dispatcher, authorize = { payload, pending, admitted ->
                io.panelassistant.android.http.awaitSessionApproval(
                    io.panelassistant.android.security.SensitiveOperation.LOCAL_ADB_MAINTENANCE,
                    payload, approvalSummary(payload), io.panelassistant.android.security.LocalApprovalBroker.instance, pending, admitted = admitted,
                )
            }, onClosed = { io.panelassistant.android.control.AdbController(context, config).resealManagedHardened() }, healthy = {
                kotlinx.coroutines.withTimeoutOrNull(1_000L) {
                    kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { acknowledgement ->
                        main.post { if (acknowledgement.isActive) acknowledgement.resume(true) }
                    }
                } == true
            }, rootKnownUnusable = { Su.rootKnownUnusable() }, daemon = daemon, leaseDiagnostics = leaseDiagnostics,
                keepOff = { config.adbKeepOff },
                helperOpened = { open -> io.panelassistant.android.control.adbOpenedByHelper(config, open) },
                ownerChoices = { Config.adbOwnerChoiceEpoch.get() },
                migrationDue = { config.takeAdbLeaseMigration() }, recoveryAsset = staging,
                // Stock firmware can report EACCES from PATH lookup even when no su is executable.
                hasExecutableSu = { suSearchPath().any { File(it, "su").canExecute() } })
                .also { ManagedNetworkAdb.owner = it }
        }
    }
}

internal class RootLocalAdbEndpoint(private val daemon: Daemon = HelperClient) : LocalAdbEndpoint {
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

    override fun state(): LocalAdbState? = runCatching {
        exchange("STATUS")?.let { input ->
            val fields = line(input).split(' ')
            check(fields.size == 6 && fields[0] == "READY" && fields[1] == "1" && fields[2].matches(Regex("[0-9a-f]{64}")) && fields[3] in listOf("0", "1") && fields[4] in listOf("0", "1") && fields[5] in listOf("0", "1"))
            LocalAdbState(fields[3] == "1", fields[4] == "1", fields[5] == "1", fields[2])
        }
    }.getOrNull()
    override fun arm(nonce: String): Boolean = command("ARM $nonce") == true
    override fun beat(nonce: String): Boolean = command("BEAT $nonce") == true
    override fun arm(nonce: String, submit: (() -> Unit) -> Boolean): Boolean = command("ARM $nonce", submit) == true
    override fun beat(nonce: String, submit: (() -> Unit) -> Boolean): Boolean = command("BEAT $nonce", submit) == true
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
