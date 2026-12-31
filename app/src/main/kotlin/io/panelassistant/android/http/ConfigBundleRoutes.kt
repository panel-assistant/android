package io.panelassistant.android.http

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.HA_SIGN_IN_KEYS
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.LOCAL_ENTITY_FILTER_WRITE_KEYS
import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.Migrations
import io.panelassistant.android.config.Scope
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.config.withoutRevisionHaConnection
import io.panelassistant.android.haAuthSnapshot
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
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import org.json.JSONObject
import io.panelassistant.android.ENTITY_REVISION_PREFIX

/** Versioned config exchange and revision rollback use the same accepted-config transaction. */
internal class ConfigBundleRoutes(
    private val config: Config,
    private val revisions: RevisionStore,
    private val values: ConfigValueProjection,
    private val transaction: AcceptedConfigTransaction,
    private val planEntityBackup: (org.json.JSONObject) -> DashboardEntityBackupState,
    private val capabilities: () -> Capabilities,
) {
    /** Export a versioned config bundle. `?include_secrets=1` can include portable credentials. */
    suspend fun handleConfigExport(call: OpCall) {
        val includeSecrets = call.request.queryParameters["include_secrets"] == "1"
        if (includeSecrets && config.restApiAuthorization().off && !call.origin.canChangeHaBinding) {
            call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
            return
        }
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
        if (refuseBeforeVersion1(call, bundle)) return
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
            if (key in SettingsRegistry.neverRestoredKeys) { skipped.add(key); continue }
            if (fleet && (spec.scope != Scope.PORTABLE || spec.secret)) { skipped.add(key); continue }
            when (val v = SettingValue.validate(spec, raw)) {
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
        // Panel Assistant owns a served panel's entity filter, and the commit refuses a local filter write
        // unless the import also moves the panel off that Home Assistant, which releases the filter.
        val serverKeepsEntityFilter = config.synchronizedTransaction {
            config.dashboardEntityServerManaged && !config.haUrlReleasesEntityInstance(accepted["ha_url"])
        }
        if (serverKeepsEntityFilter) {
            skipped += LOCAL_ENTITY_FILTER_WRITE_KEYS.filter { accepted.remove(it) != null }
        }
        if (preserveUnconfiguredZigbeeOwnership(accepted, config.zigbeeRouterConfigured)) {
            skipped.add("zigbee_router")
            warn.add("legacy zigbee_router=false skipped to preserve untouched vendor gateway ownership")
        }
        // Default exports omit secret tokens but can still carry the source OAuth client ID.
        // Keep the target's token provenance together while previewing and applying this import.
        // Backup restoration and its rollback need to keep explicit credential values, including clears.
        if (accepted["ha_token"].isNullOrEmpty() && accepted["ha_refresh_token"].isNullOrEmpty()) {
            val explicitSignOut = accepted["ha_token"] == "" && accepted["ha_refresh_token"] == ""
            for ((key, cleared) in listOf("ha_client_id" to "", "ha_token_expiry" to "0")) {
                if (explicitSignOut && accepted[key] == cleared) continue
                if (accepted.remove(key) != null) skipped.add(key)
            }
        }
        // An error, not a warning: `?strict=1` refuses the whole import, an import of nothing else is rejected,
        // and any other reports `partial`, since it did not write everything it was given.
        val origin = call.origin
        val certificateState = config.synchronizedTransaction { HaTrustedCertificatesAdmission.Current.of(config) }
        HaTrustedCertificatesAdmission.refusal(origin, accepted, certificateState)?.let {
            accepted.remove(HaTrustedCertificatesAdmission.KEY)
            skipped += HaTrustedCertificatesAdmission.KEY
            errors += "${HaTrustedCertificatesAdmission.KEY}: $it"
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
        val caps = capabilities()
        val live = values.liveValues()
        val pending = values.pendingValues()
        val unapplicable = unapplicableLiveSettings(accepted, caps)
        val unavailable = config.synchronizedTransaction {
            unavailableRestoreSettings(
                accepted,
                caps,
                differsFromCurrent = { spec, desired ->
                    withheldChoiceDiffersFromPanel(spec, desired, config, live, pending)
                },
            ) {
                config.effectiveDefault(it, caps)
            }
        }
        unapplicable.forEach { accepted.remove(it) }
        skipped += unavailable
        warn += unavailable.map { settingLine(it, "not imported, because this panel does not have it") }
        if (accepted.isEmpty() && errors.isNotEmpty()) {
            call.respondText(importJson("rejected", emptyList(), skipped, warn, errors), ContentType.Application.Json, HttpStatusCode.UnprocessableEntity)
            return
        }
        if (dryRun) {
            val current = values.currentValues()
            // As the import does: imported gesture choices decide the wave switch, not the exported switch.
            accepted[PanelGestures.OVERRIDES_KEY]?.takeIf { "wake_on_wave" in accepted }?.let { own ->
                accepted["wake_on_wave"] = PanelGestureRuntime.waveEnabled(config, PanelGestures.fromJson(own)).toString()
            }
            call.respondText(
                configDryRunJson(
                    configPreviewDiff(current, HaTrustedCertificatesAdmission.withOriginChange(accepted, certificateState)),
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
        var executionRefused = false
        val applyResult = try {
            transaction.applyAccepted(
                accepted, expectedConfig.ifEmpty { null },
                importCertificateOrigin = origin,
                admit = { call.origin.admitsExecution().also { executionRefused = !it } },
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
        if (executionRefused) {
            call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
            return
        }
        when (applyResult) {
            ApplyAcceptedResult.Stale -> {
                val actual = configConcurrencyHash(values.currentValues())
                call.respondText(
                    """{"status":"stale-preview","expected_cfg":${jsonStr(expectedConfig)},"actual_cfg":${jsonStr(actual)}}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
            is ApplyAcceptedResult.HaCertificateRefused -> {
                val key = HaTrustedCertificatesAdmission.KEY
                call.respondText(
                    importJson("rejected", emptyList(), skipped + key, warn, errors + "$key: ${applyResult.message}"),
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

    private suspend fun refuseBeforeVersion1(call: OpCall, bundle: ConfigBundle): Boolean {
        if (!SettingsRegistry.isBeforeVersion1(bundle.schema)) return false
        call.respondText(
            importJson("rejected", emptyList(), emptyList(), emptyList(), listOf(SettingsRegistry.BEFORE_VERSION_1_REFUSAL)),
            ContentType.Application.Json,
            HttpStatusCode.UnprocessableEntity,
        )
        return true
    }

    /** Roll back to a stored revision (itself recorded as a new revision, so restores are undoable). */
    suspend fun handleRevisionRestore(call: OpCall, id: Long) {
        val bundle = revisions.get(id)
        if (bundle == null) {
            call.respondText("""{"status":"not-found"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
            return
        }
        if (refuseBeforeVersion1(call, bundle)) return
        val savedEntityState = revisionEntityState(bundle.values)
        // Settings rollback keeps today's HA credentials. An older snapshot cannot establish
        // authority for them, so the current server continues to own the filter.
        val keepServerFilter = BuildConfig.ENTITY_FILTER_CENTRAL_ONLY && savedEntityState != null
        val entityState = savedEntityState.takeUnless { keepServerFilter }
        val ordinaryValues = bundle.values.filterKeys { !it.startsWith("$ENTITY_REVISION_PREFIX.") }
        val (migrated, _) = Migrations.migrate(bundle.schema, ordinaryValues)
        val accepted = LinkedHashMap<String, String>()
        for ((key, raw) in migrated.withoutRevisionHaConnection()) {
            if (keepServerFilter && key in LOCAL_ENTITY_FILTER_WRITE_KEYS) continue
            if (SettingsRegistry.isPersistedExposure(key)) {
                SettingValue.parseBool(raw)?.let { accepted[key] = it.toString() }
                continue
            }
            val spec = SettingsRegistry.spec(key) ?: continue
            if (spec.readOnly || spec.transient || key in SettingsRegistry.neverRestoredKeys) continue
            (SettingValue.validate(spec, raw) as? Validation.Ok)?.let { accepted[key] = it.normalized }
        }
        preserveUnconfiguredZigbeeOwnership(accepted, config.zigbeeRouterConfigured)
        val caps = capabilities()
        val live = values.liveValues()
        val pending = values.pendingValues()
        val unapplicable = unapplicableLiveSettings(accepted, caps)
        val skipped = config.synchronizedTransaction {
            unavailableRestoreSettings(
                accepted,
                caps,
                differsFromCurrent = { spec, desired ->
                    withheldChoiceDiffersFromPanel(spec, desired, config, live, pending)
                },
            ) {
                config.effectiveDefault(it, caps)
            }
        }
        unapplicable.forEach { accepted.remove(it) }
        val warnings = skipped.map { settingLine(it, "not imported, because this panel does not have it") }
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
        var executionRefused = false
        val applied = try {
            transaction.applyAccepted(
                accepted, entityState = entityState,
                admit = { call.origin.admitsExecution().also { executionRefused = !it } },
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
        if (executionRefused) {
            call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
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
