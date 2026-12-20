package io.panelassistant.android

import io.panelassistant.android.dashboard.EntityCatalogEvidence
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardSource
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.util.DashboardPath
import org.json.JSONObject

internal data class LegacyAutoIdentity(
    val saved: DashboardEntityBackupState,
    val legacy: String,
    val stable: String,
    val record: String,
    val entry: String,
    val known: HaConnectionAdvertisement,
    val home: String,
    val autoStatic: Boolean,
    val autoRuntime: Boolean,
)

/** Snapshot pre-existing account evidence before an incoming hello can write its own route record. */
internal fun captureLegacyAutoIdentity(config: Config, route: HaConnectionRoute, allowAdopted: Boolean = false): LegacyAutoIdentity? {
    val home = config.homeDashboard
    if (!DashboardPath.followsAccountDefault(home) || !HaConnectionRoutes.isCurrent(config, route) ||
        !config.dashboardEntityLearningEnabled || !HaConnectionRoutes.hasLearned(config)) return null
    val saved = config.dashboardEntityBackupState()
    if (saved.instanceKey.isEmpty() || saved.servedAuthority.isNotEmpty() ||
        saved.servedInstance.isNotEmpty() || saved.servedWantedIds.isNotEmpty() || saved.servedOrigin.isNotEmpty() ||
        !saved.filterEnabled || !saved.learningApplied || saved.initialActivationPending) return null
    val origin = canonicalHaOrigin(route.owner.url) ?: return null
    if (saved.instanceOrigin != origin || canonicalHaOrigin(route.url) != origin) return null
    val record = config.haConnectionRecord()
    val entry = HaConnectionRoutes.panelAssistantEntryId(config) ?: return null
    val known = HaConnectionAdvertisement.parse(runCatching { JSONObject(record).optJSONObject("connection") }.getOrNull())
        ?: return null
    val legacy = EntityLearningProtocol.hash(origin)
    val stable = EntityLearningProtocol.hash("ha-instance:" + known.instanceId.lowercase())
    val path = saved.dashboardPath
    val legacyOwner = saved.instanceKey == legacy && saved.instanceUuid.isEmpty()
    val stableOwner = allowAdopted && saved.instanceKey == stable && saved.instanceUuid == known.instanceId
    val target = dashboardEntityTargetKey(saved.instanceKey, path)
    if ((!legacyOwner && !stableOwner) || stable == legacy || path == "/" || dashboardEntityScopePath(path) != path ||
        target != saved.filterOwner || target != saved.appliedOwner || saved.overrides.isBlank() ||
        dashboardEntityInstanceOf(saved.overrideOwner) != stable) return null
    if (saved.filterIds.length !in 1..EntityCatalogEvidence.MAX_ID_BYTES) return null
    val ids = saved.filterIds.lines()
    if (ids.size > EntityCatalogEvidence.MAX_IDS ||
        ids.any { it.length > EntityCatalogEvidence.MAX_ID_BYTES_PER_ID || !EntityFilterProtocol.isEntityId(it) } ||
        ids != ids.distinct().sorted()) return null
    return LegacyAutoIdentity(saved, legacy, stable, record, entry, known, home,
        config.dashboardEntityAutoStatic, config.dashboardEntityAutoRuntime)
}

/** Retain the exact selected list when adopting an independently authenticated stable instance. */
internal suspend fun bindLegacyAutoIdentity(
    config: Config,
    route: HaConnectionRoute,
    accepted: PanelAssistantSession,
    whileCurrent: (() -> Unit) -> Unit,
    resolveHome: suspend (String, () -> Boolean) -> HomeDashboardResolution?,
    verifyRows: (legacy: String, stable: String, path: String, routeRecord: String, filterIds: String) -> Boolean,
): Boolean {
    val advertised = accepted.connection ?: return false
    if ("entity_filter" !in accepted.capabilities) return false
    val old = config.synchronizedTransaction {
        captureLegacyAutoIdentity(config, route, allowAdopted = true)
    } ?: return false
    if (accepted.entryId != old.entry || advertised.instanceId != old.known.instanceId ||
        advertised.userId != old.known.userId) return false
    fun stateCurrent() = HaConnectionRoutes.isCurrent(config, route) && config.homeDashboard == old.home &&
        config.dashboardEntityLearningEnabled && config.dashboardEntityAutoStatic == old.autoStatic &&
        config.dashboardEntityAutoRuntime == old.autoRuntime && config.haConnectionRecord() == old.record &&
        config.dashboardEntityBackupState() == old.saved
    fun current(): Boolean {
        var valid = false
        whileCurrent { valid = config.synchronizedTransaction { stateCurrent() } }
        return valid
    }
    if (!current()) return false
    val resolved = resolveHome(old.home, ::current) ?: return false
    val path = old.saved.dashboardPath
    if (resolved.source !in setOf(HomeDashboardSource.USER_DEFAULT, HomeDashboardSource.SYSTEM_DEFAULT,
            HomeDashboardSource.FIRST_LEGAL) || resolved.path == null) return false
    if (dashboardEntityScopePath(resolved.path) != path) {
        whileCurrent {
            config.synchronizedTransaction {
                if (stateCurrent()) config.activeLegacyAutoHoldToken()?.let { config.abandonLegacyAutoHold(it) }
            }
        }
        return false
    }

    var changed = false
    whileCurrent {
        config.synchronizedTransaction {
            if (!stateCurrent()) return@synchronizedTransaction
            changed = when {
                old.saved.instanceKey == old.stable -> config.hasLegacyAutoHold() || config.restoreReleasedLegacyAutoHold(old)
                !verifyRows(old.legacy, old.stable, path, old.record, old.saved.filterIds) -> false
                else -> config.adoptDashboardEntityInstance(old.saved.instanceOrigin, path, advertised.instanceId, old.legacy, old.stable)
            }
        }
    }
    return changed
}
