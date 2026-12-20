package io.panelassistant.android.sensors

import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.autoSleepExcludedEntityIds
import io.panelassistant.android.panelassistant.PanelAssistantLight
import io.panelassistant.android.panelassistant.PanelAssistantLightsResult
import io.panelassistant.android.panelassistant.PanelAssistantLightsStore
import io.panelassistant.android.panelassistant.PanelAssistantStated
import io.panelassistant.android.setAutoSleepSourceIncluded

/** Why no light counts, for the Auto-sleep page; null while at least one light counts. */
internal enum class HaRoomLightsPhase { OFF, PENDING, UNSUPPORTED, NO_AREA, NO_LIGHTS, COUNTING }

/** The lights that count now and the result they come from. */
internal data class HaRoomLightSelection(
    val phase: HaRoomLightsPhase,
    val result: PanelAssistantLightsResult? = null,
    /** Every light Panel Assistant listed, in its order; excluded ones are listed but do not count. */
    val listed: List<PanelAssistantLight> = emptyList(),
    val counted: List<PanelAssistantLight> = emptyList(),
    val excluded: Set<String> = emptySet(),
)

/**
 * Works out which lights count as presence from the lights result Panel Assistant states (chosen lights, or the
 * Area's minus the owner's exclusions), keeps them as the second demand set on the shared Home Assistant stream,
 * and hands every live snapshot to Auto sleep. Panel Assistant says which lights count; their on/off comes from
 * the panel's own stream.
 */
internal class HaRoomLightSources(
    private val streamOwner: HaExactEntityStreamOwner,
    /** The panel requests lights now: Auto sleep and Room lights count as presence are both on. */
    private val requested: () -> Boolean,
    private val stated: () -> PanelAssistantStated<PanelAssistantLightsResult>,
    statedChanges: (() -> Unit) -> (() -> Unit),
    private val excluded: (areaId: String) -> Set<String>,
    private val onSnapshot: (HaRoomLightSnapshot) -> Unit,
    /** The owner changed an input of the lights request; the session restates it. */
    private val onRequestChanged: () -> Unit = {},
) : AutoCloseable {
    constructor(
        config: Config,
        streamOwner: HaExactEntityStreamOwner,
        onSnapshot: (HaRoomLightSnapshot) -> Unit,
        onRequestChanged: () -> Unit,
    ) : this(
        streamOwner = streamOwner,
        requested = { PanelAssistantLightsStore.request(config) != null },
        stated = { PanelAssistantLightsStore.stated(config) },
        statedChanges = { listener ->
            PanelAssistantLightsStore.addListener(listener)
            ({ PanelAssistantLightsStore.removeListener(listener) })
        },
        excluded = config::autoSleepExcludedEntityIds,
        onSnapshot = onSnapshot,
        onRequestChanged = onRequestChanged,
    )

    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var latest: HaRoomLightSnapshot? = null
    private val observer = HaRoomLightObserver { snapshot ->
        latest = snapshot
        if (!closed) runCatching { onSnapshot(snapshot) }.onFailure { Log.w(TAG, "room-light snapshot failed", it) }
    }
    private val unsubscribe: () -> Unit

    init {
        streamOwner.bindLights(observer)
        unsubscribe = statedChanges { runCatching(::refresh).onFailure { Log.w(TAG, "room-light refresh failed", it) } }
    }

    fun selection(): HaRoomLightSelection {
        if (!requested()) return HaRoomLightSelection(HaRoomLightsPhase.OFF)
        val result = when (val current = stated()) {
            PanelAssistantStated.Pending -> return HaRoomLightSelection(HaRoomLightsPhase.PENDING)
            PanelAssistantStated.Unsupported -> return HaRoomLightSelection(HaRoomLightsPhase.UNSUPPORTED)
            is PanelAssistantStated.Held -> current.result
        }
        val skipped = if (result.chosen) emptySet() else result.areaId?.let(excluded).orEmpty()
        val counted = result.lights.filter { it.entityId !in skipped }
        val phase = when {
            !result.chosen && result.areaId == null -> HaRoomLightsPhase.NO_AREA
            counted.isEmpty() -> HaRoomLightsPhase.NO_LIGHTS
            else -> HaRoomLightsPhase.COUNTING
        }
        return HaRoomLightSelection(phase, result, result.lights, counted, skipped.intersect(result.lights.map { it.entityId }.toSet()))
    }

    /** The live state of each demanded light now, `on`, `off` or `unavailable`. */
    fun liveStates(): Map<String, String> = liveReading().first

    /**
     * [liveStates] with whether they come from a hydrated, live stream (until then every light reads
     * `unavailable`), both from one snapshot so a state never travels with another snapshot's liveness.
     */
    fun liveReading(): Pair<Map<String, String>, Boolean> {
        val snapshot = latest ?: return emptyMap<String, String>() to false
        return snapshot.sourceIds.associateWith { id ->
            if (!snapshot.live) "unavailable" else when (snapshot.states[id]) {
                HaPresenceValue.ON -> "on"
                HaPresenceValue.OFF -> "off"
                else -> "unavailable"
            }
        } to snapshot.live
    }

    /** Puts the counted lights on the stream and restates the request when its inputs changed. */
    fun refresh() {
        if (closed) return
        val ids = selection().counted.mapTo(sortedSetOf()) { it.entityId }
        synchronized(lock) {
            if (closed) return
            streamOwner.replaceLightSources(ids)
        }
        runCatching(onRequestChanged)
    }

    /** Include or exclude one of the Area's lights; false when it is not one of them or the commit failed. */
    fun setIncluded(config: Config, entityId: String, included: Boolean): Boolean {
        val current = selection()
        val result = current.result ?: return false
        val areaId = result.areaId ?: return false
        if (result.chosen || current.listed.none { it.entityId == entityId }) return false
        if (!config.setAutoSleepSourceIncluded(areaId, entityId, included)) return false
        refresh()
        return true
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        runCatching(unsubscribe)
        streamOwner.unbindLights(observer)
        streamOwner.replaceLightSources(emptySet())
    }

    private companion object {
        const val TAG = "HaRoomLights"
    }
}

/** Picker rows from a `light_sources` read: `{sources: [{entity_id, name, area_name}]}`; malformed rows are left out. */
internal fun lightPickerRows(answer: org.json.JSONObject): List<io.panelassistant.android.http.RoomLightPickerRow> {
    val rows = answer.optJSONArray("sources") ?: return emptyList()
    return (0 until minOf(rows.length(), MAX_LIGHT_PICKER_ROWS)).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: return@mapNotNull null
        val entityId = (row.opt("entity_id") as? String)?.takeIf { it.matches(Regex("light\\.[a-z0-9_]+")) } ?: return@mapNotNull null
        io.panelassistant.android.http.RoomLightPickerRow(
            entityId,
            row.optString("name").take(256).ifBlank { entityId },
            row.optString("area_name").take(256),
        )
    }.distinctBy { it.entityId }
}

private const val MAX_LIGHT_PICKER_ROWS = 100_000
