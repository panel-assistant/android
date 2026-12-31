package io.panelassistant.android

import android.content.SharedPreferences
import io.panelassistant.android.Config.Companion.CONFIG_LOCK
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.Validation
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.HomeDashboardLaunchCache
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.util.HaLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

// The Home Assistant connection: address, handover, credentials and their ownership snapshots, connection
// routes, and the cached links and launch path owned by that connection.

/** Cached HA device-settings URL, from the device id Panel Assistant states. [haDeviceLinkTarget] records which
 *  configured HA endpoint and Panel Assistant entry it belongs to, so a renderer/server change cannot leave
 *  "Open in HA" pointing at a device which does not exist on the new server. */
val Config.haDeviceUrl: String get() = prefs.getString("ha_device_url", "")!!
val Config.haDeviceLinkTarget: String get() = prefs.getString("ha_link_target", "")!!
fun Config.setHaDeviceUrl(url: String, target: String) {
    prefs.edit()
        .putString("ha_device_url", url)
        .putString("ha_link_target", target)
        .apply()
}

/** HA's frontend URL as the Companion knows it (its internal/external_url), resolved from the Companion
 *  DB + cached. The header "Open in HA" button falls back to this when [haDeviceUrl] (the panel's own
 *  device page) hasn't resolved — e.g. a remote panel over a tunnel — so the button is always present. */
val Config.haBaseUrl: String get() = prefs.getString("ha_base_url", "")!!
fun Config.setHaBaseUrl(url: String) { prefs.edit().putString("ha_base_url", url).apply() }

/** Best "Open in HA" target. Never expose an unowned legacy cache or a device id resolved for a
 * different native endpoint or Panel Assistant entry while its asynchronous repair is still running. */
val Config.haLinkUrl: String get() {
    val nativeTarget = HaConnectionRoutes.panelAssistantEntryId(this)?.let { HaLink.resolutionTarget(haUrl, it) }
    val ownedDeviceUrl = haDeviceUrl.takeIf {
        haDeviceLinkTarget.isNotBlank() && (haUrl.isBlank() || haDeviceLinkTarget == nativeTarget)
    }
    return ownedDeviceUrl ?: haUrl.ifBlank { haBaseUrl }
}

/** Home Assistant base URL for the built-in dashboard renderer, e.g. "http://homeassistant.local:8123".
 *  Empty => the built-in renderer is unavailable (external renderers unaffected). */
val Config.haUrl: String get() = stringPref("ha_url")

/** True when the Panel Assistant integration installed or adopted this panel and said so.
 *
 *  This is the single definition of "Home Assistant deployed this panel". Every setup step that
 *  skips a question Home Assistant can already answer reads THIS, never the presence of a value
 *  Home Assistant happened to supply: a handed-over value that failed verification still came from
 *  Home Assistant.
 *  Deriving provenance from a populated field instead would re-collapse that distinction. */
val Config.haSetupHandover: Boolean get() = prefs.getBoolean("ha_setup_handover", false)

fun Config.setHaSetupHandover(value: Boolean) {
    edit { putBoolean("ha_setup_handover", value) }
}

/** The Home Assistant address the integration handed this panel, kept only while it has not been
 *  accepted. A verified address is promoted into [haUrl] and this is cleared; a failed one stays
 *  here so the wizard can show what was tried. */
val Config.haUrlHandover: String get() = prefs.getString("ha_url_handover", "")!!

fun Config.setHaUrlHandover(raw: String) {
    edit { putString("ha_url_handover", raw.trim()) }
}

/** Why [haUrlHandover] did not answer, or blank when none was tried or it verified. Written only by
 *  the panel's own probe; `/api/v1/config` refuses it from the network. */
val Config.haUrlHandoverReason: String get() = prefs.getString("ha_url_handover_reason", "")!!

fun Config.setHaUrlHandoverReason(raw: String) {
    edit { putString("ha_url_handover_reason", raw.trim()) }
}

/** The built-in renderer is only ready once the URL and an actual auth route exist. */
internal fun Config.builtInRendererReady(): Boolean =
    haUrl.isNotBlank() && (haToken.isNotBlank() || haRefreshToken.isNotBlank())

/** Last authoritative HA server version observed for this exact renderer endpoint. This is only a
 * transient-outage fallback for the V2 compatibility preflight; a successful probe always wins. */
internal fun Config.cachedHaServerVersion(url: String): String? {
    val owner = url.trim().trimEnd('/')
    return prefs.getString("dashboard_ha_version_owner", null)
        ?.takeIf { it == owner }
        ?.let { prefs.getString("dashboard_ha_version", null) }
}

internal fun Config.setHaServerVersionIfOwned(url: String, version: String): Boolean = synchronized(CONFIG_LOCK) {
    val owner = url.trim().trimEnd('/')
    if (haUrl.trim().trimEnd('/') != owner) return@synchronized false
    durableCommit {
        putString("dashboard_ha_version_owner", owner)
        putString("dashboard_ha_version", version.take(64))
    }
}

/** The one thread that reads and writes the version cache, in the order requested. Writes queue
 *  here outside the renderer Activity's lifetime, and a read queued behind them sees the newest
 *  observation as one owner/value pair, never a pair half-replaced by a write. */
private val haServerVersionDispatcher = Dispatchers.IO.limitedParallelism(1)
private val haServerVersionWriter = CoroutineScope(SupervisorJob() + haServerVersionDispatcher)

/** Record a version the renderer's compatibility check verified without the caller taking
 *  [CONFIG_LOCK]. The owned check and the durable commit run together on [haServerVersionDispatcher],
 *  so a slow fsync holds the lock on a worker rather than on the renderer's main thread, where every
 *  background config transaction would queue behind it. [url] is the configured endpoint the caller
 *  read when its check started, so an address change since then fails the owned check instead of
 *  filing that endpoint's answer under the new one. Callers dispatch after their own config reads. */
internal fun Config.recordHaServerVersion(url: String, version: String): Job =
    haServerVersionWriter.launch { setHaServerVersionIfOwned(url, version) }

/** [cachedHaServerVersion] read behind every [recordHaServerVersion] already requested, so the
 *  fallback never answers with a version a newer observation has replaced. */
internal suspend fun Config.cachedHaServerVersionAfterWrites(url: String): String? =
    withContext(haServerVersionDispatcher) { cachedHaServerVersion(url) }

/** The cached version a compatibility [result] may fall back on. Only an outage that allows a cached
 *  admission waits for it; every other result returns at once, so the renderer acts on it (and queues
 *  its observation) before anything else can run, including its own destruction. */
internal suspend fun Config.fallbackHaServerVersion(result: DashboardV2ProbeResult, url: String): String? =
    if (result is DashboardV2ProbeResult.Unavailable && result.allowCachedVersion) {
        cachedHaServerVersionAfterWrites(url)
    } else null

/** The persisted launch cache's live owner: endpoint + stable credential + configured
 *  home_dashboard, one-way hashed (see [HomeDashboardLaunchCache.ownerFingerprint]). */
internal fun Config.homeDashboardLaunchOwner(): String = synchronized(CONFIG_LOCK) {
    HomeDashboardLaunchCache.ownerFingerprint(haAuthSnapshot().stableOwner(), homeDashboard)
}

/**
 * Last home-dashboard path a live, list-validated resolution produced for the CURRENT owner.
 * A relaunch accelerator only, the dashboard analogue of [cachedHaServerVersion]: the renderer
 * may navigate to it immediately while the authenticated resolution re-runs, and that live
 * answer always supersedes it. Any HA instance, account or explicit-path change makes the row
 * unreadable by owner mismatch; a corrupt stored value fails closed to a live resolution.
 */
internal fun Config.cachedHomeDashboardLaunchPath(): String? = synchronized(CONFIG_LOCK) {
    prefs.getString("dashboard_launch_path_owner", null)
        ?.takeIf { it == homeDashboardLaunchOwner() }
        ?.let { HomeDashboardLaunchCache.sanitizedStoredPath(prefs.getString("dashboard_launch_path", null)) }
}

/** Persist only while [ownerFingerprint] still names the live owner, so a resolution that raced
 *  a credential/endpoint/setting change cannot stamp the new identity with the old answer. */
internal fun Config.setHomeDashboardLaunchPathIfOwned(ownerFingerprint: String, path: String): Boolean =
    synchronized(CONFIG_LOCK) {
        if (homeDashboardLaunchOwner() != ownerFingerprint) return@synchronized false
        // Store the resolved route verbatim or not at all. Truncating an over-long path would
        // manufacture a DIFFERENT route that Home Assistant's dashboard list never validated,
        // and the next launch would navigate straight to it; declining to accelerate that launch
        // is the safe outcome, since the live resolution still produces the real target.
        if (path.length > HomeDashboardLaunchCache.MAX_STORED_PATH_CHARS) return@synchronized false
        if (prefs.getString("dashboard_launch_path_owner", null) == ownerFingerprint &&
            prefs.getString("dashboard_launch_path", null) == path
        ) return@synchronized true
        durableCommit {
            putString("dashboard_launch_path_owner", ownerFingerprint)
            putString("dashboard_launch_path", path)
        }
    }

/** Whether this panel last took the dashboard's Assist button, for the page a cold start draws before it knows. */
internal var Config.dashboardAssistRemembered: Boolean
    get() = voiceEnabled && prefs.getBoolean("dashboard_assist_offered", false)
    set(value) {
        if (prefs.getBoolean("dashboard_assist_offered", false) != value) {
            prefs.edit().putBoolean("dashboard_assist_offered", value).apply()
        }
    }

/** A CONFIRMED no-legal-dashboards answer is the one case that must erase the accelerator —
 *  otherwise every relaunch replays a path the completed list read just proved unreachable.
 *  Transient failures never reach here. */
internal fun Config.clearHomeDashboardLaunchPathIfOwned(ownerFingerprint: String): Boolean =
    synchronized(CONFIG_LOCK) {
        if (homeDashboardLaunchOwner() != ownerFingerprint) return@synchronized false
        durableCommit {
            remove("dashboard_launch_path_owner")
            remove("dashboard_launch_path")
        }
    }

/** Access token the built-in renderer hands the HA frontend via the external-auth bridge. Either a
 *  long-lived access token (set once at provisioning) OR the current short-lived access token kept
 *  fresh from [haRefreshToken]. Never typed on the panel. */
val Config.haToken: String get() = stringPref("ha_token")

/** OAuth refresh token (from a provisioning login). When set, [haToken] is a short-lived access
 *  token the app refreshes on demand — so no 10-year token lives on the panel. Blank => [haToken] is
 *  treated as a static long-lived token that never needs refreshing. */
val Config.haRefreshToken: String get() = stringPref("ha_refresh_token")

/** Epoch-seconds expiry of the current [haToken] (refresh model only). 0 => unknown → refresh now. */
val Config.haTokenExpiry: Long get() = longPref("ha_token_expiry")

/** OAuth client_id to use when refreshing [haToken]. Blank => the HA origin (`<ha_url>/`, what the
 *  frontend uses). Set it to match the client the refresh token was issued for — e.g.
 *  `https://home-assistant.io/android` to reuse an HA Companion refresh token. */
val Config.haClientId: String get() = stringPref("ha_client_id")

internal val Config.haEffectiveUrl: String get() = HaConnectionRoutes.current(this).url

internal fun Config.managedHaRefreshFingerprint(): String =
    prefs.getString(HaConnectionRoutes.MANAGED_REFRESH_KEY, "").orEmpty()

internal fun Config.haConnectionRecord(): String = prefs.getString(HaConnectionRoutes.RECORD_KEY, "").orEmpty()
internal fun Config.haAddressBook(): String = prefs.getString(HaAddressBook.KEY, "").orEmpty()
internal fun Config.saveHaAddressBook(value: String) = prefs.edit().putString(HaAddressBook.KEY, value).apply()
/** The last Home Assistant facts Panel Assistant stated, with the account they belong to ([io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore]). */
internal fun Config.panelAssistantHaFactsRecord(): String =
    prefs.getString(io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.PREF, "").orEmpty()
internal fun Config.commitPanelAssistantHaFacts(value: String): Boolean = synchronized(CONFIG_LOCK) {
    if (panelAssistantHaFactsRecord() == value) return@synchronized true
    durableCommit { putString(io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.PREF, value) }
}
/** The last presence result Panel Assistant stated, with its request and account ([io.panelassistant.android.panelassistant.PanelAssistantPresenceStore]). */
internal fun Config.panelAssistantPresenceRecord(): String =
    prefs.getString(io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.PREF, "").orEmpty()
internal fun Config.commitPanelAssistantPresence(value: String): Boolean = synchronized(CONFIG_LOCK) {
    if (panelAssistantPresenceRecord() == value) return@synchronized true
    durableCommit { putString(io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.PREF, value) }
}
/** The last lights result Panel Assistant stated, with its request and account ([io.panelassistant.android.panelassistant.PanelAssistantLightsStore]). */
internal fun Config.panelAssistantLightsRecord(): String =
    prefs.getString(io.panelassistant.android.panelassistant.PanelAssistantLightsStore.PREF, "").orEmpty()
internal fun Config.commitPanelAssistantLights(value: String): Boolean = synchronized(CONFIG_LOCK) {
    if (panelAssistantLightsRecord() == value) return@synchronized true
    durableCommit { putString(io.panelassistant.android.panelassistant.PanelAssistantLightsStore.PREF, value) }
}
internal fun Config.haRouteEpoch(): Long = prefs.getLong(HaConnectionRoutes.EPOCH_KEY, 0L)
internal fun Config.commitHaConnectionRecord(
    expected: HaConnectionRoute,
    value: String,
    changedRoute: Boolean,
    update: (SharedPreferences.Editor.() -> Unit)? = null,
): Boolean =
    synchronized(CONFIG_LOCK) {
        if (!HaConnectionRoutes.isCurrent(this, expected)) return@synchronized false
        durableCommit {
            putString(HaConnectionRoutes.RECORD_KEY, value)
            if (changedRoute) putLong(HaConnectionRoutes.EPOCH_KEY, expected.epoch + 1)
            update?.invoke(this)
        }
    }

/** Whether [posted] as `ha_url` moves the panel to another Home Assistant, which clears the stored credentials.
 * A credential stored while no address was set can only belong to the first address, so setting that address
 * keeps it: Configure sends each field as it is committed, and a token can arrive first. */
internal fun haOriginChanges(previousUrl: String, posted: String?): Boolean =
    posted != null && previousUrl.isNotBlank() && posted.trimEnd('/') != previousUrl.trimEnd('/')

/** [incoming] as the panel stores it. Another spelling of [stored] keeps the stored one, so the learned route, its
 * owner fingerprint, the route epoch and every raw comparison downstream see no move; a genuine move passes as
 * written. Applied where a Configure save, an import or a restore admits `ha_url`. */
internal fun storedHaUrlSpelling(stored: String, incoming: String): String =
    if (stored.isNotBlank() && incoming.isNotBlank() && incoming != stored &&
        haAddressKey(incoming) == haAddressKey(stored)
    ) stored else incoming

internal fun Map<String, String>.withStoredHaUrlSpelling(stored: String): Map<String, String> {
    val posted = this["ha_url"] ?: return this
    val kept = storedHaUrlSpelling(stored, posted)
    return if (kept == posted) this else this + ("ha_url" to kept)
}

/** One spelling per Home Assistant address: scheme and host case, a trailing dot and a default port are not a
 * move. The path still counts, and an address that does not parse is compared as typed. */
private fun haAddressKey(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    val origin = canonicalHaOrigin(trimmed) ?: return trimmed
    val path = runCatching { URI(trimmed).rawPath }.getOrNull().orEmpty().trimEnd('/')
    return origin + path
}

/** Certificate ownership uses the same canonical host as the TLS clients. */
internal fun canonicalHaTrustOrigin(raw: String): String? {
    val origin = canonicalHaOrigin(raw) ?: return null
    val host = HaServerTrust.hostOf(origin) ?: return null
    val uri = URI(origin)
    return URI(uri.scheme, null, host, uri.port, null, null, null).toString()
}

/** Trust belongs to the configured HTTP origin, or to the pending HTTPS host during setup. */
internal fun haTrustAddressChanges(
    previousUrl: String,
    previousHandoverUrl: String,
    newUrl: String?,
    newHandoverUrl: String?,
): Boolean {
    if (previousUrl.isNotBlank()) {
        if (newUrl == null) return false
        val previousOrigin = canonicalHaTrustOrigin(previousUrl)
        return if (previousOrigin == null) haOriginChanges(previousUrl, newUrl)
        else previousOrigin != canonicalHaTrustOrigin(newUrl)
    }
    val pendingHost = HaServerTrust.httpsHostOf(previousHandoverUrl)
    if (pendingHost == null) return !newUrl.isNullOrBlank() || !newHandoverUrl.isNullOrBlank()
    val pendingAddress = newUrl ?: newHandoverUrl ?: return false
    return HaServerTrust.httpsHostOf(pendingAddress) != pendingHost
}

/** The sign-in left after [incoming] moves the panel from [previousUrl] to another Home Assistant: each
 * credential [incoming] carries, and a blank for every one it does not, so the previous account's tokens never
 * reach the new address. Null when the origin does not change. The one rule for the Configure door and for
 * every import and restore. */
internal fun haSignInAfterOriginChange(previousUrl: String, incoming: Map<String, String>): HaAuthSnapshot? {
    val url = incoming["ha_url"]
    if (url == null || !haOriginChanges(previousUrl, url)) return null
    return HaAuthSnapshot(
        url = url,
        accessToken = incoming["ha_token"].orEmpty(),
        refreshToken = incoming["ha_refresh_token"].orEmpty(),
        tokenExpiry = incoming["ha_token_expiry"]?.toLongOrNull() ?: 0L,
        clientId = incoming["ha_client_id"].orEmpty(),
    )
}

/** The sign-in settings, which move together: an access token, its refresh token, its expiry and its client. */
internal val HA_SIGN_IN_KEYS = setOf("ha_token", "ha_refresh_token", "ha_token_expiry", "ha_client_id")

/**
 * [restored] with the backup's sign-in kept only when it can still sign the panel in (maintainer, 2026-11-18: "if
 * the token is expired on restore then the one that was valid just before the restore should be used", and "a
 * restore should provide a running panel where nothing else has changed"). The group moves whole, never mixed:
 * - The backup moves the panel to another Home Assistant: the panel's own sign-in belongs to the old address and
 *   the address rule ([haSignInAfterOriginChange]) clears it, so the backup's group is the only one that can sign
 *   in there and is applied whatever its expiry.
 * - The panel holds no sign-in: the backup's group is its only chance and is applied.
 * - Otherwise the backup's group is applied when it works: a long-lived token, which has no expiry
 *   ([DashboardAuth]'s static model, `ha_token_expiry` 0), or an access token whose expiry is still ahead of
 *   [nowEpochSec]. A group that does not work is left out, so the panel keeps the group it held, untouched.
 * The rule for every restore path.
 */
internal fun restoredSignIn(restored: Map<String, String>, current: HaAuthSnapshot, nowEpochSec: Long): Map<String, String> {
    if (HA_SIGN_IN_KEYS.none(restored::containsKey)) return restored
    if (haSignInAfterOriginChange(current.url, restored) != null) return restored
    if (current.accessToken.isEmpty() && current.refreshToken.isEmpty()) return restored
    return if (restoredSignInWorks(restored, nowEpochSec)) restored else restored - HA_SIGN_IN_KEYS
}

private fun restoredSignInWorks(restored: Map<String, String>, nowEpochSec: Long): Boolean {
    if (restored["ha_token"].isNullOrEmpty() && restored["ha_refresh_token"].isNullOrEmpty()) return false
    val expiry = restored["ha_token_expiry"]?.toLongOrNull() ?: 0L
    return expiry <= 0L || expiry > nowEpochSec
}

internal fun Config.forgetHaRoutes(editor: SharedPreferences.Editor) {
    // An explicit credential replacement can select a different HA user on the same instance.
    // Keep the old IDs and manual intent for custody, but require a fresh server selection for this user.
    if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
        val previousSelection = dashboardEntityServerManaged ||
            (prefs.getBoolean("dashboard_entity_learning", false) && prefs.getBoolean("dashboard_entity_filter_enabled", false) &&
                prefs.getBoolean("dashboard_entity_learning_applied", false))
        if (previousSelection) {
            clearServedEntityFilter(editor)
            editor.putBoolean("dashboard_entity_filter_enabled", false)
            editor.putBoolean("dashboard_entity_learning_applied", false)
        }
    }
    editor.remove(HaConnectionRoutes.RECORD_KEY)
    editor.remove(HaAddressBook.KEY)
    // Facts Panel Assistant stated belong to the account that learned them.
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.PREF)
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.PREF)
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantLightsStore.PREF)
    // The owner's REST policy stays on the panel.
    forgetRestApiFallback(editor)
    // A shared-settings revision belongs to the Home Assistant that sent it (section 25.1).
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore.ID_PREF)
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore.REVISION_PREF)
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore.GESTURES_PREF)
    editor.remove(io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore.VOICE_PREF)
    io.panelassistant.android.panelassistant.CentralGroup.ALL.forEach { group ->
        editor.remove(group.FLEET_PREF)
        editor.remove(group.OWN_PREF)
    }
    editor.putLong(HaConnectionRoutes.EPOCH_KEY, haRouteEpoch() + 1)
}

/** One immutable durable-state generation for renderer authentication and refresh. */
internal fun Config.haAuthSnapshot(): HaAuthSnapshot = synchronized(CONFIG_LOCK) {
    val all = prefs.all
    HaAuthSnapshot(
        url = all["ha_url"] as? String ?: "",
        accessToken = all["ha_token"] as? String ?: "",
        refreshToken = all["ha_refresh_token"] as? String ?: "",
        tokenExpiry = (all["ha_token_expiry"] as? Number)?.toLong() ?: 0L,
        clientId = all["ha_client_id"] as? String ?: "",
    )
}

internal fun Config.beginHaOAuthAttempt(): HaOAuthAttemptAuthority = synchronized(CONFIG_LOCK) {
    HaOAuthAttemptAuthority(
        owner = haAuthSnapshot().stableOwner(),
        epoch = haOAuthAttemptEpoch.incrementAndGet(),
    )
}

internal fun Config.isHaOAuthAttemptCurrent(epoch: Long): Boolean = synchronized(CONFIG_LOCK) {
    haOAuthAttemptEpoch.get() == epoch
}

/** [url] as the `ha_url` spec stores it, or null when the spec refuses it. */
private fun Config.admittedHaUrl(url: String): String? =
    (SettingValue.validate(specOf("ha_url"), url) as? Validation.Ok)?.normalized

/** Persist the built-in renderer connection (HTTP config page / provisioning). A null token leaves
 *  it unchanged. A URL the `ha_url` spec refuses stores nothing and returns false. */
fun Config.setHaConnection(url: String, token: String?): Boolean {
    val normalized = admittedHaUrl(url) ?: return false
    edit {
        if (normalized != haUrl.trim().trimEnd('/') || (token != null && token != haToken)) forgetHaRoutes(this)
        putString("ha_url", normalized)
        stageDashboardEntityHaUrlChange(this, normalized)
        if (token != null) putString("ha_token", token)
    }
    return true
}

/** Persist a refresh result only while the complete auth generation used to obtain it is still
 * current. This prevents a late OAuth response from overwriting credentials replaced by an admin. */
internal fun Config.setHaRefreshedTokenIfOwned(
    expected: HaAuthSnapshot,
    access: String,
    expiryEpochSec: Long,
): Boolean = synchronized(CONFIG_LOCK) {
    if (haAuthSnapshot() != expected) return false
    durableCommit {
        putString("ha_token", access)
        putLong("ha_token_expiry", expiryEpochSec)
    }
}

/** Replace the live auth and route in one durable write without recording an import/restore revision. */
internal fun Config.commitPanelLocalAccount(
    expected: HaConnectionRoute,
    candidate: HaAuthSnapshot,
    instanceId: String,
    userId: String,
    isSessionCurrent: () -> Boolean,
): Boolean = synchronized(CONFIG_LOCK) {
    if (HaConnectionRoutes.localAccountCutoverRoute(this, expected, instanceId, userId) != expected) return@synchronized false
    val serving = admittedHaUrl(candidate.url) ?: return@synchronized false
    if (serving != candidate.url || serving != HaConnectionRoutes.httpsOrigin(expected.url) ||
        !isSessionCurrent()
    ) return@synchronized false
    // The configured HTTPS origin remains recoverable independently of later advertisements.
    val configured = expected.owner.url.takeIf { HaConnectionRoutes.httpsOrigin(it) != null } ?: serving
    val owner = candidate.copy(url = configured).stableOwner()
    if (owner == expected.owner) return@synchronized false
    val record = HaConnectionRoutes.localAccountConnectionRecord(this, expected.owner, owner, serving, instanceId, userId)
        ?: return@synchronized false
    val committed = durableCommit {
        forgetHaRoutes(this)
        putString(HaConnectionRoutes.RECORD_KEY, record)
        // The transport policy survives edits that discard learned routes while retaining this grant.
        putString(HaConnectionRoutes.MANAGED_REFRESH_KEY, HaConnectionRoutes.refreshFingerprint(owner.refreshToken))
        stageDashboardEntityHaUrlChange(this, configured)
        clearHaDeviceLink(this)
        clearSetupRenderAttestation(this)
        remove("dashboard_launch_path")
        remove("dashboard_launch_path_owner")
        putString("ha_url", configured)
        putString("ha_token", candidate.accessToken)
        putString("ha_refresh_token", candidate.refreshToken)
        putLong("ha_token_expiry", candidate.tokenExpiry)
        putString("ha_client_id", candidate.clientId)
    }
    if (committed) {
        haOAuthAttemptEpoch.incrementAndGet()
        BuiltinDashboard.invalidateSetupRenderProof()
    }
    committed
}

/** Set (or clear, with "") the OAuth refresh token — provisioning path. */
fun Config.setHaRefreshToken(refresh: String) { edit { if (refresh != haRefreshToken) forgetHaRoutes(this); putString("ha_refresh_token", refresh) } }

/** Set the current access-token expiry (epoch seconds) — provisioning path. */
fun Config.setHaTokenExpiry(epochSec: Long) { edit { putLong("ha_token_expiry", epochSec) } }

/** Set (or clear, with "") the OAuth client_id used for token refresh. */
fun Config.setHaClientId(clientId: String) { edit { if (clientId != haClientId) forgetHaRoutes(this); putString("ha_client_id", clientId) } }

/** Atomically persist every value borrowed from the Companion for a built-in renderer switch. */
fun Config.setBorrowedRendererSettings(
    url: String,
    accessToken: String,
    refreshToken: String,
    tokenExpiry: Long,
    clientId: String,
    zoom: Int?,
): Boolean = admittedHaUrl(url) != null && applyBatch {
    setHaConnection(url, accessToken)
    setHaRefreshToken(refreshToken)
    setHaTokenExpiry(tokenExpiry)
    setHaClientId(clientId)
    zoom?.let { borrowed ->
        val spec = specOf("dashboard_zoom")
        setDashboardZoom(borrowed.coerceIn(spec.intRange))
    }
    edit { putBoolean("renderer_launch_pending", true) }
}

internal fun Config.clearHaDeviceLink(editor: SharedPreferences.Editor) {
    editor.remove("ha_device_url").remove("ha_link_target").remove("ha_link_at")
}
