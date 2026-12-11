package io.panelassistant.android

import android.content.SharedPreferences
import io.panelassistant.android.Config.Companion.CONFIG_LOCK
import io.panelassistant.android.dashboard.AutoScopeVerification
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.util.DashboardPath
import java.util.Collections

internal const val SERVED_FILTER_AUTHORITY_KEY = "dashboard_entity_filter_authority"
internal const val SERVED_FILTER_INSTANCE_KEY = "dashboard_entity_server_instance"
internal const val SERVED_FILTER_ORIGIN_KEY = "dashboard_entity_server_origin"
internal const val SERVED_FILTER_WANTED_IDS_KEY = "dashboard_entity_server_wanted_ids"

internal data class LegacyEntityAddPolicy(val autoStatic: Boolean, val autoRuntime: Boolean)
internal const val SERVED_FILTER_RELEASED_TARGET = "dashboard_entity_server_released_target"

private fun Config.firstSetReleaseOwner(auto: Boolean): String =
    (if (auto) "auto:" else "explicit:") + HaConnectionRoutes.ownerKey(this) + ":" + dashboardEntityTargetKey

/** A typed release admitted the unfiltered renderer. An unresolved Auto route may open unfiltered
 * on the same instance; a newly established root rechecks this marker before selecting a stream. */
internal fun Config.releasedFirstSetFor(path: String): Boolean {
    val auto = DashboardPath.followsAccountDefault(homeDashboard)
    return dashboardEntityTargetKey.isNotBlank() && (path == dashboardEntityDashboardPath || auto && path.isEmpty()) &&
        canonicalHaOrigin(haUrl) == dashboardEntityInstanceOrigin &&
        prefs.getString(SERVED_FILTER_RELEASED_TARGET, "") == firstSetReleaseOwner(auto)
}

internal enum class ServedEntityFilterStatus {
    APPLIED,
    NOT_COMMANDABLE,
    INVALID_VALUE,
    EXPIRED,
    STALE_INSTANCE,
    PERSIST_FAILED,
}

internal data class ServedEntityFilterResult(
    val status: ServedEntityFilterStatus,
    val changed: Boolean = false,
    val streamChanged: Boolean = false,
    val pending: Boolean = false,
)

/** Accepted server intent and the subscription currently selected for the renderer are distinct. */
internal data class ServedEntityFilterState(
    val instanceKey: String,
    val wantedIds: List<String>,
    val embodiedIds: List<String>,
) {
    val wantedHash: String get() = EntityFilterProtocol.hash(wantedIds)
    val embodiedHash: String get() = EntityFilterProtocol.hash(embodiedIds)
    val pending: Boolean get() = wantedIds != embodiedIds
}

/** Called inside the same Config transaction as a local mutation or a server-state read. */
internal val Config.dashboardEntityServerManaged: Boolean
    get() = prefs.getString(SERVED_FILTER_AUTHORITY_KEY, "") == "server" &&
        dashboardEntityInstanceKey.isNotBlank() &&
        prefs.getString(SERVED_FILTER_INSTANCE_KEY, "") == dashboardEntityInstanceKey &&
        prefs.getString(SERVED_FILTER_ORIGIN_KEY, "") == dashboardEntityInstanceOrigin &&
        dashboardEntityInstanceOrigin == canonicalHaOrigin(haUrl)

internal fun Config.servedEntityFilterState(): ServedEntityFilterState? = synchronized(CONFIG_LOCK) {
    if (!dashboardEntityServerManaged) return null
    val wanted = runCatching {
        EntityFilterProtocol.normalize(prefs.getString(SERVED_FILTER_WANTED_IDS_KEY, "").orEmpty().lineSequence().asIterable())
    }.getOrNull() ?: return null
    ServedEntityFilterState(
        dashboardEntityInstanceKey,
        Collections.unmodifiableList(wanted),
        Collections.unmodifiableList(rawDashboardEntityFilterIds),
    )
}

/** First-set evidence and commit must agree on the renderer target and current filter authority. */
internal fun Config.canAcceptFirstServedEntityFilter(expectedTarget: String): Boolean = synchronized(CONFIG_LOCK) {
    val configuredPath = dashboardEntityScopePath(homeDashboard)
    expectedTarget.isNotBlank() && expectedTarget == dashboardEntityTargetKey &&
        (!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY || AutoScopeVerification.centralHomeVerified(this)) &&
        (configuredPath == "/" || configuredPath == dashboardEntityDashboardPath) &&
        dashboardEntityInstanceOrigin == canonicalHaOrigin(haUrl) &&
        dashboardEntityLearningEnabled && !dashboardEntityFilterEnabled &&
        !dashboardEntityLearningApplied && !dashboardEntityServerManaged &&
        !(prefs.getString("dashboard_entity_applied_instance", "") == expectedTarget &&
            prefs.getBoolean("dashboard_entity_learning_applied", false)) &&
        !(prefs.getString("dashboard_entity_filter_instance", "") == expectedTarget &&
            prefs.getBoolean("dashboard_entity_filter_enabled", false))
}

/** Unregistered storage operation. Its caller owns session admission and renderer reconciliation. */
internal fun Config.commitServedEntityFilter(
    expectedInstance: String,
    entityIds: Collection<String>,
    expectedHash: String,
    defer: Boolean = false,
    expectedOrigin: String? = null,
    admit: () -> Boolean = { true },
    expectedFirstTarget: String? = null,
    expectedLegacyAddPolicy: LegacyEntityAddPolicy? = null,
): ServedEntityFilterResult = synchronized(CONFIG_LOCK) {
    if (!admit()) return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    val wanted = runCatching { EntityFilterProtocol.normalize(entityIds) }.getOrNull()
        ?: return ServedEntityFilterResult(ServedEntityFilterStatus.INVALID_VALUE)
    if (EntityFilterProtocol.hash(wanted) != expectedHash) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.INVALID_VALUE)
    }
    if (!currentServedInstance(expectedInstance, expectedOrigin)) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.STALE_INSTANCE)
    }
    // A static first set must not hand over a filter that the local learner applied while the
    // server was preparing the request. Read the target and authority under the same write lock.
    val filterActive = dashboardEntityFilterEnabled
    val commandable = if (expectedFirstTarget == null) {
        dashboardEntityLearningEnabled && filterActive
    } else {
        canAcceptFirstServedEntityFilter(expectedFirstTarget)
    }
    if (!commandable) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.NOT_COMMANDABLE)
    }
    // A first selection has no active baseline for deferral, even if inactive IDs survive in storage.
    val current = if (filterActive) dashboardEntityFilterIds else null
    val old = servedEntityFilterState()
    if (old?.wantedIds == wanted) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.APPLIED, pending = old.pending)
    }
    // On the first strict handover the server has projected the old baseline for its current user.
    // A removal can be a permission withdrawal; do not carry the old IDs into new server authority.
    val canDefer = !BuildConfig.ENTITY_FILTER_CENTRAL_ONLY || old != null
    val embodied = if (canDefer && current != null && wanted != current && (defer || current.toHashSet().containsAll(wanted))) {
        current
    } else wanted
    if (!admit()) return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    if (expectedLegacyAddPolicy != null && !dashboardEntityServerManaged &&
        (dashboardEntityAutoStatic != expectedLegacyAddPolicy.autoStatic ||
            dashboardEntityAutoRuntime != expectedLegacyAddPolicy.autoRuntime)
    ) return ServedEntityFilterResult(ServedEntityFilterStatus.NOT_COMMANDABLE)
    val changed = applyBatch { edit {
        remove(LEGACY_AUTO_HOLD_KEY)
        remove(LEGACY_AUTO_RECOVERY_KEY)
        remove(SERVED_FILTER_RELEASED_TARGET)
        putString(SERVED_FILTER_AUTHORITY_KEY, "server")
        putString(SERVED_FILTER_INSTANCE_KEY, expectedInstance)
        putString(SERVED_FILTER_ORIGIN_KEY, dashboardEntityInstanceOrigin)
        putString(SERVED_FILTER_WANTED_IDS_KEY, wanted.joinToString("\n"))
        stageServedFilterSubscription(this, embodied)
    } }
    if (!changed) return ServedEntityFilterResult(ServedEntityFilterStatus.PERSIST_FAILED)
    ServedEntityFilterResult(
        ServedEntityFilterStatus.APPLIED,
        changed = true,
        streamChanged = current != embodied,
        pending = wanted != embodied,
    )
}

/** Settle an already accepted pending set at the caller's next eligible renderer admission. */
internal fun Config.commitPendingServedEntityFilter(
    expectedInstance: String,
    expectedHash: String,
    expectedOrigin: String,
    admit: () -> Boolean,
): ServedEntityFilterResult = synchronized(CONFIG_LOCK) {
    if (!admit()) return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    if (!currentServedInstance(expectedInstance, expectedOrigin)) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.STALE_INSTANCE)
    }
    if (!dashboardEntityFilterEnabled || !dashboardEntityLearningEnabled) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.NOT_COMMANDABLE)
    }
    val state = servedEntityFilterState()
        ?: return ServedEntityFilterResult(ServedEntityFilterStatus.NOT_COMMANDABLE)
    if (state.wantedHash != expectedHash) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    }
    if (!state.pending) return ServedEntityFilterResult(ServedEntityFilterStatus.APPLIED)
    if (!admit()) return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    if (!applyBatch { edit { stageServedFilterSubscription(this, state.wantedIds) } }) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.PERSIST_FAILED, pending = true)
    }
    ServedEntityFilterResult(ServedEntityFilterStatus.APPLIED, changed = true, streamChanged = true)
}

/** Ordinary builds resume from the accepted baseline. With no local selector, release opens the stream. */
internal fun Config.releaseServedEntityFilter(
    expectedInstance: String,
    expectedOrigin: String? = null,
    admit: () -> Boolean = { true },
): ServedEntityFilterResult = synchronized(CONFIG_LOCK) {
    if (!admit()) return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    if (!currentServedInstance(expectedInstance, expectedOrigin)) {
        return ServedEntityFilterResult(ServedEntityFilterStatus.STALE_INSTANCE)
    }
    if (!dashboardEntityServerManaged) return ServedEntityFilterResult(ServedEntityFilterStatus.APPLIED)
    val state = servedEntityFilterState()
        ?: return ServedEntityFilterResult(ServedEntityFilterStatus.INVALID_VALUE)
    if (!admit()) return ServedEntityFilterResult(ServedEntityFilterStatus.EXPIRED)
    if (!applyBatch { edit {
        stageServedFilterSubscription(this, state.wantedIds)
        if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
            putBoolean("dashboard_entity_filter_enabled", false)
            putBoolean("dashboard_entity_learning_applied", false)
        }
        clearServedEntityFilter(this)
        if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
            putString(SERVED_FILTER_RELEASED_TARGET, firstSetReleaseOwner(DashboardPath.followsAccountDefault(homeDashboard)))
        }
    } }) return ServedEntityFilterResult(ServedEntityFilterStatus.PERSIST_FAILED, pending = state.pending)
    ServedEntityFilterResult(
        ServedEntityFilterStatus.APPLIED, changed = true,
        streamChanged = BuildConfig.ENTITY_FILTER_CENTRAL_ONLY || state.pending,
    )
}

private fun Config.currentServedInstance(expected: String, expectedOrigin: String? = null): Boolean =
    expected.isNotBlank() && expected == dashboardEntityInstanceKey &&
        (expectedOrigin == null || expectedOrigin == dashboardEntityInstanceOrigin) &&
        canonicalHaOrigin(haUrl) == dashboardEntityInstanceOrigin

private fun Config.stageServedFilterSubscription(editor: SharedPreferences.Editor, ids: List<String>) {
    editor.putString("dashboard_entity_filter_ids", ids.joinToString("\n"))
        .putBoolean("dashboard_entity_filter_enabled", true)
        .putString("dashboard_entity_filter_instance", dashboardEntityTargetKey)
        .putBoolean("dashboard_entity_learning_applied", true)
        .putString("dashboard_entity_applied_instance", dashboardEntityTargetKey)
        .remove(Config.DASHBOARD_ENTITY_INITIAL_ACTIVATION_PENDING_KEY)
}

internal fun clearServedEntityFilter(editor: SharedPreferences.Editor) {
    editor.remove(LEGACY_AUTO_HOLD_KEY).remove(SERVED_FILTER_RELEASED_TARGET).remove(SERVED_FILTER_AUTHORITY_KEY)
        .remove(SERVED_FILTER_INSTANCE_KEY)
        .remove(SERVED_FILTER_ORIGIN_KEY)
        .remove(SERVED_FILTER_WANTED_IDS_KEY)
}

internal val LOCAL_ENTITY_FILTER_WRITE_KEYS = setOf(
    "dashboard_entity_filter_ids", "dashboard_entity_filter_enabled", "dashboard_entity_filter_instance",
    "dashboard_entity_learning", "dashboard_entity_learning_applied", "dashboard_entity_applied_instance",
    "dashboard_entity_overrides", "dashboard_entity_override_instance", "dashboard_entity_auto_static",
    "dashboard_entity_auto_runtime", Config.DASHBOARD_ENTITY_INITIAL_ACTIVATION_PENDING_KEY,
    SERVED_FILTER_AUTHORITY_KEY, SERVED_FILTER_INSTANCE_KEY, SERVED_FILTER_ORIGIN_KEY, SERVED_FILTER_WANTED_IDS_KEY,
    SERVED_FILTER_RELEASED_TARGET,
)
