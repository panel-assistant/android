package io.panelassistant.android.sensors

import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.autoSleepExcludedEntityIds
import io.panelassistant.android.autoSleepExclusionScope
import io.panelassistant.android.setAutoSleepSourceIncludedIfScope
import io.panelassistant.android.presenceHaSources
import io.panelassistant.android.setPresenceHaSources
import io.panelassistant.android.config.isLiteralNullAreaName
import io.panelassistant.android.panelassistant.PanelAssistantHaArea
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.panelassistant.PanelAssistantHaReads
import io.panelassistant.android.panelassistant.PanelAssistantPresenceResult
import io.panelassistant.android.panelassistant.PanelAssistantPresenceSource
import io.panelassistant.android.panelassistant.PanelAssistantPresenceStated
import io.panelassistant.android.panelassistant.PanelAssistantPresenceStore
import io.panelassistant.android.panelassistant.PanelAssistantReadException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

internal data class HaPresenceRequest(
    val enabled: Boolean,
    val controllerEpoch: Long = 0L,
    /** The panel's locally configured area name; when set it names the room presence sources come from. */
    val preferredAreaName: String = "",
)

internal enum class HaPresencePhase {
    DISABLED,
    AUTHENTICATING,
    DISCOVERING,
    LEARNING,
    CONNECTING,
    SYNCHRONIZING,
    LIVE,
    NO_AREA,
    NO_CREDIBLE_SOURCES,
    NO_INCLUDED_SOURCES,
    /** Panel Assistant serves no presence result (1.0.x): the touch delay, and the page's generic unavailable text. */
    UNAVAILABLE,
    AUTH_FAILED,
    DISCOVERY_FAILED,
    RECONNECTING,
    STOPPED,
}

/**
 * One immutable manager output. Consumers retain the feed-generation/marker-sequence cursor across
 * manager refreshes: a manager-generation change must not replay an old marker from the same feed.
 * A new feed generation clears its marker while the owner's sequence remains global, so a later
 * non-null marker is new buffered/live activity rather than hydration state.
 */
@ConsistentCopyVisibility
internal data class HaPresenceAggregate private constructor(
    val phase: HaPresencePhase,
    val detail: String,
    val reconnectAttempt: Int,
    val controllerEpoch: Long,
    val managerGeneration: Long,
    val feedGeneration: Long,
    val feedRevision: Long,
    val finalStates: Map<String, HaPresenceValue>,
    val hydrated: Boolean,
    val selectedEntityIds: Set<String>,
    val discoveredEntityIds: Set<String>,
    val areaName: String,
    val areaKey: String,
    val learnedLeaseMs: Long,
    val activityMarker: HaPresenceActivityMarker?,
    /** True when the owner chose the sources; false for the automatic Area guess. */
    val chosenSources: Boolean,
    /** Owner-chosen entity ids that the latest Home Assistant snapshot did not contain. */
    val missingEntityIds: Set<String>,
) {
    fun admits(snapshot: HaPresenceFeedSnapshot, epoch: Long, generation: Long): Boolean =
        controllerEpoch == epoch && managerGeneration == generation &&
            snapshot.sourceIds == selectedEntityIds && snapshot.revision >= 0L &&
            (snapshot.generation > feedGeneration ||
                snapshot.generation == feedGeneration &&
                (snapshot.revision > feedRevision || snapshot.revision == feedRevision && !hydrated))

    companion object {
        operator fun invoke(
            phase: HaPresencePhase = HaPresencePhase.DISABLED,
            detail: String = "",
            reconnectAttempt: Int = 0,
            controllerEpoch: Long = 0L,
            managerGeneration: Long = 0L,
            feedGeneration: Long = NO_PRESENCE_FEED_VERSION,
            feedRevision: Long = NO_PRESENCE_FEED_VERSION,
            finalStates: Map<String, HaPresenceValue> = emptyMap(),
            hydrated: Boolean = false,
            selectedEntityIds: Set<String> = emptySet(),
            discoveredEntityIds: Set<String> = selectedEntityIds,
            areaName: String = "",
            areaKey: String = "",
            learnedLeaseMs: Long = MIN_AUTO_SLEEP_LEASE_MS,
            activityMarker: HaPresenceActivityMarker? = null,
            chosenSources: Boolean = false,
            missingEntityIds: Set<String> = emptySet(),
        ) = HaPresenceAggregate(
            phase, detail, reconnectAttempt, controllerEpoch, managerGeneration,
            feedGeneration, feedRevision,
            Collections.unmodifiableMap(LinkedHashMap(finalStates)), hydrated,
            Collections.unmodifiableSet(LinkedHashSet(selectedEntityIds)),
            Collections.unmodifiableSet(LinkedHashSet(discoveredEntityIds)), areaName, areaKey,
            learnedLeaseMs, activityMarker, chosenSources,
            Collections.unmodifiableSet(LinkedHashSet(missingEntityIds)),
        )
    }
}

private const val NO_PRESENCE_FEED_VERSION = -1L

internal data class HaPresenceResolution(
    val selectedEntityIds: Set<String>,
    val discoveredEntityIds: Set<String>,
    val sourceLabels: Map<String, String>,
    val learnedLeaseMs: Long,
    val areaId: String,
    val areaName: String,
    val areaKey: String,
    val sourceKeys: Map<String, String>,
    val scope: String,
    val controllerEpoch: Long,
    val chosenSources: Boolean = false,
    val missingEntityIds: Set<String> = emptySet(),
)

internal enum class HaPresenceSourceUpdate { UPDATED, STALE, COMMIT_FAILED, UNAVAILABLE, REFUSED }

internal interface HaPresenceExclusions {
    val scope: String
    fun excluded(areaId: String): Set<String>
    /** Null means [expectedScope] is no longer the active HA installation. */
    fun setIncluded(expectedScope: String, areaId: String, entityId: String, included: Boolean): Boolean?
}

/** Owner-chosen sources. Empty means the automatic Area guess; any entry replaces it entirely. */
internal interface HaPresenceChosenSources {
    fun chosen(): List<String>
    fun setChosen(entityIds: List<String>): Boolean

    companion object {
        val NONE = object : HaPresenceChosenSources {
            override fun chosen() = emptyList<String>()
            override fun setChosen(entityIds: List<String>) = false
        }
    }
}

private class ConfigHaPresenceChosenSources(private val config: Config) : HaPresenceChosenSources {
    override fun chosen() = config.presenceHaSources()
    override fun setChosen(entityIds: List<String>) = config.setPresenceHaSources(entityIds)
}

/** One presence sensor for the owner's picker, as Panel Assistant lists it. */
internal data class HaPresencePickerRow(
    val entityId: String,
    val name: String,
    val areaName: String,
    val deviceClass: String,
    val platform: String,
)

/** Picker rows plus the active choice. */
internal data class HaPresenceSourceCatalog(
    val chosen: List<String>,
    val missing: List<String>,
    val candidates: List<HaPresencePickerRow>,
)

private class ConfigHaPresenceExclusions(private val config: Config) : HaPresenceExclusions {
    override val scope: String get() = config.autoSleepExclusionScope()
    override fun excluded(areaId: String) = config.autoSleepExcludedEntityIds(areaId)
    override fun setIncluded(expectedScope: String, areaId: String, entityId: String, included: Boolean) =
        config.setAutoSleepSourceIncludedIfScope(expectedScope, areaId, entityId, included)
}

internal fun presenceOpaqueKey(scope: String, kind: String, areaId: String, entityId: String = ""): String {
    val bytes = "$scope\u0000$kind\u0000$areaId\u0000$entityId".toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

internal enum class HaPanelAreaPrerequisitePhase { ASSIGNED, UNASSIGNED, AUTH_FAILED, UNAVAILABLE }

internal data class HaPanelAreaPrerequisite(
    val phase: HaPanelAreaPrerequisitePhase,
    val areaName: String = "",
    val detail: String = "",
    val authOwner: io.panelassistant.android.HaAuthOwner? = null,
) {
    val eligible: Boolean get() = phase == HaPanelAreaPrerequisitePhase.ASSIGNED
}

internal data class HaPresenceSelectedHistory(
    val sourceIds: Set<String>,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val transitions: Map<String, List<HaPresenceTransition>>,
    val sourceLabels: Map<String, String> = sourceIds.associateWith { it },
    val discoveredSourceIds: Set<String> = sourceIds,
    val excludedSourceIds: Set<String> = emptySet(),
    val areaName: String = "",
    val areaKey: String = "",
    val sourceKeys: Map<String, String> = discoveredSourceIds.associateWith { it },
)


/** What the panel makes of Panel Assistant's result: a selection, a setup state, a failure or nothing yet. */
internal sealed interface HaPresenceOutcome {
    data class Selected(val resolution: HaPresenceResolution) : HaPresenceOutcome

    data class Absent(
        val phase: HaPresencePhase,
        val detail: String,
        val areaName: String = "",
        val chosen: Boolean = false,
        val missing: Set<String> = emptySet(),
    ) : HaPresenceOutcome

    /** Panel Assistant has not stated a result for this request yet: a transit phase the controller rides out. */
    data object Waiting : HaPresenceOutcome
}

/**
 * The panel's own part of presence selection (protocol section 28.2), from Panel Assistant's [stated] result:
 * the owner's exclusions, the selection, the learned lease, the opaque keys and the phases the pages show.
 */
internal fun resolvePresence(
    stated: PanelAssistantPresenceStated,
    chosen: List<String>,
    exclusions: HaPresenceExclusions,
    controllerEpoch: Long,
    panelAreaName: String = "",
): HaPresenceOutcome {
    val result = when (stated) {
        PanelAssistantPresenceStated.Pending -> return HaPresenceOutcome.Waiting
        // A Panel Assistant that serves no presence result leaves the panel on the touch delay, as no Area does.
        PanelAssistantPresenceStated.Unsupported ->
            return HaPresenceOutcome.Absent(HaPresencePhase.UNAVAILABLE, PRESENCE_UNSUPPORTED)
        is PanelAssistantPresenceStated.Held -> stated.result
    }
    val scope = exclusions.scope
    if (result.chosen) {
        // Owner-chosen sources replace the Area guess: any Area, any platform, no credibility gate.
        val byId = result.sources.associateBy(PanelAssistantPresenceSource::entityId)
        val present = chosen.filterTo(linkedSetOf()) { it in byId }
        val missing = chosen.filterTo(linkedSetOf()) { it !in byId }
        // A failed read sends no sources at all; it is Panel Assistant failing, not the choice.
        result.failure?.let { return HaPresenceOutcome.Absent(HaPresencePhase.DISCOVERY_FAILED, it, panelAreaName) }
        if (present.isEmpty()) {
            return HaPresenceOutcome.Absent(
                HaPresencePhase.NO_CREDIBLE_SOURCES, "chosen_sources_missing", panelAreaName, chosen = true, missing = missing,
            )
        }
        return HaPresenceOutcome.Selected(HaPresenceResolution(
            selectedEntityIds = present,
            discoveredEntityIds = present,
            sourceLabels = present.associateWithTo(linkedMapOf()) { byId.getValue(it).name },
            learnedLeaseMs = learnedLease(present.map { byId.getValue(it) }),
            areaId = "",
            areaName = panelAreaName,
            areaKey = presenceOpaqueKey(scope, "chosen", ""),
            sourceKeys = present.associateWithTo(linkedMapOf()) { presenceOpaqueKey(scope, "chosen_source", "", it) },
            scope = scope,
            controllerEpoch = controllerEpoch,
            chosenSources = true,
            missingEntityIds = missing,
        ))
    }
    val areaId = result.areaId ?: return HaPresenceOutcome.Absent(HaPresencePhase.NO_AREA, "no_area")
    val areaName = result.areaName.orEmpty().ifEmpty { areaId }
    result.failure?.let { return HaPresenceOutcome.Absent(HaPresencePhase.DISCOVERY_FAILED, it, areaName) }
    if (result.sources.isEmpty()) return HaPresenceOutcome.Absent(HaPresencePhase.NO_CREDIBLE_SOURCES, "no_device_source", areaName)
    val credible = result.sources.filter {
        it.available && it.behaviour != PanelAssistantPresenceResult.BEHAVIOUR_INSUFFICIENT
    }
    if (credible.isEmpty()) return HaPresenceOutcome.Absent(HaPresencePhase.NO_CREDIBLE_SOURCES, "insufficient_history", areaName)
    val excluded = exclusions.excluded(areaId)
    val selected = credible.filter { it.entityId !in excluded }
    return HaPresenceOutcome.Selected(HaPresenceResolution(
        selectedEntityIds = selected.mapTo(linkedSetOf(), PanelAssistantPresenceSource::entityId),
        discoveredEntityIds = credible.mapTo(linkedSetOf(), PanelAssistantPresenceSource::entityId),
        sourceLabels = credible.associateTo(linkedMapOf()) { it.entityId to it.name },
        learnedLeaseMs = learnedLease(selected),
        areaId = areaId,
        areaName = areaName,
        areaKey = presenceOpaqueKey(scope, "area", areaId),
        sourceKeys = credible.associateTo(linkedMapOf()) { it.entityId to presenceOpaqueKey(scope, "source", areaId, it.entityId) },
        scope = scope,
        controllerEpoch = controllerEpoch,
    ))
}

/** The largest suggestion among [sources], within the 10 to 60 minute lease bounds. */
private fun learnedLease(sources: List<PanelAssistantPresenceSource>): Long =
    sources.maxOfOrNull { it.suggestedLeaseMs }?.coerceIn(MIN_AUTO_SLEEP_LEASE_MS, MAX_AUTO_SLEEP_LEASE_MS)
        ?: MIN_AUTO_SLEEP_LEASE_MS

/** The detail of a panel whose Panel Assistant serves no presence result (1.0.x). */
internal const val PRESENCE_UNSUPPORTED = "presence_unsupported"

/**
 * The panel's Area name from the facts Panel Assistant states: the named override when such an Area exists, else
 * the panel device's own Area. Null when the panel has none.
 */
internal fun panelAreaName(area: PanelAssistantHaArea, preferredAreaName: String): String? {
    val preferred = preferredAreaName.trim()
    if (preferred.isNotEmpty()) {
        area.areas.firstOrNull { !isLiteralNullAreaName(it.name) && it.name.equals(preferred, ignoreCase = true) }
            ?.let { return it.name }
    }
    val id = area.id?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val name = area.name?.takeIf(String::isNotBlank)
        ?: area.areas.firstOrNull { it.areaId.equals(id, ignoreCase = true) }?.name ?: id
    return name.takeUnless(::isLiteralNullAreaName)
}

/**
 * Selects the Auto sleep presence sources from what Panel Assistant states (protocol section 28) and keeps the
 * selected-source stream on [streamOwner], the service's sole persistent HA socket/auth/reconnect/hydration
 * authority. The panel no longer discovers: a new result reaches it through [statedChanges]. [offerAggregate]
 * runs in generation order under the manager lock and therefore must be a constant-time, non-blocking offer
 * (normally `Channel.trySend`). `false` means the consumer closed; the manager logs and does not queue.
 */
internal class HaPresenceSourceManager(
    private val streamOwner: HaExactEntityStreamOwner,
    private val offerAggregate: (HaPresenceAggregate) -> Boolean,
    /** Panel Assistant's result for the panel's current request. */
    private val stated: () -> PanelAssistantPresenceStated,
    /** Registers a listener for a changed result; returns its removal. */
    statedChanges: (() -> Unit) -> (() -> Unit) = { { } },
    private val reads: PanelAssistantHaReads = PanelAssistantHaReads.UNAVAILABLE,
    private val auth: HaApiSessionProvider = HaApiSessionProvider { HaApiSession("", null) },
    /** The Area facts Panel Assistant states for this panel; null when it has stated none. */
    private val areaFacts: () -> PanelAssistantHaArea? = { null },
    /** The owner changed an input of the presence request; the session restates it. */
    private val onRequestChanged: () -> Unit = {},
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val exclusions: HaPresenceExclusions = object : HaPresenceExclusions {
        override val scope = "test"
        override fun excluded(areaId: String) = emptySet<String>()
        override fun setIncluded(expectedScope: String, areaId: String, entityId: String, included: Boolean) = false
    },
    private val chosenSources: HaPresenceChosenSources = HaPresenceChosenSources.NONE,
    private val writeConfiguration: (() -> HaPresenceSourceUpdate) -> HaPresenceSourceUpdate = { write -> write() },
) : AutoCloseable {
    constructor(
        config: Config,
        streamOwner: HaExactEntityStreamOwner,
        offerAggregate: (HaPresenceAggregate) -> Boolean,
        reads: PanelAssistantHaReads,
        onRequestChanged: () -> Unit,
    ) : this(
        streamOwner,
        offerAggregate,
        stated = { PanelAssistantPresenceStore.stated(config) },
        statedChanges = { listener ->
            PanelAssistantPresenceStore.addListener(listener)
            ({ PanelAssistantPresenceStore.removeListener(listener) })
        },
        reads = reads,
        auth = DashboardHaApiSessionProvider(config),
        areaFacts = { PanelAssistantHaFactsStore.read(config)?.area },
        onRequestChanged = onRequestChanged,
        exclusions = ConfigHaPresenceExclusions(config),
        chosenSources = ConfigHaPresenceChosenSources(config),
        writeConfiguration = config::synchronizedTransaction,
    )

    private val generation = AtomicLong()
    private val lock = Any()
    private var request = disabledRequest()
    @Volatile private var aggregate = HaPresenceAggregate()
    @Volatile private var selection: HaPresenceResolution? = null
    /** The outcome last published for [request]; an equal one publishes nothing. Guarded by [lock]. */
    private var outcome: HaPresenceOutcome? = null
    private var configured = false
    @Volatile private var closed = false
    private val feedObserver = HaPresenceFeedObserver(::acceptFeed)
    private val statedListener: () -> Unit = {
        runCatching(::refresh).onFailure { Log.w(TAG, "presence result refresh failed: ${it.javaClass.simpleName}") }
    }
    private val unsubscribe: () -> Unit

    init {
        streamOwner.bindPresence(feedObserver)
        unsubscribe = statedChanges(statedListener)
    }

    /**
     * Whether this panel may enable Auto sleep on Home Assistant presence: its Area, from the facts Panel
     * Assistant states, and the signed-in account that answers for the save.
     */
    suspend fun prerequisite(preferredAreaName: String = ""): HaPanelAreaPrerequisite {
        val session = withContext(workerDispatcher) { auth.resolve(false) }
        if (session.rejected) {
            return HaPanelAreaPrerequisite(
                HaPanelAreaPrerequisitePhase.AUTH_FAILED,
                detail = "Home Assistant rejected the panel sign-in",
            )
        }
        val owner = session.owner
        val area = runCatching(areaFacts).getOrNull()
        if (owner == null || area == null) {
            return HaPanelAreaPrerequisite(
                HaPanelAreaPrerequisitePhase.UNAVAILABLE,
                detail = "Home Assistant Area information is unavailable",
            )
        }
        val name = panelAreaName(area, preferredAreaName)
        // Owner-chosen sensors are named directly, so they need no panel Area.
        if (name != null || runCatching { chosenSources.chosen() }.getOrDefault(emptyList()).isNotEmpty()) {
            return HaPanelAreaPrerequisite(HaPanelAreaPrerequisitePhase.ASSIGNED, areaName = name.orEmpty(), authOwner = owner)
        }
        return HaPanelAreaPrerequisite(
            HaPanelAreaPrerequisitePhase.UNASSIGNED,
            detail = "Assign this panel to a Home Assistant Area before enabling Auto sleep.",
        )
    }

    fun latestAggregate(): HaPresenceAggregate = aggregate

    /** One bounded, on-demand read of the sources Panel Assistant named for this panel, for the activity chart. */
    suspend fun selectedHistory(startEpochMs: Long, endEpochMs: Long): HaPresenceSelectedHistory {
        require(startEpochMs >= 0L && endEpochMs > startEpochMs) { "Invalid presence history range" }
        data class Demand(val generation: Long, val request: HaPresenceRequest, val selection: HaPresenceResolution)
        val demand = synchronized(lock) {
            check(!closed) { "presence source manager is closed" }
            val current = selection
            check(request.enabled && current != null && current.discoveredEntityIds.isNotEmpty()) {
                "selected Area sources are unavailable"
            }
            Demand(generation.get(), request, current)
        }
        val discovered = demand.selection.discoveredEntityIds.toSortedSet()
        val transitions = linkedMapOf<String, List<HaPresenceTransition>>()
        for (batch in discovered.chunked(MAX_HISTORY_SOURCES_PER_READ)) {
            val answer = try {
                reads.read(
                    PanelAssistantHaReads.PRESENCE_HISTORY,
                    JSONObject().put("entity_ids", JSONArray(batch)).put("start", startEpochMs).put("end", endEpochMs),
                    HISTORY_READ_TIMEOUT_MS,
                )
            } catch (refused: PanelAssistantReadException) {
                when (refused.code) {
                    PanelAssistantHaReads.CODE_HISTORY_LIMIT ->
                        throw HaPresenceHistoryLimitException("Home Assistant presence history exceeds its row bound")
                    PanelAssistantHaReads.CODE_HISTORY_TRANSPORT -> throw IllegalStateException("history_transport")
                    else -> throw IllegalStateException("history_unavailable")
                }
            }
            transitions += parseTransitions(answer, batch, startEpochMs, endEpochMs)
        }
        synchronized(lock) {
            check(!closed && generation.get() == demand.generation && request == demand.request &&
                selection?.selectedEntityIds == demand.selection.selectedEntityIds &&
                selection?.discoveredEntityIds == demand.selection.discoveredEntityIds
            ) { "selected Area sources changed during history retrieval" }
        }
        val sourceIds = demand.selection.selectedEntityIds.toSortedSet()
        return HaPresenceSelectedHistory(
            sourceIds, startEpochMs, endEpochMs, transitions, demand.selection.sourceLabels,
            discovered, discovered - sourceIds,
            demand.selection.areaName, demand.selection.areaKey, demand.selection.sourceKeys,
        )
    }

    fun setSourceIncluded(
        areaKey: String, sourceKey: String, included: Boolean, admit: () -> Boolean = { true },
    ): HaPresenceSourceUpdate {
        val target = synchronized(lock) {
            if (closed || !request.enabled) return HaPresenceSourceUpdate.UNAVAILABLE
            val current = selection ?: return HaPresenceSourceUpdate.UNAVAILABLE
            // Area exclusions do not apply to owner-chosen sources; the owner removes one instead.
            if (current.chosenSources) return HaPresenceSourceUpdate.UNAVAILABLE
            if (current.controllerEpoch != request.controllerEpoch) return HaPresenceSourceUpdate.STALE
            if (areaKey != current.areaKey) return HaPresenceSourceUpdate.STALE
            val entityId = current.sourceKeys.entries.firstOrNull { it.value == sourceKey }?.key
                ?: return HaPresenceSourceUpdate.STALE
            Triple(current.scope, current.areaId, entityId)
        }
        val result = writeConfiguration {
            if (!admit()) return@writeConfiguration HaPresenceSourceUpdate.REFUSED
            val committed = runCatching {
                exclusions.setIncluded(target.first, target.second, target.third, included)
            }.getOrElse { return@writeConfiguration HaPresenceSourceUpdate.COMMIT_FAILED }
            when (committed) {
                null -> HaPresenceSourceUpdate.STALE
                false -> HaPresenceSourceUpdate.COMMIT_FAILED
                true -> HaPresenceSourceUpdate.UPDATED
            }
        }
        if (result == HaPresenceSourceUpdate.UPDATED) runCatching(::refresh)
        return result
    }

    /** Replaces the owner's chosen sources (empty restores the Area guess); Panel Assistant is told at once. */
    fun setChosenSources(entityIds: List<String>, admit: () -> Boolean = { true }): HaPresenceSourceUpdate {
        val result = writeConfiguration {
            if (!admit()) return@writeConfiguration HaPresenceSourceUpdate.REFUSED
            if (runCatching { chosenSources.setChosen(entityIds) }.getOrDefault(false)) {
                HaPresenceSourceUpdate.UPDATED
            } else {
                HaPresenceSourceUpdate.COMMIT_FAILED
            }
        }
        if (result == HaPresenceSourceUpdate.UPDATED) {
            runCatching(::refresh)
            runCatching(onRequestChanged)
        }
        return result
    }

    /** Every presence-class binary_sensor Panel Assistant lists for the owner's picker, with the active choice. */
    suspend fun sourceCatalog(): HaPresenceSourceCatalog {
        val answer = reads.read(PanelAssistantHaReads.PRESENCE_SOURCES, JSONObject(), PICKER_READ_TIMEOUT_MS)
        val rows = answer.optJSONArray("sources") ?: JSONArray()
        val candidates = (0 until minOf(rows.length(), MAX_PICKER_ROWS)).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val entityId = (row.opt("entity_id") as? String)?.takeIf { it.startsWith("binary_sensor.") }
                ?: return@mapNotNull null
            HaPresencePickerRow(
                entityId = entityId,
                name = row.optString("name").take(MAX_NAME_CHARS).ifBlank { entityId },
                areaName = row.optString("area_name").take(MAX_NAME_CHARS),
                deviceClass = row.optString("device_class"),
                platform = row.optString("platform"),
            )
        }.distinctBy(HaPresencePickerRow::entityId)
        val chosen = chosenSources.chosen()
        val known = candidates.mapTo(hashSetOf()) { it.entityId }
        return HaPresenceSourceCatalog(chosen, chosen.filter { it !in known }, candidates)
    }

    fun configure(next: HaPresenceRequest) = resolve(next)

    /** Works the selection out again from the result held now. */
    fun refresh() = resolve()

    /**
     * Applies [configuration] or refreshes the current request against the result Panel Assistant states.
     * An unchanged request whose selection, Area key and missing ids stay the same keeps its generation
     * and live feed, replacing only the stored selection (labels, lease). Any other outcome takes a new
     * generation and publishes.
     */
    private fun resolve(configuration: HaPresenceRequest? = null) {
        var run = 0L
        var published: HaPresenceAggregate? = null
        val requestChanged: Boolean
        synchronized(lock) {
            check(!closed) { "presence source manager is closed" }
            val next = configuration ?: request
            requestChanged = next != request || !configured
            if (configuration != null && !requestChanged) return
            configured = true
            request = next
            if (!next.enabled) {
                if (!requestChanged) return
                run = generation.incrementAndGet()
                selection = null
                outcome = null
                published = HaPresenceAggregate(HaPresencePhase.DISABLED)
            } else {
                val found = runCatching {
                    resolvePresence(
                        stated(), chosenSources.chosen(), exclusions, next.controllerEpoch,
                        runCatching { areaFacts()?.let { panelAreaName(it, next.preferredAreaName) } }.getOrNull().orEmpty(),
                    )
                }.getOrElse { error ->
                    Log.w(TAG, "presence selection failed: ${error.javaClass.simpleName}")
                    HaPresenceOutcome.Absent(HaPresencePhase.DISCOVERY_FAILED, "discovery_failed")
                }
                val kept = selection
                if (!requestChanged && found is HaPresenceOutcome.Selected && kept != null &&
                    found.resolution.selectedEntityIds == kept.selectedEntityIds &&
                    found.resolution.discoveredEntityIds == kept.discoveredEntityIds &&
                    found.resolution.areaKey == kept.areaKey &&
                    found.resolution.missingEntityIds == kept.missingEntityIds
                ) {
                    selection = found.resolution
                    outcome = found
                    return
                }
                if (!requestChanged && found !is HaPresenceOutcome.Selected && found == outcome) return
                run = generation.incrementAndGet()
                outcome = found
                selection = (found as? HaPresenceOutcome.Selected)?.resolution
                published = when (found) {
                    is HaPresenceOutcome.Selected -> if (found.resolution.selectedEntityIds.isEmpty()) {
                        HaPresenceAggregate(HaPresencePhase.NO_INCLUDED_SOURCES, "All credible activity sources are excluded")
                    } else HaPresenceAggregate(HaPresencePhase.CONNECTING)
                    is HaPresenceOutcome.Absent -> HaPresenceAggregate(
                        found.phase, found.detail, areaName = found.areaName,
                        chosenSources = found.chosen, missingEntityIds = found.missing,
                    )
                    HaPresenceOutcome.Waiting -> HaPresenceAggregate(HaPresencePhase.DISCOVERING)
                }
            }
        }
        // A new selection is announced before its stream starts; anything else first stops the old stream.
        if (published?.phase == HaPresencePhase.CONNECTING) {
            publish(run, published!!)
            reconcileStreamSources()
        } else {
            reconcileStreamSources()
            published?.let { publish(run, it) }
        }
        if (requestChanged) runCatching(onRequestChanged)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val run = generation.incrementAndGet()
            selection = null
            outcome = null
            emitLocked(HaPresenceAggregate(
                controllerEpoch = request.controllerEpoch,
                managerGeneration = run,
                phase = HaPresencePhase.STOPPED,
            ))
        }
        runCatching(unsubscribe)
        streamOwner.replacePresenceDemand(emptySet())
        streamOwner.unbindPresence(feedObserver)
    }

    /** Single synchronous ingress used by the bound shared-owner observer and deterministic races. */
    internal fun acceptFeed(snapshot: HaPresenceFeedSnapshot) {
        synchronized(lock) {
            if (closed || !request.enabled) return
            val currentSelection = selection ?: return
            val current = aggregate
            val run = generation.get()
            if (!current.admits(snapshot, request.controllerEpoch, run)) return
            val ids = currentSelection.selectedEntityIds.toSortedSet()
            val next = HaPresenceAggregate(
                controllerEpoch = request.controllerEpoch,
                managerGeneration = run,
                feedGeneration = snapshot.generation,
                feedRevision = snapshot.revision,
                phase = snapshot.phase.toPresencePhase(),
                detail = snapshot.detail.take(MAX_DETAIL_CHARS),
                finalStates = ids.associateWith { snapshot.states[it] ?: HaPresenceValue.UNAVAILABLE },
                hydrated = snapshot.hydrated,
                selectedEntityIds = ids,
                discoveredEntityIds = currentSelection.discoveredEntityIds,
                areaName = currentSelection.areaName,
                areaKey = currentSelection.areaKey,
                learnedLeaseMs = currentSelection.learnedLeaseMs,
                activityMarker = snapshot.lastOnActivity?.takeIf { it.entityId in ids },
                reconnectAttempt = snapshot.reconnectAttempt,
                chosenSources = currentSelection.chosenSources,
                missingEntityIds = currentSelection.missingEntityIds,
            )
            emitLocked(next)
        }
    }

    private fun HaExactEntityStreamPhase.toPresencePhase(): HaPresencePhase = when (this) {
        HaExactEntityStreamPhase.DISABLED -> HaPresencePhase.DISABLED
        HaExactEntityStreamPhase.AUTHENTICATING -> HaPresencePhase.AUTHENTICATING
        HaExactEntityStreamPhase.CONNECTING, HaExactEntityStreamPhase.SUBSCRIBING -> HaPresencePhase.CONNECTING
        HaExactEntityStreamPhase.SYNCHRONIZING -> HaPresencePhase.SYNCHRONIZING
        HaExactEntityStreamPhase.LIVE -> HaPresencePhase.LIVE
        HaExactEntityStreamPhase.AUTH_FAILED -> HaPresencePhase.AUTH_FAILED
        HaExactEntityStreamPhase.RECONNECTING -> HaPresencePhase.RECONNECTING
        HaExactEntityStreamPhase.STOPPED -> HaPresencePhase.STOPPED
    }

    private fun publish(run: Long, next: HaPresenceAggregate) {
        synchronized(lock) {
            if (!current(run, request)) return
            val currentSelection = selection
            val ids = currentSelection?.selectedEntityIds?.toSortedSet().orEmpty()
            val discovered = currentSelection?.discoveredEntityIds?.toSortedSet().orEmpty()
            val newManagerRun = aggregate.managerGeneration != run
            val candidate = HaPresenceAggregate(
                controllerEpoch = request.controllerEpoch,
                managerGeneration = run,
                feedGeneration = aggregate.feedGeneration,
                feedRevision = aggregate.feedRevision,
                phase = next.phase,
                detail = next.detail.take(MAX_DETAIL_CHARS),
                finalStates = if (!newManagerRun && ids == aggregate.selectedEntityIds) aggregate.finalStates
                    else ids.associateWith { HaPresenceValue.UNAVAILABLE },
                hydrated = !newManagerRun && ids.isNotEmpty() &&
                    ids == aggregate.selectedEntityIds && aggregate.hydrated,
                selectedEntityIds = ids,
                discoveredEntityIds = discovered,
                // A no-source phase has no selection, but must still name the room discovery searched.
                areaName = currentSelection?.areaName.orEmpty().ifEmpty { next.areaName },
                areaKey = currentSelection?.areaKey.orEmpty(),
                learnedLeaseMs = currentSelection?.learnedLeaseMs ?: MIN_AUTO_SLEEP_LEASE_MS,
                activityMarker = aggregate.activityMarker?.takeIf { !newManagerRun && it.entityId in ids },
                reconnectAttempt = next.reconnectAttempt,
                chosenSources = currentSelection?.chosenSources ?: next.chosenSources,
                missingEntityIds = currentSelection?.missingEntityIds ?: next.missingEntityIds,
            )
            emitLocked(candidate)
        }
    }

    /** Caller holds [lock], making callback order and terminal delivery generation-atomic. */
    private fun emitLocked(next: HaPresenceAggregate) {
        if (next == aggregate) return
        aggregate = next
        safeCallback {
            if (!offerAggregate(next)) Log.w(TAG, "HA presence aggregate consumer is closed")
        }
    }

    private fun current(run: Long, expected: HaPresenceRequest): Boolean =
        !closed && generation.get() == run && request == expected

    /** Applies only the latest admitted demand without holding the manager lock across owner calls. */
    private fun reconcileStreamSources() {
        while (true) {
            val (stamp, desired) = synchronized(lock) {
                generation.get() to if (!closed && request.enabled) {
                    selection?.selectedEntityIds.orEmpty()
                } else emptySet()
            }
            streamOwner.replacePresenceDemand(desired)
            if (generation.get() == stamp) return
        }
    }

    private inline fun safeCallback(block: () -> Unit) {
        runCatching(block).onFailure { Log.w(TAG, "HA presence callback failed: ${it.javaClass.simpleName}") }
    }

    /** `presence_history` transitions (protocol section 28.5) for [requested]; an id Panel Assistant left out has none. */
    private fun parseTransitions(
        answer: JSONObject,
        requested: List<String>,
        startEpochMs: Long,
        endEpochMs: Long,
    ): Map<String, List<HaPresenceTransition>> {
        val all = answer.optJSONObject("transitions") ?: JSONObject()
        var rows = 0
        return requested.associateWith { id ->
            val list = all.optJSONArray(id) ?: return@associateWith emptyList()
            rows += list.length()
            if (rows > MAX_HISTORY_ROWS) throw HaPresenceHistoryLimitException("Home Assistant presence history exceeds its row bound")
            val out = ArrayList<HaPresenceTransition>(list.length())
            for (index in 0 until list.length()) {
                val row = list.optJSONArray(index) ?: continue
                val at = (row.opt(0) as? Number)?.toLong() ?: continue
                if (at > endEpochMs) continue
                val next = HaPresenceTransition(id, maxOf(startEpochMs, at), HaPresenceProtocol.value(row.optString(1)))
                if (out.lastOrNull()?.atEpochMs == next.atEpochMs) out[out.lastIndex] = next
                else if (out.lastOrNull()?.value != next.value) out += next
            }
            out
        }
    }

    private companion object {
        const val TAG = "HaPresence"
        const val MAX_HISTORY_ROWS = 100_000
        const val MAX_DETAIL_CHARS = 240
        const val MAX_NAME_CHARS = 256
        const val MAX_PICKER_ROWS = 100_000
        /** Panel Assistant reads at most 64 sources per `presence_history` request. */
        const val MAX_HISTORY_SOURCES_PER_READ = 64
        const val HISTORY_READ_TIMEOUT_MS = 30_000L
        const val PICKER_READ_TIMEOUT_MS = 20_000L

        fun disabledRequest() = HaPresenceRequest(false)
    }
}
