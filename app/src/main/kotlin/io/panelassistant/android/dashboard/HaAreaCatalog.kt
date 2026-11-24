package io.panelassistant.android.dashboard

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.haUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The area registry, this panel's device row, and what the signed-in account may do about it. */
internal data class HaAreaCatalog(
    /** Credential/endpoint owner actually used for this read; callers reject stale catalogs. */
    val ownerKey: String = "",
    val queried: Boolean = false,
    val admin: Boolean = false,
    val areas: List<io.panelassistant.android.http.HaAreaProtocol.HaArea> = emptyList(),
    val device: io.panelassistant.android.http.HaAreaProtocol.PanelDeviceArea =
        io.panelassistant.android.http.HaAreaProtocol.PanelDeviceArea(),
)

/**
 * The area registry and this panel's device row as Panel Assistant last stated them; the panel reads neither
 * itself. `queried=false` means Panel Assistant has not stated them for this account, which callers must keep
 * distinct from "device has no area".
 */
internal fun haAreaCatalog(config: Config): HaAreaCatalog {
    val ownerKey = credentialFingerprint(config)
    if (config.haUrl.isBlank()) return HaAreaCatalog(ownerKey = ownerKey)
    val facts = PanelAssistantHaFactsStore.read(config) ?: return HaAreaCatalog(ownerKey = ownerKey)
    val area = facts.area ?: return HaAreaCatalog(ownerKey = ownerKey)
    return HaAreaCatalog(
        ownerKey = ownerKey, queried = true, admin = area.admin, areas = area.areas,
        device = area.deviceArea(facts.deviceId),
    )
}

/** Non-secret digest identifying the HA endpoint and credential generation used by area operations. */
internal fun haAreaOwnerKey(config: Config): String = credentialFingerprint(config)

/**
 * Admin write-back of an area request; blank repairs only a current literal-null assignment. Panel Assistant states
 * the device and its areas, and moves its stated Area once Home Assistant reports the write.
 */
internal suspend fun applyRequestedArea(
    config: Config,
    areaName: String,
    expectedOwnerKey: String? = null,
    admit: () -> Boolean = { true },
): Boolean =
    withContext(Dispatchers.IO) {
        val requested = io.panelassistant.android.config.normalizedHaAreaName(areaName)
        if (expectedOwnerKey != null && credentialFingerprint(config) != expectedOwnerKey) return@withContext false
        val configuredBase = config.haUrl.trim().trimEnd('/')
        if (configuredBase.isBlank()) return@withContext false
        // The device and the areas come from Panel Assistant; only the writes go to Home Assistant.
        val catalog = haAreaCatalog(config)
        val device = catalog.device
        val areas = catalog.areas
        if (!catalog.queried || !catalog.admin || !device.found || device.deviceId.isBlank()) return@withContext false
        // Only facts Panel Assistant stated since the app started: a stored set may predate a change in Home Assistant.
        if (!PanelAssistantHaFactsStore.statedSinceStart(config)) return@withContext false
        // Write-back only fills an Area Home Assistant does not have: one it states now wins, whatever an earlier
        // read decided (the facts may have moved between the decision and this write).
        if (requested.isNotBlank() && device.areaId.isNotBlank() &&
            !io.panelassistant.android.http.HaAreaProtocol.hasLiteralNullAssignment(device, areas) &&
            !device.areaName.equals(requested, ignoreCase = true)
        ) return@withContext false
        if (requested.isBlank()) {
            if (device.areaId.isBlank()) return@withContext true
            if (!io.panelassistant.android.http.HaAreaProtocol.hasLiteralNullAssignment(device, areas)) return@withContext false
        }
        if (requested.isNotBlank() && device.areaName.equals(requested, ignoreCase = true)) return@withContext true
        val auth = HaCredentialManager.resolve(config, stillCurrent = admit)
        val token = auth.session?.accessToken ?: return@withContext false
        val route = auth.route ?: return@withContext false
        val base = route.url
        runCatching {
            var moved = false
            withHaSocket(config, base, token, route, admit) { request ->
                if (expectedOwnerKey != null && credentialFingerprint(config) != expectedOwnerKey) return@withHaSocket
                val areaId: Any = if (requested.isBlank()) JSONObject.NULL else {
                    io.panelassistant.android.http.HaAreaProtocol.resolveAreaId(areas, requested)
                        ?: request(
                            JSONObject().put("type", "config/area_registry/create").put("name", requested),
                        ).optJSONObject("result")?.optString("area_id")?.trim().takeUnless { it.isNullOrBlank() }
                        ?: return@withHaSocket
                }
                if (expectedOwnerKey != null && credentialFingerprint(config) != expectedOwnerKey) return@withHaSocket
                val updated = request(
                    JSONObject().put("type", "config/device_registry/update")
                        .put("device_id", device.deviceId)
                        .put("area_id", areaId),
                )
                moved = updated.optJSONObject("result") != null
            }
            check(HaConnectionRoutes.isCurrent(config, route)) { "Home Assistant route changed during area update" }
            moved
        }.getOrDefault(false)
    }
