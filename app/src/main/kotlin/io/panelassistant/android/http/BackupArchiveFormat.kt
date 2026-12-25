package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.HA_SIGN_IN_KEYS
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.backup.CompanionRestore
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.config.Migrations
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.managedHaRefreshFingerprint
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.restoredSignIn
import io.panelassistant.android.withStoredHaUrlSpelling
import io.panelassistant.android.stableOwner
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.Json

internal const val MAX_RESTORE_BYTES = 64L * 1024L * 1024L
internal const val MAX_COMPANION_BACKUP_BYTES = CompanionRestore.MAX_AGGREGATE_BYTES
// v2 keeps large profile/entity payloads in separately bounded entries, leaving only config and
// small ownership metadata here. This avoids one multi-tens-of-MiB String + JSONObject allocation.
internal const val MAX_BACKUP_MANIFEST_BYTES = 1L * 1024L * 1024L
internal const val MAX_PROFILE_BACKUP_ENTRY_BYTES = 9L * 1024L * 1024L
internal const val MAX_ENTITY_BACKUP_TEXT_BYTES = 13_000_000L
// Compatibility-only v1 JSON is multiply materialized by JSONObject; keep its heap exposure much
// smaller than the streamed/file-backed v2 manifest. New backups are always v2.
internal const val MAX_LEGACY_BACKUP_JSON_BYTES = 6L * 1024L * 1024L
internal const val BACKUP_STORAGE_MARGIN_BYTES = 64L * 1024L * 1024L
internal const val PROFILE_BACKUP_ENTRY = "profiles/catalog.json"

/** Configuration is tens of kilobytes on real panels; this is headroom, not a target. */
internal const val MAX_STATE_BACKUP_BYTES = 4L * 1024L * 1024L

internal data class ArchiveTextRef(
    val entry: String,
    val size: Long,
    val maxBytes: Long,
    val allowEmpty: Boolean,
)

internal fun archiveTextRef(
    obj: org.json.JSONObject,
    entryKey: String,
    sizeKey: String,
    expectedEntry: String,
    maxBytes: Long,
    allowEmpty: Boolean,
): ArchiveTextRef {
    val entry = obj.opt(entryKey) as? String ?: throw IllegalArgumentException("missing $entryKey")
    require(entry == expectedEntry) { "unexpected $entryKey" }
    val rawSize = obj.opt(sizeKey) as? Number ?: throw IllegalArgumentException("missing $sizeKey")
    val size = rawSize.toLong()
    require(rawSize.toDouble() == size.toDouble())
    val minimum = if (allowEmpty) 0L else 1L
    require(size in minimum..maxBytes)
    return ArchiveTextRef(entry, size, maxBytes, allowEmpty)
}

internal fun declaredArchiveEntries(
    entity: org.json.JSONObject?,
    profiles: org.json.JSONObject?,
    companion: org.json.JSONObject?,
    state: org.json.JSONObject?,
    wakeWords: org.json.JSONObject?,
): Set<String> {
    val entries = ArrayList<String>(8)
    wakeWords?.let { entries += io.panelassistant.android.backup.WakeWordBackup.declaredEntry(it) }
    if (state?.has("entry") == true) {
        entries += archiveTextRef(
            state,
            "entry",
            "size",
            STATE_BACKUP_ENTRY,
            MAX_STATE_BACKUP_BYTES,
            allowEmpty = false,
        ).entry
    }
    if (entity?.has("filter_ids_entry") == true || entity?.has("overrides_entry") == true) {
        entries += archiveTextRef(
            entity,
            "filter_ids_entry",
            "filter_ids_size",
            ENTITY_FILTER_BACKUP_ENTRY,
            MAX_ENTITY_BACKUP_TEXT_BYTES,
            allowEmpty = true,
        ).entry
        entries += archiveTextRef(
            entity,
            "overrides_entry",
            "overrides_size",
            ENTITY_OVERRIDES_BACKUP_ENTRY,
            MAX_ENTITY_BACKUP_TEXT_BYTES,
            allowEmpty = true,
        ).entry
    }
    if (entity?.has("served_wanted_ids_entry") == true) {
        entries += archiveTextRef(
            entity, "served_wanted_ids_entry", "served_wanted_ids_size",
            ENTITY_SERVED_WANTED_BACKUP_ENTRY, MAX_ENTITY_BACKUP_TEXT_BYTES, allowEmpty = true,
        ).entry
    }
    if (profiles?.has("entry") == true) {
        entries += archiveTextRef(
            profiles,
            "entry",
            "size",
            PROFILE_BACKUP_ENTRY,
            MAX_PROFILE_BACKUP_ENTRY_BYTES,
            allowEmpty = false,
        ).entry
    }
    companion?.optJSONArray("files")?.let { files ->
        for (index in 0 until files.length()) {
            val file = files.optJSONObject(index)
                ?: throw IllegalArgumentException("invalid Companion file metadata")
            entries += (file.opt("entry") as? String)
                ?: throw IllegalArgumentException("missing Companion entry")
        }
    }
    require(entries.size < PanelBackup.MAX_ARCHIVE_ENTRIES)
    require(entries.toSet().size == entries.size)
    return entries.toSet()
}

internal fun invalidCompanionPayload(reason: String): CompanionRestore.PlanResult.Invalid =
    CompanionRestore.PlanResult.Invalid(reason, InstallPresentation("companion-payload-invalid"))

/** Validate + apply the config half of a backup (reuses the import apply path). Returns keys applied. */
internal data class RestoreConfigPlan(
    val values: Map<String, String>,
    val warnings: List<String>,
    val errors: List<String>,
    val skipped: List<String> = emptyList(),
    val managedSignIn: ArchivedManagedSignIn? = null,
)

internal data class ArchivedManagedSignIn(
    val refreshHash: String,
    val instanceId: String? = null,
    val userId: String? = null,
)

internal fun archivedManagedSignIn(
    manifest: org.json.JSONObject,
    settings: Map<String, String>,
    state: List<ConfigVault.StateRow>,
): ArchivedManagedSignIn? {
    val refresh = settings["ha_refresh_token"].orEmpty()
    val expected = refresh.takeIf(String::isNotEmpty)?.let(HaConnectionRoutes::refreshFingerprint)
    if (manifest.has("ha_sign_in")) {
        val signIn = manifest.optJSONObject("ha_sign_in")
        val hash = signIn?.opt("managed_refresh_hash") as? String
        require(hash != null && hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' } &&
            (expected == null || hash == expected)
        ) { "invalid HA sign-in metadata" }
        return ArchivedManagedSignIn(hash, signIn.opt("instance_id") as? String, signIn.opt("user_id") as? String)
    }
    if (expected == null) return null
    // Early archives recorded the marker only in the complete app-state payload. A stored marker
    // for a previous grant is intentionally inert, and does not follow the archived sign-in.
    return state.singleOrNull { it.namespace == "config" && it.key == HaConnectionRoutes.MANAGED_REFRESH_KEY }
        ?.takeIf { it.type == "string" && it.valueText == expected }
        ?.let { ArchivedManagedSignIn(expected) }
}

internal fun RestoreConfigPlan.withoutArchivedManagedSignIn(): RestoreConfigPlan = copy(
    values = values - HA_SIGN_IN_KEYS - "ha_url",
    managedSignIn = null,
    warnings = warnings + "The backup's managed Home Assistant sign-in was skipped because its installation or server could not be verified.",
)

/** A backup can identify its own grant, but only the receiving installation's live record supplies trust. */
internal fun RestoreConfigPlan.admitManagedSignIn(config: Config): RestoreConfigPlan {
    val current = config.haAuthSnapshot()
    val owner = current.stableOwner()
    val archivedRefresh = values["ha_refresh_token"].orEmpty()
    val managedHash = config.managedHaRefreshFingerprint()
    if (managedSignIn != null) {
        val live = HaConnectionRoutes.managedAccountConnection(config, owner)
        val origin = HaConnectionRoutes.httpsOrigin(values["ha_url"].orEmpty())
        if (live == null || origin == null || origin != HaConnectionRoutes.httpsOrigin(owner.url) ||
            live.instanceId != managedSignIn.instanceId || live.userId != managedSignIn.userId ||
            managedHash != managedSignIn.refreshHash
        ) return withoutArchivedManagedSignIn()
        // The original grant is already installed. Keep its live cache, client and learned route.
        return copy(values = values - HA_SIGN_IN_KEYS - "ha_url")
    }
    if (HaConnectionRoutes.isManaged(config, owner)) {
        val hasArchivedSignIn = !values["ha_token"].isNullOrBlank() || archivedRefresh.isNotEmpty()
        val changesOrigin = values["ha_url"]?.let { HaConnectionRoutes.normalize(it) != HaConnectionRoutes.normalize(current.url) } == true
        return copy(
            values = values - HA_SIGN_IN_KEYS - "ha_url",
            warnings = if (hasArchivedSignIn || changesOrigin) {
                warnings + "The panel's managed Home Assistant sign-in was kept. To change it, sign in on the panel."
            } else warnings,
        )
    }
    // An older backup can omit the marker, but an exact match to the live managed grant still
    // belongs to that account and origin.
    if (managedHash.isNotEmpty() && archivedRefresh.isNotEmpty() &&
        managedHash == HaConnectionRoutes.refreshFingerprint(archivedRefresh)
    ) return withoutArchivedManagedSignIn()
    return this
}

internal fun RestoreConfigPlan.admitSignIn(config: Config, nowEpochSec: Long): RestoreConfigPlan {
    // Another spelling of the stored address is no server move, so the archive's sign-in is judged as for the same server.
    val plan = copy(values = values.withStoredHaUrlSpelling(config.haAuthSnapshot().url)).admitManagedSignIn(config)
    val admitted = restoredSignIn(plan.values, config.haAuthSnapshot(), nowEpochSec)
    if (admitted.size == plan.values.size) return plan
    // A backup of a panel that was not signed in stores blanks, so nothing in it expired.
    val hadSignIn = listOf("ha_token", "ha_refresh_token").any { !plan.values[it].isNullOrEmpty() }
    return plan.copy(
        values = admitted,
        warnings = if (hadSignIn) plan.warnings + "the backup's sign-in had expired; the panel's own sign-in was kept" else plan.warnings,
    )
}

internal fun entityBackupArchiveJson(
    state: DashboardEntityBackupState,
    filterBytes: Long,
    overrideBytes: Long,
    servedWantedBytes: Long? = null,
): String = buildString {
    append("{\"instance_key\":").append(Json.str(state.instanceKey))
    append(",\"instance_origin\":").append(Json.str(state.instanceOrigin))
    append(",\"instance_uuid\":").append(Json.str(state.instanceUuid))
    append(",\"dashboard_path\":").append(Json.str(state.dashboardPath))
    append(",\"filter_ids_entry\":").append(Json.str(ENTITY_FILTER_BACKUP_ENTRY))
    append(",\"filter_ids_size\":").append(filterBytes)
    append(",\"filter_enabled\":").append(state.filterEnabled)
    append(",\"filter_owner\":").append(Json.str(state.filterOwner))
    append(",\"learning_applied\":").append(state.learningApplied)
    append(",\"applied_owner\":").append(Json.str(state.appliedOwner))
    append(",\"overrides_entry\":").append(Json.str(ENTITY_OVERRIDES_BACKUP_ENTRY))
    append(",\"overrides_size\":").append(overrideBytes)
    append(",\"override_owner\":").append(Json.str(state.overrideOwner))
    if (state.servedAuthority.isNotEmpty()) {
        require(servedWantedBytes != null)
        append(",\"served_authority\":").append(Json.str(state.servedAuthority))
        append(",\"served_instance\":").append(Json.str(state.servedInstance))
        append(",\"served_origin\":").append(Json.str(state.servedOrigin))
        append(",\"served_wanted_ids_entry\":").append(Json.str(ENTITY_SERVED_WANTED_BACKUP_ENTRY))
        append(",\"served_wanted_ids_size\":").append(servedWantedBytes)
    }
    append('}')
}

internal fun planEntityBackup(obj: org.json.JSONObject): DashboardEntityBackupState {
    fun string(key: String, max: Int, allowNewline: Boolean = false): String {
        val value = obj.opt(key) as? String ?: throw IllegalArgumentException("$key must be a string")
        require(value.length <= max && value.none {
            it.code < 0x20 && !(allowNewline && it == '\n')
        }) { "$key is invalid" }
        return value
    }
    fun bool(key: String): Boolean = obj.opt(key) as? Boolean
        ?: throw IllegalArgumentException("$key must be boolean")
    val ids = EntityFilterProtocol.normalize(
        string("filter_ids", 13_000_000, allowNewline = true).lineSequence().toList(),
    )
        .joinToString("\n")
    val overrideLines = string("overrides", 13_000_000, allowNewline = true)
        .lineSequence().filter(String::isNotBlank).toList()
    val overrideIds = overrideLines.map { line ->
        require(line.firstOrNull() == '+' || line.firstOrNull() == '-') { "invalid override marker" }
        line.drop(1).trim()
    }
    EntityFilterProtocol.normalize(overrideIds)
    val servedAuthority = if (obj.has("served_authority")) string("served_authority", 16) else ""
    require(servedAuthority.isEmpty() || servedAuthority == "server") { "invalid served authority" }
    val servedInstance = if (servedAuthority.isEmpty()) "" else string("served_instance", 256)
    val servedOrigin = if (servedAuthority.isEmpty()) "" else string("served_origin", 2_048)
    val servedWanted = if (servedAuthority.isEmpty()) "" else EntityFilterProtocol.normalize(
        string("served_wanted_ids", 13_000_000, allowNewline = true).lineSequence().asIterable(),
    ).joinToString("\n")
    if (servedAuthority.isNotEmpty()) {
        require(servedInstance.isNotBlank() && servedInstance == string("instance_key", 256))
        require(servedOrigin == string("instance_origin", 2_048) &&
            io.panelassistant.android.canonicalHaOrigin(servedOrigin) == servedOrigin)
        require(bool("filter_enabled") && bool("learning_applied"))
        require(io.panelassistant.android.dashboardEntityInstanceOf(string("filter_owner", 2_560)) == servedInstance)
        require(io.panelassistant.android.dashboardEntityInstanceOf(string("applied_owner", 2_560)) == servedInstance)
    } else {
        require(listOf("served_instance", "served_origin", "served_wanted_ids", "served_wanted_ids_entry", "served_wanted_ids_size")
            .none(obj::has)) { "served metadata requires server authority" }
    }
    return DashboardEntityBackupState(
        instanceKey = string("instance_key", 256),
        instanceOrigin = string("instance_origin", 2_048),
        instanceUuid = string("instance_uuid", 256),
        dashboardPath = string("dashboard_path", 2_048),
        filterIds = ids,
        filterEnabled = bool("filter_enabled"),
        filterOwner = string("filter_owner", 2_560),
        learningApplied = bool("learning_applied"),
        appliedOwner = string("applied_owner", 2_560),
        overrides = overrideLines.sorted().joinToString("\n"),
        overrideOwner = string("override_owner", 2_560),
        // A restored archive is established state, never an in-flight first activation.
        initialActivationPending = false,
        servedAuthority = servedAuthority,
        servedInstance = servedInstance,
        servedOrigin = servedOrigin,
        servedWantedIds = servedWanted,
    )
}

/**
 * A stored value from an older archive, in the form the current validator can read.
 *
 * `home_dashboard` had no validator before this release, so a backup taken then can hold anything the
 * panel was given, including a whole URL. Validating it verbatim now fails, and because a restore is
 * all-or-nothing that one historical value makes the entire archive unrestorable — precisely when the
 * owner needs it. Canonicalizing first is the same rule the live store applies on upgrade, so an old
 * archive restores to exactly what saving it today would produce. A value that cannot be canonicalized
 * still fails, with its own reason.
 */

internal fun planRestoreConfig(
    cfgObj: org.json.JSONObject,
    schema: Int,
    currentHaOrigin: () -> String?,
    zigbeeRouterConfigured: () -> Boolean,
): RestoreConfigPlan {
    val raw = LinkedHashMap<String, String>()
    for (key in cfgObj.keys()) {
        val value = cfgObj.opt(key)
        if (value == null || value == org.json.JSONObject.NULL || value is org.json.JSONObject || value is org.json.JSONArray) {
            return RestoreConfigPlan(emptyMap(), emptyList(), listOf("$key: expected a scalar setting value"))
        }
        raw[key] = value.toString()
    }
    val (migrated, warnings) = Migrations.migrate(schema, raw)
    val decided = planRestoreSettings(migrated, currentHaOrigin())
    val accepted = LinkedHashMap(decided.accepted)
    val errors = ArrayList(decided.errors)
    val ownershipPreserved = preserveUnconfiguredZigbeeOwnership(
        accepted,
        zigbeeRouterConfigured(),
    )
    if (accepted.isEmpty() && errors.isEmpty()) errors += "config object contains no restorable settings"
    return RestoreConfigPlan(
        accepted,
        buildList {
            addAll(warnings)
            if (ownershipPreserved) {
                add("legacy zigbee_router=false skipped to preserve untouched vendor gateway ownership")
            }
        },
        errors,
    )
}

internal const val ENTITY_FILTER_BACKUP_ENTRY = "entity/filter-ids.txt"
internal const val ENTITY_SERVED_WANTED_BACKUP_ENTRY = "entity/served-wanted-ids.txt"
internal const val ENTITY_OVERRIDES_BACKUP_ENTRY = "entity/overrides.txt"

/**
 * The complete `app_state` dump. The manifest's `config` block is a projection of declared
 * settings, so it cannot represent a namespace that is not a setting; this entry is the whole
 * table, in the same flat-text codec the config vault uses.
 */
internal const val STATE_BACKUP_ENTRY = "state/app-state.txt"

internal val ENTITY_STATE_CONFIG_KEYS = setOf(
    "dashboard_entity_overrides",
    "dashboard_entity_learning_applied",
)
