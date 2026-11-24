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
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.sensors.HaPanelAreaPrerequisitePhase
import io.panelassistant.android.HaAuthOwner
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
import io.panelassistant.android.control.PowerSafetyMutationPolicy
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.security.SensitiveOperation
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
    private val authorizeSensitive: suspend (OpCall, SensitiveOperation, String, String) -> Boolean,
    private val rejectHardenedNetworkAdb: suspend (OpCall, String?) -> Boolean,
    private val applySetting: (String, String) -> LiveSettingRequestOutcome,
    // The owner's Network ADB ON from this page, made as Home Assistant's switch makes it: one live command.
    private val pressNetworkAdbOn: (io.panelassistant.android.CommandOrigin) -> LiveSettingRequestOutcome,
    private val applyRendererEffects: (RendererConfigEffects) -> Unit,
    private val onEntityTargetChanged: () -> Unit,
    private val setEntityLearningEnabled: (Boolean) -> Boolean,
    private val requestTameReconcileAfterCommit: () -> Boolean,
    private val onHaAreaCommitted: () -> Unit,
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
        // Area prerequisite or hardened approval by changing the value while this request waits. It is
        // taken before the handover probe, which waits on the network: a save that lands during the
        // probe (an address typed while the handover was checking its own) must refuse this commit
        // rather than become its baseline and be overwritten.
        val (admissionBaseline, certificateBaseline, requiresBindingAuthority) = config.synchronizedTransaction {
            Triple(directMutationValues(), HaTrustedCertificatesAdmission.Current.of(config), requiresHaBindingAuthority(call))
        }
        val currentHaUrl = certificateBaseline.haUrl
        val admissionBaselineHash = io.panelassistant.android.config.ConfigHash.of(admissionBaseline)
        val offeredHaUrl = normalizedPost["ha_url_handover"]
        // With no stored address, verifying a handover could adopt a new Home Assistant. Refuse
        // that path before contacting any of the offered addresses.
        if (requiresBindingAuthority && currentHaUrl.isBlank() && !offeredHaUrl.isNullOrBlank()) {
            respondHaBindingRefused(call)
            return
        }
        // Settle a handed-over Home Assistant URL before anything else looks at `ha_url`: every
        // admission decision below reads the posted parameters, and a handover that verified is an
        // ordinary `ha_url` write from here on.
        val handoverPost = onboarding.augmentPostWithVerifiedHandover(normalizedPost, currentHaUrl)
        var p = handoverPost.parameters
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
        val postedValues = p.names().associateWith { p[it].orEmpty() }
        val writesTrustBinding = "ha_url" in postedValues || "ha_url_handover" in postedValues ||
            HaTrustedCertificatesAdmission.KEY in postedValues
        SettingsRegistry.automaticBrightnessBoundsError(
            postedValues, config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
        )?.let { reason ->
            call.respondText("$reason\n", status = HttpStatusCode.BadRequest)
            return
        }
        if (rejectHardenedNetworkAdb(call, p["network_adb"])) return
        if (rejectOwnerOnlySettings(call, postedValues, admissionBaseline)) return
        val requestedAutoSleepSource = p[PresenceMode.KEY] ?: config.presenceMode.wire
        val requestedAutoSleep = p["auto_sleep"]?.let(SettingValue::parseBool) ?: config.autoSleep
        val enablingAutoSleep = autoSleepRequiresHaAdmission(
            config.autoSleep, config.presenceMode.wire, requestedAutoSleep, requestedAutoSleepSource,
        )
        var autoSleepPrerequisiteOwner: HaAuthOwner? = null
        var prerequisiteDeviceUid: String? = null
        val prerequisitePanelId = config.panelId
        if (enablingAutoSleep) {
            prerequisiteDeviceUid = config.deviceUid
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
            val prerequisite = autoSleepHttpApi.prerequisite()
            when (prerequisite.phase) {
                HaPanelAreaPrerequisitePhase.ASSIGNED -> {
                    autoSleepPrerequisiteOwner = prerequisite.authOwner ?: run {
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
                HaPanelAreaPrerequisitePhase.AUTH_FAILED, HaPanelAreaPrerequisitePhase.UNAVAILABLE -> {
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
        var ambientSourceOwner: io.panelassistant.android.HaAuthOwner? = null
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
            ambientSourceOwner = validation.authOwner ?: run {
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
                // The commit clears the stored credentials on an origin change in every security mode.
                currentHasCredentials = (config.haToken.isNotBlank() || config.haRefreshToken.isNotBlank()) &&
                    !haOriginChanges(config.haUrl, p["ha_url"]),
                requestedPackage = dashboardPackage,
                requestedHaUrl = p["ha_url"],
                requestHasCredentials = p["ha_token"].orEmpty().isNotBlank() ||
                    p["ha_refresh_token"].orEmpty().isNotBlank(),
            )
        ) {
            call.respondText(
                """{"ok":false,"error":"ha-sign-in-required","message":"Connect Home Assistant with Browser sign-in before selecting the Built-in renderer."}""",
                ContentType.Application.Json,
                HttpStatusCode.Conflict,
            )
            return
        }
        if (p["dashboard_idle_return_min"] != null &&
            !DashboardIdleReturnPolicy.appliesTo(dashboardPackage ?: config.dashboardPackage)
        ) {
            call.respondText(
                """{"ok":false,"error":"built-in-renderer-required","message":"Idle return is available only for the built-in renderer."}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val tamePackagesChanged = p["tame_vendor_packages"]?.split(' ')?.filter(String::isNotBlank)?.toSet()
            ?.let { requested -> requested != config.tameVendorPackages.toSet() } == true
        val powerSafetyReduction = PowerSafetyMutationPolicy.requestsSafetyReduction(
            keepAwake = config.keepAwake,
            requestedKeepAwake = p["keep_awake"]?.let(SettingValue::parseBool),
            preventIdleDim = config.preventIdleDim,
            requestedPreventIdleDim = p["prevent_idle_dim"]?.let(SettingValue::parseBool),
        )
        val sensitiveOperations = buildList {
            if (powerSafetyReduction) add(SensitiveOperation.POWER_CONFIGURATION)
            if (tamePackagesChanged) add(SensitiveOperation.PACKAGE_TAME)
        }
        val approvalPayload = exactHttpApprovalPayload(call, p.canonicalDigest())
        when (ConfigSensitiveAdmission.authorize(
            hardenedSecurityEnabled = config.hardenedSecurityEnabled,
            loopbackPeer = call.origin.isLoopback,
            requestedOperations = sensitiveOperations,
            exempt = { operation -> relayedAdministratorExempt(call.origin, operation) },
            authorize = { operation ->
                authorizeSensitive(
                    call,
                    operation,
                    approvalPayload,
                    when (operation) {
                        SensitiveOperation.POWER_CONFIGURATION -> "Disable a panel power-safety guard"
                        SensitiveOperation.PACKAGE_TAME -> "Change the persistent vendor package blocklist"
                        else -> error("Unexpected Configure approval operation")
                    },
                )
            },
        )) {
            ConfigSensitiveAdmissionResult.SEPARATE_SENSITIVE_CHANGES -> {
                call.respondText(
                    """{"ok":false,"error":"separate-sensitive-changes","message":"Save power-safety reductions separately from vendor-package changes."}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
            ConfigSensitiveAdmissionResult.DENIED -> return
            ConfigSensitiveAdmissionResult.AUTHORIZED -> Unit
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
        val liveApplied = ArrayList<String>()
        val livePending = ArrayList<String>()
        val liveRejected = ArrayList<String>()
        var ambientSourceValidationStale = false
        var autoSleepPrerequisiteStale = false
        var directAdmissionStale = false
        var haBindingRefused = false
        var previous: ConfigBundle? = null
        val committed = withContext(Dispatchers.IO) {
            synchronized(directConfigMutationLock) {
                val saved = rendererPreparation.transaction {
                    val persisted = config.synchronizedTransaction {
                    val currentValues = directMutationValues()
                    // The effective settings hash omits the pending handover address. Compare the
                    // complete trust binding before using admission or its derived certificate clear.
                    if ((writesTrustBinding && HaTrustedCertificatesAdmission.Current.of(config) != certificateBaseline) ||
                        io.panelassistant.android.config.ConfigHash.of(currentValues) != admissionBaselineHash ||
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
                    if (credentials.changesAuth && requiresHaBindingAuthority(call)) {
                        haBindingRefused = true
                        return@synchronizedTransaction false
                    }
                    if (ambientSourceOwner != null &&
                        (config.haAuthSnapshot().stableOwner() != ambientSourceOwner || config.autoBrightnessHaEntity != previousAmbientSource)
                    ) {
                        ambientSourceValidationStale = true
                        return@synchronizedTransaction false
                    }
                    if (autoSleepPrerequisiteOwner != null &&
                        (config.haAuthSnapshot().stableOwner() != autoSleepPrerequisiteOwner ||
                            config.deviceUid != prerequisiteDeviceUid || config.panelId != prerequisitePanelId ||
                            (config.autoSleep && config.presenceMode == PresenceMode.HOME_ASSISTANT))
                    ) {
                        autoSleepPrerequisiteStale = true
                        return@synchronizedTransaction false
                    }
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
                val requestedHaArea = mutationPlan.changedLive
                    .firstOrNull { it.first == "ha_area" }
                    ?.second
                    ?.trim()
                val durableHaArea = requestedHaArea?.takeIf { requested ->
                    saved && config.haArea == requested &&
                        config.haAreaUserOverride == requested.isNotBlank()
                }
                if (requestedHaArea != null && durableHaArea == null) {
                    // A pending live journal is not the Area authority: until the atomic Config commit
                    // publishes both fields, HTTP must not call this saved or start Area-dependent work.
                    liveApplied.remove("ha_area")
                    livePending.remove("ha_area")
                    if ("ha_area" !in liveRejected) liveRejected += "ha_area"
                }
                if (durableHaArea != null) {
                    // commitRaw owns Area + override in one durable transaction. Only the matching
                    // read-back may admit dependent work; a failed SQLite commit leaves both old values
                    // visible and the response's live outcome remains rejected for an explicit retry.
                    autoSleepHttpApi.noteAreaChanged()
                }
                if (!durableHaArea.isNullOrBlank()) {
                    // Requested-area write-back, post-commit and in the background: admin sessions move
                    // the device now; non-admin attempts fail closed inside and the request simply stands
                    // (it retries when an admin next reads the ha-area endpoint). Afterwards adopt whatever HA actually reports — for a value HA
                    // agrees with the override bit retires; a deliberate divergence is KEPT.
                    onHaAreaCommitted()
                }
                saved
            }
        }
        if (haBindingRefused) {
            respondHaBindingRefused(call)
            return
        }
        if (ambientSourceValidationStale) {
            call.respondText(
                """{"ok":false,"error":"ha-source-validation-stale","message":"Home Assistant settings changed during the check. Try again."}""",
                ContentType.Application.Json,
                HttpStatusCode.Conflict,
            )
            return
        }
        if (autoSleepPrerequisiteStale) {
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
        if (directAdmissionStale) {
            respondConfigMutation(
                call,
                "configuration-stale",
                emptyList(),
                emptyList(),
                emptyList(),
                "Settings changed while this request was being checked. Reload and try again.",
                HttpStatusCode.Conflict,
            )
            return
        }
        if (!committed) {
            call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
            return
        }
        if (mutationPlan.isNoOp) {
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
                failureMessage,
                HttpStatusCode.InternalServerError,
                ignored,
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

    private fun requiresHaBindingAuthority(call: OpCall): Boolean =
        !call.origin.isLoopback && !call.origin.isUser && config.restApiAuthorization().off

    private suspend fun respondHaBindingRefused(call: OpCall) {
        call.respondText(
            """{"ok":false,"error":"ha-binding-owner-required","message":"Home Assistant connection settings can be changed on the panel or from Home Assistant's sidebar."}""",
            ContentType.Application.Json,
            HttpStatusCode.Forbidden,
        )
    }

    /**
     * The panel itself and authenticated sidebar users can change the REST API switch. Every origin may submit
     * its unchanged value with other settings. Compare with the baseline the commit rechecks before writing.
     */
    private suspend fun rejectOwnerOnlySettings(
        call: OpCall,
        posted: Map<String, String>,
        admissionBaseline: Map<String, String>,
    ): Boolean {
        if (call.origin.isLoopback || call.origin.isUser) return false
        val changed = SettingsRegistry.ownerOnlyKeys.filter { key ->
            val value = posted[key] ?: return@filter false
            val spec = SettingsRegistry.spec(key) ?: return@filter false
            (SettingValue.validate(spec, value) as? Validation.Ok)?.normalized != admissionBaseline[key]
        }
        if (changed.isEmpty()) return false
        call.respondText(
            """{"ok":false,"error":"owner-only-setting","rejected":["${changed.joinToString("\",\"")}"],"message":"The REST API setting changes only in the panel's settings page, on the panel or from Home Assistant's sidebar."}""",
            ContentType.Application.Json,
            HttpStatusCode.Forbidden,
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
            call.respondText(
                if (ignored.isEmpty()) body else "{" + ignoredJson(ignored) + "," + body.removePrefix("{"),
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
