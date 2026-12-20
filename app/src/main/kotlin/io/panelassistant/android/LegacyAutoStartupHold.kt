package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantSession
import java.security.MessageDigest
import java.util.UUID
import java.util.WeakHashMap
import org.json.JSONObject

internal const val LEGACY_AUTO_HOLD_KEY = "device_local_entity_filter_legacy_auto_hold"
internal const val LEGACY_AUTO_RECOVERY_KEY = "device_local_entity_filter_legacy_auto_recovery"
private const val ACTIVE = "holding:"
private const val RELEASED = "released:"

private fun String?.holdsDigest(digest: String): Boolean {
    val prefix = ACTIVE + digest + ":"
    return this != null && length == prefix.length + 36 && startsWith(prefix)
}

/** The pre-adoption and post-adoption owner *spellings* differ; the authenticated target and bytes do not. */
private fun LegacyAutoIdentity.digest(config: Config): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in listOf(
        "legacy-auto-filter-v1", HaConnectionRoutes.ownerKey(config), known.instanceId, known.userId, entry,
        legacy, stable, saved.instanceOrigin, saved.dashboardPath, home, saved.filterIds, saved.overrides,
        saved.overrideOwner, autoStatic.toString(), autoRuntime.toString(),
    )) {
        val bytes = field.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        digest.update(':'.code.toByte())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Evidence for manual recovery only; none of these values is applied to another scope. */
private fun LegacyAutoIdentity.recovery(config: Config, digest: String): String = JSONObject()
    .put("version", 1)
    .put("digest", digest)
    .put("account", HaConnectionRoutes.ownerKey(config))
    .put("entry_id", entry)
    .put("instance_id", known.instanceId)
    .put("user_id", known.userId)
    .put("configured_home", home)
    .put("dashboard_path", saved.dashboardPath)
    .put("override_owner", saved.overrideOwner)
    .put("overrides", saved.overrides)
    .put("filter_ids", saved.filterIds)
    .put("auto_static", autoStatic)
    .put("auto_runtime", autoRuntime)
    .toString()

/** Only a current, hash-matched hold reaches the hot path. Recheck raw settings without
 * copying the full preference map, hashing a long allow-list, or parsing the route on each use. */
private val holdStrings = listOf(
    LEGACY_AUTO_HOLD_KEY, HaConnectionRoutes.RECORD_KEY, "home_dashboard", "ha_url", "ha_token",
    "ha_refresh_token", "ha_client_id", "dashboard_entity_instance", "dashboard_entity_instance_origin",
    "dashboard_entity_instance_uuid", "dashboard_entity_dashboard_path", "dashboard_entity_filter_ids",
    "dashboard_entity_filter_instance", "dashboard_entity_applied_instance", "dashboard_entity_overrides",
    "dashboard_entity_override_instance", SERVED_FILTER_AUTHORITY_KEY, SERVED_FILTER_INSTANCE_KEY,
    SERVED_FILTER_ORIGIN_KEY, SERVED_FILTER_WANTED_IDS_KEY,
)
private val holdFlags = listOf(
    "dashboard_entity_learning", "dashboard_entity_auto_static", "dashboard_entity_auto_runtime",
    "dashboard_entity_learning_applied", "dashboard_entity_filter_enabled", Config.DASHBOARD_ENTITY_INITIAL_ACTIVATION_PENDING_KEY,
)

private class CurrentHold(config: Config) {
    private val strings = holdStrings.map { config.prefs.getString(it, null) }
    private val flags = holdFlags.map { flag(config, it) }
    private val epoch = config.haRouteEpoch()

    fun matches(config: Config): Boolean = epoch == config.haRouteEpoch() &&
        holdStrings.indices.all { config.prefs.getString(holdStrings[it], null) == strings[it] } &&
        holdFlags.indices.all { flag(config, holdFlags[it]) == flags[it] }

    private fun flag(config: Config, key: String): Boolean? =
        if (config.prefs.contains(key)) config.prefs.getBoolean(key, false) else null
}

// Access always occurs inside Config's shared transaction lock, including across independent Config wrappers.
private val currentHolds = WeakHashMap<Config, CurrentHold>()

internal fun Config.hasLegacyAutoHold(): Boolean {
    val marker = prefs.getString(LEGACY_AUTO_HOLD_KEY, null) ?: return false
    if (!marker.startsWith(ACTIVE)) return false
    return synchronizedTransaction {
        if (currentHolds[this]?.matches(this) == true) return@synchronizedTransaction true
        val actual = prefs.getString(LEGACY_AUTO_HOLD_KEY, null)
        val identity = captureLegacyAutoIdentity(this, HaConnectionRoutes.current(this), allowAdopted = true)
        val holds = identity != null && actual.holdsDigest(identity.digest(this))
        if (holds) currentHolds[this] = CurrentHold(this) else currentHolds.remove(this)
        holds
    }
}

internal fun Config.armLegacyAutoHold(
    forceGranted: Boolean = false,
    verifyRows: (String, String, String, String, String) -> Boolean,
): Boolean = synchronizedTransaction {
    if (hasLegacyAutoHold()) return@synchronizedTransaction true
    val route = HaConnectionRoutes.current(this)
    val identity = captureLegacyAutoIdentity(this, route, allowAdopted = forceGranted) ?: return@synchronizedTransaction false
    val digest = identity.digest(this)
    if (identity.saved.instanceKey != identity.legacy && prefs.getString(LEGACY_AUTO_HOLD_KEY, null) != RELEASED + digest) {
        return@synchronizedTransaction false
    }
    if (!forceGranted && prefs.getString(LEGACY_AUTO_HOLD_KEY, null) == RELEASED + digest) return@synchronizedTransaction false
    val saved = identity.saved
    if (!verifyRows(identity.legacy, identity.stable, saved.dashboardPath, identity.record, saved.filterIds)) {
        return@synchronizedTransaction false
    }
    if (identity != captureLegacyAutoIdentity(this, route, allowAdopted = forceGranted)) return@synchronizedTransaction false
    val witness = identity.recovery(this, digest)
    val previous = prefs.getString(LEGACY_AUTO_RECOVERY_KEY, null)
    if (previous != null && previous != witness) return@synchronizedTransaction false
    durableCommit {
        if (previous == null) putString(LEGACY_AUTO_RECOVERY_KEY, witness)
        putString(LEGACY_AUTO_HOLD_KEY, ACTIVE + digest + ":" + UUID.randomUUID())
    }
}

/** A previously adopted baseline can re-arm only with its exact original, still-owned recovery bytes. */
internal fun Config.restoreReleasedLegacyAutoHold(identity: LegacyAutoIdentity): Boolean = synchronizedTransaction {
    val digest = identity.digest(this)
    if (identity.saved.instanceKey != identity.stable || prefs.getString(LEGACY_AUTO_HOLD_KEY, null) != RELEASED + digest ||
        prefs.getString(LEGACY_AUTO_RECOVERY_KEY, null) != identity.recovery(this, digest)) return@synchronizedTransaction false
    durableCommit { putString(LEGACY_AUTO_HOLD_KEY, ACTIVE + digest + ":" + UUID.randomUUID()) }
}

internal fun Config.releaseUnsupportedLegacyAutoHold(
    route: HaConnectionRoute,
    accepted: PanelAssistantSession,
): Boolean = synchronizedTransaction {
    if ("entity_filter" in accepted.capabilities) return@synchronizedTransaction false
    val identity = captureLegacyAutoIdentity(this, route, allowAdopted = true) ?: return@synchronizedTransaction false
    val connection = accepted.connection ?: return@synchronizedTransaction false
    if (accepted.entryId != identity.entry || connection.instanceId != identity.known.instanceId ||
        connection.userId != identity.known.userId) return@synchronizedTransaction false
    val digest = identity.digest(this)
    val marker = prefs.getString(LEGACY_AUTO_HOLD_KEY, null)
    if (marker == RELEASED + digest) return@synchronizedTransaction false
    if (!marker.holdsDigest(digest) && identity.saved.instanceKey != identity.legacy) {
        return@synchronizedTransaction false
    }
    // Remember the explicit downgrade even when the accepted session beats learner initialization.
    durableCommit { putString(LEGACY_AUTO_HOLD_KEY, RELEASED + digest) } && marker.holdsDigest(digest)
}

/** A deadline can settle only the session-independent, still-current hold that scheduled it. */
internal fun Config.activeLegacyAutoHoldToken(): String? = synchronizedTransaction {
    if (hasLegacyAutoHold()) prefs.getString(LEGACY_AUTO_HOLD_KEY, null)?.removePrefix(ACTIVE) else null
}

internal fun Config.abandonLegacyAutoHold(expectedToken: String): Boolean = synchronizedTransaction {
    if (activeLegacyAutoHoldToken() != expectedToken) return@synchronizedTransaction false
    durableCommit { putString(LEGACY_AUTO_HOLD_KEY, RELEASED + expectedToken.substringBefore(':')) }
}
