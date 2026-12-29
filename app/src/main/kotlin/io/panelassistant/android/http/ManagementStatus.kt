package io.panelassistant.android.http

import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.platform.VendorSoftwareState
import io.panelassistant.android.PanelTokens
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.Config
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.PanelStatus
import io.panelassistant.android.dashboardRecoveryPresentation
import io.panelassistant.android.camera.CameraPresentation
import io.panelassistant.android.platform.PanelPermissionRepair
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import io.panelassistant.android.platform.observeDeviceAdminActive
import io.panelassistant.android.control.CompanionDb
import io.panelassistant.android.control.HardwareSerial
import io.panelassistant.android.control.MetaPortalSupport
import io.panelassistant.android.control.NetworkMacs
import io.panelassistant.android.control.PowerSafetyAdvisory
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.util.UpdateChecker
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.Json.str as jsonStr
import io.panelassistant.android.util.PanelAssistantDevice
import io.panelassistant.android.panelassistant.PanelAssistantTransportFacts
import io.panelassistant.android.panelassistant.PanelAssistantTransportPhase
import io.panelassistant.android.RendererAdmissionPresentation
import io.panelassistant.android.sensors.HaNetworkPathRuntime
import io.panelassistant.android.sensors.PathProbeRuntime
import io.panelassistant.android.control.zigbeeHealthPresentation
import io.panelassistant.android.storage.StorageUsageSample
import org.json.JSONObject

/**
 * Whether Panel Assistant's Meta Portal setup is missing: both of Meta's dreams blank and Meta's package verifier off
 * mean it is in place, and a value that is unset or cannot be read means it is not. Setup also denies the control
 * centre its overlay, in the same step; Android tells no ordinary app another app's overlay mode, so that is not read.
 */
internal fun portalSetupRequired(secure: (String) -> String?, global: (String) -> String?): Boolean = runCatching {
    secure("screensaver_components") != "" || secure("screensaver_default_component") != "" ||
        global("package_verifier_enable") != "0"
}.getOrDefault(true)

/**
 * Live, read-only commissioning facts for the authenticated Panel Assistant session. `package_verifier_enable` is the
 * setting's own text, "unset" where the panel has none, and left out when it cannot be read: a Meta Portal whose
 * verifier is on refuses every update of this app.
 */
internal fun deviceSetupStatus(
    context: Context,
    secure: (String) -> String? = { Settings.Secure.getString(context.contentResolver, it) },
    global: (String) -> String? = { Settings.Global.getString(context.contentResolver, it) },
    adminRequired: () -> Boolean,
): JSONObject? {
    val adminActive = observeDeviceAdminActive(context) ?: return null
    val required = runCatching(adminRequired).getOrNull() ?: return null
    val device = Build.DEVICE
    // Match the Meta Portal and Shelly recipes in PA_VENDOR and Panel Assistant's ADB fallback.
    val vendorRequired = if (device in MetaPortalSupport.PORTAL_FAMILY_DEVICES) {
        portalSetupRequired(secure, global)
    } else try {
        context.packageManager.getPackageInfo("cloud.shelly.stargate", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        if (device.isNullOrBlank() || device == Build.UNKNOWN) return null
        false
    } catch (_: RuntimeException) {
        return null
    }
    return JSONObject()
        .put("admin_active", adminActive)
        .put("admin_required", required)
        .put("vendor_setup_required", vendorRequired)
        .put("device", device)
        .put("package_verifier_enable", runCatching { global("package_verifier_enable") ?: "unset" }.getOrNull())
}

/** Health inputs and live observations read at their original positions in the status response. */
internal data class StatusHealth(
    val updates: List<UpdateChecker.UpdateInfo>,
    val findings: List<HealthAudit.Finding>,
    val recovery: () -> PanelStatus.DashboardRecoveryState,
    val mdns: () -> Pair<String?, InstallPresentation?>,
    val rollback: () -> Pair<Int, Int>?,
)

internal fun managementStatusJson(
    config: Config,
    management: ManagementSnapshot,
    companion: CompanionDb.ServerObservation,
    powerAdvisory: PowerSafetyAdvisory,
    radio: ZigbeeHealthSnapshot?,
    storage: HealthAudit.StoragePresentation,
    health: StatusHealth,
    renderer: () -> RendererAdmissionPresentation,
    camera: () -> CameraPresentation,
    databaseObservationNonce: String?,
    permissions: () -> Map<PanelPermissionRepair.Grant, PanelPermissionRepair.State>,
    homeProof: (() -> String)? = null,
    /** The `proximity` component, or null to omit it on a panel with no proximity source. Sent only while Wake on
     *  wave is on. */
    proximity: () -> String? = { null },
    /** The native transport's phase and refusal; null when no transport owner runs. */
    panelAssistantTransport: PanelAssistantTransportFacts? = null,
    /** The capability rows' wire text is English, from the same catalogue the dashboard reads. */
    english: AppStrings,
    /** The panel profile id, read only to link a WebView-too-old warning to that model's update steps. */
    profileId: () -> String,
    webViewPolicy: () -> io.panelassistant.android.device.WebViewPolicy = {
        io.panelassistant.android.device.WebViewPolicy.EMPTY
    },
    webView: (() -> JSONObject)? = null,
    includeVendorPackages: Boolean = false,
    vendorSoftware: VendorSoftwareState? = null,
    /** An installed package's version name, read now: the recorded one can be older ([VendorSoftwareLedger.observe]). */
    installedVersion: (String) -> String? = { null },
    rootLostSinceBoot: () -> Boolean = io.panelassistant.android.control.Su::rootLostSinceBoot,
    screenLockSecure: () -> Boolean? = { null },
    deviceSetup: JSONObject? = null,
    /** The fingerprint of what a backup taken now would hold ([BackupFingerprint]); null, or a failed read, omits
     *  the `backup` object rather than report a value that may be wrong. */
    backupFingerprint: () -> String? = { null },
    storageUsage: StorageUsageSample? = null,
    haTime: () -> io.panelassistant.android.panelassistant.HaTimeSyncSnapshot =
        io.panelassistant.android.panelassistant.HaTimeSyncStatus::snapshot,
): String {
    val vendorMetadata = if (includeVendorPackages) null else
        PublicVendorMetadata.from(vendorSoftware, config.profile?.vendorHomePackages.orEmpty())
    fun vendorText(value: String): String? = if (vendorMetadata == null) value else vendorMetadata.vendorText(value)
    // Engine-aware WebView age check (a Cromite swap reports the stale OEM package version). Same finding
    // set as the dashboard banner + Install tab (HealthAudit); the audit lists ALL available updates
    // (not the ignore-filtered view — Ignore only silences the dashboard banner). Plus two warnings not
    // modelled by HealthAudit: renderer recovery suppression and a Companion with a blank internal_url.
    val currentUpdates = health.updates
    val findings = health.findings
    val warns = mutableListOf<String>()
    val severities = mutableListOf<NoticeSeverity>()
    val warningPresentations = mutableListOf<InstallPresentation?>()
    fun addWarning(severity: NoticeSeverity, warning: String?, presentation: InstallPresentation?) {
        if (warning == null) return
        warns += stripNoticeGlyph(warning)
        severities += severity
        warningPresentations += presentation
    }
    fun addNotice(spec: NoticeSpec?, presentation: InstallPresentation?) {
        if (spec != null) addWarning(spec.severity, spec.wire(), presentation)
    }
    val recoveryState = health.recovery()
    addNotice(recoveryNotice(recoveryState, english), dashboardRecoveryPresentation(recoveryState))
    val timeSnapshot = haTime()
    addNotice(haTimeNotice(config.haTimeSyncEnabled, timeSnapshot, english), haTimePresentation(timeSnapshot))
    val videoPercent = io.panelassistant.android.dashboard.VideoCost.warning()
    addNotice(videoCostNotice(videoPercent, english), videoCostPresentation(videoPercent))
    // Same companion internal-URL decision as the dashboard/Install banner (CompanionDb.warning); this
    // surface presents it as bare JSON strings (no Ignore/repair buttons), so the copy stays distinct.
    when (val w = CompanionDb.warning(config.dashboardPackage, companion, management.privilege.directSuReady)) {
        is CompanionDb.Warning.NeedsRepair -> addWarning(
            NoticeSeverity.ACTION_NEEDED,
            "<b>Home Assistant Companion has no internal URL</b> (${w.affected} server${if (w.affected == 1) "" else "s"}) — " +
                "the dashboard can fail with \"Missing 'Host' header\". Repair it on the Install tab.",
            InstallPresentation.create("status-companion-url-missing", mapOf("count" to w.affected.toString())),
        )
        CompanionDb.Warning.ProbeFailed -> addWarning(
            NoticeSeverity.WARNING,
            "<b>Home Assistant Companion settings could not be inspected</b> — " +
                "Panel Assistant will retain any last-known result and retry automatically.",
            InstallPresentation("status-companion-probe-failed"),
        )
        null -> {}
    }
    radio?.let { z ->
        val configuredOn = config.zigbeeRouterConfigured && config.zigbeeRouterEnabled
        addNotice(zigbeeNotice(z, configuredOn, english), zigbeeHealthPresentation(z, configuredOn))
    }
    addNotice(storageNotice(storage, english), storage.warningPresentation)
    addNotice(
        powerSafetyNotice(powerAdvisory, inlineRepair = false, strings = english),
        PowerSafetyPresentation.warningPresentation(powerAdvisory),
    )
    val mdns = runCatching(health.mdns).getOrNull()
    addWarning(NoticeSeverity.WARNING, mdns?.first, mdns?.second)
    val rollback = health.rollback()
    val separateDashboardApp = config.dashboardPackage.let { it.isNotBlank() && it != SystemController.BUILTIN_DASHBOARD }
    findings.forEach { observed ->
        val finding = if (observed.kind == HealthAudit.Kind.WEBVIEW_OLD && vendorMetadata != null) {
            observed.copy(detail = publicWebViewDisplay(observed.detail, vendorMetadata) ?: "?")
        } else observed
        addWarning(
            statusWarningSeverity(finding),
            statusWarning(finding, separateDashboardApp, profileId, webViewPolicy),
            HealthAudit.presentation(
                finding,
                targetChromium = PanelHealth.MIN_CHROMIUM,
                fromSchema = rollback?.first,
                toSchema = rollback?.second,
                updateComponent = finding.update?.component,
                guideUrl = if (finding.kind == HealthAudit.Kind.WEBVIEW_OLD) {
                    webViewUpdateSteps(profileId(), webViewPolicy())
                } else null,
                separateDashboardApp = separateDashboardApp,
            ),
        )
    }
    val capColor = mapOf(
        "ok" to PanelTokens.Page.CAPABILITY_OK,
        "degraded" to PanelTokens.Page.CAPABILITY_DEGRADED,
        "none" to PanelTokens.Page.CAPABILITY_NONE,
    )
    // Stale-while-revalidate keeps status polling fast while ensuring a status-only client still
    // admits one background refresh instead of preserving an old capability view indefinitely.
    val caps = management.capabilityRows.joinToString(",") { c ->
        "{\"name\":${jsonStr(c.name(english))},\"note\":${jsonStr(c.note(english))},\"color\":${jsonStr(capColor[c.status] ?: PanelTokens.Page.CAPABILITY_UNKNOWN)}}"
    }
    val zigbee = radio?.let {
        JSONObject(it.attributesJson()).put("state", it.state.wireValue).toString()
    } ?: "null"
    // `renderer` is emitted UNCONDITIONALLY, including for an external or unconfigured renderer,
    // because a consumer must never have to infer applicability from an absent field. A fleet
    // check that reads a missing object as "nothing to worry about" restates the very failure
    // this object exists to expose: a blank panel that every check still reports as green.
    // `camera` follows the exact same rule for a board with no camera at all — CameraPresentation
    // .absent() is emitted rather than the field being omitted.
    val storageProof = databaseObservationNonce?.let {
        "\"database_observation_nonce\":${jsonStr(it)},"
    }.orEmpty()
    val homeProofJson = homeProof?.let { "\"home_ui\":${it()}," }.orEmpty()
    // Panel Assistant raises its proximity setup Repair from this component. Proximity is optional and only Wake on
    // wave needs a calibration (the panel's own setup banner has the same gate), so a panel that does not wake on a
    // wave sends none, and Panel Assistant clears a Repair it raised before.
    val proximityJson = if (!config.wakeOnWave) "" else
        runCatching(proximity).getOrNull()?.let { "\"proximity\":$it," }.orEmpty()
    val backupJson = runCatching(backupFingerprint).getOrNull()
        ?.let { "\"backup\":{\"fingerprint\":${jsonStr(it)}}," }.orEmpty()
    val presentationOverlay = installWarningPresentationsJson(warns, warningPresentations)
        ?.let { "\"warning_presentations\":$it," }
        .orEmpty()
    return "{\"warnings\":[${warns.joinToString(",") { jsonStr(it) }}]," +
        "\"warning_severities\":[${severities.joinToString(",") { jsonStr(it.wire) }}]," + presentationOverlay +
        "\"capabilities\":[$caps],${installCapabilityStatusJson(management.privilege, management.confirmedSelfUpdate)}," +
        // The hello's `features`, readable here too before any session exists.
        "\"features\":[${PanelAssistantTransportProtocol.FEATURES.joinToString(",") { jsonStr(it) }}]," +
        "\"root_lost_since_boot\":${runCatching(rootLostSinceBoot).getOrDefault(false)}," +
        // Why the helper's ADB recovery is unavailable (its fixed code), null when ready or not yet asked.
        "\"adb_recovery_unavailable\":${io.panelassistant.android.panelassistant.LocalAdbLeaseDiagnosticHolder.custodyUnavailable()?.let(::jsonStr) ?: "null"}," +
        "\"screen_lock_secure\":${runCatching(screenLockSecure).getOrNull() ?: "null"}," +
        storageProof +
        homeProofJson +
        deviceSetup?.let { "\"device_setup\":$it," }.orEmpty() +
        // Additive, presentation-only, and read from state the panel already holds.
        "\"panel_assistant_device\":${
            PanelAssistantDevice.json(
                config.chosenFriendlyName ?: vendorText(config.friendlyName),
                config.manufacturerRaw.takeIf(String::isNotBlank) ?: vendorText(config.manufacturer),
                config.modelRaw.takeIf(String::isNotBlank) ?: vendorText(config.model),
                config.haArea,
            )
        }," +
        "\"panel_assistant_hardware\":${
            PanelAssistantDevice.hardwareJson(
                PanelInfo.firmware(config.profile?.vendorHomePackages.orEmpty(), installedVersion),
                Build.VERSION.RELEASE,
                HardwareSerial.shared.read(management.privilege.directSuReady),
                config.androidId,
                NetworkMacs.shared.read(),
                Build.FINGERPRINT,
                vendorSoftware,
                metadata = vendorMetadata,
                modelVariant = config.profile?.panelModelLabel(io.panelassistant.android.util.SystemProps.get("ro.product.version")),
            )
        }," +
        "\"zigbee_gateway\":$zigbee,\"storage_health\":${storage.statusJson()}," +
        (storageUsage?.let { "\"storage_usage\":${it.json()}," } ?: "") +
        // `ha_network` follows the same unconditional rule: idle with measuring=false when no
        // socket is held, never absent.
        "\"ha_network\":${HaNetworkPathRuntime.statusJson()}," +
        // What holds ADB off and when the owner's own switch works; Panel Assistant words its texts from it.
        "\"network_adb\":${io.panelassistant.android.control.ManagedNetworkAdb.statusJson()}," +
            "\"ha_path_probe\":${PathProbeRuntime.statusJson()}," +
        "\"ha_time_sync\":${if (config.haTimeSyncEnabled) timeSnapshot.statusJson() else
            "{\"state\":\"disabled\",\"warning\":false}"}," +
        // Unconditional too, so a panel Panel Assistant refuses says why somewhere a reader can see.
        "\"panel_assistant_transport\":${
            (panelAssistantTransport ?: PanelAssistantTransportFacts(PanelAssistantTransportPhase.STOPPED, null)).statusJson()
        }," +
        (webView?.invoke()?.let { observation ->
            if (vendorMetadata != null) vendorMetadata.filterWebViewObservation(observation)
            "\"webview\":$observation,"
        } ?: "") +
        "\"renderer\":${renderer().statusJson()}," +
        "\"camera\":${camera().statusJson()}," +
        proximityJson +
        backupJson +
        "\"permissions\":${PanelPermissionRepair.statusJson(runCatching(permissions).getOrDefault(emptyMap()))}," +
        "\"power_safety\":${PowerSafetyPresentation.json(powerAdvisory)}}"
}

/** Wire projection of the system controller\'s HOME observation. */
internal fun homeUiProofJson(state: String, reason: String, evidence: String): String =
    "{\"state\":${jsonStr(state)},\"reason\":${jsonStr(reason)},\"evidence\":${jsonStr(evidence)}}"

/** A health finding as a one-line HTML warning for GET /api/v1/status (no Ignore button; updates keep
 *  a direct download link — this is the machine-readable audit, not the dashboard banner). */
private fun statusWarningSeverity(f: HealthAudit.Finding): NoticeSeverity = when (f.kind) {
    HealthAudit.Kind.WEBVIEW_OLD, HealthAudit.Kind.SCHEMA_ROLLED_BACK -> NoticeSeverity.ACTION_NEEDED
    HealthAudit.Kind.NO_RENDERER -> NoticeSeverity.NOTE
    HealthAudit.Kind.UPDATE -> NoticeSeverity.UPDATE
}

internal fun publicWebViewDisplay(value: String, metadata: PublicVendorMetadata): String? =
    // PanelInfo intentionally includes the WebView provider first. Only the version is free-form.
    metadata.text(value)?.takeIf { metadata.vendorText(value.substringAfter(' ', value)) != null }

private fun statusWarning(
    f: HealthAudit.Finding,
    separateDashboardApp: Boolean,
    profileId: () -> String,
    webViewPolicy: () -> io.panelassistant.android.device.WebViewPolicy = {
        io.panelassistant.android.device.WebViewPolicy.EMPTY
    },
): String = when (f.kind) {
    HealthAudit.Kind.WEBVIEW_OLD ->
        "⚠ <b>System WebView is too old</b> (${esc(f.detail)}) — the Home Assistant dashboard may render blank. " +
            "<a href=\"${webViewUpdateSteps(profileId(), webViewPolicy())}\" target=\"_blank\" rel=\"noopener\">How &amp; why to update</a> (target Chromium ${PanelHealth.MIN_CHROMIUM}+)."
    HealthAudit.Kind.NO_RENDERER ->
        if (separateDashboardApp) {
            "<b>The chosen dashboard app is not installed</b> — this panel has no dashboard to show. " +
                "Install the app, or choose another Dashboard app in Configure → Dashboard."
        } else {
            "<b>This panel has no dashboard to show yet</b> — it does not have your Home Assistant address. " +
                "Set it in Configure → Home Assistant connection."
        }
    HealthAudit.Kind.UPDATE -> f.update!!.let { u ->
        "⬆ <b>${esc(u.label)}</b> ${esc(u.latestVersion)} is available (installed ${esc(u.currentVersion)}) — " +
            "<a href=\"${esc(u.releaseUrl)}\" target=\"_blank\" rel=\"noopener\">download</a>"
    }
    HealthAudit.Kind.SCHEMA_ROLLED_BACK ->
        "⚠ <b>Newer database preserved after a version downgrade</b> (${esc(f.detail)}) — this build opened a " +
            "fresh state store because its schema is older; some settings may have reset. The previous database " +
            "is preserved on the panel for recovery. Check Configure or restore a backup."
}
