package io.panelassistant.android.http

import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.config.isLiteralNullAreaName
import io.panelassistant.android.config.normalizedHaAreaName
import io.panelassistant.android.dashboard.HaAreaCatalog
import io.panelassistant.android.dashboard.haAreaCatalog
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.panelassistant.PanelAssistantHaReads
import io.panelassistant.android.panelassistant.PanelAssistantReadException
import io.panelassistant.android.panelassistant.PanelAssistantSessionRequests
import io.panelassistant.android.util.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * This panel's one Area: its device's in Home Assistant. A choice made on the panel moves the device over the Panel
 * Assistant session ([choose]), and the value shown and used is the one Home Assistant states back ([follow]). Only a
 * choice made before the panel was added waits here, until there is a device to move.
 */
internal class HaAreaRuntime(
    private val config: Config,
    private val scope: CoroutineScope,
    private val requests: PanelAssistantSessionRequests? = null,
    private val onAreaAdopted: () -> Unit = {},
    private val stopping: () -> Boolean,
) {
    private val followLock = Any()
    private var following: ((Set<String>) -> Unit)? = null
    private var haAreaJob: kotlinx.coroutines.Job? = null
    private val stated = Channel<Unit>(Channel.CONFLATED)

    /**
     * Make [name] (blank for none) this panel's Area. False when Home Assistant did not take it: no session, a Panel
     * Assistant without the command, or an Area that no longer exists. Nothing is stored for later then.
     */
    suspend fun choose(name: String): Boolean {
        val area = normalizedHaAreaName(name)
        val catalog = haAreaCatalog(config)
        if (!movesDevice(catalog)) return config.commitHaArea(area, unsent = true)
        val id = if (area.isBlank()) null else HaAreaProtocol.resolveAreaId(catalog.areas, area) ?: return false
        if (requests?.movesArea != true || move(id) != Move.DONE) return false
        // Home Assistant's own statement follows the answer, so the reply to this save already shows it.
        withTimeoutOrNull(STATED_WAIT_MS) { while (!config.haArea.equals(area, ignoreCase = true)) delay(20) }
        return true
    }

    /** The areas, this panel's device and Area, and whether a choice made now can reach Home Assistant. */
    fun areaJson(): String {
        val catalog = haAreaCatalog(config)
        val areas = catalog.areas.filterNot { isLiteralNullAreaName(it.name) }.joinToString(",") { area ->
            "{\"area_id\":${Json.str(area.areaId)},\"name\":${Json.str(area.name)},\"icon\":${Json.str(area.icon)}}"
        }
        return "{\"areas\":[$areas],\"device\":{\"found\":${catalog.device.found}," +
            "\"area_id\":${Json.str(catalog.device.areaId)},\"area_name\":${Json.str(catalog.device.areaName)}}," +
            "\"queried\":${catalog.queried},\"editable\":${requests?.movesArea == true || !movesDevice(catalog)}," +
            "\"requested\":${Json.str(config.haArea)}}"
    }

    /** [areaJson] once Panel Assistant has stated the areas; never blocks a config response. */
    fun haAreaCatalogJson(): String? = if (haAreaCatalog(config).queried) areaJson() else null

    /** Once Home Assistant has this panel's device, only Home Assistant holds its Area. */
    private fun movesDevice(catalog: HaAreaCatalog): Boolean =
        if (catalog.queried) catalog.device.found else HaConnectionRoutes.panelAssistantEntryId(config) != null

    private enum class Move { DONE, REFUSED, UNANSWERED }

    private suspend fun move(areaId: String?): Move = try {
        checkNotNull(requests).moveArea(areaId, MOVE_TIMEOUT_MS)
        Move.DONE
    } catch (failed: PanelAssistantReadException) {
        when (failed.code) {
            PanelAssistantHaReads.CODE_NO_SESSION, PanelAssistantHaReads.CODE_SESSION_CLOSED,
            PanelAssistantHaReads.CODE_TIMEOUT -> Move.UNANSWERED
            else -> Move.REFUSED
        }
    }

    /**
     * Follow the Area Panel Assistant states in every hello and whenever Home Assistant moves the device or changes
     * its areas, without waiting for a person to open a page. Nothing is read from Home Assistant here.
     */
    fun startHaAreaConvergence() {
        val listener: (Set<String>) -> Unit = { sections ->
            if (PanelAssistantHaFactsProtocol.AREA in sections || PanelAssistantHaFactsProtocol.DEVICE_ID in sections) {
                followStatedArea()
            }
        }
        synchronized(followLock) {
            if (following != null || stopping()) return
            following = listener
            PanelAssistantHaFactsStore.addListener(listener)
            // An unsent Area can go only once the session takes requests, just after its hello stated the Area.
            requests?.onOpen = ::followStatedArea
            // One at a time, so the answer to a move is recorded before the statement that follows it is read.
            haAreaJob = scope.launch {
                for (signal in stated) {
                    try {
                        follow()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failed: Exception) {
                        Log.w(TAG, "ha-area: following Panel Assistant's Area failed", failed)
                    }
                }
            }
        }
        followStatedArea()
    }

    fun stop() {
        synchronized(followLock) {
            following?.let(PanelAssistantHaFactsStore::removeListener)
            following = null
            requests?.onOpen = {}
            haAreaJob?.cancel()
            haAreaJob = null
        }
    }

    private fun followStatedArea() {
        stated.trySend(Unit)
    }

    private suspend fun follow() {
        val catalog = statedCatalog() ?: return
        val settled = when {
            catalog.device.areaName.isNotBlank() || !config.haAreaUnsent -> true
            // Home Assistant has no Area and the person chose one before it could take it: send that once.
            requests?.movesArea != true -> return
            else -> when (val id = HaAreaProtocol.resolveAreaId(catalog.areas, config.haArea)) {
                null -> true
                else -> when (move(id)) {
                    Move.UNANSWERED -> return
                    // Its answer is the Area it states next.
                    Move.DONE -> { config.synchronizedTransaction { config.commitHaArea(config.haArea, unsent = false) }; return }
                    Move.REFUSED -> true
                }
            }
        }
        val adopted = settled && config.synchronizedTransaction {
            // Read again under the lock the facts are stored under: an account change since makes them another panel's.
            val area = statedCatalog()?.device?.areaName ?: return@synchronizedTransaction false
            if (area == config.haArea && !config.haAreaUnsent) return@synchronizedTransaction false
            config.commitHaArea(area, unsent = false)
        }
        if (adopted) onAreaAdopted()
    }

    /** What Panel Assistant stated about this panel's device since the app started; before it has one, "no Area" means nothing. */
    private fun statedCatalog(): HaAreaCatalog? =
        haAreaCatalog(config).takeIf { it.device.found && PanelAssistantHaFactsStore.statedSinceStart(config) }

    private companion object {
        const val TAG = "ha-paneld/http"
        const val MOVE_TIMEOUT_MS = 10_000L
        const val STATED_WAIT_MS = 2_000L
    }
}
