package io.panelassistant.android.control

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.autoSleep
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.presenceMode
import io.panelassistant.android.autoSleepTouchDelaySeconds
import io.panelassistant.android.roomLightsPresence
import io.panelassistant.android.sensors.HaPresenceValue as HaLightValue
import io.panelassistant.android.sensors.HaRoomLightSnapshot
import io.panelassistant.android.haUrl
import io.panelassistant.android.AutoSleepActivitySnapshot
import io.panelassistant.android.sensors.HaPresenceAggregate
import io.panelassistant.android.sensors.HaPanelAreaPrerequisite
import io.panelassistant.android.sensors.HaPanelAreaPrerequisitePhase
import io.panelassistant.android.sensors.HaPresenceHistoryLimitException
import io.panelassistant.android.sensors.HaPresencePhase
import io.panelassistant.android.sensors.HaPresenceRequest
import io.panelassistant.android.sensors.HaPresenceSelectedHistory
import io.panelassistant.android.sensors.HaPresenceSourceManager
import io.panelassistant.android.sensors.HaPresenceSourceUpdate
import io.panelassistant.android.sensors.HaPresenceValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class AutoSleepManagerHandle(
    val configure: (HaPresenceRequest) -> Unit,
    val close: () -> Unit,
    val refresh: () -> Unit = {},
    val history: suspend (Long, Long) -> HaPresenceSelectedHistory = { _, _ ->
        error("selected Area source history is unavailable")
    },
    val setSourceIncluded: (String, String, Boolean) -> HaPresenceSourceUpdate = { _, _, _ ->
        HaPresenceSourceUpdate.UNAVAILABLE
    },
    val prerequisite: suspend (String) -> HaPanelAreaPrerequisite = { _ ->
        HaPanelAreaPrerequisite(
            HaPanelAreaPrerequisitePhase.UNAVAILABLE,
            detail = "Auto-sleep Area discovery is unavailable",
        )
    },
)

internal data class AutoSleepRuntimeConfig(
    val enabled: Boolean,
    val haUrl: String,
    /** Locally configured area name (`ha_area`); presence sources come from here when it is set. */
    val haArea: String = "",
    val source: String = "home_assistant",
    val touchDelaySeconds: Int = 30,
    /** Room lights count as presence; takes effect only while [enabled]. */
    val roomLights: Boolean = false,
)

/** The room-light owner Auto sleep drives: it follows the configuration on every refresh and is closed with it. */
internal data class AutoSleepRoomLightsHandle(val refresh: () -> Unit = {}, val close: () -> Unit = {}) {
    companion object {
        val NONE = AutoSleepRoomLightsHandle()
    }
}

internal interface AutoSleepLearning {
    fun learnedLease(partition: String, baseLeaseMs: Long): AutoSleepLearnedLease
    fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long)
    fun recordCorrection(partition: String, floorMs: Long)
    fun flush()
    fun adoptRestoredRecord() {}
}

private class StoredAutoSleepLearning(context: Context) : AutoSleepLearning {
    private val store = AutoSleepLearningStore(context)
    override fun learnedLease(partition: String, baseLeaseMs: Long) = store.learnedLease(partition, baseLeaseMs)
    override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) =
        store.recordGap(partition, evidence, gapMs)
    override fun recordCorrection(partition: String, floorMs: Long) = store.recordCorrection(partition, floorMs)
    override fun flush() = store.flush()
    override fun adoptRestoredRecord() = store.adoptRestoredRecord()
}

/** One bounded owner joining immutable HA aggregates, local evidence and physical screen epochs. */
internal class AutoSleepController private constructor(
    private val scope: CoroutineScope,
    private val screen: ScreenController,
    private val configuration: () -> AutoSleepRuntimeConfig,
    private val learning: AutoSleepLearning,
    private val subscribeToTouches: ((() -> Unit) -> PanelTouchObserver.Subscription?),
    private val onScreenChanged: (Boolean) -> Unit,
    private val onProjectionChanged: () -> Unit,
    private val elapsedRealtime: () -> Long,
    private val epochMillis: () -> Long,
    private val workerDispatcher: CoroutineDispatcher,
    sourceManagerFactory: ((HaPresenceAggregate) -> Boolean) -> AutoSleepManagerHandle,
    roomLightsFactory: ((HaRoomLightSnapshot) -> Boolean) -> AutoSleepRoomLightsHandle,
) {
    private enum class Slot {
        CONFIGURE, RESTORED, AGGREGATE, LIGHTS, TOUCH, TAP_WAKE, PROXIMITY, SCREEN_WAKE, DEADLINE, PRESENCE_GAP,
        VISIBLE_HOLDS_RELEASED, TERMINAL,
    }
    private enum class Admission { OPEN, CLOSING, CLOSED }
    private data class Entry(val sequence: Long, val slot: Slot, val value: Any?)
    private data class Configuration(val epoch: Long, val value: AutoSleepRuntimeConfig)
    private data class Touch(val atMs: Long, val expectedOffGeneration: Long?)
    private data class TapWake(val atMs: Long, val epoch: AutomaticOffEpoch)
    private data class Proximity(val atMs: Long, val near: Boolean?)
    private data class ScreenWake(val atMs: Long)
    private data class Deadline(val atMs: Long, val token: Long)
    private data class HistoryFlightKey(val hours: Int, val projectionRevision: Long)

    constructor(
        context: Context,
        scope: CoroutineScope,
        config: Config,
        screen: ScreenController,
        onScreenChanged: (Boolean) -> Unit,
        onProjectionChanged: () -> Unit = {},
        elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
        epochMillis: () -> Long = System::currentTimeMillis,
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
        sourceManagerFactory: (((HaPresenceAggregate) -> Boolean) -> HaPresenceSourceManager),
        roomLightsFactory: ((HaRoomLightSnapshot) -> Boolean) -> AutoSleepRoomLightsHandle = { AutoSleepRoomLightsHandle.NONE },
    ) : this(
        scope = scope,
        screen = screen,
        configuration = {
            AutoSleepRuntimeConfig(
                config.autoSleep, config.haUrl, config.haArea, autoSleepSourceFor(config.presenceMode),
                config.autoSleepTouchDelaySeconds, config.roomLightsPresence,
            )
        },
        learning = StoredAutoSleepLearning(context),
        subscribeToTouches = { callback -> PanelTouchObserver.shared(context).subscribeWithActivityFallback(callback) },
        onScreenChanged = onScreenChanged,
        onProjectionChanged = onProjectionChanged,
        elapsedRealtime = elapsedRealtime,
        epochMillis = epochMillis,
        workerDispatcher = workerDispatcher,
        sourceManagerFactory = { offer ->
            sourceManagerFactory(offer).let { manager ->
                AutoSleepManagerHandle(
                    manager::configure, manager::close, manager::refresh, manager::selectedHistory,
                    manager::setSourceIncluded,
                    manager::prerequisite,
                )
            }
        },
        roomLightsFactory = roomLightsFactory,
    )

    internal constructor(
        scope: CoroutineScope,
        screen: ScreenController,
        configuration: () -> AutoSleepRuntimeConfig,
        learning: AutoSleepLearning,
        subscribeToTouches: ((() -> Unit) -> PanelTouchObserver.Subscription?) = { null },
        onScreenChanged: (Boolean) -> Unit = {},
        onProjectionChanged: () -> Unit = {},
        elapsedRealtime: () -> Long,
        epochMillis: () -> Long = System::currentTimeMillis,
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
        sourceManagerFactory: ((HaPresenceAggregate) -> Boolean) -> AutoSleepManagerHandle,
        @Suppress("UNUSED_PARAMETER") testing: Unit = Unit,
        roomLightsFactory: ((HaRoomLightSnapshot) -> Boolean) -> AutoSleepRoomLightsHandle = { AutoSleepRoomLightsHandle.NONE },
    ) : this(
        scope, screen, configuration, learning, subscribeToTouches, onScreenChanged, onProjectionChanged,
        elapsedRealtime, epochMillis, workerDispatcher, sourceManagerFactory, roomLightsFactory,
    )

    private val ingressLock = Any()
    private var sequence = 0L
    private val controllerEpoch = AtomicLong()
    private val slots = arrayOfNulls<Entry>(Slot.entries.size)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val manager = sourceManagerFactory(::offerAggregate)
    private val worker = scope.launch(workerDispatcher) { runOwner() }
    private val historyFlightLock = Any()
    private val historyFlights = mutableMapOf<HistoryFlightKey, CompletableDeferred<String>>()
    private val historyReadMutex = Mutex()
    private val projectionRevision = AtomicLong()

    @Volatile private var admission = Admission.OPEN
    private var configured = AutoSleepRuntimeConfig(false, "", "")
    @Volatile private var status = Status()
    private var aggregate = HaPresenceAggregate()
    private var decision: AutoSleepDecision? = null
    private var touchSubscription: PanelTouchObserver.Subscription? = null
    private var policy: AutoSleepPolicyState? = null
    private var partition = ""
    private var acceptedManagerGeneration = -1L
    private var automaticEpoch: AutomaticOffEpoch? = null
    /** An off adopted from a replaced process; Home Assistant reconnecting is not a reason to wake it. */
    private var inheritedEpoch: AutomaticOffEpoch? = null
    /** Set once by [start]; consumed by the first configuration the owner accepts, whichever epoch it is. */
    private val adoptionPending = AtomicBoolean(false)
    /** Startup holds the main thread, so the first touch-wake attach can time out; a dark panel gets two more tries. */
    private var adoptionRetriesLeft = 2
    private var provedTapGeneration: Long? = null
    private var manualSuppression = false
    private var suppressionSawAllOff = false
    private var rearmOffGeneration: Long? = null
    private var lastHaActivityAtMs: Long? = null
    private var lastProximityNear: Boolean? = null
    private var localRevision = 0L
    private val usesPanelPresence: Boolean get() = configured.source == "panel"
    private val usesTouchInactivity: Boolean get() = configured.source == "touch" || haTouchFallback != null
    /** The Home Assistant phase that left this panel with no presence device to use; null unless the Home
     *  Assistant source has fallen back to the touch delay for that reason. */
    private var haTouchFallback: HaPresencePhase? = null
    private var fallbackDetail = ""
    private var deadlineToken = 0L
    private var deadlineJob: Job? = null
    /** A presence-feed gap held for [PRESENCE_GAP_GRACE_MS] instead of treated as presence lost; null while none. */
    private var presenceGapJob: Job? = null
    private var presenceGapToken = 0L
    /** Set by [wakeOwnedScreen] so the wake it causes is not booked as a touch. */
    private var ownWakePending = false
    /** The last room-light snapshot from the stream; null before the first. */
    private var latestLights: HaRoomLightSnapshot? = null
    /** The counted lights as the policy holds them; empty while they do not count. */
    @Volatile private var roomLightStates: Map<String, AutoSleepSourceState> = emptyMap()
    /** The stream's edge count already seen; -1 until the first snapshot sets the baseline. */
    private var seenLightEdges = -1L
    private val lightEdgeBaseline = java.util.concurrent.atomic.AtomicLong(-1L)
    /** Sequence of the latest admitted non-live light snapshot with counted lights, preserved across coalescing. */
    @Volatile private var lightsOutageSequence = 0L
    /** Sequence of the latest drained light snapshot that resolved live or cleared all counted lights. */
    private var handledLightsSequence = 0L
    /** Set when a light's off-to-on woke the screen: that wake holds by the light, so it grants no lease. */
    private var lightWakePending = false
    // Last of the fields: the room-light owner answers its binding at once, inside this construction, so every
    // field [noteRoomLights] and the admission path read must already be initialised.
    private val roomLights = roomLightsFactory(::noteRoomLights)

    fun start(): Boolean {
        screen.onVisibleHoldsReleased = { admit(Slot.VISIBLE_HOLDS_RELEASED, Unit) }
        adoptionPending.set(true)
        return configureLatest()
    }
    fun refresh(): Boolean = configureLatest()
    fun adoptRestoredRecord(): Boolean = admit(Slot.RESTORED, Unit)

    fun statusJson(): String {
        val current = status
        return JSONObject()
            .put("available", current.available)
            .put("enabled", current.enabled)
            .put("source", current.source)
            .put("phase", current.phase)
            .put("reason", current.reason)
            .put("learned_lease_ms", current.learnedLeaseMs ?: JSONObject.NULL)
            .put("source_count", current.sourceCount.coerceAtLeast(0))
            .put("discovered_source_count", current.discoveredSourceCount.coerceAtLeast(0))
            .put("area_name", current.areaName)
            .put("manual_suppression", current.manualSuppression)
            .put("detail", current.detail)
            .put("room_lights", roomLightStates.let { lights ->
                JSONObject().put("count", lights.size)
                    .put("on", lights.values.count { it == AutoSleepSourceState.ON })
                    .put("unavailable", lights.values.count { it == AutoSleepSourceState.UNAVAILABLE })
            })
            .toString()
    }

    fun setSourceIncluded(areaKey: String, sourceKey: String, included: Boolean): HaPresenceSourceUpdate =
        manager.setSourceIncluded(areaKey, sourceKey, included)

    suspend fun prerequisite(): HaPanelAreaPrerequisite {
        val current = configuration()
        return manager.prerequisite(current.haArea)
    }

    /** Counterfactual history using today's policy/lease and HA Area-source history only. */
    suspend fun historyJson(hours: Int): String {
        require(hours in 1..48) { "hours must be between 1 and 48" }
        val key = HistoryFlightKey(hours, status.projectionRevision)
        var leader = false
        val flight = synchronized(historyFlightLock) {
            historyFlights[key] ?: CompletableDeferred<String>().also {
                historyFlights[key] = it
                leader = true
            }
        }
        if (!leader) return flight.await()
        try {
            val result = historyReadMutex.withLock { calculateHistoryJson(hours) }
            flight.complete(result)
            return result
        } catch (cancelled: CancellationException) {
            flight.completeExceptionally(cancelled)
            throw cancelled
        } catch (error: Throwable) {
            flight.completeExceptionally(error)
            throw error
        } finally {
            synchronized(historyFlightLock) { historyFlights.remove(key, flight) }
        }
    }

    private suspend fun calculateHistoryJson(hours: Int): String {
        val endEpochMs = epochMillis().coerceAtLeast(1L)
        val windowStartEpochMs = (endEpochMs - hours * HOUR_MS).coerceAtLeast(0L)
        val historyStartEpochMs = (windowStartEpochMs - HISTORY_WARMUP_MS).coerceAtLeast(0L)
        val current = status
        val leaseMs = current.replayLeaseMs
        if (current.source != "home_assistant") {
            return JSONObject(unavailableHistoryJson(
                hours, windowStartEpochMs, endEpochMs, leaseMs, "local_history_unavailable",
            )).put("source_scope", if (current.source == "touch") "touch_inactivity" else "panel_proximity")
                .put("area_sources_only", false).toString()
        }
        if (!current.enabled || leaseMs == null) {
            return unavailableHistoryJson(hours, windowStartEpochMs, endEpochMs, null, "runtime_unavailable")
        }
        return try {
            val historyReadStartedMs = elapsedRealtime()
            val history = manager.history(historyStartEpochMs, endEpochMs)
            val historyFetchMs = (elapsedRealtime() - historyReadStartedMs).coerceAtLeast(0L)
            val replayStartedMs = elapsedRealtime()
            val trace = AutoSleepReplay.run(
                sourceIds = history.sourceIds,
                events = autoSleepHistoryEvents(history),
                fromMs = historyStartEpochMs,
                untilMs = endEpochMs,
                config = AutoSleepPolicyConfig(learnedLeaseMs = leaseMs),
            )
            val segments = AutoSleepReplay.minuteSegments(trace, windowStartEpochMs, endEpochMs)
            val visibleMs = endEpochMs - windowStartEpochMs
            val requiredBucketMs = if (history.discoveredSourceIds.isEmpty()) REPLAY_BUCKET_MS else
                (visibleMs * history.discoveredSourceIds.size + MAX_SOURCE_CELLS - 1) / MAX_SOURCE_CELLS
            val sourceBucketMs = maxOf(
                REPLAY_BUCKET_MS,
                (requiredBucketMs + REPLAY_BUCKET_MS - 1) / REPLAY_BUCKET_MS * REPLAY_BUCKET_MS,
            )
            val sourceSegments = AutoSleepReplay.bucketSourceSegments(
                history, windowStartEpochMs, endEpochMs, sourceBucketMs,
            )
            val displayLabels = uniqueSourceLabels(history)
            val replayMs = (elapsedRealtime() - replayStartedMs).coerceAtLeast(0L)
            JSONObject()
                .put("available", true)
                .put("hours", hours)
                .put("bucket_ms", REPLAY_BUCKET_MS)
                .put("source_bucket_ms", sourceBucketMs)
                .put("window_start_epoch_ms", windowStartEpochMs)
                .put("window_end_epoch_ms", endEpochMs)
                .put("warmup_ms", windowStartEpochMs - historyStartEpochMs)
                .put("learned_lease_ms", leaseMs)
                .put("source_scope", "selected_area_sources")
                .put("area_sources_only", true)
                .put("source_count", history.sourceIds.size)
                .put("discovered_source_count", history.discoveredSourceIds.size)
                .put("area_name", history.areaName)
                .put("area_key", history.areaKey)
                .put("exclusions", org.json.JSONArray(HISTORY_EXCLUSIONS))
                .put("segments", org.json.JSONArray().apply {
                    segments.forEach { segment ->
                        put(JSONObject()
                            .put("start_epoch_ms", segment.startEpochMs)
                            .put("end_epoch_ms", segment.endEpochMs)
                            .put("output", segment.output.name.lowercase(Locale.ROOT))
                            .put("reason", segment.reason.name.lowercase(Locale.ROOT)))
                    }
                })
                .put("source_lanes", org.json.JSONArray().apply {
                    sourceSegments.forEach { (sourceId, laneSegments) ->
                        put(JSONObject()
                            .put("source_key", history.sourceKeys.getValue(sourceId))
                            .put("label", displayLabels.getValue(sourceId))
                            .put("included", sourceId !in history.excludedSourceIds)
                            .put("segments", org.json.JSONArray().apply {
                                laneSegments.forEach { segment ->
                                    put(JSONObject()
                                        .put("start_epoch_ms", segment.startEpochMs)
                                        .put("end_epoch_ms", segment.endEpochMs)
                                        .put("state", segment.value.name.lowercase(Locale.ROOT)))
                                }
                            }))
                    }
                })
                .put("diagnostics", JSONObject()
                    .put("history_rows", history.transitions.values.sumOf { it.size })
                    .put("source_segments", sourceSegments.values.sumOf { it.size })
                    .put("history_fetch_ms", historyFetchMs)
                    .put("replay_ms", replayMs))
                .toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val detail = historyFailureDetail(error)
            Log.w(TAG, "auto-sleep history replay unavailable code=$detail type=${error.javaClass.simpleName}")
            unavailableHistoryJson(hours, windowStartEpochMs, endEpochMs, leaseMs, detail)
        }
    }

    private fun historyFailureDetail(error: Exception): String = when {
        error is HaPresenceHistoryLimitException -> "history_limit"
        error.message in setOf("history_transport", "history_limit") -> error.message!!
        error.message?.contains("sources changed", ignoreCase = true) == true -> "sources_changed"
        error.message?.contains("sources are unavailable", ignoreCase = true) == true -> "runtime_unavailable"
        else -> "history_unavailable"
    }

    private fun unavailableHistoryJson(
        hours: Int,
        startEpochMs: Long,
        endEpochMs: Long,
        learnedLeaseMs: Long?,
        detail: String,
    ) =
        JSONObject()
            .put("available", false)
            .put("hours", hours)
            .put("bucket_ms", REPLAY_BUCKET_MS)
            .put("source_bucket_ms", REPLAY_BUCKET_MS)
            .put("window_start_epoch_ms", startEpochMs)
            .put("window_end_epoch_ms", endEpochMs)
            .put("warmup_ms", HISTORY_WARMUP_MS)
            .put("learned_lease_ms", learnedLeaseMs ?: JSONObject.NULL)
            .put("source_scope", "selected_area_sources")
            .put("area_sources_only", true)
            .put("source_count", 0)
            .put("exclusions", org.json.JSONArray(HISTORY_EXCLUSIONS))
            .put("segments", org.json.JSONArray())
            .put("source_lanes", org.json.JSONArray())
            .put("detail", detail)
            .toString()

    private fun uniqueSourceLabels(history: HaPresenceSelectedHistory): Map<String, String> {
        val used = mutableMapOf<String, Int>()
        return history.discoveredSourceIds.toSortedSet().associateWithTo(linkedMapOf()) { sourceId ->
            val base = history.sourceLabels[sourceId]?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals(sourceId, ignoreCase = true) }
                ?.take(MAX_SOURCE_LABEL_CHARS) ?: "Activity source"
            val duplicate = used.merge(base.lowercase(Locale.ROOT), 1, Int::plus) ?: 1
            if (duplicate == 1) base else "$base ($duplicate)"
        }
    }

    internal fun activitySnapshot(): AutoSleepActivitySnapshot {
        val current = status
        return AutoSleepActivitySnapshot(
            holdingAwake = decision?.output == AutoSleepOutput.HOLD_AWAKE,
            policyHealthy = current.available,
            reason = current.reason,
            learnedDelay = current.learnedLeaseMs?.let {
                if (current.source == "touch") "${it / 1_000}s" else "${it / 60_000}m"
            } ?: "unknown",
            sourceCount = current.sourceCount,
            phase = current.phase,
            manualSuppression = current.manualSuppression,
        )
    }

    /** Feed only the learned, qualified near edge; raw proximity never enters this controller. */
    fun noteProximityState(near: Boolean?): Boolean =
        admit(Slot.PROXIMITY, Proximity(elapsedRealtime(), near))

    fun noteScreenWoken(): Boolean = admit(Slot.SCREEN_WAKE, ScreenWake(elapsedRealtime()))

    /** The counted room lights on the stream; latest wins, and its edge count keeps every off-to-on. */
    fun noteRoomLights(snapshot: HaRoomLightSnapshot): Boolean {
        // The edge baseline is the first snapshot admitted, not the first drained: coalescing must not swallow an edge.
        lightEdgeBaseline.compareAndSet(-1L, snapshot.onEdges)
        return synchronized(ingressLock) {
            if (admission != Admission.OPEN) false else {
                putLocked(Slot.LIGHTS, snapshot)
                if (!snapshot.live && snapshot.sourceIds.isNotEmpty()) lightsOutageSequence = sequence
                wake.trySend(Unit)
                true
            }
        }
    }

    /** The counted lights as Auto sleep holds them now. */
    internal fun roomLightStatesForTest(): Map<String, AutoSleepSourceState> = roomLightStates

    /** Exact proof emitted only by the screen epoch that a physical tap actually woke. */
    fun noteTapWake(epoch: AutomaticOffEpoch): Boolean =
        admit(Slot.TAP_WAKE, TapWake(elapsedRealtime(), epoch))

    internal fun advanceToForTest(atMs: Long, token: Long = deadlineToken): Boolean =
        admit(Slot.DEADLINE, Deadline(atMs, token))

    internal fun deadlineTokenForTest(): Long = deadlineToken

    /** One owner drain split at its dequeue, so a test can land ingress between taking and handling. */
    internal fun drainForTest(afterTake: () -> Unit) {
        val batch = takeBatch()
        afterTake()
        batch.forEach(::handle)
    }

    internal fun feedPositionForTest(): AutoSleepFeedPosition? = policy?.feed

    internal fun noteTouchForTest(atMs: Long, expectedOffGeneration: Long?): Boolean =
        admit(Slot.TOUCH, Touch(atMs, expectedOffGeneration))

    fun closeAndJoin(timeoutMs: Long): Boolean {
        val first = synchronized(ingressLock) {
            if (admission != Admission.OPEN) false else {
                admission = Admission.CLOSING
                true
            }
        }
        if (first) {
            screen.onVisibleHoldsReleased = null
            deadlineJob?.cancel()
            presenceGapJob?.cancel()
            touchSubscription?.close()
            touchSubscription = null
            runCatching(manager.close)
                .onFailure { Log.w(TAG, "presence manager close failed", it) }
            runCatching(roomLights.close)
                .onFailure { Log.w(TAG, "room-light owner close failed", it) }
            synchronized(ingressLock) {
                putLocked(Slot.TERMINAL, Unit)
                wake.trySend(Unit)
            }
        }
        val joined = runBlocking {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { worker.join(); true } ?: false
        }
        if (!joined) worker.cancel()
        return joined
    }

    private fun configureLatest(): Boolean = synchronized(ingressLock) {
        if (admission != Admission.OPEN) return false
        val next = Configuration(controllerEpoch.incrementAndGet(), configuration())
        putLocked(Slot.CONFIGURE, next)
        wake.trySend(Unit)
        true
    }

    /** Constant-time latest-state admission; false has the single meaning "controller is closing". */
    private fun offerAggregate(next: HaPresenceAggregate): Boolean = synchronized(ingressLock) {
        if (admission != Admission.OPEN) return false
        val prior = slots[Slot.AGGREGATE.ordinal]?.value as? HaPresenceAggregate
        if (prior == null || next.positionAtLeast(prior)) putLocked(Slot.AGGREGATE, next)
        wake.trySend(Unit)
        true
    }

    private fun admit(slot: Slot, value: Any?): Boolean = synchronized(ingressLock) {
        if (admission != Admission.OPEN) return false
        putLocked(slot, value)
        wake.trySend(Unit)
        true
    }

    private fun putLocked(slot: Slot, value: Any?) {
        slots[slot.ordinal] = Entry(++sequence, slot, value)
    }

    private fun takeBatch(): List<Entry> = synchronized(ingressLock) {
        slots.mapNotNull { it }.also { slots.fill(null) }.sortedBy(Entry::sequence)
    }

    private suspend fun runOwner() {
        try {
            var terminal = false
            while (!terminal) {
                wake.receiveCatching().getOrNull() ?: break
                do {
                    val batch = takeBatch()
                    batch.forEach { entry ->
                        if (entry.slot == Slot.TERMINAL) terminal = true else try {
                            handle(entry)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.e(TAG, "auto-sleep ${entry.slot.name.lowercase()} failed", error)
                        }
                    }
                } while (!terminal && synchronized(ingressLock) { slots.any { it != null } })
            }
        } finally {
            withContext(NonCancellable) {
                runCatching(learning::flush).onFailure { Log.w(TAG, "auto-sleep learning flush failed", it) }
                synchronized(ingressLock) { admission = Admission.CLOSED }
                wake.close()
            }
        }
    }

    private fun handle(entry: Entry) {
        when (entry.slot) {
            Slot.CONFIGURE -> configure(entry.value as Configuration)
            Slot.RESTORED -> {
                learning.adoptRestoredRecord()
                configureLatest()
            }
            Slot.AGGREGATE -> applyAggregate(entry.value as HaPresenceAggregate)
            Slot.LIGHTS -> applyLights(entry.value as HaRoomLightSnapshot, entrySequence = entry.sequence)
            Slot.TOUCH -> applyTouch(entry.value as Touch)
            Slot.TAP_WAKE -> applyTapWake(entry.value as TapWake)
            Slot.PROXIMITY -> applyProximity(entry.value as Proximity)
            // A tap callback carrying the exact automatic epoch may be queued behind this generic wake
            // notification. Never let generic reconciliation consume that proof before it is reduced.
            Slot.SCREEN_WAKE -> {
                val reason = if (ownWakePending) AutoSleepReason.SOURCE_LOSS_WAKE else AutoSleepReason.TOUCH_ACTIVITY
                ownWakePending = false
                val clearedSuppression = !screen.isIntendedOff() &&
                    (manualSuppression || suppressionSawAllOff || rearmOffGeneration != null)
                if (clearedSuppression) {
                    manualSuppression = false
                    suppressionSawAllOff = false
                    rearmOffGeneration = null
                }
                // A light's own wake is held by the light alone: no lease, so its off can end the hold at once.
                val reduced = if (lightWakePending) {
                    lightWakePending = false
                    null
                } else {
                    reduce(AutoSleepEvent.ScreenWoken((entry.value as ScreenWake).atMs, reason), actuate = false)
                }
                if (clearedSuppression && reduced == null) publishProjection()
            }
            Slot.VISIBLE_HOLDS_RELEASED -> {
                // Retry only a still-current sleep decision. A touch during the hold has its own deadline.
                decision?.takeIf { it.output == AutoSleepOutput.ALLOW_SLEEP }?.let(::actuate)
            }
            Slot.DEADLINE -> (entry.value as Deadline).let { deadline ->
                if (deadline.token == deadlineToken) reduce(AutoSleepEvent.TimeAdvanced(deadline.atMs))
            }
            Slot.PRESENCE_GAP -> if (entry.value == presenceGapToken && presenceGapJob != null) {
                endPresenceGap()
                // Past the grace the feed is lost: wake as for any source loss. The wake grants its own lease
                // (booked as source_loss_wake), which the returning feed then resumes.
                releaseForPresenceLoss(transient = true)
            }
            Slot.TERMINAL -> Unit
        }
    }

    private fun configure(next: Configuration) {
        if (next.epoch != controllerEpoch.get()) return
        deadlineJob?.cancel()
        deadlineToken++
        val sourceChanged = configured.source != next.value.source
        val touchDelayChanged = (next.value.source == "touch" || haTouchFallback != null) &&
            configured.touchDelaySeconds != next.value.touchDelaySeconds
        // Another Home Assistant or another Area is a new presence source; a route or credential is not.
        val presenceOriginChanged = next.value.source == "home_assistant" &&
            (normalizedHaUrl(configured.haUrl) != normalizedHaUrl(next.value.haUrl) ||
                configured.haArea != next.value.haArea)
        if (sourceChanged || presenceOriginChanged || !next.value.enabled) haTouchFallback = null
        val wasAwaitingLights = awaitingRoomLights()
        configured = next.value
        if (sourceChanged || presenceOriginChanged) {
            wakeOwnedScreen()
            policy = null
            decision = null
            lastProximityNear = null
            lastHaActivityAtMs = null
        }
        if (touchDelayChanged) {
            policy = null
            decision = null
        }
        acceptedManagerGeneration = -1L
        if (!next.value.enabled) {
            wakeOwnedScreen()
            policy = null
            decision = null
            aggregate = HaPresenceAggregate(controllerEpoch = next.epoch, phase = HaPresencePhase.DISABLED)
            automaticEpoch = null
            manualSuppression = false
            suppressionSawAllOff = false
            rearmOffGeneration = null
            touchSubscription?.close()
            touchSubscription = null
            publishProjection()
        } else if (touchSubscription == null) {
            touchSubscription = subscribeToTouches {
                admit(Slot.TOUCH, Touch(elapsedRealtime(), screen.currentOffGeneration()))
            }
        }
        if (adoptionPending.getAndSet(false) && automaticEpoch == null) {
            val adopted = screen.adoptInheritedDark(automatic = next.value.enabled) { onScreenChanged(true) }
            if (screen.isIntendedOff()) {
                automaticEpoch = adopted
                inheritedEpoch = adopted
                // A retried adoption can land after presence went live and granted its startup lease;
                // drop that policy so the next feed rebuilds it starting asleep.
                if (adopted != null && (next.value.source == "home_assistant" || usesTouchInactivity)) {
                    policy = null
                    decision = null
                }
                onScreenChanged(false)
            } else if (adoptionRetriesLeft > 0 && screen.looksDark()) {
                adoptionRetriesLeft--
                scope.launch(workerDispatcher) {
                    delay(ADOPTION_RETRY_MS)
                    adoptionPending.set(true)
                    configureLatest()
                }
            }
        }
        if (policy == null) endPresenceGap()
        manager.configure(HaPresenceRequest(
            enabled = next.value.enabled && next.value.source == "home_assistant",
            controllerEpoch = next.epoch,
            preferredAreaName = next.value.haArea,
        ))
        runCatching(roomLights.refresh).onFailure { Log.w(TAG, "room-light refresh failed", it) }
        applyLights(null, wasAwaitingLights)
        if (next.value.enabled && usesTouchInactivity) {
            installTouchInactivity(next.epoch)
        } else if (next.value.enabled && usesPanelPresence) {
            partition = "panel_proximity|v1"
            val learned = learning.learnedLease(partition, MIN_AUTO_SLEEP_LEASE_MS)
            if (policy == null) {
                policy = newPolicy(
                    setOf(LOCAL_SOURCE), AutoSleepPolicyConfig(learnedLeaseMs = learned.leaseMs),
                )
                applyPanelPresence(null, eventTime())
            } else {
                // A refresh for Home Assistant keys leaves the proximity reading and its lease alone.
                reduce(AutoSleepEvent.LearnedLeaseChanged(eventTime(), learned.leaseMs), actuate = false)
            }
        } else if (next.value.enabled) {
            decision?.let { acceptDecision(it, shouldActuate = false) }
        }
    }

    /** Touch inactivity: a fixed lease of the touch delay, renewed by every touch. */
    private fun installTouchInactivity(epoch: Long) {
        partition = "touch_inactivity"
        if (policy == null) {
            policy = newPolicy(
                setOf(LOCAL_SOURCE), AutoSleepPolicyConfig(
                    fixedLeaseMs = configured.touchDelaySeconds * 1_000L,
                    qualifiedProximityExtensionMs = 0L,
                    startsAsleep = screen.isConfirmedDark(),
                ),
            )
            aggregate = HaPresenceAggregate(
                phase = HaPresencePhase.LIVE,
                controllerEpoch = epoch,
                selectedEntityIds = setOf(LOCAL_SOURCE),
            )
            reduce(AutoSleepEvent.SourcesHydrated(
                eventTime(), mapOf(LOCAL_SOURCE to AutoSleepSourceState.OFF),
                AutoSleepFeedPosition(epoch, ++localRevision),
            ), actuate = !screen.isIntendedOff())
        } else {
            decision?.let { acceptDecision(it, shouldActuate = false) }
        }
    }

    private fun applyAggregate(next: HaPresenceAggregate) {
        if (configured.source != "home_assistant") return
        if (next.controllerEpoch != controllerEpoch.get()) return
        if (next.managerGeneration < acceptedManagerGeneration) return
        if (configured.enabled && next.phase in CONFIGURATION_ABSENCE_PHASES) {
            // Home Assistant answered that this panel has no presence device to use, which is a setup
            // state rather than an outage: behave as presence Off and sleep after the touch delay.
            acceptedManagerGeneration = next.managerGeneration
            endPresenceGap()
            if (haTouchFallback == null) {
                releaseForPresenceLoss(transient = next.phase != HaPresencePhase.NO_AREA)
                policy = null
                decision = null
            }
            haTouchFallback = next.phase
            fallbackDetail = diagnosticDetail(next)
            installTouchInactivity(next.controllerEpoch)
            publishProjection()
            return
        }
        // Only a live feed ends the fallback; an outage while falling back keeps the touch delay.
        if (haTouchFallback != null) {
            if (next.phase != HaPresencePhase.LIVE || !next.hydrated) return
            haTouchFallback = null
            policy = null
            decision = null
        }
        val currentFeed = policy?.feed
        if (next.hydrated && currentFeed != null && next.selectedEntityIds == policy?.sources?.keys &&
            (next.feedGeneration < currentFeed.generation ||
                next.feedGeneration == currentFeed.generation && next.feedRevision < currentFeed.revision)
        ) return
        if (!configured.enabled || next.phase != HaPresencePhase.LIVE || !next.hydrated ||
            next.selectedEntityIds.isEmpty() || next.feedGeneration < 0L || next.feedRevision < 0L
        ) {
            acceptedManagerGeneration = next.managerGeneration
            aggregate = next
            if (holdsPresenceGap(next)) {
                publishProjection()
                return
            }
            // The stream reports DISABLED before it subscribes, so only a resolved missing Area releases an
            // adopted off here; turning auto-sleep off goes through configure(), which always releases it.
            releaseForPresenceLoss(transient = next.phase != HaPresencePhase.NO_AREA)
            return
        }
        endPresenceGap()
        val states = next.selectedEntityIds.associateWith { id ->
            when (next.finalStates[id] ?: HaPresenceValue.UNAVAILABLE) {
                HaPresenceValue.ON -> AutoSleepSourceState.ON
                HaPresenceValue.OFF -> AutoSleepSourceState.OFF
                HaPresenceValue.UNAVAILABLE -> AutoSleepSourceState.UNAVAILABLE
            }
        }
        val previous = policy
        val sourceChanged = previous == null || previous.sources.keys != states.keys
        val marker = next.activityMarker?.let {
            AutoSleepActivityMarker(it.sequence, it.receivedAtMonotonicMs)
        }
        if (!sourceChanged && currentFeed?.generation == next.feedGeneration &&
            currentFeed.revision == next.feedRevision &&
            (previous.sources != states || previous.activityMarker != marker)
        ) return
        acceptedManagerGeneration = next.managerGeneration
        aggregate = next
        val startsAsleep = inheritedEpoch != null && inheritedEpoch == automaticEpoch && screen.isIntendedOff()
        val hasFreshActivity = marker != null && (sourceChanged || marker != previous?.activityMarker)
        if (states.values.any { it != AutoSleepSourceState.UNAVAILABLE } || hasFreshActivity) inheritedEpoch = null
        if (sourceChanged) {
            partition = buildString {
                append(normalizedHaUrl(configured.haUrl))
                append('|')
                append(next.selectedEntityIds.sorted().joinToString(","))
                append("|v1")
            }
            val learned = learning.learnedLease(partition, next.learnedLeaseMs)
            policy = newPolicy(
                states.keys, AutoSleepPolicyConfig(learnedLeaseMs = learned.leaseMs, startsAsleep = startsAsleep),
            )
            decision = null
            manualSuppression = false
            suppressionSawAllOff = false
            rearmOffGeneration = null
        } else {
            val learned = learning.learnedLease(partition, next.learnedLeaseMs)
            reduce(AutoSleepEvent.LearnedLeaseChanged(eventTime(), learned.leaseMs), actuate = false)
        }
        val beforeMarker = policy?.activityMarker
        val atMs = maxOf(eventTime(), marker?.atMs ?: 0L)
        val transition = reduce(AutoSleepEvent.SourcesHydrated(
            atMs = atMs,
            states = states,
            feed = AutoSleepFeedPosition(next.feedGeneration, next.feedRevision),
            activityMarker = marker,
        )) ?: return
        val markerAdvanced = marker != null && marker != beforeMarker
        if (markerAdvanced) {
            lastHaActivityAtMs = marker.atMs
            if (manualSuppression && suppressionSawAllOff) {
                manualSuppression = false
                suppressionSawAllOff = false
            }
            if (automaticEpoch == null && screen.isIntendedOff()) {
                rearmOffGeneration = screen.currentOffGeneration()
                actuate(transition)
            }
        }
        if (manualSuppression && states.values.all { it == AutoSleepSourceState.OFF }) {
            suppressionSawAllOff = true
        }
    }

    /**
     * A reconnect, a route change or a refresh of the same Home Assistant and Area passes through these
     * phases. While a live policy exists, hold its decision, its deadline and an automatic-off screen for
     * [PRESENCE_GAP_GRACE_MS]: actuation stays refused until the feed is LIVE again, and its return resumes
     * the lease. A discovery that could not reach Home Assistant is part of the same gap; a resolved outcome
     * (no Area, no sources, refused sign-in, an unusable registry) is not held.
     */
    private fun holdsPresenceGap(next: HaPresenceAggregate): Boolean {
        val transit = next.phase in PRESENCE_TRANSIT_PHASES ||
            next.phase == HaPresencePhase.DISCOVERY_FAILED && next.detail in DISCOVERY_TRANSPORT_FAILURES
        if (!configured.enabled || policy == null || !transit) {
            endPresenceGap()
            return false
        }
        if (presenceGapJob == null) {
            val token = ++presenceGapToken
            presenceGapJob = scope.launch(workerDispatcher) {
                delay(PRESENCE_GAP_GRACE_MS)
                admit(Slot.PRESENCE_GAP, token)
            }
        }
        return true
    }

    private fun endPresenceGap() {
        presenceGapJob?.cancel()
        presenceGapJob = null
        presenceGapToken++
    }

    private fun releaseForPresenceLoss(transient: Boolean) {
        deadlineJob?.cancel()
        deadlineToken++
        wakeOwnedScreen(transient)
        publishProjection()
    }

    private fun normalizedHaUrl(url: String) = url.trim().lowercase(Locale.ROOT).trimEnd('/')

    private fun applyTouch(touch: Touch) {
        val expected = touch.expectedOffGeneration
        if (expected == null) {
            applyLocalEvidence(AutoSleepLocalEvidence.TOUCH, touch.atMs, false)
            return
        }
        if (provedTapGeneration == expected) return
        val epoch = automaticEpoch
        if (epoch?.generation != expected) {
            applyLocalEvidence(AutoSleepLocalEvidence.TOUCH, touch.atMs, false)
            return
        }
        when (screen.wakeAutomaticallyIfOwned(epoch) { configured.enabled && admission == Admission.OPEN }) {
            WakeOutcome.WOKEN -> {
                automaticEpoch = null
                provedTapGeneration = expected
                onScreenChanged(true)
                applyLocalEvidence(AutoSleepLocalEvidence.TOUCH, touch.atMs, true)
            }
            // The overlay callback or a generic wake event now owns the exact proof. Reducing this as a
            // non-causal touch would erase the correction evidence before that proof reaches the actor.
            WakeOutcome.ALREADY_ON, WakeOutcome.STALE_GENERATION -> Unit
            WakeOutcome.ACTUATION_FAILED -> Unit
        }
    }

    private fun applyTapWake(tap: TapWake) {
        if (provedTapGeneration == tap.epoch.generation) return
        if (automaticEpoch != tap.epoch) return
        automaticEpoch = null
        provedTapGeneration = tap.epoch.generation
        applyLocalEvidence(AutoSleepLocalEvidence.TOUCH, tap.atMs, true)
    }

    private fun applyProximity(next: Proximity) {
        val previous = lastProximityNear
        lastProximityNear = next.near
        if (usesTouchInactivity) return
        if (usesPanelPresence) {
            if (configured.enabled) applyPanelPresence(next.near, next.atMs)
            return
        }
        if (next.near == true && previous != true) {
            // Presence may extend an already visible interaction, never override a dark screen.
            // Keep the check and reduction with the screen transition monitor: a queued approach
            // must not race a manual/automatic OFF and turn its lease extension into a wake.
            synchronized(screen) {
                if (screen.isIntendedOff() || !screen.isOn() || screen.observedLit() != true) return
                applyLocalEvidence(AutoSleepLocalEvidence.PROXIMITY, next.atMs, false)
            }
        }
    }

    /** Local presence owns an independent source; it never borrows HA availability or history. */
    private fun applyPanelPresence(near: Boolean?, atMs: Long) {
        aggregate = HaPresenceAggregate(
            phase = HaPresencePhase.LIVE,
            controllerEpoch = controllerEpoch.get(),
            selectedEntityIds = setOf(LOCAL_SOURCE),
        )
        val state = when (near) {
            true -> AutoSleepSourceState.ON
            false -> AutoSleepSourceState.OFF
            null -> AutoSleepSourceState.UNAVAILABLE
        }
        // Hydration can hold a visible screen, but is never a wake gesture. Source loss restores only
        // the screen epoch this controller put to sleep so touch remains a guaranteed fallback.
        reduce(AutoSleepEvent.SourcesHydrated(
            eventTime(atMs), mapOf(LOCAL_SOURCE to state),
            AutoSleepFeedPosition(controllerEpoch.get(), ++localRevision),
        ), actuate = false)
        if (near == null) wakeOwnedScreen(transient = true)
        else decision?.let(::actuate)
    }

    private fun applyLocalEvidence(kind: AutoSleepLocalEvidence, atMs: Long, causalTapWake: Boolean) {
        val active = policy ?: return
        if (usesTouchInactivity) {
            if (kind == AutoSleepLocalEvidence.TOUCH) reduce(AutoSleepEvent.Touch(eventTime(atMs), causalTapWake))
            return
        }
        val last = lastHaActivityAtMs
        if (last != null && active.sources.values.none { it == AutoSleepSourceState.ON }) {
            learning.recordGap(partition, kind, atMs - last)
        }
        val learned = learning.learnedLease(partition, aggregate.learnedLeaseMs)
        reduce(AutoSleepEvent.LearnedLeaseChanged(eventTime(atMs), learned.leaseMs), actuate = false)
        val before = decision?.effectiveLeaseMs ?: learned.leaseMs
        val event = when (kind) {
            AutoSleepLocalEvidence.TOUCH -> AutoSleepEvent.Touch(eventTime(atMs), causalTapWake)
            AutoSleepLocalEvidence.PROXIMITY -> AutoSleepEvent.QualifiedProximity(eventTime(atMs))
        }
        val after = reduce(event) ?: return
        if (causalTapWake && after.effectiveLeaseMs > before) {
            learning.recordCorrection(partition, after.effectiveLeaseMs)
        }
    }

    private fun reduce(event: AutoSleepEvent, actuate: Boolean = true): AutoSleepDecision? {
        val current = policy ?: return null
        if (event.atMs < (current.lastEventAtMs ?: 0L)) {
            Log.d(TAG, "clamped late auto-sleep ${event.javaClass.simpleName} event")
        }
        return runCatching { AutoSleepPolicyReducer.reduce(current, event) }
            .onFailure { Log.w(TAG, "rejected auto-sleep event ${event.javaClass.simpleName}", it) }
            .getOrNull()?.let { transition ->
                policy = transition.state
                acceptDecision(transition.decision, actuate)
                transition.decision
            }
    }

    private fun acceptDecision(next: AutoSleepDecision, shouldActuate: Boolean) {
        decision = next
        deadlineJob?.cancel()
        val token = ++deadlineToken
        next.nextDeadlineMs?.let { deadline ->
            deadlineJob = scope.launch(workerDispatcher) {
                delay((deadline - elapsedRealtime()).coerceAtLeast(1L))
                admit(Slot.DEADLINE, Deadline(maxOf(deadline, elapsedRealtime()), token))
            }
        }
        if (shouldActuate) actuate(next)
        publishProjection()
    }

    private fun actuate(next: AutoSleepDecision) {
        if (admission != Admission.OPEN || !configured.enabled || aggregate.phase != HaPresencePhase.LIVE) return
        when {
            next.output == AutoSleepOutput.ALLOW_SLEEP && !screen.isIntendedOff() && !manualSuppression && !awaitingRoomLights() -> {
                val slept = screen.sleepAutomatically()
                automaticEpoch = slept ?: screen.automaticRecoveryEpoch()
                slept?.let {
                    reduce(AutoSleepEvent.AutomaticSleepRecorded(eventTime()), actuate = false)
                    onScreenChanged(false)
                }
            }
            // A hold by room lights alone never wakes: only a light's observed off-to-on does ([wakeForLight]).
            // An unknown presence reading after a restart is not a reason to wake an inherited dark screen.
            next.output != AutoSleepOutput.ALLOW_SLEEP && next.reason != AutoSleepReason.ROOM_LIGHT_ON &&
                !(next.output == AutoSleepOutput.INHIBITED && automaticEpoch != null && automaticEpoch == inheritedEpoch) &&
                screen.isIntendedOff() && !usesPanelPresence -> {
                val epoch = automaticEpoch
                if (epoch == null) {
                    val generation = rearmOffGeneration
                    if (generation != null) {
                        val result = screen.wakeIfStillDark(generation) {
                            configured.enabled && aggregate.phase == HaPresencePhase.LIVE
                        }
                        rearmOffGeneration = null
                        manualSuppression = result != WakeOutcome.WOKEN && screen.isIntendedOff()
                        suppressionSawAllOff = false
                        if (result == WakeOutcome.WOKEN) onScreenChanged(true)
                    } else {
                        manualSuppression = true
                    }
                } else when (screen.wakeAutomaticallyIfOwned(epoch) {
                    configured.enabled && !manualSuppression && admission == Admission.OPEN
                }) {
                    WakeOutcome.WOKEN -> {
                        automaticEpoch = null
                        rearmOffGeneration = null
                        onScreenChanged(true)
                    }
                    WakeOutcome.STALE_GENERATION -> {
                        automaticEpoch = null
                        manualSuppression = screen.isIntendedOff()
                    }
                    WakeOutcome.ALREADY_ON -> {
                        automaticEpoch = null
                        manualSuppression = false
                    }
                    WakeOutcome.ACTUATION_FAILED -> Unit
                }
            }
            !screen.isIntendedOff() -> {
                automaticEpoch = null
                manualSuppression = false
                suppressionSawAllOff = false
                rearmOffGeneration = null
            }
        }
    }

    /** A new policy starts from the lights as they are: that is hydration, never an edge. */
    private fun newPolicy(sourceIds: Set<String>, config: AutoSleepPolicyConfig): AutoSleepPolicyState =
        AutoSleepPolicyReducer.initial(sourceIds, config).copy(lights = roomLightStates)

    /** Whether Home Assistant presence returned LIVE before its shared stream delivered returning room lights. */
    private fun awaitingRoomLights(): Boolean =
        configured.roomLights && configured.source == "home_assistant" && !usesTouchInactivity &&
            handledLightsSequence < lightsOutageSequence

    /**
     * The counted lights, from [next] or (null) the last snapshot under the current configuration. They count only
     * while Auto sleep and Room lights count as presence are on, in every Presence mode; a stream that is not live
     * keeps each one's last known state, and only Home Assistant reporting a light unavailable stops it counting.
     * A light's observed off-to-on, counted by the stream, wakes the screen.
     */
    private fun applyLights(
        next: HaRoomLightSnapshot?,
        wasAwaiting: Boolean = awaitingRoomLights(),
        entrySequence: Long = 0L,
    ) {
        next?.let {
            latestLights = it
            if (it.live || it.sourceIds.isEmpty()) handledLightsSequence = maxOf(handledLightsSequence, entrySequence)
        }
        val snapshot = latestLights
        val counting = configured.enabled && configured.roomLights && snapshot != null
        // A lost stream is no light change: each light still counted keeps its last known state until the hydration
        // on return; a light no longer counted is dropped at once.
        val states = if (!counting) emptyMap() else if (!snapshot!!.live) roomLightStates.filterKeys(snapshot.sourceIds::contains)
            else snapshot.sourceIds.associateWith { id ->
            when (snapshot.states[id]) {
                HaLightValue.ON -> AutoSleepSourceState.ON
                HaLightValue.OFF -> AutoSleepSourceState.OFF
                else -> AutoSleepSourceState.UNAVAILABLE
            }
        }
        if (seenLightEdges < 0L) seenLightEdges = lightEdgeBaseline.get()
        val edge = next != null && seenLightEdges >= 0L && next.onEdges > seenLightEdges
        if (next != null) seenLightEdges = next.onEdges
        val wasLit = roomLightStates.values.any { it == AutoSleepSourceState.ON }
        val lit = states.values.any { it == AutoSleepSourceState.ON }
        val lightsResolved = wasAwaiting && !awaitingRoomLights()
        if (states != roomLightStates) {
            roomLightStates = states
            if (policy != null) reduce(AutoSleepEvent.LightsChanged(eventTime(), states), actuate = wasLit != lit || lightsResolved)
        } else if (lightsResolved) {
            decision?.let(::actuate)
        }
        // Only an edge the stream observed after the current screen-off may wake it, however late it is delivered.
        val dark = screen.currentDark()
        if (edge && dark != null && next!!.lastEdgeOrder > dark.second && counting && snapshot!!.live && lit) wakeForLight(dark.first)
    }

    /**
     * A counted light turned on: the room is occupied again, as a Home Assistant activity edge is. It wakes the
     * screen whoever put it to sleep, the owner included; the next touch or the next light edge is the owner's way
     * back from a manual off that a light then left alone.
     */
    private fun wakeForLight(darkGeneration: Long) {
        if (admission != Admission.OPEN || !configured.enabled || !screen.isIntendedOff()) return
        val epoch = automaticEpoch
        val admit = { configured.enabled && admission == Admission.OPEN }
        // An owner's off that replaced the automatic one leaves its epoch stale: wake against the current dark instead.
        var result = epoch?.let { screen.wakeAutomaticallyIfOwned(it, admit) }
        if (result == null || result == WakeOutcome.STALE_GENERATION) {
            if (epoch != null) automaticEpoch = null
            result = screen.wakeIfStillDark(darkGeneration, admit)
        }
        when (result) {
            WakeOutcome.WOKEN -> {
                automaticEpoch = null
                rearmOffGeneration = null
                manualSuppression = false
                suppressionSawAllOff = false
                lightWakePending = true
                policy = policy?.copy(startsAsleep = false)
                onScreenChanged(true)
            }
            WakeOutcome.STALE_GENERATION, WakeOutcome.ALREADY_ON -> if (epoch != null) automaticEpoch = null
            WakeOutcome.ACTUATION_FAILED -> Unit
        }
    }

    private fun wakeOwnedScreen(transient: Boolean = false) {
        val epoch = automaticEpoch ?: return
        if (transient && epoch == inheritedEpoch) return
        if (admission == Admission.OPEN && screen.wakeAutomaticallyIfOwned(epoch) == WakeOutcome.WOKEN) {
            ownWakePending = true
            onScreenChanged(true)
        }
        automaticEpoch = null
    }

    private fun publishProjection() {
        val current = decision
        val revision = projectionRevision.incrementAndGet()
        status = Status(
            available = configured.enabled && aggregate.phase == HaPresencePhase.LIVE && current != null &&
                current.output != AutoSleepOutput.INHIBITED,
            enabled = configured.enabled,
            source = configured.source,
            reason = if (haTouchFallback != null) TOUCH_FALLBACK_REASON
            else if (aggregate.phase == HaPresencePhase.LIVE) {
                current?.reason?.name?.lowercase(Locale.ROOT) ?: "live"
            } else aggregate.phase.name.lowercase(Locale.ROOT),
            learnedLeaseMs = current?.effectiveLeaseMs,
            replayLeaseMs = policy?.let { it.fixedLeaseMs ?: maxOf(it.learnedLeaseMs, it.correctionFloorMs) }
                ?: aggregate.learnedLeaseMs.takeIf { aggregate.phase == HaPresencePhase.NO_INCLUDED_SOURCES },
            sourceCount = aggregate.selectedEntityIds.size,
            discoveredSourceCount = aggregate.discoveredEntityIds.size,
            areaName = aggregate.areaName,
            phase = haTouchFallback?.name?.lowercase(Locale.ROOT)
                ?: if (usesPanelPresence && configured.enabled && current?.output == AutoSleepOutput.INHIBITED)
                    "source_unavailable" else aggregate.phase.name.lowercase(Locale.ROOT),
            manualSuppression = manualSuppression,
            detail = if (haTouchFallback != null) "No usable Home Assistant presence device ($fallbackDetail); " +
                "using the touch delay."
            else if (usesPanelPresence && configured.enabled && current?.output == AutoSleepOutput.INHIBITED)
                "Calibrate panel proximity or wait for a trustworthy presence reading." else diagnosticDetail(aggregate),
            projectionRevision = revision,
        )
        runCatching(onProjectionChanged).onFailure {
            Log.w(TAG, "auto-sleep projection callback failed", it)
        }
    }

    private fun diagnosticDetail(next: HaPresenceAggregate): String = when (next.phase) {
        HaPresencePhase.DISCOVERY_FAILED,
        HaPresencePhase.NO_AREA,
        HaPresencePhase.NO_CREDIBLE_SOURCES,
        HaPresencePhase.NO_INCLUDED_SOURCES,
        HaPresencePhase.UNAVAILABLE,
        HaPresencePhase.AUTH_FAILED,
        -> next.detail.take(64).ifBlank { next.phase.name.lowercase(Locale.ROOT) }
        else -> ""
    }

    private fun eventTime(candidate: Long = elapsedRealtime()): Long =
        maxOf(candidate, policy?.lastEventAtMs ?: 0L)

    private fun HaPresenceAggregate.positionAtLeast(other: HaPresenceAggregate): Boolean = when {
        controllerEpoch != other.controllerEpoch -> controllerEpoch > other.controllerEpoch
        managerGeneration != other.managerGeneration -> managerGeneration > other.managerGeneration
        feedGeneration != other.feedGeneration -> feedGeneration > other.feedGeneration
        else -> feedRevision >= other.feedRevision
    }

    private companion object {
        const val TAG = "AutoSleep"
        const val LOCAL_SOURCE = "panel_proximity"
        const val TOUCH_FALLBACK_REASON = "no_presence_device"
        /** Home Assistant phases that mean nothing is set up to report presence, not that it is unreachable. */
        val CONFIGURATION_ABSENCE_PHASES = setOf(
            HaPresencePhase.NO_AREA,
            HaPresencePhase.NO_CREDIBLE_SOURCES,
            HaPresencePhase.NO_INCLUDED_SOURCES,
            HaPresencePhase.UNAVAILABLE,
        )
        const val HOUR_MS = 60L * 60_000L
        const val HISTORY_WARMUP_MS = HOUR_MS
        const val MAX_SOURCE_LABEL_CHARS = 96
        const val MAX_SOURCE_CELLS = 12_000L
        val PRESENCE_TRANSIT_PHASES = setOf(
            HaPresencePhase.AUTHENTICATING,
            HaPresencePhase.DISCOVERING,
            HaPresencePhase.LEARNING,
            HaPresencePhase.CONNECTING,
            HaPresencePhase.SYNCHRONIZING,
            HaPresencePhase.RECONNECTING,
            HaPresencePhase.LIVE,
        )
        /** [HaPresenceSourceManager] discovery failure codes that mean Home Assistant could not be reached. */
        val DISCOVERY_TRANSPORT_FAILURES = setOf("registry_transport", "history_transport", "discovery_failed")
        val HISTORY_EXCLUSIONS = listOf(
            "past_touch",
            "panel_proximity",
            "manual_override_or_suppression",
            "screen_wake",
            "historical_learning_changes",
        )
    }

    private data class Status(
        val available: Boolean = false,
        val enabled: Boolean = false,
        val source: String = "home_assistant",
        val phase: String = "disabled",
        val reason: String = "disabled",
        val learnedLeaseMs: Long? = null,
        val replayLeaseMs: Long? = null,
        val sourceCount: Int = 0,
        val discoveredSourceCount: Int = 0,
        val areaName: String = "",
        val manualSuppression: Boolean = false,
        val detail: String = "",
        val projectionRevision: Long = 0L,
    )
}

/**
 * How long a presence-feed gap from the same Home Assistant and Area holds the current decision. Longer than
 * one worst-case stream reconnect (60 s backoff ceiling, 15 s connect, 35 s subscribe, 20 s hydration =
 * 130 s) and a Home Assistant Core restart; shorter than the 10-minute minimum lease.
 */
internal const val PRESENCE_GAP_GRACE_MS = 5L * 60_000L

/** Gap between startup adoption attempts; two retries still land before the never-blank guard's 15 s first check. */
internal const val ADOPTION_RETRY_MS = 4_000L

/** The controller's activity source for a presence mode: the panel's own sensor, Home Assistant, or touch. */
internal fun autoSleepSourceFor(mode: PresenceMode): String = when (mode) {
    PresenceMode.AUTOMATIC, PresenceMode.MANUAL, PresenceMode.HYBRID -> "panel"
    PresenceMode.HOME_ASSISTANT -> "home_assistant"
    PresenceMode.OFF -> "touch"
}
