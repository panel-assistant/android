package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.PanelTokens
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haSetupHandover
import io.panelassistant.android.haSignInAfterOriginChange
import io.panelassistant.android.haUrlHandover
import io.panelassistant.android.haUrlHandoverReason
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaTokenExpiry

internal data class DirectConfigMutationPlan(
    val changedKeys: Set<String>,
    val changedLive: List<Pair<String, String>>,
) {
    val isNoOp: Boolean get() = changedKeys.isEmpty()
}

/** Direct settings whose real writer is a post-commit subsystem transition rather than Config's
 * registry writer. The list is exact: adding a key requires an owner callback and walker evidence. */
internal val DIRECT_CONFIG_DELEGATED_KEYS: Set<String> = setOf("dashboard_entity_learning")

/**
 * The one writer of ordinary direct-POST settings: each validated changed value reaches Config once, so no
 * registered setting can be silently read and dropped. `panel_id` and `dashboard_package` go through the
 * setters that also stage their secondary keys, as a bundle import does. The bespoke block which follows
 * owns only coupled credentials, keys with no spec and live keys.
 */
internal fun stageDirectConfigRegistryValues(
    config: Config,
    posted: Map<String, String>,
    changedKeys: Set<String>,
): Set<String> = buildSet {
    SettingsRegistry.directPostable().forEach { spec ->
        if (spec.liveApply || spec.key in DIRECT_CONFIG_DELEGATED_KEYS || spec.key !in changedKeys) return@forEach
        val raw = posted[spec.key] ?: return@forEach
        val normalized = (SettingValue.validate(spec, raw) as? Validation.Ok)?.normalized ?: return@forEach
        when (spec.key) {
            "panel_id" -> config.setPanelId(normalized)
            "dashboard_package" -> config.setDashboardPackage(normalized)
            else -> config.setRaw(spec, normalized)
        }
        add(spec.key)
    }
}

/** Route the exact post-commit owner-managed subset through an injected real owner. */
internal fun applyDirectConfigDelegatedSettings(
    posted: Map<String, String>,
    changedKeys: Set<String>,
    apply: (String, String) -> Boolean,
): Set<String> = buildSet {
    DIRECT_CONFIG_DELEGATED_KEYS.forEach { key ->
        if (key in changedKeys && posted[key]?.let { apply(key, it) } == true) add(key)
    }
}

internal data class DirectCredentialEffects(val haChanged: Boolean)

/** The writes staged together by Configure. Null leaves a field alone, while blank clears it. */
internal class DirectCredentialMutation(
    private val url: String?,
    private val accessToken: String?,
    private val refreshToken: String?,
    private val tokenExpiry: Long?,
    private val clientId: String?,
    val changesAuth: Boolean,
) {
    fun stage(config: Config) {
        // A posted URL was admitted by the same spec. An inadmissible stored URL refuses this whole
        // transaction rather than storing a token alongside it.
        if (url != null) {
            check(config.setHaConnection(url, accessToken)) { "ha_url: the stored address is not admissible" }
        }
        refreshToken?.let(config::setHaRefreshToken)
        tokenExpiry?.let(config::setHaTokenExpiry)
        clientId?.let(config::setHaClientId)
    }
}

/** Plan admission and staging from the same coupled credentials, including dependent clears. */
internal fun planDirectCredentialSettings(
    before: HaAuthSnapshot,
    posted: Map<String, String>,
): DirectCredentialMutation {
    val url = posted["ha_url"]
    val moved = haSignInAfterOriginChange(before.url, posted)
    val clearingHa = url != null && url.isEmpty()
    val token = when {
        clearingHa -> ""
        moved != null -> moved.accessToken
        else -> posted["ha_token"]?.takeIf(String::isNotEmpty)
    }
    val stagedUrl = (url ?: before.url).takeIf { url != null || token != null }
    val refresh = when {
        clearingHa -> ""
        moved != null -> moved.refreshToken
        else -> posted["ha_refresh_token"]?.takeIf(String::isNotEmpty)
    }
    val replacingAccess = token != null && token.isNotEmpty() && token != before.accessToken
    val clearRefresh = replacingAccess && refresh == null && before.refreshToken.isNotEmpty()
    val stagedRefresh = if (clearRefresh) "" else refresh
    val expiry = if (clearRefresh) 0L else posted["ha_token_expiry"]?.toLongOrNull() ?: moved?.tokenExpiry
    val clientId = posted["ha_client_id"]?.let { if (clearingHa) "" else it } ?: moved?.clientId
    val normalizedUrl = stagedUrl?.let {
        val spec = requireNotNull(SettingsRegistry.spec("ha_url"))
        (SettingValue.validate(spec, it) as? Validation.Ok)?.normalized
    }
    val after = HaAuthSnapshot(
        normalizedUrl ?: before.url,
        token ?: before.accessToken,
        stagedRefresh ?: before.refreshToken,
        expiry ?: before.tokenExpiry,
        clientId ?: before.clientId,
    )
    return DirectCredentialMutation(stagedUrl, token, stagedRefresh, expiry, clientId, after != before)
}

internal fun stageDirectCredentialSettings(
    config: Config,
    posted: Map<String, String>,
    mutation: DirectCredentialMutation = planDirectCredentialSettings(config.haAuthSnapshot(), posted),
): DirectCredentialEffects {
    mutation.stage(config)
    return DirectCredentialEffects(haChanged = mutation.changesAuth)
}

/** Production-used iteration seam between HTTP planning and the shared service dispatcher. */
internal fun dispatchDirectConfigLiveSettings(
    changedLive: List<Pair<String, String>>,
    dispatch: (String, String) -> Unit,
) {
    changedLive.forEach { (key, value) -> dispatch(key, value) }
}

internal data class DirectConfigOrdinaryOutcomes(
    val applied: Set<String>,
    val rejected: Set<String>,
)

/**
 * Describe durable outcomes from committed read-back, never from the planned changed-key set. This is
 * intentionally independent of which writer claimed a key: a read-then-drop handler and a setter whose
 * storage owner failed both compare unequal and therefore cannot be reported as applied.
 */
internal fun directConfigOrdinaryOutcomes(
    config: Config,
    posted: Map<String, String>,
    changedKeys: Set<String>,
): DirectConfigOrdinaryOutcomes {
    val applied = linkedSetOf<String>()
    val rejected = linkedSetOf<String>()
    changedKeys.filterNot { it in SettingsRegistry.liveApplyKeys() }.forEach { key ->
        val expected = posted[key] ?: return@forEach
        val spec = SettingsRegistry.spec(key)
        val actual = when {
            key in SettingsRegistry.directPostExcludedKeys -> null
            spec != null -> config.getRaw(spec)
            SettingsRegistry.parseExposure(key) != null -> {
                val exposed = requireNotNull(SettingsRegistry.parseExposure(key))
                config.haExposed(exposed.key, exposed.haExposedByDefault).toString()
            }
            key == "http_allowed_hosts" -> config.httpAllowedHostsRaw
            key == "http_port" -> (config.httpPortRequest ?: config.httpPort).toString()
            // Bespoke keys with no spec, read back from their own accessors so a handover is reported
            // applied on the evidence of what was stored rather than of what was planned.
            key == "ha_setup_handover" -> config.haSetupHandover.toString()
            key == "ha_url_handover" -> config.haUrlHandover
            key == "ha_url_handover_reason" -> config.haUrlHandoverReason
            else -> null
        }
        if (actual == expected) applied += key else rejected += key
    }
    return DirectConfigOrdinaryOutcomes(applied, rejected)
}

/** Name post-commit effect failures separately from their already-durable desired setting. */
internal fun directConfigEffectFailureOwner(entityLearningTransitionIncomplete: Boolean): String =
    if (entityLearningTransitionIncomplete) "dashboard_entity_learning_effect" else "renderer"

/**
 * The pending keys the Configure page may present as unappliable rather than about to apply.
 *
 * Every stalled key is also a pending key, and the page reads the desired value from `apply_pending`, so
 * a stall reported for anything outside it would mark a row the page is not showing as saved-and-waiting
 * — the value would appear unappliable with nothing to say what value. Ordered so the response is stable.
 */
internal fun stalledApplyKeys(pending: Set<String>, stalled: Set<String>): List<String> =
    stalled.filter { it in pending }.sorted()

/** Server-side equality is the transaction authority; browser dirty tracking is only a UX hint. */
internal fun planDirectConfigMutation(
    posted: Map<String, String>,
    before: Map<String, String>,
): DirectConfigMutationPlan {
    val liveKeys = SettingsRegistry.liveApplyKeys()
    val changed = linkedSetOf<String>()
    posted.forEach { (key, value) ->
        val spec = SettingsRegistry.spec(key)
        val unchangedSecretPlaceholder = spec?.secret == true && value.isEmpty()
        // "Unchanged" means the write would not alter STORED state, which is the canonical form the
        // validator produces compared against the raw value already held. Comparing renderer semantics
        // instead made canonicalization unreachable: replacing a stored `/` or `/?kiosk` with the blank
        // that means "follow the account default" resolves identically, so it was discarded as a no-op
        // and the stale spelling survived — reopening the picker in Custom after the user had chosen and
        // saved Auto. A stored value that is already canonical still compares equal, so re-saving an
        // unchanged setting remains a no-op.
        val equivalent = when (val validated = spec?.let { SettingValue.validate(it, value) }) {
            is Validation.Ok -> validated.normalized == before[key].orEmpty()
            else -> before[key] == value
        }
        if (!unchangedSecretPlaceholder && !equivalent) changed += key
    }
    return DirectConfigMutationPlan(
        changedKeys = changed,
        changedLive = liveKeys.mapNotNull { key ->
            posted[key]?.takeIf { key in changed }?.let { key to it }
        },
    )
}

internal fun configMutationWantsJson(accept: String?, contentType: String?): Boolean =
    accept?.contains("application/json", ignoreCase = true) == true ||
        contentType?.startsWith("application/json", ignoreCase = true) == true

internal fun configMutationHtml(message: String): String {
    return "<!doctype html><base href=\"/\"><meta charset=utf-8>" +
        "<meta http-equiv=refresh content='2;url=configure'>" +
        "<body style='font-family:system-ui;background:${PanelTokens.Page.BACKGROUND};color:${PanelTokens.Page.TEXT};padding:20px'>" +
        esc(message) + "</body>"
}
