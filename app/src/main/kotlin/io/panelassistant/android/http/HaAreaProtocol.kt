package io.panelassistant.android.http

import io.panelassistant.android.config.normalizedHaAreaName
import io.panelassistant.android.config.isLiteralNullAreaName

/**
 * Pure decisions for the panel's Home Assistant Area — read, match, and the precedence rule.
 *
 * Home Assistant increasingly builds dynamic dashboards from areas, so a wall panel's device should sit
 * in the right one. Panel Assistant states the device, its Area and the area list; the panel reads no registry
 * itself. The WRITES (`config/device_registry/update`, which is how an area is assigned, and
 * `config/area_registry/create`) are admin-only — so everything here is honest about what the signed-in
 * account can actually do.
 *
 * The precedence rule: **Home Assistant's value, when set, is
 * canonical.** The local `ha_area` setting records the panel's *requested* area — it seeds the device
 * registration `suggested_area` (which applies only at first device registration) and drives write-back
 * attempts — but a differing area reported by HA overwrites the local value, never the reverse. That
 * keeps the non-admin story coherent: a non-admin's choice stands only while HA has none, and an admin's
 * later change in HA flows down instead of fighting.
 *
 * Pure — no Android imports, unit-tested in HaAreaProtocolTest.
 */
object HaAreaProtocol {
    data class HaArea(val areaId: String, val name: String, val icon: String = "")

    /** The panel device's registry state; [found] false means "could not identify our device row". */
    data class PanelDeviceArea(
        val found: Boolean = false,
        val deviceId: String = "",
        val areaId: String = "",
        val areaName: String = "",
    )

    enum class ReconcileAction {
        /** HA reports a different area: adopt it locally — HA is canonical. */
        ADOPT_HA,

        /** HA has no area, we have a request, and the session may write: apply the request. */
        WRITE_BACK,

        /** Nothing to change. */
        KEEP,
    }

    /**
     * The precedence rule as one total function.
     *
     * HA is canonical over ADOPTED values — but a value a PERSON chose is a deliberate local override
     * that adoption must never undo. The first version had no such distinction, so saving a divergent
     * area was impossible: the convergence pass reverted it seconds after the save. Motion sources may
     * come from a neighbouring HA area while the local area is deliberately different. Blank local =
     * "follow HA".
     * A user override matching HA (any casing) is not overriding anything, so HA's spelling is adopted
     * and the caller should clear the override bit.
     */
    fun reconcile(localName: String, haName: String, admin: Boolean, userOverride: Boolean = false): ReconcileAction {
        val local = normalizedHaAreaName(localName)
        val ha = normalizedHaAreaName(haName)
        return when {
            isLiteralNullAreaName(localName) -> ReconcileAction.ADOPT_HA
            userOverride && local.isNotBlank() && ha.isNotBlank() && !ha.equals(local, ignoreCase = true) ->
                ReconcileAction.KEEP
            ha.isNotBlank() && !ha.equals(local, ignoreCase = true) -> ReconcileAction.ADOPT_HA
            // Same area but HA's casing differs: HA's spelling is the one users see everywhere else.
            ha.isNotBlank() && ha != local -> ReconcileAction.ADOPT_HA
            ha.isBlank() && local.isNotBlank() && admin -> ReconcileAction.WRITE_BACK
            else -> ReconcileAction.KEEP
        }
    }

    /** Only a registry row actually named `null` is safe to clear; an unmatched id is not evidence. */
    fun hasLiteralNullAssignment(device: PanelDeviceArea, areas: List<HaArea>): Boolean =
        device.areaId.isNotBlank() && areas.any { area ->
            area.areaId == device.areaId && isLiteralNullAreaName(area.name)
        }

    /** Case-insensitive area-name resolution, because names are what people type and remember. */
    fun resolveAreaId(areas: List<HaArea>, name: String): String? =
        areas.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.areaId
}
