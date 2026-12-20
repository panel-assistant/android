package io.panelassistant.android.http

import android.util.Log
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.config.isLiteralNullAreaName
import io.panelassistant.android.dashboard.HaAreaCatalog
import io.panelassistant.android.dashboard.applyRequestedArea
import io.panelassistant.android.dashboard.haAreaCatalog
import io.panelassistant.android.dashboard.haAreaOwnerKey
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.util.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Share the area presentation for Configure and Setup while retaining raw rows for repair. */
internal fun haAreaCatalogPresentationJson(catalog: HaAreaCatalog): String {
    val areas = catalog.areas.filterNot { isLiteralNullAreaName(it.name) }.joinToString(",") { area ->
        "{\"area_id\":${Json.str(area.areaId)},\"name\":${Json.str(area.name)}," +
            "\"icon\":${Json.str(area.icon)}}"
    }
    val invalidDeviceArea = HaAreaProtocol.hasLiteralNullAssignment(catalog.device, catalog.areas)
    return "{\"areas\":[$areas],\"device\":{\"found\":${catalog.device.found}," +
        "\"area_id\":${Json.str(if (invalidDeviceArea) "" else catalog.device.areaId)}," +
        "\"area_name\":${Json.str(if (invalidDeviceArea) "" else catalog.device.areaName)}}," +
        "\"admin\":${catalog.admin},\"queried\":${catalog.queried}}"
}

internal class HaAreaRuntime(
    private val config: Config,
    private val scope: CoroutineScope,
    private val directConfigMutationLock: Any,
    private val onAreaAdopted: () -> Unit = {},
    private val stopping: () -> Boolean,
) {
    private val followLock = Any()
    private var following: ((Set<String>) -> Unit)? = null
    private var haAreaJob: kotlinx.coroutines.Job? = null
    private var haAreaWriteJob: kotlinx.coroutines.Job? = null

    suspend fun areaJson(origin: CommandOrigin): String {
        // `admin` tells the pickers whether editing is honest to offer (moving a device is admin-only).
        val snapshot = captureHaAreaSnapshot()
        // A read-only grant (REST off) reads the catalog without reconciling the Area either way.
        val catalog = applyHaAreaPrecedence(snapshot, haAreaCatalog(config), reconcile = !origin.readOnly)
        return JSONObject(haAreaCatalogPresentationJson(catalog))
            .put("requested", config.haArea)
            .toString()
    }

    fun stop() {
        synchronized(followLock) {
            following?.let(PanelAssistantHaFactsStore::removeListener)
            following = null
            haAreaJob?.cancel()
            haAreaJob = null
        }
        haAreaWriteJob?.cancel()
        haAreaWriteJob = null
    }

    fun onHaAreaCommitted() {
        haAreaWriteJob?.cancel()
        val snapshot = captureHaAreaSnapshot()
        haAreaWriteJob = scope.launch {
            runCatching { applyHaAreaPrecedence(snapshot, haAreaCatalog(config)) }
                .onFailure { Log.w(TAG, "ha-area: write-back after config save failed", it) }
        }
    }

    /**
     * The single owner of the HA-canonical area rule: adopt what Home Assistant reports, or push a pending
     * request when HA has none and this session may write. Called by the area endpoint and whenever Panel
     * Assistant states the Area, so the rule has exactly one implementation.
     */
    private data class HaAreaSnapshot(
        val ownerKey: String,
        val deviceUid: String,
        val panelId: String,
        val localArea: String,
        val userOverride: Boolean = false,
    )

    private fun captureHaAreaSnapshot(): HaAreaSnapshot = HaAreaSnapshot(
        ownerKey = haAreaOwnerKey(config),
        deviceUid = config.deviceUid,
        panelId = config.panelId,
        localArea = config.haArea,
        userOverride = config.haAreaUserOverride,
    )

    private fun ownsHaAreaSnapshot(snapshot: HaAreaSnapshot): Boolean =
        snapshot.ownerKey == haAreaOwnerKey(config) &&
            snapshot.deviceUid == config.deviceUid && snapshot.panelId == config.panelId &&
            snapshot.localArea == config.haArea && snapshot.userOverride == config.haAreaUserOverride

    private suspend fun applyHaAreaPrecedence(
        snapshot: HaAreaSnapshot,
        catalog: HaAreaCatalog,
        reconcile: Boolean = true,
    ): HaAreaCatalog {
        if (!reconcile || !catalog.queried || !catalog.device.found || catalog.ownerKey != snapshot.ownerKey ||
            !ownsHaAreaSnapshot(snapshot)
        ) return catalog
        if (catalog.admin &&
            HaAreaProtocol.hasLiteralNullAssignment(catalog.device, catalog.areas) &&
            ownsHaAreaSnapshot(snapshot)
        ) {
            val cleared = applyRequestedArea(config, "", snapshot.ownerKey)
            // Panel Assistant states the cleared Area once Home Assistant reports it; nothing more to do here.
            if (cleared) return catalog
        }
        when (HaAreaProtocol.reconcile(snapshot.localArea, catalog.device.areaName, catalog.admin, snapshot.userOverride)) {
            HaAreaProtocol.ReconcileAction.ADOPT_HA -> withContext(Dispatchers.IO) {
                val adopted = synchronized(directConfigMutationLock) {
                    if (!ownsHaAreaSnapshot(snapshot)) return@synchronized false
                    config.synchronizedTransaction {
                        if (!ownsHaAreaSnapshot(snapshot)) return@synchronizedTransaction false
                        Log.i(TAG, "ha-area: adopting Home Assistant's area for this device")
                        // Adoption is only reachable for a non-override value, or for an override that
                        // matches HA in a different casing — either way nothing local-only remains.
                        config.commitHaArea(catalog.device.areaName, userOverride = false)
                    }
                }
                if (adopted) onAreaAdopted()
            }
            // Panel Assistant states the moved Area once Home Assistant reports it, and the rule then keeps it.
            HaAreaProtocol.ReconcileAction.WRITE_BACK -> if (ownsHaAreaSnapshot(snapshot)) {
                applyRequestedArea(config, snapshot.localArea, snapshot.ownerKey)
            }
            HaAreaProtocol.ReconcileAction.KEEP -> {
                // An override HA has come to agree with (exactly) is no longer overriding anything.
                if (snapshot.userOverride && catalog.device.areaName == snapshot.localArea &&
                    ownsHaAreaSnapshot(snapshot)
                ) withContext(Dispatchers.IO) {
                    synchronized(directConfigMutationLock) {
                        if (!ownsHaAreaSnapshot(snapshot)) return@synchronized
                        config.synchronizedTransaction {
                            if (!ownsHaAreaSnapshot(snapshot)) return@synchronizedTransaction false
                            config.commitHaArea(snapshot.localArea, userOverride = false)
                        }
                    }
                }
            }
        }
        return catalog
    }

    /**
     * Converge the panel's area WITHOUT waiting for a person.
     *
     * "Home Assistant is canonical" was once implemented only at read time, and every reader was a UI control, so a
     * panel nobody had opened the picker on never adopted anything. Panel Assistant states the Area in every hello
     * and again whenever Home Assistant moves the device or changes its areas; each statement runs the rule once.
     * Nothing is read from Home Assistant here.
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
        }
        // The stored statement may predate a local change made while Panel Assistant was unreachable.
        followStatedArea()
    }

    private fun followStatedArea() {
        synchronized(followLock) {
            if (following == null || stopping()) return
            haAreaJob?.cancel()
            haAreaJob = scope.launch {
                runCatching { applyHaAreaPrecedence(captureHaAreaSnapshot(), haAreaCatalog(config)) }
                    .onFailure { Log.w(TAG, "ha-area: following Panel Assistant's Area failed", it) }
            }
        }
    }

    /** The Area as Panel Assistant last stated it for the current owner; never blocks a config response. */
    fun haAreaCatalogJson(): String? {
        val catalog = haAreaCatalog(config)
        if (!catalog.queried) return null
        return haAreaCatalogPresentationJson(catalog)
    }

    companion object {
        private const val TAG = "ha-paneld/http"
    }
}
