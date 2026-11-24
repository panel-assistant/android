package io.panelassistant.android.http

import io.panelassistant.android.canonicalHaOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.HA_SIGN_IN_KEYS
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.Migrations
import io.panelassistant.android.config.Scope
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.config.withoutRevisionHaConnection
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haUrl
import io.panelassistant.android.security.SensitiveOperation
import io.panelassistant.android.stableOwner
import io.panelassistant.android.util.Json
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.Route
import org.json.JSONObject
import io.panelassistant.android.http.ConfigValueProjection.Companion.ENTITY_REVISION_PREFIX

/** Versioned config exchange and revision rollback use the same accepted-config transaction. */
internal class ConfigBundleRoutes(
    private val config: Config,
    private val revisions: RevisionStore,
    private val values: ConfigValueProjection,
    private val transaction: AcceptedConfigTransaction,
    private val authorizeSensitive: suspend (OpCall, SensitiveOperation, String, String) -> Boolean,
    private val rejectHardenedNetworkAdb: suspend (OpCall, String?) -> Boolean,
    private val planEntityBackup: (org.json.JSONObject) -> DashboardEntityBackupState,
    private val capabilities: () -> Capabilities,
) {
    /** Export a versioned config bundle. `?include_secrets=1` can include portable credentials. */
    suspend fun handleConfigExport(call: OpCall) {
        val includeSecrets = call.request.queryParameters["include_secrets"] == "1"
        if (includeSecrets && !authorizeSensitive(
                call,
                SensitiveOperation.CONFIG_SECRET_EXPORT,
                exactHttpApprovalPayload(call, sha256Hex(ByteArray(0))),
                "Export settings including stored credentials",
            )
        ) return
        val live = values.liveValues()
        val bundle = config.synchronizedTransaction {
            // Read the login policy and its values in the same generation as cutover.
            val managed = HaConnectionRoutes.isManaged(config, config.haAuthSnapshot().stableOwner())
            val settings = projectConfigSnapshot(
                specs = SettingsRegistry.settable().filter { includeSecrets || !it.secret },
                zigbeeRouterConfigured = config.zigbeeRouterConfigured,
                excludedKeys = if (managed) HA_SIGN_IN_KEYS else emptySet(),
                effectiveValue = { values.effectiveValue(it, live) },
            )
            settings.putAll(persistedExposureValues(config))
            ConfigBundle.fromValues(
                settings, exportedAt = System.currentTimeMillis().toString(), exportedBy = config.panelId,
            )
        }
        call.response.headers.append("Content-Disposition", "attachment; filename=\"${bundle.exportedBy}-config.json\"")
        call.respondText(bundle.serialize(), ContentType.Application.Json)
    }

    /**
     * Bundle import — BEST-EFFORT by design (a bundle exported from different hardware or a different
     * ha-paneld version must still restore what it can). Parse → migrate to the current schema →
     * scope/secret filter (`?mode=fleet` applies only PORTABLE, non-secret keys; default `restore`
     * applies everything) → validate per-key against the registry: valid keys apply, invalid keys are
     * reported in `errors` and skipped, unknown keys warn and skip. `?strict=1` restores the old
     * all-or-nothing validation behaviour. Apply is ordered in two phases: atomically commit ordinary
     * preferences, then apply controller/hardware-backed live settings and reconfigure. The latter
     * cannot be rolled back across Android settings, sysfs, services, and hardware. `?dry_run=1`
     * returns the diff without writing.
     * Status: "applied" (all valid), "partial" (some skipped as invalid), "rejected" (nothing usable
     * or strict mode with any error).
     */
    suspend fun handleConfigImport(call: OpCall) {
        val bodyBytes = when (val receipt = receiveBoundedBody(call, PaneldServer.MAX_CONFIG_IMPORT_BYTES)) {
            is BoundedBodyReceipt.Received -> receipt.bytes
            BoundedBodyReceipt.TooLarge -> {
                call.respondText("""{"status":"too-large"}""", ContentType.Application.Json, HttpStatusCode.PayloadTooLarge)
                return
            }
            BoundedBodyReceipt.TimedOut -> {
                call.respondText("""{"status":"timeout"}""", ContentType.Application.Json, HttpStatusCode.RequestTimeout)
                return
            }
        }
        val body = String(bodyBytes, Charsets.UTF_8)
        val bundle = ConfigBundle.parse(body)
        if (bundle == null) {
            call.respondText("""{"status":"bad-bundle"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
            return
        }
        if (bundle.kind != ConfigBundle.KIND_CONFIG || bundle.schema < 1) {
            call.respondText("""{"status":"wrong-kind-or-schema"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
            return
        }
        val (migrated, warnings) = Migrations.migrate(bundle.schema, bundle.values)
        val fleet = call.request.queryParameters["mode"] == "fleet"
        val dryRun = call.request.queryParameters["dry_run"] == "1"
        val expectedConfig = call.request.queryParameters["expected_cfg"]?.trim().orEmpty()
        if (expectedConfig.isNotEmpty() && !expectedConfig.matches(Regex("^[a-f0-9]{8}$"))) {
            call.respondText(
                """{"status":"bad-expected-cfg"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val accepted = LinkedHashMap<String, String>()
        val skipped = ArrayList<String>()
        val errors = ArrayList<String>()
        val warn = warnings.toMutableList()
        for ((key, raw) in migrated) {
            val spec = SettingsRegistry.spec(key)
            if (SettingsRegistry.isPersistedExposure(key)) {
                val normalized = SettingValue.parseBool(raw)?.toString()
                if (normalized == null) errors.add("$key: expected a boolean") else accepted[key] = normalized
                continue
            }
            if (spec == null) { warn.add("unknown key skipped: $key"); continue }
            if (spec.readOnly || spec.transient) { skipped.add(key); continue }
            // The owner's REST API switch stays as it is: an import never turns it on (or off).
            if (key in SettingsRegistry.ownerOnlyKeys) { skipped.add(key); continue }
            if (fleet && (spec.scope != Scope.PORTABLE || spec.secret)) { skipped.add(key); continue }
            // Same rule the upgrade and the restore apply: a value an older release was allowed to store
            // is read in the form the current validator understands, so an import of an older export
            // carries it across instead of silently dropping it. A route naming a different server is
            // still refused here, exactly as it is there.
            when (val v = SettingValue.validate(spec, restorableSettingValue(key, raw, canonicalHaOrigin(config.haUrl)))) {
                is Validation.Ok -> {
                    // A blank portable HA URL means “renderer not configured” on the source panel. In
                    // fleet mode it must not clear a target's URL and, through import dependencies, its
                    // device-local OAuth credentials. A non-blank common endpoint remains portable.
                    if (fleetImportPreservesTargetLocalValue(fleet, key, v.normalized)) {
                        skipped.add(key)
                        warn.add("blank ha_url skipped in fleet mode to preserve target-local Home Assistant login")
                    } else {
                        accepted[key] = v.normalized
                    }
                }
                is Validation.Bad -> errors.add(v.reason)
            }
        }
        if (preserveUnconfiguredZigbeeOwnership(accepted, config.zigbeeRouterConfigured)) {
            skipped.add("zigbee_router")
            warn.add("legacy zigbee_router=false skipped to preserve untouched vendor gateway ownership")
        }
        // An error, not a warning: `?strict=1` refuses the whole import, an import of nothing else is rejected,
        // and any other reports `partial`, since it did not write everything it was given.
        HaTrustedCertificatesAdmission.refusal(call.origin, accepted, HaTrustedCertificatesAdmission.Current.of(config))?.let {
            accepted.remove(HaTrustedCertificatesAdmission.KEY)
            skipped += HaTrustedCertificatesAdmission.KEY
            errors += "${HaTrustedCertificatesAdmission.KEY}: $it"
        }
        if (HaTrustedCertificatesAdmission.clearsOnOriginChange(accepted, HaTrustedCertificatesAdmission.Current.of(config))) {
            accepted[HaTrustedCertificatesAdmission.KEY] = ""
        }
        val strict = call.request.queryParameters["strict"] == "1"
        if ((strict && errors.isNotEmpty()) || (accepted.isEmpty() && errors.isNotEmpty())) {
            call.respondText(importJson("rejected", emptyList(), skipped, warn, errors), ContentType.Application.Json, HttpStatusCode.UnprocessableEntity)
            return
        }
        SettingsRegistry.automaticBrightnessBoundsError(
            accepted, config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
        )?.let { reason ->
            call.respondText(importJson("rejected", emptyList(), skipped, warn, errors + reason), ContentType.Application.Json, HttpStatusCode.UnprocessableEntity)
            return
        }
        // Security policy sees requested intent even if this hardware cannot apply the value.
        if (rejectHardenedNetworkAdb(call, accepted["network_adb"])) return
        val unavailable = unavailableRestoreSettings(accepted, capabilities())
        unavailable.forEach { accepted.remove(it) }
        skipped += unavailable
        warn += unavailable.map { "$it: unavailable on this panel" }
        if (dryRun) {
            val current = values.currentValues()
            call.respondText(
                configDryRunJson(
                    configPreviewDiff(current, accepted),
                    skipped,
                    warn + errors.map { "would skip (invalid): $it" },
                    configConcurrencyHash(current),
                ),
                ContentType.Application.Json,
            )
            return
        }
        if (accepted.isEmpty()) {
            call.respondText(importJson("no-op", emptyList(), skipped, warn, errors), ContentType.Application.Json)
            return
        }
        val haBindingOwnerAuthorized = call.origin.canChangeHaBinding
        if (!haBindingOwnerAuthorized && config.importRequiresHaBindingOwner(accepted)) {
            call.respondHaBindingOwnerRequired()
            return
        }
        val importDigest = sha256Hex(bodyBytes)
        if (!authorizeSensitive(
                call,
                SensitiveOperation.CONFIG_IMPORT,
                exactHttpApprovalPayload(call, importDigest),
                "Import ${accepted.size} panel setting${if (accepted.size == 1) "" else "s"}",
            )
        ) return
        val applyResult = try {
            transaction.applyAccepted(
                accepted, expectedConfig.ifEmpty { null }, haBindingOwnerAuthorized = haBindingOwnerAuthorized,
            )
        } catch (refused: ConfigLiveApplyRefused) {
            // External effects do not share the preference transaction. Report the durable ordinary
            // phase and prior acknowledged live values; do not claim they were rolled back.
            call.respondText(
                importJson(
                    if (refused.appliedKeys.isEmpty() && refused.pendingKeys.isEmpty()) "error" else "partial",
                    refused.appliedKeys, skipped, warn, errors + requireNotNull(refused.message), refused.pendingKeys,
                ),
                ContentType.Application.Json,
                if (refused.appliedKeys.isEmpty() && refused.pendingKeys.isEmpty()) HttpStatusCode.InternalServerError else HttpStatusCode.OK,
            )
            return
        }
        when (applyResult) {
            ApplyAcceptedResult.HaBindingOwnerRequired -> {
                call.respondHaBindingOwnerRequired()
                return
            }
            ApplyAcceptedResult.Stale -> {
                val actual = configConcurrencyHash(values.currentValues())
                call.respondText(
                    """{"status":"stale-preview","expected_cfg":${jsonStr(expectedConfig)},"actual_cfg":${jsonStr(actual)}}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
            ApplyAcceptedResult.CommitFailed -> {
                call.respondText(
                    importJson("error", emptyList(), skipped, warn, listOf("configuration commit failed")),
                    ContentType.Application.Json,
                    HttpStatusCode.InternalServerError,
                )
                return
            }
            is ApplyAcceptedResult.CompatibilityRefused -> {
                call.respondText(
                    importJson("database-compatibility-refused", emptyList(), skipped, warn, listOf(applyResult.message)),
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
            is ApplyAcceptedResult.Applied -> Unit
        }
        val status = if (errors.isEmpty() && unavailable.isEmpty() && applyResult.pendingKeys.isEmpty()) "applied" else "partial"
        call.respondText(importJson(status, applyResult.appliedKeys, skipped, warn, errors, applyResult.pendingKeys), ContentType.Application.Json)
    }

    /** List on-panel revisions (newest first) as `[{id, exported_at, keys}]`. */
    fun revisionsJson(): String =
        "[" + revisions.list().joinToString(",") { (id, b) ->
            "{\"id\":$id,\"exported_at\":\"${b.exportedAt}\",\"keys\":${b.values.size}}"
        } + "]"

    /** Roll back to a stored revision (itself recorded as a new revision, so restores are undoable). */
    suspend fun handleRevisionRestore(call: OpCall, id: Long) {
        val bundle = revisions.get(id)
        if (bundle == null) {
            call.respondText("""{"status":"not-found"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
            return
        }
        val entityState = revisionEntityState(bundle.values)
        val ordinaryValues = bundle.values.filterKeys { !it.startsWith("$ENTITY_REVISION_PREFIX.") }
        val (migrated, _) = Migrations.migrate(bundle.schema, ordinaryValues)
        val accepted = LinkedHashMap<String, String>()
        for ((key, raw) in migrated.withoutRevisionHaConnection()) {
            if (SettingsRegistry.isPersistedExposure(key)) {
                SettingValue.parseBool(raw)?.let { accepted[key] = it.toString() }
                continue
            }
            val spec = SettingsRegistry.spec(key) ?: continue
            if (spec.readOnly || spec.transient || key in SettingsRegistry.ownerOnlyKeys) continue
            (SettingValue.validate(spec, raw) as? Validation.Ok)?.let { accepted[key] = it.normalized }
        }
        preserveUnconfiguredZigbeeOwnership(accepted, config.zigbeeRouterConfigured)
        if (rejectHardenedNetworkAdb(call, accepted["network_adb"])) return
        val skipped = unavailableRestoreSettings(accepted, capabilities()).toMutableList()
        skipped.forEach { accepted.remove(it) }
        val warnings = skipped.map { "$it: unavailable on this panel" }.toMutableList()
        HaTrustedCertificatesAdmission.refusal(call.origin, accepted, HaTrustedCertificatesAdmission.Current.of(config))?.let {
            accepted.remove(HaTrustedCertificatesAdmission.KEY)
            skipped += HaTrustedCertificatesAdmission.KEY
            warnings += "${HaTrustedCertificatesAdmission.KEY}: $it"
        }
        if (HaTrustedCertificatesAdmission.clearsOnOriginChange(accepted, HaTrustedCertificatesAdmission.Current.of(config))) {
            accepted[HaTrustedCertificatesAdmission.KEY] = ""
        }
        val haBindingOwnerAuthorized = call.origin.canChangeHaBinding
        if (!haBindingOwnerAuthorized && config.importRequiresHaBindingOwner(accepted)) {
            call.respondHaBindingOwnerRequired()
            return
        }
        val revisionDigest = sha256Hex(bundle.serialize().toByteArray(Charsets.UTF_8))
        if (!authorizeSensitive(
                call,
                SensitiveOperation.CONFIG_IMPORT,
                exactHttpApprovalPayload(call, revisionDigest),
                "Restore stored configuration revision $id",
            )
        ) return
        if (entityState == null && (
                accepted["dashboard_entity_overrides"].orEmpty().isNotBlank() ||
                    accepted["dashboard_entity_learning_applied"] == "true"
                )
        ) {
            call.respondText(
                importJson("rejected", emptyList(), emptyList(), emptyList(), listOf("revision lacks entity owner metadata")),
                ContentType.Application.Json,
                HttpStatusCode.UnprocessableEntity,
            )
            return
        }
        val applied = try {
            transaction.applyAccepted(
                accepted, entityState = entityState, haBindingOwnerAuthorized = haBindingOwnerAuthorized,
            )
        } catch (refused: ConfigLiveApplyRefused) {
            call.respondText(
                importJson(if (refused.appliedKeys.isEmpty() && refused.pendingKeys.isEmpty()) "error" else "partial",
                    refused.appliedKeys, skipped, warnings, listOf(requireNotNull(refused.message)), refused.pendingKeys),
                ContentType.Application.Json,
                if (refused.appliedKeys.isEmpty() && refused.pendingKeys.isEmpty()) HttpStatusCode.InternalServerError else HttpStatusCode.OK,
            )
            return
        }
        if (applied == ApplyAcceptedResult.HaBindingOwnerRequired) {
            call.respondHaBindingOwnerRequired()
            return
        }
        if (applied !is ApplyAcceptedResult.Applied) {
            call.respondText(
                importJson(
                    if (applied is ApplyAcceptedResult.CompatibilityRefused) "database-compatibility-refused" else "error",
                    emptyList(), skipped, warnings,
                    listOf(
                        if (applied is ApplyAcceptedResult.CompatibilityRefused) {
                            applied.message
                        } else "configuration commit failed",
                    ),
                ),
                ContentType.Application.Json,
                if (applied is ApplyAcceptedResult.CompatibilityRefused) HttpStatusCode.Conflict
                else HttpStatusCode.InternalServerError,
            )
            return
        }
        call.respondText(importJson(if (skipped.isEmpty() && applied.pendingKeys.isEmpty()) "restored" else "partial", applied.appliedKeys, skipped, warnings, emptyList(), applied.pendingKeys), ContentType.Application.Json)
    }

    private fun revisionEntityState(values: Map<String, String>): DashboardEntityBackupState? {
        val fields = values.filterKeys { it.startsWith("$ENTITY_REVISION_PREFIX.") }
        if (fields.isEmpty()) return null
        val obj = org.json.JSONObject()
        for ((key, value) in fields) {
            val name = key.removePrefix("$ENTITY_REVISION_PREFIX.")
            obj.put(name, if (name == "filter_enabled" || name == "learning_applied") {
                SettingValue.parseBool(value) ?: return null
            } else value)
        }
        return runCatching { planEntityBackup(obj) }.getOrNull()
    }

    private fun importJson(status: String, applied: List<String>, skipped: List<String>, warnings: List<String>, errors: List<String>, pending: List<String> = emptyList()): String =
        "{\"status\":\"$status\",\"applied\":${jarr(applied)},\"pending\":${jarr(pending)},\"skipped\":${jarr(skipped)},\"warnings\":${jarr(warnings)},\"errors\":${jarr(errors)}}"

    private fun configConcurrencyHash(values: Map<String, String>): String =
        io.panelassistant.android.config.ConfigHash.of(configConcurrencyValues(values))

    private fun jsonStr(value: String): String = Json.str(value)

    private fun jarr(items: List<String>): String =
        "[" + items.joinToString(",") { Json.str(it) } + "]"
}

internal suspend fun OpCall.respondHaBindingOwnerRequired() = respondText(
    """{"ok":false,"error":"ha-binding-owner-required","message":"Change the Home Assistant connection on the panel or from Home Assistant's sidebar."}""",
    ContentType.Application.Json,
    HttpStatusCode.Forbidden,
)

internal fun Route.configBundleRoutes(owner: () -> ConfigBundleRoutes) {
    // Versioned config bundle: backup (export) and validated restore/deploy (import).
    ops {
        get("/config/export") { owner().handleConfigExport(call) }
        post("/config/import") { owner().handleConfigImport(call) }
    }
    // On-panel revision history + rollback.
    get("/config/revisions") { call.respondText(owner().revisionsJson(), ContentType.Application.Json) }
    post("/config/revisions/{id}/restore") {
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null) call.respondText("bad-id\n", status = HttpStatusCode.BadRequest)
        else owner().handleRevisionRestore(call.op(), id)
    }
}
