package io.panelassistant.android.http

import io.panelassistant.android.dashboardEntityServerManaged
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardIdleReturnPolicy
import io.panelassistant.android.NativeLocale
import io.panelassistant.android.autoSleep
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.presenceMode
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haOriginChanges
import io.panelassistant.android.storedHaUrlSpelling
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.sensors.HaPanelAreaPrerequisitePhase
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.setHaSetupHandover
import io.panelassistant.android.setHaUrlHandover
import io.panelassistant.android.setHaUrlHandoverReason
import io.panelassistant.android.stableOwner
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.panelassistant.CentralGroup
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.Json
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Direct Configure mutations retain one admission, commit and live-apply sequence. */
internal class DirectConfigPost(
    private val config: Config,
    private val revisions: RevisionStore,
    private val directConfigMutationLock: Any,
    private val rendererPreparation: RendererPreparationCoordinator,
    private val autoSleepHttpApi: AutoSleepHttpApi,
    private val autoBrightnessHttpApi: AutoBrightnessHttpApi,
    private val onboarding: DirectConfigOnboarding,
    private val capabilities: () -> Capabilities,
    private val directMutationValues: () -> Map<String, String>,
    private val revisionValues: () -> Map<String, String>,
    private val applySetting: (String, String) -> LiveSettingRequestOutcome,
    // The owner's Network ADB ON from this page, made as Home Assistant's switch makes it: one live command.
    private val pressNetworkAdbOn: (io.panelassistant.android.CommandOrigin) -> LiveSettingRequestOutcome,
    // Reset beside "All panels: {value}.": the panel follows All panels again for one central renderer setting.
    private val clearRendererOwn: suspend (String, () -> Boolean) -> String?,
    private val applyRendererEffects: (RendererConfigEffects) -> Unit,
    private val onEntityTargetChanged: () -> Unit,
    private val setEntityLearningEnabled: (Boolean) -> Boolean,
    private val requestTameReconcileAfterCommit: () -> Boolean,
    private val chooseHaArea: suspend (String) -> Boolean,
    private val snapInvalidate: () -> Unit,
    private val onReconfigure: (Set<String>) -> Unit,
    private val configJson: (String, List<String>, List<String>, List<String>, String) -> String,
) {
    /**
     * Apply a POSTed config form/JSON (partial-merge), then live-reconfigure. Shared by the legacy
     * `/config` route and `/api/v1/config`. Fleet/JSON clients (Accept: application/json) get the new
     * config back; a browser form gets an HTML redirect to the info page. The bespoke handling of
     * identity/logging/tame keys is preserved; the formerly command-only behaviour keys are applied
     * through [applySetting] (same path as an HA command), and per-row HA-exposure toggles are stored.
     */
    suspend fun handle(
        call: OpCall,
        capabilityProvider: (() -> Capabilities)? = null,
    ) {
        val received = receiveBoundedConfigParameters(call) ?: return
        CentralGroup.ALL.firstOrNull { received.contains(it.CLEAR_OWN) }?.let { group ->
            resetCentralOwn(call, received, group)
            return
        }
        // Same capability snapshot the Configure form was rendered from, so a choice the form offered is
        // the same set this admission step accepts.
        val postCaps = capabilityProvider?.invoke() ?: capabilities()
        val normalizedPost = when (val result = normalizeConfigPostParameters(received, postCaps, config.dashboardEntityServerManaged)) {
            is ConfigPostParameters.Ok -> result.values
            is ConfigPostParameters.Bad -> {
                call.respondText("${result.reason}\n", status = HttpStatusCode.BadRequest)
                return
            }
        }
        // Fence every baseline-dependent admission decision below. The direct mutation lane rechecks
        // this complete effective snapshot before persistence, so a concurrent save cannot bypass an
        // Area prerequisite by changing the value while this request waits. It is
        // taken before the handover probe, which waits on the network: a save that lands during the
        // probe (an address typed while the handover was checking its own) must refuse this commit
        // rather than become its baseline and be overwritten.
        val (admissionBaseline, certificateBaseline) = config.synchronizedTransaction {
            directMutationValues() to HaTrustedCertificatesAdmission.Current.of(config)
        }
        val currentHaUrl = certificateBaseline.haUrl
        // Without the Area, which Home Assistant may state at any moment and this save itself moves below.
        val admissionBaselineHash = io.panelassistant.android.config.ConfigHash.of(admissionBaseline - "ha_area")
        val offeredHaUrl = normalizedPost["ha_url_handover"]
        // Settle a handed-over Home Assistant URL before anything else looks at `ha_url`: every
        // admission decision below reads the posted parameters, and a handover that verified is an
        // ordinary `ha_url` write from here on.
        val handoverPost = onboarding.augmentPostWithVerifiedHandover(normalizedPost, currentHaUrl)
        var p = handoverPost.parameters
        // Another spelling of the stored address is no move: the learned route and sign-in stay.
        p["ha_url"]?.let { posted ->
            val kept = storedHaUrlSpelling(currentHaUrl, posted)
            if (kept != posted) {
                val respelled = p
                p = io.ktor.http.Parameters.build {
                    for (name in respelled.names()) {
                        if (name == "ha_url") append(name, kept) else respelled.getAll(name).orEmpty().forEach { append(name, it) }
                    }
                }
            }
        }
        // Judged on the rewritten parameters: on a configured panel a handover is dropped but anything posted with
        // it is still carried, so only what this save would actually write decides.
        val ignored = ArrayList<String>()
        val refusal = HaTrustedCertificatesAdmission.refusal(
            call.origin, p.names().associateWith { p[it].orEmpty() }, certificateBaseline,
        )
        val primaryTlsHost = HaServerTrust.httpsHostOf(offeredHaUrl)
        val configuredHaUrl = p["ha_url"] ?: currentHaUrl
        val effectiveHaUrl = configuredHaUrl.ifBlank { p["ha_url_handover"] ?: certificateBaseline.handoverUrl }
        val unrelatedCertificate = !offeredHaUrl.isNullOrBlank() && HaTrustedCertificatesAdmission.KEY in p &&
            (primaryTlsHost == null || primaryTlsHost != HaServerTrust.httpsHostOf(effectiveHaUrl))
        if (refusal != null || unrelatedCertificate) {
            if (refusal != null && offeredHaUrl.isNullOrBlank()) {
                call.respondText(
                    """{"ok":false,"error":${Json.str(HaTrustedCertificatesAdmission.REFUSAL_CODE)},"message":${Json.str(refusal)}}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Forbidden,
                )
                return
            }
            // An explicit address can survive a failed probe, and an alternate can answer instead.
            // Keep the supplied certificate only when its primary HTTPS host owns the final binding.
            Log.w(TAG, "config: ignored ${HaTrustedCertificatesAdmission.KEY} from Home Assistant handover")
            val kept = p
            p = io.ktor.http.Parameters.build {
                for (name in kept.names()) {
                    if (name != HaTrustedCertificatesAdmission.KEY) kept.getAll(name).orEmpty().forEach { append(name, it) }
                }
            }
            ignored += HaTrustedCertificatesAdmission.KEY
        }
        if (HaTrustedCertificatesAdmission.clearsOnOriginChange(
                p.names().associateWith { p[it].orEmpty() }, certificateBaseline,
            )
        ) {
            val moving = p
            p = io.ktor.http.Parameters.build {
                appendAll(moving)
                append(HaTrustedCertificatesAdmission.KEY, "")
            }
        }
        // The Area is never stored with the rest: Home Assistant moves the device ([chooseHaArea]) and states it back.
        val postedValues = (p.names() - "ha_area").associateWith { p[it].orEmpty() }
        val chosenArea = p["ha_area"]?.takeIf { it != config.haArea }
        // The session is still the previous home's, so the move would reach the panel's device there.
        if (chosenArea != null && haOriginChanges(currentHaUrl, p["ha_url"])) {
            call.respondText(
                """{"ok":false,"error":"ha-area-connection-change","message":"Save the Home Assistant connection first, then choose the area."}""",
                ContentType.Application.Json,
                HttpStatusCode.Conflict,
            )
            return
        }
        val writesTrustBinding = "ha_url" in postedValues || "ha_url_handover" in postedValues ||
            HaTrustedCertificatesAdmission.KEY in postedValues
        SettingsRegistry.automaticBrightnessBoundsError(
            postedValues, config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
        )?.let { reason ->
            call.respondText("$reason\n", status = HttpStatusCode.BadRequest)
            return
        }
        if (rejectOwnerOnlySettings(call, postedValues, admissionBaseline)) return
        if (rejectCentralVoiceSettings(call, postedValues, admissionBaseline)) return
        val requestedAutoSleepSource = p[PresenceMode.KEY] ?: config.presenceMode.wire
        val requestedAutoSleep = p["auto_sleep"]?.let(SettingValue::parseBool) ?: config.autoSleep
        val enablingAutoSleep = autoSleepRequiresHaAdmission(
            config.autoSleep, config.presenceMode.wire, requestedAutoSleep, requestedAutoSleepSource,
        )
        val prerequisitePanelId = config.panelId
        if (enablingAutoSleep) {
            val connectionChanged = p["ha_url"]?.trimEnd('/')?.let { it != config.haUrl.trimEnd('/') } == true ||
                listOf("ha_token", "ha_refresh_token", "ha_token_expiry", "ha_client_id").any { p[it] != null }
            val identityChanged = p["panel_id"]?.let { it != prerequisitePanelId } == true
            if (connectionChanged || identityChanged) {
                call.respondText(
                    autoSleepConfigErrorJson(
                        "auto-sleep-prerequisite-stale",
                        "Save the Home Assistant connection and panel identity first, then enable Auto sleep.",
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
            val prerequisite = autoSleepHttpApi.prerequisite(chosenArea)
            when (prerequisite.phase) {
                HaPanelAreaPrerequisitePhase.ASSIGNED -> {
                    // A connection that changed during the check fails the admission baseline at commit.
                    if (prerequisite.authOwner == null) {
                        call.respondText(
                            autoSleepConfigErrorJson(
                                "auto-sleep-prerequisite-stale",
                                "Home Assistant settings changed during the Area check. Try again.",
                            ),
                            ContentType.Application.Json,
                            status = HttpStatusCode.Conflict,
                        )
                        return
                    }
                }
                HaPanelAreaPrerequisitePhase.UNASSIGNED -> {
                    call.respondText(
                        autoSleepConfigErrorJson(
                            "auto-sleep-area-required",
                            "Assign this panel to a Home Assistant Area before enabling Auto sleep.",
                        ),
                        ContentType.Application.Json,
                        status = HttpStatusCode.Conflict,
                    )
                    return
                }
                HaPanelAreaPrerequisitePhase.AUTH_FAILED -> {
                    call.respondText(
                        autoSleepConfigErrorJson(
                            "auto-sleep-sign-in-refused",
                            "Home Assistant refused this panel's sign-in. Select Reconnect under Configure → Home Assistant connection.",
                        ),
                        ContentType.Application.Json,
                        status = HttpStatusCode.ServiceUnavailable,
                    )
                    return
                }
                HaPanelAreaPrerequisitePhase.UNAVAILABLE -> {
                    call.respondText(
                        autoSleepConfigErrorJson(
                            "auto-sleep-prerequisite-unavailable",
                            "Auto sleep could not check this panel's Home Assistant Area. Check the Home Assistant connection.",
                        ),
                        ContentType.Application.Json,
                        status = HttpStatusCode.ServiceUnavailable,
                    )
                    return
                }
            }
        }
        val previousAmbientSource = config.autoBrightnessHaEntity
        p["auto_brightness_ha_entity"]?.takeIf { it.isNotBlank() && it != previousAmbientSource }?.let { entityId ->
            val connectionChangesBesideSource = p["ha_url"]?.trimEnd('/')?.let { it != config.haUrl.trimEnd('/') } == true ||
                listOf("ha_token", "ha_refresh_token", "ha_token_expiry", "ha_client_id").any { p[it] != null }
            if (connectionChangesBesideSource) {
                call.respondText(
                    """{"ok":false,"error":"ha-source-connection-change","message":"Save the Home Assistant connection first, then select the ambient light entity."}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
            val validation = autoBrightnessHttpApi.validateHaSource(entityId)
            if (validation.action.statusCode !in 200..299) {
                respondAutoBrightnessAction(call, validation.action)
                return
            }
            if (validation.authOwner == null) {
                call.respondText(
                    """{"ok":false,"error":"ha-source-validation-stale","message":"Home Assistant settings changed during the check. Try again."}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
        }
        val dashboardPackage = p["dashboard_package"]
        if (builtinRendererNeedsConnection(
                currentPackage = config.dashboardPackage,
                currentHaUrl = config.haUrl,
                // The commit clears the stored credentials on an origin change.
                currentHasCredentials = (config.haToken.isNotBlank() || config.haRefreshToken.isNotBlank()) &&
                    !haOriginChanges(config.haUrl, p["ha_url"]),
                requestedPackage = dashboardPackage,
                requestedHaUrl = p["ha_url"],
                requestHasCredentials = p["ha_token"].orEmpty().isNotBlank() ||
                    p["ha_refresh_token"].orEmpty().isNotBlank(),
            )
        ) {
            call.respondText(
                """{"ok":false,"error":"ha-sign-in-required","message":"Sign in to Home Assistant before selecting the Built-in renderer."}""",
                ContentType.Application.Json,
                HttpStatusCode.Conflict,
            )
            return
        }
        if (p["dashboard_idle_return_min"] != null &&
            !DashboardIdleReturnPolicy.appliesTo(dashboardPackage ?: config.dashboardPackage)
        ) {
            call.respondText(
                """{"ok":false,"error":"built-in-renderer-required","message":"Idle return works only with the built-in renderer. Choose it under Dashboard app first."}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        // The Server step submits just the address. Leave handovers and established bindings alone.
        val typedAddress = normalizedPost["ha_url"]
        if (!certificateBaseline.hasCredentials && normalizedPost.names().size == 1 && !typedAddress.isNullOrBlank() &&
            onboarding.isPageAddress(typedAddress)
        ) {
            val help = requireNotNull(SettingsRegistry.spec("ha_url")).help
            call.respondText("ha_url: $help\n", status = HttpStatusCode.BadRequest)
            return
        }
        val configMutationTicket = InstallProgress.startConfigMutation()
        if (configMutationTicket == null) {
            respondConfigMutation(
                call,
                "operation-busy",
                emptyList(),
                emptyList(),
                emptyList(),
                "Another panel operation is in progress. Wait for it to finish, then save again.",
                HttpStatusCode.Conflict,
            )
            return
        }
        try {
        if (chosenArea != null) {
            if (!call.origin.admitsExecution()) {
                call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
                return
            }
            // Before anything is stored, so a refused Area refuses the whole save.
            if (!chooseHaArea(chosenArea)) {
                call.respondText(
                    """{"ok":false,"error":"ha-area-refused","message":"Home Assistant did not change this panel's area. Check that the panel is connected to Panel Assistant and that the area still exists."}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
        }
        lateinit var mutationPlan: DirectConfigMutationPlan
        // Partial-merge: apply ONLY keys present, so a fleet tool can set one field without clobbering
        // the rest. The UI form sends every key (blank = clear), preserving its full-replace behaviour.
        // Persisted fields are staged into one editor and committed atomically, so a power loss mid-apply
        // can't leave a half-written config (e.g. address set but credentials not). Live side-effects
        // (behaviour keys, reconfigure) run after the commit so they read freshly-committed state, and
        // renderer effects come from what changed against the pre-commit revision, never a read-back
        // inside applyBatch, which returns the pre-commit value.
        var credentialsChanged = false
        var entityLearningChanged: Boolean? = null
        var homeDashboardAppliedEarly = false
        var homeDashboardChangedEarly = false
        var rendererFailure: Throwable? = null
        val liveApplied = ArrayList<String>().apply { if (chosenArea != null) add("ha_area") }
        val livePending = ArrayList<String>()
        val liveRejected = ArrayList<String>()
        var lockFailure: LiveSettingRequestOutcome? = null
        var directAdmissionStale = false
        var executionRefused = false
        var previous: ConfigBundle? = null
        val committed = withContext(Dispatchers.IO) {
            synchronized(directConfigMutationLock) {
                val saved = rendererPreparation.transaction {
                    val persisted = config.synchronizedTransaction {
                    if (!call.origin.admitsExecution()) {
                        executionRefused = true
                        return@synchronizedTransaction false
                    }
                    val currentValues = directMutationValues()
                    // The effective settings hash omits the pending handover address. Compare the
                    // complete trust binding before using admission or its derived certificate clear.
                    if ((writesTrustBinding && HaTrustedCertificatesAdmission.Current.of(config) != certificateBaseline) ||
                        io.panelassistant.android.config.ConfigHash.of(currentValues - "ha_area") != admissionBaselineHash ||
                        SettingsRegistry.automaticBrightnessBoundsError(
                            postedValues, config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
                        ) != null
                    ) {
                        directAdmissionStale = true
                        return@synchronizedTransaction false
                    }
                    mutationPlan = planDirectConfigMutation(
                        posted = postedValues,
                        before = currentValues.let { before ->
                            // An ON the door let through while Panel Assistant manages network ADB is the
                            // owner's press (PaneldServer refuses it otherwise). ADB is off, so compare it with
                            // off: an ON queued while the lease held (a restore, say) would otherwise make the
                            // press a no-op that never asks for the lease back. An OFF still meets that
                            // queued ON, and clears it.
                            if (io.panelassistant.android.control.ManagedNetworkAdb.managed &&
                                SettingValue.parseBool(postedValues["network_adb"].orEmpty()) == true
                            ) before + ("network_adb" to "false") else before
                        },
                    )
                    if (mutationPlan.isNoOp) return@synchronizedTransaction true
                    val credentials = planDirectCredentialSettings(config.haAuthSnapshot(), postedValues)
                    previous = ConfigBundle.fromValues(
                        revisionValues(), kind = ConfigBundle.KIND_REVISION,
                        exportedAt = System.currentTimeMillis().toString(), exportedBy = config.panelId,
                    )
                    config.applyBatch(
                        afterCommit = {
                            if ("tame_vendor_packages" in p) requestTameReconcileAfterCommit()
                            p["ui_language"]?.let(NativeLocale::apply)
                        },
                    ) {
                    // An explicitly supplied PEM also accompanies a rebind when its bytes match the old PEM.
                    val registryKeys = if (HaTrustedCertificatesAdmission.KEY in postedValues) {
                        mutationPlan.changedKeys + HaTrustedCertificatesAdmission.KEY
                    } else mutationPlan.changedKeys
                    stageDirectConfigRegistryValues(config, postedValues, registryKeys)
                    // Commit the coupled range before either live handler schedules a new evaluation.
                    p["auto_brightness_minimum_percent"]?.toInt()?.let(config::setAutoBrightnessMinimumPercent)
                    p["auto_brightness_maximum_percent"]?.toInt()?.let(config::setAutoBrightnessMaximumPercent)
                    p["http_allowed_hosts"]?.let { config.setHttpAllowedHosts(it) }
                    // Saved for the next start of the HTTP server; the running listener keeps its port.
                    p["http_port"]?.toInt()?.let { port -> config.setHttpPortRequest(port.takeIf { it != config.httpPort }) }
                    // The handover trio persists here for the same reason `http_allowed_hosts` does:
                    // they are bespoke config keys with no SettingsRegistry spec, so the generic
                    // registry writer never sees them. The reason is only ever appended by this
                    // panel's own verification, never accepted from the network.
                    p["ha_setup_handover"]?.let {
                        config.setHaSetupHandover(SettingValue.parseBool(it) == true)
                    }
                    p["ha_url_handover"]?.let { config.setHaUrlHandover(it) }
                    p["ha_url_handover_reason"]?.let { config.setHaUrlHandoverReason(it) }
                    // Live keys are deliberately excluded from this batch. Their handlers must observe
                    // the previous value before the live-setting authority persists the applied value.
                    val prevEntityLearning = config.dashboardEntityLearningEnabled
                    val postedEntityLearning = p["dashboard_entity_learning"]?.let {
                        it.trim().equals("true", ignoreCase = true) || it.trim() == "1"
                    }
                    if (postedEntityLearning != null && postedEntityLearning != prevEntityLearning) {
                        // The manager owns this transition after the surrounding config transaction.
                        // Pre-writing it here makes setEnabled() observe the new value as the old value,
                        // defeating its fresh-opt-in latch reset and bootstrap semantics.
                        entityLearningChanged = postedEntityLearning
                    }
                    // Credential groups carry dependent-clear semantics which cannot be represented as
                    // independent generic keys. Keep their actual owner in one production-used helper so
                    // the behavioural contract can prove the HA session transitions.
                    credentialsChanged = stageDirectCredentialSettings(config, postedValues, credentials).haChanged

                    // Per-row "expose to HA" toggles (ha_expose_<key>=true|false); a sensor's pip withholds its
                    // reading, and the reconfigure re-reports that channel.
                    for (name in p.names()) {
                        val exposed = SettingsRegistry.parseExposure(name) ?: continue
                        SettingValue.parseBool(p[name].orEmpty())?.let {
                            config.setHaExposed(exposed.key, it)
                        }
                    }
                    }
                }
                if (persisted && !mutationPlan.isNoOp) {
                    revisions.snapshot(requireNotNull(previous))
                    runCatching {
                        // Home dashboard normally travels through the live command path. Apply this
                        // one target-defining value before any renderer effect so owner-scoped filter state
                        // is rebound (or hidden) before a relaunched WebView can observe it.
                        mutationPlan.changedLive.firstOrNull { it.first == "home_dashboard" }?.let { (_, posted) ->
                            val previousHome = config.homeDashboard
                            recordLiveApplyOutcome(
                                "home_dashboard",
                                applySetting("home_dashboard", posted),
                                liveApplied,
                                livePending,
                                liveRejected,
                            )
                            homeDashboardAppliedEarly = true
                            homeDashboardChangedEarly = config.homeDashboard != previousHome
                        }
                        if (credentialsChanged && !homeDashboardChangedEarly) {
                            onEntityTargetChanged()
                        }
                        entityLearningChanged?.let { enabled ->
                            val delegated = applyDirectConfigDelegatedSettings(
                                postedValues,
                                mutationPlan.changedKeys,
                            ) { key, value ->
                                key == "dashboard_entity_learning" &&
                                    setEntityLearningEnabled(value.toBoolean())
                            }
                            check("dashboard_entity_learning" in delegated) {
                                "entity-learning transition failed"
                            }
                            entityLearningChanged = null
                        }
                        // A dashboard app switch re-anchors HOME to the new renderer and brings it up now;
                        // the kiosk and watchdog loops read dashboard_package per tick and retarget alone.
                        applyRendererEffects(
                            RendererConfigEffects.between(
                                requireNotNull(previous).values,
                                postedValues.filterKeys(mutationPlan.changedKeys::contains),
                                // The credential group's own owner decides a credential change, and the home
                                // path counts only once applied, because its live handler may refuse it.
                                credentialChanged = credentialsChanged,
                                homeChanged = homeDashboardChangedEarly,
                            ),
                        )
                    }.onFailure { rendererFailure = it }
                }
                    persisted
                }
                // Admission can refuse before a plan exists; only committed saves have live effects.
                if (!saved) return@synchronized false
                if (!mutationPlan.isNoOp) {
                    // Keep equality planning, persistence and hardware admission in one request lane. A
                    // concurrent retry therefore observes this request's durable desired state as its baseline.
                    dispatchDirectConfigLiveSettings(mutationPlan.changedLive) { key, raw ->
                        if (key == "home_dashboard" && homeDashboardAppliedEarly) {
                            return@dispatchDirectConfigLiveSettings
                        }
                        val spec = SettingsRegistry.spec(key)
                        val value = if (spec != null) {
                            when (val validated = SettingValue.validate(spec, raw)) {
                                is Validation.Ok -> validated.normalized
                                is Validation.Bad -> return@dispatchDirectConfigLiveSettings
                            }
                        } else raw.trim()
                        // The owner's press of Network ADB or Keep ADB off: every admission above has passed.
                        // An ON is the same live command as Home Assistant's switch, one turn that gives a held
                        // lease back and applies, never journalled. A Keep ADB off OFF gives the lease back at
                        // its door; one that cannot have it is rejected before anything is queued.
                        val outcome = when {
                            key == "network_adb" && value == "true" -> pressNetworkAdbOn(call.origin)
                            !io.panelassistant.android.control.liveOwnerDoor(config, key, value) -> null
                            else -> applySetting(key, value)
                        }
                        if (key == "kiosk_lock" && outcome?.reason != null) lockFailure = outcome
                        if (outcome == null) {
                            liveRejected += key
                            return@dispatchDirectConfigLiveSettings
                        }
                        recordLiveApplyOutcome(
                            key,
                            outcome,
                            liveApplied,
                            livePending,
                            liveRejected,
                        )
                    }
                }
                saved
            }
        }
        if (executionRefused) {
            call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
            return
        }
        if (directAdmissionStale) {
            respondConfigMutation(
                call,
                "configuration-stale",
                liveApplied,
                emptyList(),
                emptyList(),
                "Settings changed while this request was being checked. Reload and try again.",
                HttpStatusCode.Conflict,
            )
            return
        }
        if (!committed) {
            val notSaved = mutationPlan.changedKeys.toList()
            respondConfigMutation(
                call,
                "commit-failed",
                liveApplied,
                emptyList(),
                notSaved,
                "Settings could not be durably accepted: ${notSaved.joinToString()}.",
                HttpStatusCode.InternalServerError,
            )
            return
        }
        if (mutationPlan.isNoOp && chosenArea == null) {
            respondConfigMutation(call, "no-op", emptyList(), emptyList(), emptyList(), null, ignored = ignored)
            return
        }
        // Ordinary preferences are named only after committed read-back matches the normalized request.
        // Planned keys are intent, not evidence: echoing them here hid both the idle-return and camera
        // writer defects by reporting values the handler had silently dropped.
        val ordinaryOutcomes = directConfigOrdinaryOutcomes(
            config,
            postedValues,
            mutationPlan.changedKeys,
        )
        liveApplied.addAll(0, ordinaryOutcomes.applied)
        ordinaryOutcomes.rejected.filterNot(liveRejected::contains).forEach(liveRejected::add)
        snapInvalidate()
        val reconfigureKeys = ordinaryOutcomes.applied.toCollection(linkedSetOf()).apply {
            if ("home_dashboard" in liveApplied || "home_dashboard" in livePending) add("home_dashboard")
            addAll(livePending)
            // Nothing changes until the HTTP server next starts, so nothing republishes the port now.
            remove("http_port")
        }
        if (reconfigureKeys.isNotEmpty()) onReconfigure(reconfigureKeys)
        rendererFailure?.let {
            Log.e(TAG, "configuration committed but renderer preparation failed", it)
            val failedOwner = directConfigEffectFailureOwner(entityLearningChanged != null)
            liveApplied.remove(failedOwner)
            if (failedOwner !in liveRejected) liveRejected += failedOwner
        }
        if (liveRejected.isNotEmpty()) {
            val nothingSaved = liveApplied.isEmpty() && livePending.isEmpty()
            val effectFailures = liveRejected.filter { it == "renderer" || it.endsWith("_effect") }
            val failureMessage = when {
                effectFailures.size == liveRejected.size && !nothingSaved ->
                    "Settings were saved, but these post-commit effects failed: ${effectFailures.joinToString()}."
                nothingSaved ->
                    "Settings could not be durably accepted: ${liveRejected.joinToString()}."
                else ->
                    "Some settings were saved, but ${liveRejected.joinToString()} could not be durably accepted."
            }
            respondConfigMutation(
                call,
                if (nothingSaved) "commit-failed" else "saved-partial",
                liveApplied,
                livePending,
                liveRejected,
                lockFailure?.reason?.let { reason ->
                    if (nothingSaved && liveRejected.size == 1) reason else "$failureMessage $reason"
                } ?: failureMessage,
                HttpStatusCode.InternalServerError,
                ignored,
                error = lockFailure?.error,
            )
            return
        }
        val pendingMessage = livePending.takeIf(List<String>::isNotEmpty)?.let {
            "Settings were saved; retrying hardware apply: ${it.joinToString()}. " +
                "If they remain pending, restart the service."
        }
        // A handover that failed still saved the marker and the address, so this is a successful write
        // reporting an unsuccessful address — not an error. The authoritative state the integration
        // reads is `GET /api/v1/setup`, which carries the same verdict; this message exists so an
        // operator watching the wire sees the reason immediately.
        val handoverMessage = handoverPost.outcome?.let { outcome ->
            if (outcome.verified) {
                "Home Assistant's address was verified from this panel and saved."
            } else {
                "Home Assistant handed this panel ${handoverPost.url}, which did not answer " +
                    "(${outcome.reason}). Setup will ask for the address instead."
            }
        }
        val portMessage = config.httpPortRequest?.takeIf { "http_port" in liveApplied }?.let {
            "Settings saved. The panel moves to port $it the next time its HTTP server starts."
        }
        respondConfigMutation(
            call,
            if (livePending.isEmpty()) "saved" else "saved-apply-pending",
            liveApplied,
            livePending,
            emptyList(),
            pendingMessage ?: handoverMessage ?: portMessage,
            if (livePending.isEmpty()) HttpStatusCode.OK else HttpStatusCode.Accepted,
            ignored,
        )
        } finally {
            InstallProgress.finishConfigMutation(configMutationTicket)
        }
    }

    /**
     * Only the panel itself and authenticated sidebar users change an owner-only setting. Every origin may submit
     * its unchanged value with other settings. Compare with the baseline the commit rechecks before writing.
     * The page words the refusal from its catalogue (`configure.owner_only.change_elsewhere`), by the error code.
     */
    private suspend fun rejectOwnerOnlySettings(
        call: OpCall,
        posted: Map<String, String>,
        admissionBaseline: Map<String, String>,
    ): Boolean {
        if (call.origin.canChangeOwnerOnlySettings) return false
        val changed = SettingsRegistry.ownerOnlyKeys.filter { key ->
            val value = posted[key] ?: return@filter false
            val spec = SettingsRegistry.spec(key) ?: return@filter false
            (SettingValue.validate(spec, value) as? Validation.Ok)?.normalized != admissionBaseline[key]
        }
        if (changed.isEmpty()) return false
        call.respondText(
            """{"ok":false,"error":"owner-only-setting","rejected":["${changed.joinToString("\",\"")}"]}""",
            ContentType.Application.Json,
            HttpStatusCode.Forbidden,
        )
        return true
    }

    /**
     * While Panel Assistant sets the wake words, their pipelines and the stop word for every panel, a save that
     * changes one of them is refused; one that repeats the panel's own stored value is not a change.
     */
    private suspend fun rejectCentralVoiceSettings(
        call: OpCall,
        posted: Map<String, String>,
        admissionBaseline: Map<String, String>,
    ): Boolean {
        val refused = io.panelassistant.android.assist.CentralVoice.refusedKeys(config, posted) { admissionBaseline[it] }
        if (refused.isEmpty()) return false
        call.respondText(
            org.json.JSONObject().put("ok", false)
                .put("error", io.panelassistant.android.assist.CentralVoice.CODE_MANAGED_CENTRALLY)
                .put("rejected", org.json.JSONArray(refused))
                .put("message", io.panelassistant.android.assist.CentralVoice.MANAGED_MESSAGE)
                .toString(),
            ContentType.Application.Json,
            HttpStatusCode.Conflict,
        )
        return true
    }

    private fun recordLiveApplyOutcome(
        key: String,
        outcome: LiveSettingRequestOutcome,
        applied: MutableList<String>,
        pending: MutableList<String>,
        rejected: MutableList<String>,
    ) {
        when {
            outcome == LiveSettingRequestOutcome.APPLIED -> applied += key
            outcome.pending -> pending += key
            else -> rejected += key
        }
    }

    /**
     * Configure's Reset for a central setting: `<group>_own_clear=<key>` (`renderer_own_clear`, `system_own_clear`),
     * alone. It clears the key from the panel's own set explicitly, so the panel follows All panels again even when its
     * own value equals the All panels value (a save of an unchanged value changes nothing), then answers the config
     * with the value it now shows.
     */
    private suspend fun resetCentralOwn(call: OpCall, received: io.ktor.http.Parameters, group: CentralGroup) {
        val key = received[group.CLEAR_OWN]
        if (received.names().size != 1 || key !in group.KEYS) {
            call.respondText("${group.CLEAR_OWN}: name one central ${group.SECTION} setting, alone\n", status = HttpStatusCode.BadRequest)
            return
        }
        when (clearRendererOwn(requireNotNull(key)) { call.origin.admitsExecution() }) {
            null -> respondConfigMutation(call, "saved", listOf(group.CLEAR_OWN), emptyList(), emptyList(), null)
            io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_EXPIRED ->
                call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
            else -> call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
        }
    }

    private suspend fun respondConfigMutation(
        call: OpCall,
        status: String,
        applied: List<String>,
        pending: List<String>,
        rejected: List<String>,
        message: String?,
        httpStatus: HttpStatusCode = HttpStatusCode.OK,
        /** Posted keys this save did not write, each refused by [HaTrustedCertificatesAdmission]. */
        ignored: List<String> = emptyList(),
        error: String? = null,
    ) {
        val resolvedMessage = message ?: when (status) {
            "no-op" -> "No settings changed."
            else -> "Settings saved."
        }
        // A form post (Panel Assistant's handover) gets HTML, so the header carries the same note there.
        if (ignored.isNotEmpty()) {
            call.response.headers.append(
                IGNORED_HEADER, ignored.joinToString(",") { "$it=${HaTrustedCertificatesAdmission.REFUSAL_CODE}" },
            )
        }
        val jsonResponse = configMutationWantsJson(
            call.request.headers["Accept"],
            call.request.headers["Content-Type"],
        )
        if (jsonResponse) {
            val body = configJson(status, applied, pending, rejected, resolvedMessage)
            val extra = buildString {
                if (ignored.isNotEmpty()) append(ignoredJson(ignored)).append(',')
                if (error != null) append("\"error\":").append(Json.str(error)).append(',')
            }
            call.respondText(
                if (extra.isEmpty()) body else "{" + extra + body.removePrefix("{"),
                ContentType.Application.Json,
                httpStatus,
            )
        } else {
            call.respondText(
                configMutationHtml(resolvedMessage),
                ContentType.Text.Html,
                httpStatus,
            )
        }
    }

    private companion object {
        const val TAG = "ha-paneld/http"

        /** Names each posted key a save ignored, as `key=code`. */
        const val IGNORED_HEADER = "X-ha-paneld-Ignored"

        /** `"ignored":[keys],"ignored_reasons":{key:code}`: machine-readable, so Panel Assistant and logs see it. */
        fun ignoredJson(keys: List<String>): String =
            "\"ignored\":[${keys.joinToString(",") { Json.str(it) }}]," +
                "\"ignored_reasons\":{${keys.joinToString(",") { "${Json.str(it)}:${Json.str(HaTrustedCertificatesAdmission.REFUSAL_CODE)}" }}}"
    }
}
