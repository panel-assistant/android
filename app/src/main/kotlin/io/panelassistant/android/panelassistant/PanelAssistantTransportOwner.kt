package io.panelassistant.android.panelassistant

import android.util.Log
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.haOriginChanges
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaAuthenticationException
import io.panelassistant.android.util.HaTransportFault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** One authenticated socket to Home Assistant, already past `auth_ok`. */
internal interface PanelAssistantTransportConnection {
    suspend fun send(text: String)

    /**
     * The next text frame, or null when [timeoutMs] passes first. A timeout must not consume a frame:
     * losing a `session_closed` event at a timeout boundary would leave a session-less socket that
     * still answers pings, and nothing would ever reconnect it.
     */
    suspend fun receive(timeoutMs: Long): String?

    suspend fun close()

    /** One binary frame: a voice turn's handler byte and its PCM. Safe beside [send] from another coroutine. */
    suspend fun sendBinary(bytes: ByteArray): Unit = throw UnsupportedOperationException("binary frames")

    /** The address this socket connected to, or null when it is not known; recorded when the hello is accepted. */
    val connectedPeer: java.net.InetAddress? get() = null
}

/** The panel's synchronised voice player, which Panel Assistant streams to over Sendspin inside the session. */
internal interface PanelAssistantVoiceStreamPeer {
    /** The panel's Sendspin client id (its persisted public key), or null when the player cannot run here. */
    fun clientId(): String?

    /** The session granted the stream: connect, sending each of the player's messages to [send] in order. */
    fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit = {}, send: (frame: ByteArray, text: Boolean) -> Unit)

    /** One message Panel Assistant sent; called in session order. */
    fun receive(frame: ByteArray, text: Boolean)

    /** A frame's stream identity stays with it through native playback. */
    fun receive(frame: ByteArray, text: Boolean, streamId: String?) = receive(frame, text)

    /** Permit this stream to open the speaker in the current native session. Returns an exact revoker. */
    fun permitOutput(streamId: String, broadcast: Boolean = false): () -> Unit = {}

    /** This stream ended locally without successful speaker playback. */
    fun outputDeclined(streamId: String): Boolean = false

    /** The speaker was muted or turned all the way down when it opened for this stream. */
    fun outputSilent(streamId: String): Boolean = false

    /** The current native session has finished this stream, independently of the wire receipt. */
    fun nativeEnded(streamId: String): Boolean = false

    /** Silence this stream even if its writer has not started yet. */
    fun retire(streamId: String) = Unit

    /** Capture this native session's output so playback can await its release even after reconnect. */
    fun captureDrain(streamId: String): suspend () -> Unit = {}

    /** Wait for retired streams to give up the physical speaker. */
    suspend fun awaitRetiredOutput() = Unit

    /** Silence the stream playing now, and any that starts, until [unmute]. */
    fun mute()

    fun unmute()

    /** The session that opened the stream ended. */
    fun close()
}

internal fun interface PanelAssistantTransportConnector {
    /** Opens and authenticates; throws [HaAuthenticationException] when Home Assistant rejects the token. */
    suspend fun connect(baseUrl: String, accessToken: String): PanelAssistantTransportConnection
}

/** Everything a session is opened for. Equal demand never disturbs a live session. */
internal data class PanelAssistantTransportDemand(
    /**
     * The credential's stable identity, deliberately not the access token: an access-token refresh by
     * any consumer leaves this equal, so a healthy session is never recycled because a token rolled.
     */
    val credential: HaAuthOwner,
    val identity: PanelAssistantHelloIdentity,
    val routeEpoch: Long = 0L,
    /** A newly selected dashboard needs an authenticated filter session scoped to it. */
    val filterDashboard: String? = null,
    /** Only a switch into or out of the built-in renderer can change the dashboard snapshot offer in hello. */
    val builtinDashboard: Boolean = false,
)

/**
 * Demand for the transport, or null when there is nothing to connect with: no Home Assistant address,
 * no credential, or no panel identity for `hello` to carry.
 */
internal fun panelAssistantTransportDemand(
    credential: HaAuthOwner,
    accessTokenPresent: Boolean,
    identity: PanelAssistantHelloIdentity,
): PanelAssistantTransportDemand? {
    if (credential.url.isBlank()) return null
    if (credential.refreshToken.isBlank() && !accessTokenPresent) return null
    if (identity.did == null) return null
    return PanelAssistantTransportDemand(credential, identity)
}

internal enum class PanelAssistantTransportPhase { STOPPED, CONNECTING, HANDSHAKING, CONNECTED, WAITING }

/** What the panel's local control plane reports about the transport: codes and facts, no display text. */
internal data class PanelAssistantTransportFacts(
    val phase: PanelAssistantTransportPhase,
    /** The owner's last refusal or retry code, null while none applies. */
    val refusal: String?,
) {
    /** The `panel_assistant_transport` object of `GET /api/v1/status`. */
    fun statusJson(): String =
        JSONObject().put("phase", phase.name.lowercase()).putOpt("refusal", refusal).toString()
}

internal data class PanelAssistantTransportStatus(
    val phase: PanelAssistantTransportPhase = PanelAssistantTransportPhase.STOPPED,
    /** Consecutive attempts since the last accepted `hello`. */
    val attempt: Int = 0,
    /** The code that put the owner on the slow schedule, or the last refusal on the fast one. */
    val refusal: String? = null,
    val slowRetry: Boolean = false,
    val session: PanelAssistantSession? = null,
) {
    fun liveUpdatePolicy(): PanelAssistantUpdatePolicy? =
        session?.updatePolicy.takeIf { phase == PanelAssistantTransportPhase.CONNECTED }

    /** Log form. Carries no credential, identity or session token. */
    fun describe(): String = buildString {
        append(phase.name.lowercase())
        if (attempt > 0) append(" attempt=").append(attempt)
        refusal?.let { append(" refusal=").append(it) }
        if (slowRetry) append(" slow")
        session?.let {
            append(" protocol=").append(it.protocol)
            append(" integration=").append(it.integrationVersion)
            append(" capabilities=").append(it.capabilities)
        }
    }
}

/**
 * The panel's long-lived native-transport socket to Panel Assistant (protocol specification section 3).
 *
 * It owns connection, reconnect and backoff: Home Assistant cannot dial a panel, so nothing else ever
 * retries. Unlike the exact-entity stream owner it never parks. Network and protocol failures retry
 * on full-jitter exponential backoff from [backoffBaseMs] to [backoffMaxMs], and the attempt counter
 * resets only on an accepted `hello`. Two conditions move to the fixed [slowRetryMs] schedule instead:
 * a token still rejected after one forced refresh, and terminal `hello` refusals. A panel waiting
 * for identity or account confirmation retries every 5 seconds, so approval becomes visible promptly.
 * Every wait, slow or fast, ends early on [nudge] (the default network returned) and on a demand
 * change (the credential or identity moved).
 *
 * `unknown_command` is also what a Home Assistant restart looks like from here: Core accepts
 * WebSocket connections before custom integrations finish loading. Within [warmupWindowMs] of demand
 * starting or a session ending, this code stays on the fast schedule, so a restart costs seconds
 * rather than the slow interval.
 *
 * Credentials come from the shared [HaApiSessionProvider]; this owner holds no token cache. It sends
 * `hello`, protocol pings, the [reporter]'s `report_state` requests on a session granted `state`,
 * and the answers to the commands a session delivers, which run on the panel's own command authority
 * through [commands]. A hello refused `entry_removed` waits on the slow schedule like any terminal
 * refusal, until the panel is added again.
 */
internal class PanelAssistantTransportOwner(
    private val scope: CoroutineScope,
    private val auth: HaApiSessionProvider,
    private val connector: PanelAssistantTransportConnector,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Returns a value in `[0, bound]`; injected so a test can pin the jitter. */
    private val jitter: (bound: Long) -> Long = { bound -> Random.nextLong(bound + 1) },
    private val backoffBaseMs: Long = 1_000L,
    private val backoffMaxMs: Long = 60_000L,
    private val slowRetryMs: Long = 15L * 60_000L,
    private val warmupWindowMs: Long = 10L * 60_000L,
    private val pingIntervalMs: Long = 30_000L,
    private val pongTimeoutMs: Long = 15_000L,
    private val helloTimeoutMs: Long = 15_000L,
    private val closeTimeoutMs: Long = 2_000L,
    private val log: (String) -> Unit = { message -> Log.i(TAG, message) },
    /** Null reports no state and offers no capability, exactly as the handshake-only slice did. */
    private val reporter: PanelAssistantStateReporter? = null,
    /** Samples the running panel and finds its hardware before each hello; false when its runtime was replaced. */
    private val observeForHello: suspend () -> Boolean,
    /** Null offers neither commands nor approval. */
    private val commands: PanelAssistantCommandSink? = null,
    /** Null offers no `management`, so Panel Assistant reads and writes this panel over HTTP. */
    private val management: PanelAssistantManagement? = null,
    private val withReclaimBinding: (PanelAssistantTransportDemand, () -> String?) -> String? = { _, action -> action() },
    private val approvalTtlMs: Long = io.panelassistant.android.security.ApprovalBroker.DEFAULT_TTL_MS,
    /** Evidence that a Panel Assistant answers this panel: an accepted hello, or an enrollment refusal only it sends. */
    private val onConnected: () -> Unit = {},
    private val onLifecycleNotice: (io.panelassistant.android.sensors.HaLifecycleNotice) -> Unit = {},
    private val onLifecycleSocketAuthenticated: () -> Unit = {},
    private val onLifecycleAuthenticated: () -> Unit = {},
    private val onLifecycleDisconnected: () -> Unit = {},
    private val onLifecycleRetired: () -> Unit = {},
    /** The Assist satellite; null, or one reporting no configuration, offers no `voice`. */
    private val voice: PanelAssistantVoice? = null,
    /** The synchronised voice stream; null, or one whose player has no client id, offers no `voice_stream_session`. */
    private val voiceStream: PanelAssistantVoiceStream? = null,
    /** Fresh interface addresses for each hello; independent of demand identity. */
    private val addresses: () -> List<String> = { emptyList() },
    /** Probe live routes for each hello using this demand's renderer selection; null states nothing. */
    private val screenAccess: (builtinDashboard: Boolean) -> JSONObject? = { null },
    private val onConnection: suspend (HaApiSession, PanelAssistantSession, (() -> Unit) -> Unit) -> Boolean =
        { _, _, _ -> true },
    /** An update, backup or restore is part way: moving to another address would break it off. */
    private val operationRunning: () -> Boolean = { false },
    /** The move to the preferred address once it is back, else null; it answers whether it was recorded. */
    private val checkPreferred: suspend () -> (() -> Boolean)? = { null },
    private val onTransportFailure: (HaConnectionRoute) -> Unit = {},
    private val isManagedRoute: (HaConnectionRoute) -> Boolean = { false },
    private val readdSetupProof: (HaConnectionRoute) -> String? = { null },
    /** The current session's Home Assistant refused the hello `entry_removed`: its Panel Assistant removed this panel. */
    private val onEntryRemoved: (io.panelassistant.android.sensors.HaApiSession, String?) -> Unit = { _, _ -> },
    private val logs: PanelAssistantLogs? = null,
    /** Wake clips to hand over (section 29); null makes no `wake_clips` offer. */
    private val wakeClips: io.panelassistant.android.assist.WakeClips? = null,
    /** This panel's usual restart times by reason, read for each hello; null states nothing. */
    private val restartTimes: () -> JSONObject? = { null },
    /** Moves each wake clip's WAV to the upload slot Panel Assistant opens for it, on the session's own credential. */
    private val blobs: PanelAssistantBlobs = PanelAssistantBlobs(auth),
    private val notifications: PanelNotificationSink? = null,
    private val notificationAudio: PanelNotificationAudioSink? = null,
    /** The live notification session observes changes without reopening the transport. */
    private val notificationConfig: Config? = null,
    private val retireNotificationAudio: (Any) -> Unit = {},
    /** Where the applied shared-settings revision is kept; null serves no `shared_settings.apply` and makes no offer. */
    private val sharedSettings: PanelAssistantSharedSettingsStore? = null,
    /** The Bluetooth proxy sender; null on a panel without BLE hardware, which makes no offer. */
    private val bluetooth: PanelAssistantBluetooth? = null,
    /** The panel's presence offer, its restatement and its Home Assistant reads; null makes no offer and no read. */
    private val requests: PanelAssistantSessionRequests? = null,
    /** Dormant evidence publisher: only an explicitly injected reporter offers `entity_filter`. */
    private val filterReporter: PanelAssistantFilterReporter? = null,
    /** Optional source-context binding for the same dormant evidence reporter. */
    private val filterLoads: PanelAssistantFilterLoadOwner? = null,
    filterRecovery: PanelAssistantEntityFilterRecovery? = null,
    /** Resamples captured renderer status after a successful entity-filter management reply send. */
    private val onFilterApplied: () -> Unit = {},
    /** Capture identity before learning a hello; release its document only after that grant opens. */
    private val prepareFilterDocument: suspend (io.panelassistant.android.sensors.HaApiSession, PanelAssistantSession, (() -> Unit) -> Unit) -> (() -> Unit)? =
        { _, _, _ -> null },
    private val onFilterUnsupported: (io.panelassistant.android.sensors.HaApiSession, PanelAssistantSession, (() -> Unit) -> Unit) -> Unit = { _, _, _ -> },
    /** Posts a renderer wake. The renderer re-reads the admitted grant when it handles the wake. */
    private val onFilterGrantChanged: () -> Unit = {},
    private val timeSync: PanelAssistantTimeSync? = null,
) : AutoCloseable {
    // Capability loss can return selection to the local analyzer only in builds that still have one.
    private val filterRecovery = if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) null else filterRecovery

    init {
        require(filterLoads == null || filterLoads.reporter === filterReporter)
    }
    private val lock = Any()
    private val generation = AtomicLong()
    // Reclaim takes this only around final admission and unlink. Retirement never takes it around
    // cancellation, lifecycle callbacks, configuration access or network I/O.
    private val reclaimLock = Any()
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private data class RestartRequest(
        val scope: String,
        val reason: String,
        val expiresAtMs: Long,
        val acknowledged: CompletableDeferred<Boolean>,
    )
    private val restart = AtomicReference<RestartRequest?>()
    private val restartWake = Channel<Unit>(Channel.CONFLATED)

    /** A support report waiting to be handed to Panel Assistant; [answer] completes with its reference or null. */
    /** A report bound to the [session] that granted it: a replacement session fails it rather than sending it. */
    private class SupportReportRequest(val report: String, val session: PanelAssistantSession, val answer: CompletableDeferred<String?>)
    private val supportReports = java.util.concurrent.ConcurrentLinkedQueue<SupportReportRequest>()
    private val supportReportWake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Held for a generation's whole run, teardown included. The state reporter has no session identity, so
     * a replaced generation still closing it must finish before the next one opens it, or its late close
     * would switch reporting off for the new session. A generation cancelled while waiting never takes it.
     */
    private val sessions = Mutex()
    private var demand: PanelAssistantTransportDemand? = null
    private var job: Job? = null
    private var stopped = false
    /** Runs with or without a session, whose retries may be further apart than what a power cut may lose. */
    private val logSaver = logs?.let {
        scope.launch(workerDispatcher) { while (true) { delay(PanelAssistantLogs.SAVE_MS); it.save() } }
    }
    // Route retries may keep the lease, but a different sign-in must earn its own accepted grant.
    @Volatile private var certificateLeaseOwner: HaAuthOwner? = null

    @Volatile
    var status: PanelAssistantTransportStatus = PanelAssistantTransportStatus()
        private set
    private var lastLoggedStatus: PanelAssistantTransportStatus? = null

    /**
     * A document-scoped observer for this owner's optional load binding. The trusted native caller
     * supplies currently embodied filter status; neither this factory nor the page enables reporting.
     * Close the returned port with its document. Connection retirement remains this owner's job.
     */
    fun createFilterObserver(
        applied: () -> PanelAssistantFilterReporter.Applied?,
    ): PanelAssistantFilterObserverPort? = createFilterObserver(null, applied)

    fun createFilterObserver(
        expectedLife: String?,
        applied: () -> PanelAssistantFilterReporter.Applied?,
    ): PanelAssistantFilterObserverPort? = synchronized(lock) {
        if (stopped) null else filterLoads?.let { PanelAssistantFilterObserverPort(it, expectedLife, applied) }
    }

    /** Start, replace or stop the session to match [next]. An equal demand is a no-op. */
    fun replaceDemand(next: PanelAssistantTransportDemand?) {
        val run: Long
        synchronized(lock) {
            if (stopped) return
            if (next == demand && (next == null || job?.isActive == true)) return
            run = synchronized(reclaimLock) { generation.incrementAndGet() }
            filterRecovery?.pause()
            closeFilterGrant()
            job?.cancel()
            job = null
            // A session replaced for the same Home Assistant (a re-chosen route, a new app version) keeps
            // its restart notice: the successor's hello reports the current phase. Only another Home
            // Assistant, or none, retires it.
            val previous = demand
            val credentialChanged = previous?.credential != next?.credential
            if (credentialChanged) certificateLeaseOwner = null
            if (credentialChanged || previous?.routeEpoch != next?.routeEpoch) timeSync?.retire()
            val sameHomeAssistant = previous != null && next != null &&
                !haOriginChanges(previous.credential.url, next.credential.url)
            logs?.authority(next?.credential)
            demand = next
            if (!sameHomeAssistant) {
                onLifecycleRetired()
                reporter?.withdrawn()
            }
            // Replacement cancels this session immediately, even while its socket teardown keeps the
            // next generation behind the run mutex. No retired hello may authorize an update meanwhile.
            status = PanelAssistantTransportStatus(
                phase = if (next == null) PanelAssistantTransportPhase.STOPPED else PanelAssistantTransportPhase.CONNECTING,
            )
            if (next != null) {
                job = scope.launch(workerDispatcher) { sessions.withLock { runSource(run, next) } }
            }
        }
        if (next == null) publish(run, PanelAssistantTransportStatus())
    }

    /** Advisory count belongs only to the currently configured Home Assistant account. */
    fun expectedEntityCount(owner: HaAuthOwner): Int? = synchronized(lock) {
        status.session?.expectedEntityCount.takeIf {
            demand?.credential == owner && status.phase == PanelAssistantTransportPhase.CONNECTED
        }
    }

    /** End any pending wait now; used when the default network becomes available. */
    fun nudge() {
        nudges.trySend(Unit)
    }

    /** The same bounded notice feeds the socket and the existing HTTP health poll. */
    fun announceRestart(scope: String, reason: String, expectedBackMs: Long): CompletableDeferred<Boolean> {
        require(scope in setOf("app", "panel"))
        require(reason in setOf("update", "settings", "recovery", "reboot"))
        require(expectedBackMs in 1..300_000L)
        val answer = CompletableDeferred<Boolean>()
        val notice = RestartRequest(scope, reason, monotonicMillis() + expectedBackMs, answer)
        restart.getAndSet(notice)?.acknowledged?.complete(false)
        if (status.phase == PanelAssistantTransportPhase.CONNECTED && status.session != null) {
            restartWake.trySend(Unit)
        } else {
            answer.complete(false)
        }
        return answer
    }

    /**
     * Hand [report] to Panel Assistant to upload, when the current session granted `support_report`; null
     * otherwise, and the caller uploads it itself. The answer is the `PA-` reference, or null when Panel
     * Assistant could not send it or the session ended first. A caller that stops waiting completes it with
     * null, and a report still queued then is never sent.
     */
    fun sendSupportReport(report: String): CompletableDeferred<String?>? {
        val current = status
        val session = current.session ?: return null
        if (current.phase != PanelAssistantTransportPhase.CONNECTED ||
            !session.supportReport
        ) return null
        val answer = CompletableDeferred<String?>()
        supportReports.add(SupportReportRequest(report, session, answer))
        supportReportWake.trySend(Unit)
        return answer
    }

    fun restartHealthToken(): String {
        val notice = restart.get() ?: return ""
        val remaining = notice.expiresAtMs - monotonicMillis()
        return if (remaining > 0) " pa_restarting=${notice.scope},${notice.reason},$remaining" else ""
    }

    /** This owner's current phase and refusal. */
    fun facts(): PanelAssistantTransportFacts {
        val current = status
        return PanelAssistantTransportFacts(current.phase, current.refusal)
    }

    override fun close() {
        restart.get()?.acknowledged?.complete(false)
        synchronized(lock) {
            if (stopped) return
            stopped = true
            synchronized(reclaimLock) { generation.incrementAndGet() }
            timeSync?.retire()
            filterRecovery?.pause()
            onLifecycleRetired()
            job?.cancel()
            job = null
            demand = null
            logSaver?.cancel()
            logs?.close()
            closeFilterGrant()
        }
        status = PanelAssistantTransportStatus()
    }

    /** Serialize reporting with demand retirement, so an old session cannot overwrite its successor. */
    private fun lifecycleCurrent(run: Long, report: () -> Unit) = synchronized(lock) {
        if (generation.get() == run && !stopped) report()
    }

    /** [sessionEnded]: this demand's session ended and its successor may resume the same grant. */
    private fun closeFilterGrant(sessionEnded: Boolean = false) {
        val wasGranted = filterLoads?.retireGrant(sessionEnded) == true
        filterReporter?.close()
        if (wasGranted) onFilterGrantChanged()
    }

    private sealed interface Retry {
        val refusal: String?

        data class Fast(override val refusal: String? = null, val certificateBinding: HaConnectionRoute? = null) : Retry
        data class Slow(override val refusal: String) : Retry
    }

    private suspend fun runSource(run: Long, demand: PanelAssistantTransportDemand) {
        var attempt = 0
        var lastAttemptFailure: String? = null
        var forceAuth = false
        var authRefreshed = false
        var observeAfter = Long.MIN_VALUE
        val rejectedRoutes = mutableSetOf<String>()
        var warmUntil = monotonicMillis() + warmupWindowMs
        while (generation.get() == run) {
            val attemptJob = currentCoroutineContext()[Job]
            val recoveryActive = AtomicBoolean(true)
            val recoveryAttempt = filterRecovery?.capture(demand.credential.url) {
                generation.get() == run && recoveryActive.get() && attemptJob?.isActive == true
            }
            var answeredUnknown = false
            var hadSession = false
            var connection: PanelAssistantTransportConnection? = null
            var attemptedRoute: HaConnectionRoute? = null
            val retry: Retry = try {
                publish(run, PanelAssistantTransportStatus(PanelAssistantTransportPhase.CONNECTING, attempt))
                val session = auth.resolve(forceAuth)
                val token = session.accessToken
                // Keep bypassing a rejected cached token while a refresh is transiently blocked.
                if (token != null) forceAuth = false
                when {
                    token == null && session.rejected -> Retry.Slow(REFUSAL_CREDENTIAL_REJECTED)
                    // The credential is held but Home Assistant was not reachable: no route proved
                    // itself, or the token refresh failed in transport. Both carry typed evidence.
                    token == null && session.transientEvidence.fault != HaTransportFault.NONE ->
                        Retry.Fast(
                            REFUSAL_ROUTE_UNAVAILABLE,
                            certificateBinding = session.connectionFailure?.takeIf {
                                !session.notAttempted && it.binding.owner == demand.credential &&
                                    it.isBoundCertificateRefusal()
                            }?.binding,
                        )
                    // No credential is configured, or none could be judged yet.
                    token == null -> Retry.Fast(REFUSAL_CREDENTIAL_UNAVAILABLE)
                    // The credential moved while it was being resolved. The service replaces the
                    // demand for the new credential; until then this generation does not use it.
                    session.owner != demand.credential -> Retry.Fast(REFUSAL_CREDENTIAL_UNAVAILABLE)
                    else -> {
                        // This pass registers the channels of the hardware it finds. Described before it, a new
                        // process left them out, and its first session closed as soon as the pass added them.
                        // Before the socket, so no connection waits on it and no route is blamed for it. One
                        // that hangs must not keep the panel offline, so the wait is bounded. Retries that
                        // reach no session, perhaps for days, share one for a minute.
                        if (reporter != null && monotonicMillis() >= observeAfter) {
                            val current = withTimeoutOrNull(HELLO_OBSERVATION_MS) { observeForHello() }
                            if (current == false) throw PanelAssistantProtocolException("panel state owner changed during hello")
                            if (current == true) observeAfter = monotonicMillis() + HELLO_OBSERVATION_FRESH_MS
                        }
                        attemptedRoute = session.route
                        val opened = connector.connect(session.baseUrl, token)
                        connection = opened
                        lifecycleCurrent(run, onLifecycleSocketAuthenticated)
                        publish(run, PanelAssistantTransportStatus(PanelAssistantTransportPhase.HANDSHAKING, attempt))
                        val streamClientId = voiceStream?.clientId()
                        val localAdbOffered by lazy { management?.localAdb?.offered() == true }
                        val offered = PanelAssistantTransportProtocol.CAPABILITIES.filter { capability ->
                            when (capability) {
                                PanelAssistantTransportProtocol.CAPABILITY_STATE -> reporter != null
                                PanelAssistantTransportProtocol.CAPABILITY_LOGS -> logs != null
                                PanelAssistantTransportProtocol.CAPABILITY_NOTIFICATIONS,
                                PanelAssistantTransportProtocol.CAPABILITY_NOTIFICATION_RICH,
                                -> notifications != null
                                PanelAssistantTransportProtocol.CAPABILITY_VOICE -> voice?.offered() == true
                                PanelAssistantTransportProtocol.CAPABILITY_MEDIA,
                                PanelAssistantTransportProtocol.CAPABILITY_UNKNOWN_STATE,
                                -> reporter != null
                                PanelAssistantTransportProtocol.CAPABILITY_VOICE_STREAM_SESSION -> streamClientId != null
                                PanelAssistantTransportProtocol.CAPABILITY_LOCAL_ADB,
                                PanelAssistantTransportProtocol.CAPABILITY_LOCAL_ADB_COMMANDS,
                                -> localAdbOffered
                                // The sidebar relay, its subscriptions and the bundle ride the management requests.
                                PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT,
                                PanelAssistantTransportProtocol.CAPABILITY_UI_SUBSCRIBE,
                                PanelAssistantTransportProtocol.CAPABILITY_UI_BUNDLE,
                                PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL,
                                -> management != null
                                else -> commands != null
                            }
                        }
                        val capabilities = offered + if (filterReporter != null) listOf(CAPABILITY_ENTITY_FILTER) else emptyList()
                        val offer = reporter?.offer()
                        val described = offer?.descriptors.orEmpty()
                        val presenceOffer = requests?.helloOffer()
                        val lightsOffer = requests?.helloLightsOffer()
                        val (outcome, helloId, offeredReaddProof) = handshake(
                            opened, demand, capabilities, described, offer?.unsupported.orEmpty(), streamClientId, presenceOffer,
                            setupProof = session.route?.let(readdSetupProof), lightsOffer = lightsOffer,
                        )
                        when (outcome) {
                            is PanelAssistantHelloOutcome.Accepted -> {
                                val accepted = outcome.session.copy(
                                    presenceOffer = presenceOffer, lightsOffer = lightsOffer, connectedPeer = opened.connectedPeer,
                                )
                                val documentReady = if (generation.get() == run && filterLoads != null) {
                                    if (CAPABILITY_ENTITY_FILTER in accepted.capabilities) {
                                        prepareFilterDocument(session, accepted) { action -> lifecycleCurrent(run, action) }
                                    } else {
                                        onFilterUnsupported(session, accepted) { action -> lifecycleCurrent(run, action) }
                                        null
                                    }
                                } else null
                                val bound = generation.get() == run &&
                                    onConnection(session, accepted) { write -> lifecycleCurrent(run, write) }
                                if (!bound || generation.get() != run) {
                                    throw PanelAssistantProtocolException("Home Assistant connection owner changed")
                                }
                                // Release is outside this owner's lock, with the captured attempt checked at Config's write.
                                filterRecovery?.accepted(recoveryAttempt, outcome.session.capabilities)
                                outcome.session.lifecycle?.let { notice -> lifecycleCurrent(run) { onLifecycleNotice(notice) } }
                                lifecycleCurrent(run, onLifecycleAuthenticated)
                                onConnected()
                                attempt = 0
                                observeAfter = Long.MIN_VALUE
                                authRefreshed = false
                                rejectedRoutes.clear()
                                publish(run, PanelAssistantTransportStatus(
                                    PanelAssistantTransportPhase.CONNECTED,
                                    session = outcome.session,
                                ))
                                hadSession = true
                                lastAttemptFailure = null
                                val reporting = reporter?.takeIf {
                                    PanelAssistantTransportProtocol.CAPABILITY_STATE in outcome.session.capabilities
                                }
                                val filtering = filterReporter?.takeIf { CAPABILITY_ENTITY_FILTER in outcome.session.capabilities }
                                val loading = filterLoads?.takeIf { filtering != null }
                                if (filtering == null) closeFilterGrant()
                                // Commands run only on a session that granted them.
                                val commanding = commands?.takeIf {
                                    PanelAssistantTransportProtocol.CAPABILITY_COMMANDS in outcome.session.capabilities
                                }?.let { sink ->
                                    PanelAssistantCommandProcessor(
                                        sink = sink,
                                        session = outcome.session,
                                        channels = described,
                                        monotonicMillis = monotonicMillis,
                                        approvalTtlMs = approvalTtlMs,
                                        baseUrl = session.baseUrl,
                                        log = log,
                                        acceptVoiceStream = { streamId, from, broadcast ->
                                            outcome.session.voiceStream != null && voiceStream?.accept(streamId, from, broadcast) == true
                                        },
                                    )
                                }
                                val speaking = voice?.takeIf {
                                    PanelAssistantTransportProtocol.CAPABILITY_VOICE in outcome.session.capabilities
                                }
                                val adbGranted = PanelAssistantTransportProtocol.CAPABILITY_LOCAL_ADB in outcome.session.capabilities
                                lifecycleCurrent(run) {
                                    certificateLeaseOwner = demand.credential.takeIf { outcome.session.haCertificateRecovery }
                                }
                                management?.localAdb?.session(outcome.session.token, adbGranted)
                                val streamGrant = outcome.session.voiceStream
                                val streaming = voiceStream?.takeIf { streamGrant != null }
                                val reason = try {
                                    lifecycleCurrent(run) {
                                        filtering?.open(outcome.session.token)
                                        if (loading != null) {
                                            loading.open(outcome.session.token)
                                            documentReady?.invoke()
                                            onFilterGrantChanged()
                                        }
                                    }
                                    logs?.open(outcome.session.logs.orEmpty(), outcome.session.logsStream)
                                    // Keyed like learned records: an access-token refresh keeps the queue, another account or
                                    // Home Assistant deletes it.
                                    wakeClips?.grant(outcome.session.wakeClips, io.panelassistant.android.HaConnectionRoutes.ownerKey(demand.credential))
                                    requests?.open(outcome.session.token, presenceOffer, lightsOffer, outcome.session.areaCommand)
                                    bluetooth?.open(outcome.session.bluetooth)
                                    // A retired session must not undo its own withdrawal.
                                    lifecycleCurrent(run) {
                                        reporting?.open(
                                            described,
                                            PanelAssistantTransportProtocol.CAPABILITY_UNKNOWN_STATE in outcome.session.capabilities,
                                        )
                                    }
                                    speaking?.open(
                                        opened, outcome.session.token, session.baseUrl, outcome.session.voiceRunPipeline,
                                        broadcastRoom = outcome.session.entryId.takeIf { outcome.session.broadcastAudio },
                                    )
                                    // Start the handshake only once initial sampling can no longer block its carrier.
                                    if (streaming != null && streamGrant != null) streaming.open(outcome.session.token, streamGrant)
                                    holdSession(
                                        run, opened, outcome.session, reporting, filtering, loading, commanding,
                                        speaking, streaming, demand, session, helloId,
                                    )
                                } finally {
                                    closeFilterGrant(sessionEnded = true)
                                    publish(run, PanelAssistantTransportStatus(PanelAssistantTransportPhase.WAITING, attempt))
                                    logs?.disconnect()
                                    wakeClips?.disconnect()
                                    bluetooth?.disconnect()
                                    requests?.close()
                                    speaking?.close()
                                    streaming?.close()
                                    commanding?.close()
                                    reporting?.close()
                                    management?.localAdb?.sessionEnded(outcome.session.token)
                                    // Every way an accepted session ends reopens the window: a Core
                                    // restart is a bare socket close, never a session_closed event.
                                    warmUntil = monotonicMillis() + warmupWindowMs
                                }
                                log("native transport session closed: ${reason.ifEmpty { "unspecified" }}")
                                if (reason in PanelAssistantTransportProtocol.REASONS_UNBOUND) lifecycleCurrent(run) { reporter?.withdrawn() }
                                // Another connection took this panel's session. Coming straight back
                                // would take it back, and two claimants would trade it every second.
                                if (reason == PanelAssistantTransportProtocol.REASON_SUPERSEDED) {
                                    Retry.Slow(REFUSAL_SESSION_SUPERSEDED)
                                } else {
                                    Retry.Fast(REFUSAL_SESSION_CLOSED)
                                }
                            }
                            is PanelAssistantHelloOutcome.Refused -> {
                                filterRecovery?.refused(recoveryAttempt, outcome.code)
                                answeredUnknown = outcome.code == PanelAssistantTransportProtocol.CODE_UNKNOWN_COMMAND
                                lifecycleCurrent(run, onLifecycleAuthenticated)
                                // A panel awaiting its owner's confirmation is managed by Panel Assistant, not missing it.
                                if (outcome.code in ENROLLMENT_REFUSALS) onConnected()
                                if (outcome.code == PanelAssistantTransportProtocol.CODE_ENTRY_REMOVED && generation.get() == run) {
                                    onEntryRemoved(session, offeredReaddProof)
                                }
                                refusalRetry(outcome.code, monotonicMillis() < warmUntil)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                // Ktor also throws CancellationException from a send on a socket Home Assistant has
                // just closed. Only this coroutine's own cancellation ends the owner; anything else is
                // a lost socket and retries like one.
                currentCoroutineContext().ensureActive()
                lifecycleCurrent(run, onLifecycleDisconnected)
                if (!hadSession) attemptedRoute?.let(onTransportFailure)
                Retry.Fast(REFUSAL_TRANSPORT).also {
                    val line = "native transport attempt failed: ${cancelled.javaClass.simpleName}"
                    if (line != lastAttemptFailure) {
                        lastAttemptFailure = line
                        log(line)
                    }
                }
            } catch (rejected: HaAuthenticationException) {
                val route = attemptedRoute
                when {
                    !authRefreshed -> {
                        authRefreshed = true
                        forceAuth = true
                        Retry.Fast(REFUSAL_AUTH_INVALID)
                    }
                    route != null && isManagedRoute(route) && rejectedRoutes.add(route.url) -> {
                        // A fresh managed token may still be usable through a proved peer.
                        onTransportFailure(route)
                        Retry.Fast(REFUSAL_AUTH_INVALID)
                    }
                    else -> {
                        rejectedRoutes.clear()
                        Retry.Slow(REFUSAL_AUTH_INVALID)
                    }
                }
            } catch (failure: Exception) {
                lifecycleCurrent(run, onLifecycleDisconnected)
                // A route that carried an accepted session reached Home Assistant; the session's end (a stall,
                // a dropped socket, a Core restart) is not the route's fault. Marking it failed sent the
                // reconnect to a peer address, and the dashboard rebuilt on every blip (ha-integration #25).
                // The reconnect still proves each address first, so a route that is really gone still yields.
                if (!hadSession) attemptedRoute?.let(onTransportFailure)
                // Network, TLS, frame bound, closed socket, malformed reply or liveness: never parks.
                Retry.Fast(
                    REFUSAL_TRANSPORT,
                    certificateBinding = attemptedRoute?.takeIf {
                        connection == null && it.owner == demand.credential &&
                            HaConnectionRoutes.isBoundHttpsOrigin(it.owner, it.url) &&
                            HaTransportFault.classify(failure) == HaTransportFault.TLS_TRUST
                    },
                ).also {
                    val line = "native transport attempt failed: ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
                    if (line != lastAttemptFailure) {
                        lastAttemptFailure = line
                        log(line)
                    }
                }
            } finally {
                recoveryActive.set(false)
                if (!answeredUnknown) filterRecovery?.pause()
                // A known-ended session cannot authorize updates while bounded socket cleanup waits.
                // This also covers an accepted hello whose setup failed before holdSession began.
                closeFilterGrant(sessionEnded = true)
                publish(run, PanelAssistantTransportStatus(PanelAssistantTransportPhase.WAITING, attempt))
                connection?.let { open ->
                    withContext(NonCancellable) {
                        withTimeoutOrNull(closeTimeoutMs) { runCatching { open.close() } }
                    }
                }
            }
            if (generation.get() != run) return
            val delayMs = when (retry) {
                is Retry.Fast -> {
                    attempt = nextAttempt(attempt)
                    if (retry.refusal in ENROLLMENT_REFUSALS) {
                        CONFIRMATION_RETRY_MS
                    } else {
                        backoffDelay(attempt)
                    }
                }
                is Retry.Slow -> {
                    attempt = nextAttempt(attempt)
                    slowRetryMs
                }
            }
            // Refused or signed out, as against out of reach for a while, which ends no call.
            if (retry is Retry.Slow || retry.refusal in ENROLLMENT_REFUSALS) lifecycleCurrent(run) { reporter?.withdrawn() }
            // Surface the native failure even when the dashboard remains admitted.
            val certificateBinding = (retry as? Retry.Fast)?.certificateBinding?.takeIf(auth::isCurrent)
            publish(run, PanelAssistantTransportStatus(
                PanelAssistantTransportPhase.WAITING,
                attempt,
                if (certificateBinding != null) REFUSAL_CERTIFICATE_UNTRUSTED else retry.refusal,
                slowRetry = retry is Retry.Slow,
            ))
            // A nudge that arrived while connected, or before Home Assistant answered with a reason to
            // wait slowly, describes a network that is already in use.
            if (hadSession || retry is Retry.Slow) nudges.tryReceive()
            val localAdb = management?.localAdb.takeIf {
                certificateBinding != null && certificateLeaseOwner == demand.credential
            }
            val recoveryWait = localAdb?.certificateRecoveryWaitMs()
            if (recoveryWait == 0L) localAdb.recoverCertificate {
                generation.get() == run && certificateLeaseOwner == demand.credential &&
                    certificateBinding != null && auth.isCurrent(certificateBinding)
            }
            // Probe again at the deadline. Only a fresh certificate refusal may reopen ADB.
            val retryWait = recoveryWait?.takeIf { it > 0 }?.let { minOf(delayMs, it) } ?: delayMs
            withTimeoutOrNull(retryWait) { nudges.receive() }
        }
    }

    private fun refusalRetry(code: String, warm: Boolean): Retry = when (code) {
        in ENROLLMENT_REFUSALS -> Retry.Fast(code)
        PanelAssistantTransportProtocol.CODE_UNKNOWN_COMMAND -> if (warm) Retry.Fast(code) else Retry.Slow(code)
        else -> Retry.Slow(code)
    }

    /** Screen view readiness as of this wire hello, so a retried hello states it afresh; a failing probe states nothing. */
    private fun screenAccessNow(builtinDashboard: Boolean): JSONObject? = try {
        screenAccess(builtinDashboard)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun handshake(
        connection: PanelAssistantTransportConnection,
        demand: PanelAssistantTransportDemand,
        offered: List<String>,
        described: List<PanelAssistantChannelDescriptor>,
        unsupported: List<String>,
        voiceStreamClientId: String?,
        presenceOffer: JSONObject? = null,
        setupProof: String? = null,
        lightsOffer: JSONObject? = null,
    ): Triple<PanelAssistantHelloOutcome, Long, String?> {
        val currentAddresses = try {
            addresses()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        val logOffer = logs?.hello()
        val sharedSettingsOffer = sharedSettings?.let(PanelAssistantSharedSettings::offer)
        val bluetoothOffer = bluetooth?.hello()
        val usualRestartTimes = runCatching(restartTimes).getOrNull()
        var helloOffered = offered
        // Offered whatever Panel notifications says, so the switch takes effect on the live session.
        var notificationAudioOffered = notificationAudio != null &&
            PanelAssistantTransportProtocol.CAPABILITY_NOTIFICATION_RICH in offered
        var offerRestFallback = PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL in helloOffered
        fun hasLegacyExtensions() = logOffer?.opt("reliable") == 1 || CAPABILITY_ENTITY_FILTER in helloOffered
        val fallbackOffers = buildList {
            if (notificationAudioOffered && offerRestFallback) {
                // Peers can support either extension independently.
                add(false to true)
                add(true to false)
            }
            if (notificationAudioOffered || (offerRestFallback && !hasLegacyExtensions())) add(false to false)
        }.iterator()
        var helloId = HELLO_ID
        var offeredReaddProof = setupProof
        fun hello() = PanelAssistantTransportProtocol.hello(
            helloId, demand.identity, helloOffered, described, unsupported, currentAddresses, voiceStreamClientId, logOffer,
            sharedSettingsOffer, bluetoothOffer, presenceOffer,
            restApiFallback = offerRestFallback, notificationAudio = notificationAudioOffered,
            readdSetupProof = offeredReaddProof, screenAccess = screenAccessNow(demand.builtinDashboard),
            wakeClips = wakeClips?.offered() == true,
            lights = lightsOffer, restartTimes = usualRestartTimes,
        )
        connection.send(hello())
        val deadline = monotonicMillis() + helloTimeoutMs
        while (true) {
            val remaining = deadline - monotonicMillis()
            if (remaining <= 0) throw PanelAssistantProtocolException("hello was not answered")
            val text = connection.receive(remaining)
                ?: throw PanelAssistantProtocolException("hello was not answered")
            val frame = parse(text)
            val outcome = PanelAssistantTransportProtocol.helloOutcome(
                frame, helloId, helloOffered,
                restApiFallback = offerRestFallback, notificationAudioOffered = notificationAudioOffered,
            ) ?: continue
            if (outcome !is PanelAssistantHelloOutcome.Refused ||
                frame.optJSONObject("error")?.opt("code") != PanelAssistantTransportProtocol.CODE_INVALID_FORMAT
            ) {
                return Triple(outcome, helloId, offeredReaddProof)
            }
            when {
                offeredReaddProof != null -> offeredReaddProof = null
                fallbackOffers.hasNext() -> {
                    val (rest, audio) = fallbackOffers.next()
                    offerRestFallback = rest
                    notificationAudioOffered = audio
                }
                hasLegacyExtensions() -> {
                    offerRestFallback = false
                    helloOffered = helloOffered - CAPABILITY_ENTITY_FILTER
                    logOffer?.remove("reliable")
                    logOffer?.remove("stream")
                }
                else -> return Triple(outcome, helloId, offeredReaddProof)
            }
            helloId++
            connection.send(hello())
        }
    }

    /**
     * Hold an accepted session until it ends. Returns the `session_closed` reason, or a local reason when
     * this panel ends it; throws when the socket fails or stops answering. Pings go out on a fixed
     * cadence, and a ping with no inbound frame of any kind within [pongTimeoutMs] means the socket is dead.
     *
     * This coroutine is the only sender on the connection, so message ids strictly increase in send order.
     * A child only receives frames; [reporting], when present, is asked for its next request whenever an
     * observation, a result or a deadline may have made one due.
     */
    private suspend fun holdSession(
        run: Long,
        connection: PanelAssistantTransportConnection,
        session: PanelAssistantSession,
        reporting: PanelAssistantStateReporter?,
        filtering: PanelAssistantFilterReporter?,
        loading: PanelAssistantFilterLoadOwner?,
        commanding: PanelAssistantCommandProcessor?,
        speaking: PanelAssistantVoice?,
        streaming: PanelAssistantVoiceStream?,
        demand: PanelAssistantTransportDemand,
        authenticated: HaApiSession,
        helloId: Long,
    ): String = coroutineScope {
        // Local filter-port receive bound only: suspend the reader rather than drop ACKs.
        // This is not a measured fleet throughput or transport-capacity claim.
        val frames = Channel<String>(if (filtering != null) 16 else Channel.UNLIMITED)
        val managing = management?.takeIf {
            PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT in session.capabilities
        // Parented on the owner, not this session scope: a snapshot build that cannot be interrupted must
        // never hold the session's teardown, and with it the reconnect, until it finishes.
        }?.let {
            PanelAssistantManagementRequests(
                scope, it, session, monotonicMillis, sharedSettings = sharedSettings, logs = logs,
                onEntityFilterApplied = onFilterApplied,
                route = authenticated.route,
                isSessionCurrent = { generation.get() == run },
                reclaimSession = authenticated,
                reclaimOwner = BackupReclaimAdmission { action ->
                    withReclaimBinding(demand) {
                        synchronized(reclaimLock) {
                            if (generation.get() == run) action() else "session_closed"
                        }
                    }
                },
            )
        }
        val notifying = notifications?.takeIf {
            PanelAssistantTransportProtocol.CAPABILITY_NOTIFICATIONS in session.capabilities
        }?.let { sink ->
            PanelAssistantNotifications(
                this, sink, session, demand.credential, authenticated.baseUrl, notificationAudio,
                sessionCurrent = { generation.get() == run },
                retireAudio = retireNotificationAudio,
                monotonicMillis = monotonicMillis,
                notificationConfig = notificationConfig,
                log = log,
            )
        }
        val reader = launch {
            try {
                while (true) connection.receive(pingIntervalMs)?.let { frames.send(it) }
            } catch (failure: Exception) {
                // Ktor reports a socket Home Assistant closed as a CancellationException too; only this
                // child's own cancellation is the end of the session rather than a lost socket.
                if (failure is CancellationException && !isActive) throw failure
                frames.close(failure)
            }
        }
        val clockSync = timeSync?.takeIf { requests != null }?.let { synchronizer ->
            launch {
                synchronizer.run(
                    sessionCurrent = { generation.get() == run },
                    publishCurrent = { publish -> lifecycleCurrent(run, publish) },
                )
            }
        }
        val reportAnswers = HashMap<Long, CompletableDeferred<String?>>()
        val clipBlobs = blobs.forSession(authenticated) { generation.get() == run }
        // On the owner's scope, off the session loop: a PUT blocked in I/O must never hold the session's teardown.
        val uploadClip: (io.panelassistant.android.assist.WakeClipUpload) -> Unit = { put ->
            scope.launch(workerDispatcher) {
                val ok = try {
                    clipBlobs.upload(put.token, put.bytes, io.panelassistant.android.assist.WakeClips.CONTENT_TYPE) != null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                wakeClips?.uploaded(put, ok, monotonicMillis())
            }
        }
        try {
            sessionLoop(run, connection, session, reporting, filtering, loading, commanding, managing, frames, speaking, streaming, notifying, helloId, reportAnswers, uploadClip)
        } finally {
            // This scope joins the cancelled clock reader before the caller closes the session requests.
            clockSync?.cancel()
            // A report handed over without an answer may or may not have been stored; the owner sees an error.
            reportAnswers.values.forEach { it.complete(null) }
            // Retire capture authority before coroutineScope waits for a cancelled socket reader.
            closeFilterGrant(sessionEnded = true)
            logs?.disconnect()
            bluetooth?.disconnect()
            notifying?.close()
            managing?.close()
            reader.cancel()
        }
    }

    private suspend fun sessionLoop(
        run: Long,
        connection: PanelAssistantTransportConnection,
        session: PanelAssistantSession,
        reporting: PanelAssistantStateReporter?,
        filtering: PanelAssistantFilterReporter?,
        loading: PanelAssistantFilterLoadOwner?,
        commanding: PanelAssistantCommandProcessor?,
        managing: PanelAssistantManagementRequests?,
        frames: Channel<String>,
        speaking: PanelAssistantVoice?,
        streaming: PanelAssistantVoiceStream?,
        notifying: PanelAssistantNotifications?,
        helloId: Long,
        // Support reports handed to Panel Assistant on this session, by request id; the caller fails the rest.
        reportAnswers: HashMap<Long, CompletableDeferred<String?>>,
        uploadClip: (io.panelassistant.android.assist.WakeClipUpload) -> Unit,
    ): String {
        var nextMessageId = helloId + 1
        // Ids of command_result requests awaiting their result, kept apart from report_state results.
        val answering = HashSet<Long>()
        val restartAnswers = HashMap<Long, CompletableDeferred<Boolean>>()
        var sentRestart: RestartRequest? = null
        var nextPingAt = monotonicMillis() + pingIntervalMs
        var pongDeadline: Long? = null
        if (reporting != null) log("native transport state reporting started")
        suspend fun send(text: String) {
            if (filtering == null) {
                connection.send(text)
                return
            }
            // A begin may arrive while another send is suspended. Bound every opt-in send, not
            // just filter requests, so cooperative writes cannot hide their result deadlines.
            val now = monotonicMillis()
            val remaining = minOf(
                PanelAssistantFilterReporter.RESULT_TIMEOUT_MS,
                loading?.nextDeadline()?.minus(now) ?: Long.MAX_VALUE,
                filtering.outstandingDeadline()?.minus(now) ?: Long.MAX_VALUE,
            )
            if (remaining <= 0L || withTimeoutOrNull(remaining) { connection.send(text); true } != true) {
                throw PanelAssistantProtocolException("filter-enabled transport send was not completed")
            }
        }
        fun checkAcknowledgements(now: Long) {
            if (loading?.expire(now) == true) {
                throw PanelAssistantProtocolException("filter source context was not acknowledged")
            }
            if (filtering?.expire(now) == true) {
                throw PanelAssistantProtocolException("filter batch was not acknowledged")
            }
            if (bluetooth?.expire(now) == true) {
                throw PanelAssistantProtocolException("Bluetooth batch was not acknowledged")
            }
        }
        var deferredCheck: Long? = null
        while (true) {
            // Check after dispatch, before another queued frame can postpone an unrelated timeout.
            deferredCheck?.let { checkAcknowledgements(it) }
            // Even a continuously dirty producer yields to the reader, and queued ACKs win over sends.
            if (filtering != null) yield()
            val queued = if (filtering != null) frames.tryReceive().getOrNull() else null
            val now = monotonicMillis()
            deferredCheck = if (queued != null) now else null
            if (queued == null) checkAcknowledgements(now)
            wakeClips?.expire(now)
            if (queued == null) {
                val notice = restart.get()
                if (notice != null && now >= notice.expiresAtMs) notice.acknowledged.complete(false)
                if (notice != null && notice !== sentRestart && !notice.acknowledged.isCompleted) {
                    send(PanelAssistantTransportProtocol.restartNotice(
                        nextMessageId, session.token, notice.scope, notice.reason, notice.expiresAtMs - now,
                    ))
                    restartAnswers[nextMessageId++] = notice.acknowledged
                    sentRestart = notice
                }
                val awaiting = pongDeadline
                if (awaiting != null && now >= awaiting) {
                    throw PanelAssistantProtocolException("Home Assistant stopped answering pings")
                }
                if (awaiting == null && now >= nextPingAt) {
                    val move = if (operationRunning()) null else checkPreferred()
                    // Asked again: a request received just before can start while the address is checked.
                    if (move != null && !operationRunning() && move()) return "preferred_route"
                    send(PanelAssistantTransportProtocol.ping(nextMessageId++))
                    pongDeadline = monotonicMillis() + pongTimeoutMs
                    nextPingAt = monotonicMillis() + pingIntervalMs
                    continue
                }
                if (commanding != null) {
                    commanding.pollApprovals(now)
                    val answer = commanding.next(nextMessageId)
                    if (answer != null) {
                        send(answer)
                        answering += nextMessageId++
                        continue
                    }
                }
                val notified = notifying?.next(nextMessageId)
                if (notified != null) {
                    send(notified)
                    answering += nextMessageId++
                    continue
                }
                val managed = managing?.next(nextMessageId)
                if (managed != null) {
                    send(managed)
                    managing.onSent(nextMessageId)
                    answering += nextMessageId++
                    continue
                }
                val requested = requests?.next(nextMessageId, session.token)
                if (requested != null) {
                    send(requested)
                    nextMessageId++
                    continue
                }
                val spoken = speaking?.next(nextMessageId) ?: streaming?.next(nextMessageId)
                if (spoken != null) {
                    send(spoken)
                    nextMessageId++
                    continue
                }
                val sourceRequest = loading?.next(nextMessageId, now)
                if (sourceRequest != null) {
                    send(sourceRequest)
                    nextMessageId++
                    continue
                }
                val filterBatch = filtering?.next(nextMessageId, now)
                if (filterBatch != null) {
                    send(filterBatch)
                    nextMessageId++
                    continue
                }
                if (reporting != null) {
                    reporting.expire(now)
                    reporting.descriptorChange()?.let { return "$REASON_DESCRIPTORS_CHANGED $it" }
                    val request = reporting.next(nextMessageId, session.token, now)
                    if (request != null) {
                        send(request)
                        nextMessageId++
                        continue
                    }
                }
                val bleBatch = bluetooth?.next(nextMessageId, now, session.token)
                if (bleBatch != null) {
                    send(bleBatch.toString())
                    nextMessageId++
                    continue
                }
                val report = generateSequence { supportReports.poll() }.firstOrNull { !it.answer.isCompleted }
                if (report != null &&
                    session.supportReport && report.session === session
                ) {
                    send(PanelAssistantTransportProtocol.sendSupportReport(nextMessageId, session.token, report.report))
                    reportAnswers[nextMessageId++] = report.answer
                    continue
                } else report?.answer?.complete(null)
                val logBatch = logs?.next(nextMessageId, now, session.token)
                if (logBatch != null) {
                    send(logBatch.toString())
                    nextMessageId++
                    continue
                }
                wakeClips?.takeUpload()?.let(uploadClip)
                val clip = wakeClips?.next(nextMessageId, now, session.token, PanelAssistantTransportProtocol.COMMAND_REPORT_WAKE_CLIP)
                if (clip != null) {
                    send(clip)
                    nextMessageId++
                    continue
                }
            }
            val due = listOfNotNull(pongDeadline ?: nextPingAt, reporting?.nextDeadline(now), filtering?.nextDeadline(now), loading?.nextDeadline(), commanding?.nextDeadline(now), logs?.deadline(), bluetooth?.deadline(now), wakeClips?.deadline()).min()
            val text = queued ?: select<String?> {
                frames.onReceive { it }
                reporting?.wake?.onReceive { null }
                filtering?.wake?.onReceive { null }
                loading?.wake?.onReceive { null }
                commanding?.wake?.onReceive { null }
                managing?.wake?.onReceive { null }
                notifying?.wake?.onReceive { null }
                restartWake.onReceive { null }
                supportReportWake.onReceive { null }
                speaking?.wake?.onReceive { null }
                streaming?.wake?.onReceive { null }
                logs?.wake?.onReceive { null }
                wakeClips?.wake?.onReceive { null }
                bluetooth?.wake?.onReceive { null }
                requests?.wake?.onReceive { null }
                onTimeout((due - now).coerceAtLeast(0L)) { null }
            } ?: continue
            pongDeadline = null
            val frame = parse(text)
            when (loading?.onResult(frame, monotonicMillis())) {
                PanelAssistantFilterLoadOwner.Result.ANSWERED -> continue
                PanelAssistantFilterLoadOwner.Result.SESSION_REFUSED -> return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                PanelAssistantFilterLoadOwner.Result.EXPIRED -> throw PanelAssistantProtocolException("filter source context was not answered")
                PanelAssistantFilterLoadOwner.Result.MALFORMED -> throw PanelAssistantProtocolException("filter source result was malformed")
                else -> Unit
            }
            when (filtering?.onResult(frame)) {
                PanelAssistantFilterReporter.Result.ACKNOWLEDGED -> continue
                PanelAssistantFilterReporter.Result.REFUSED -> throw PanelAssistantProtocolException("filter batch was refused")
                PanelAssistantFilterReporter.Result.MALFORMED -> throw PanelAssistantProtocolException("filter batch result was malformed")
                else -> Unit
            }
            if (streaming != null && streaming.onFrame(frame, helloId)) continue
            if (speaking != null && speaking.onFrame(frame, helloId)) continue
            when (val event = PanelAssistantTransportProtocol.sessionEvent(frame, helloId)) {
                is PanelAssistantSessionEvent.Lifecycle -> lifecycleCurrent(run) { onLifecycleNotice(event.notice) }
                is PanelAssistantSessionEvent.Closed -> return event.reason
                // A command the sidebar relays runs as its browser's user, through the same door as a `/ui` frame.
                is PanelAssistantSessionEvent.Command -> if (event.origin != null) {
                    managing?.onRelayed(event) ?: log("native transport ignored a relayed command: management not granted")
                } else {
                    commanding?.onCommand(event) ?: log("native transport ignored a command: commands not offered")
                }
                is PanelAssistantSessionEvent.Manage ->
                    managing?.onRequest(event) ?: log("native transport ignored a management request: not granted")
                is PanelAssistantSessionEvent.Notification ->
                    notifying?.onNotification(event) ?: log("native transport ignored a notification: not granted")
                PanelAssistantSessionEvent.MalformedCommand -> log("native transport ignored a command without an id")
                is PanelAssistantSessionEvent.Ignored -> log("native transport ignored event kind ${event.kind}")
                null -> Unit
            }
            val id = PanelAssistantTransportProtocol.messageId(frame)
            if (id != null) {
                restartAnswers.remove(id)?.let { answer ->
                    answer.complete(frame.optString("type") == "result" && frame.opt("success") == true)
                    continue
                }
                reportAnswers.remove(id)?.let { answer ->
                    answer.complete(PanelAssistantTransportProtocol.supportReportReference(frame))
                    continue
                }
            }
            // The panel's own requests are answered here, before any result can reach the state reporter.
            if (id != null && requests?.result(id, frame) == true) {
                if (frame.optJSONObject("error")?.opt("code") == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN) {
                    return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                }
                continue
            }
            if (id != null && answering.remove(id)) {
                when (val result = PanelAssistantTransportProtocol.reportResult(frame)) {
                    is PanelAssistantReportResult.Failed -> {
                        if (result.code == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN) {
                            return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                        }
                        log("native transport command_result refused: ${result.code}")
                    }
                    else -> Unit
                }
                continue
            }
            if (frame.optString("type") == "result" && id != null && bluetooth?.result(
                    id, frame.opt("success") == true, frame.optJSONObject("error")?.opt("code") as? String,
                ) == true
            ) {
                val result = PanelAssistantTransportProtocol.reportResult(frame)
                if (result is PanelAssistantReportResult.Failed &&
                    result.code == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                ) {
                    return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                }
                if (result is PanelAssistantReportResult.Failed) log("native transport report_ble refused: ${result.code}")
                continue
            }
            if (frame.optString("type") == "result" && id != null && wakeClips?.result(
                    id, monotonicMillis(), frame.opt("success") == true, frame.optJSONObject("result"),
                    frame.optJSONObject("error")?.opt("code") as? String,
                ) == true
            ) {
                if (frame.optJSONObject("error")?.opt("code") == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN) {
                    return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                }
                continue
            }
            if (frame.optString("type") == "result" && id != null && logs?.result(id, frame.opt("success") == true, frame.optJSONObject("result")) == true) {
                val result = PanelAssistantTransportProtocol.reportResult(frame)
                if (result is PanelAssistantReportResult.Failed &&
                    result.code == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                ) {
                    return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                }
                continue
            }
            if (reporting != null && id != helloId) {
                val result = PanelAssistantTransportProtocol.reportResult(frame)
                if (result is PanelAssistantReportResult.Failed &&
                    result.code == PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                ) {
                    return PanelAssistantTransportProtocol.CODE_SESSION_UNKNOWN
                }
                result?.let { reporting.onResult(it, monotonicMillis()) }
            }
        }
    }

    private fun parse(text: String): JSONObject = try {
        JSONObject(text)
    } catch (malformed: JSONException) {
        throw PanelAssistantProtocolException("Home Assistant sent a malformed frame")
    }

    private fun backoffDelay(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 20)
        val ceiling = (backoffBaseMs shl shift).coerceAtMost(backoffMaxMs)
        return jitter(ceiling).coerceIn(MIN_DELAY_MS, ceiling.coerceAtLeast(MIN_DELAY_MS))
    }

    private fun nextAttempt(current: Int): Int = minOf(current, MAX_ATTEMPT - 1) + 1

    private fun publish(run: Long, next: PanelAssistantTransportStatus) {
        val changed = synchronized(lock) {
            if (generation.get() != run) return
            status = next
            // Attempts cycle through connecting, handshaking and pre-close teardown; only an outcome is worth a line.
            if (next.phase == PanelAssistantTransportPhase.CONNECTING ||
                next.phase == PanelAssistantTransportPhase.HANDSHAKING
            ) return@synchronized false
            val previous = lastLoggedStatus ?: PanelAssistantTransportStatus()
            if (next.phase == PanelAssistantTransportPhase.WAITING &&
                next.refusal == null && !next.slowRetry &&
                previous.phase == PanelAssistantTransportPhase.WAITING
            ) return@synchronized false
            val report = previous.refusal != next.refusal ||
                previous.slowRetry != next.slowRetry ||
                previous.session != next.session ||
                (previous.phase == PanelAssistantTransportPhase.STOPPED) !=
                (next.phase == PanelAssistantTransportPhase.STOPPED)
            if (report) lastLoggedStatus = next
            report
        }
        if (changed) log("native transport ${next.describe()}")
    }

    companion object {
        internal const val TAG = "PanelAssistantTransport"
        private const val CAPABILITY_ENTITY_FILTER = "entity_filter"
        private const val HELLO_ID = 1L
        /** Refusals that only a Panel Assistant sends, each resolvable at any moment by its owner's confirmation. */
        private val ENROLLMENT_REFUSALS = setOf(
            PanelAssistantTransportProtocol.CODE_PANEL_USER_MISMATCH,
            PanelAssistantTransportProtocol.CODE_UNKNOWN_PANEL,
        )
        private const val MAX_ATTEMPT = 1_000
        private const val MIN_DELAY_MS = 250L
        private const val CONFIRMATION_RETRY_MS = 5_000L
        private const val HELLO_OBSERVATION_MS = 15_000L
        private const val HELLO_OBSERVATION_FRESH_MS = 60_000L

        const val REFUSAL_AUTH_INVALID = "auth_invalid"
        const val REFUSAL_CERTIFICATE_UNTRUSTED = "certificate_untrusted"
        const val REFUSAL_CREDENTIAL_REJECTED = "credential_rejected"
        const val REFUSAL_CREDENTIAL_UNAVAILABLE = "credential_unavailable"
        const val REFUSAL_ROUTE_UNAVAILABLE = "route_unavailable"
        const val REFUSAL_SESSION_CLOSED = "session_closed"
        const val REFUSAL_SESSION_SUPERSEDED = "session_superseded"
        const val REFUSAL_TRANSPORT = "transport_failure"

        /** Local session end: the bridge's channel set moved, so the session must be described again. */
        const val REASON_DESCRIPTORS_CHANGED = "descriptors_changed"
    }
}
