package io.panelassistant.android.http

import android.content.Context
import io.panelassistant.android.Config
import io.panelassistant.android.PanelStatus
import io.panelassistant.android.control.DisplaySizingObservation
import io.panelassistant.android.control.PowerSafetyAdvisory
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.TameController
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.TameCandidate
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.CompanionInstaller

/** Samples the existing installation observations and composes the software-management page. */
internal class InstallPageHandler(
    private val config: Config,
    private val appContext: Context,
    private val profile: DeviceProfile,
    private val managementObservations: ManagementObservations,
    private val pageHealth: PageHealth,
    private val tame: TameController,
    private val tameProfileCandidates: List<TameCandidate>,
    private val recommendedDensity: Int?,
    private val recommendedFontScale: Float?,
    /** Whether the app's own settings grants can size the display where no root route can. */
    private val appSizingReady: () -> Boolean,
    private val catalogueLoader: () -> CatalogueLoader,
    private val radioStatus: () -> ZigbeeHealthSnapshot?,
    private val dashboardRecoveryState: () -> PanelStatus.DashboardRecoveryState,
    private val powerSafetyAdvisory: (PrivilegedRouteObservation) -> PowerSafetyAdvisory,
) {
    /** Install tab — software-management hub: setup warnings, managed component versions, radio firmware,
     *  on-demand health audit, and config backup. (The Capabilities card lives on the Dashboard.) */
    fun body(strings: AppStrings): String {
        val management = managementObservations.snapStaleOk()
        val companion = managementObservations.companionServersStaleOk(config.dashboardPackage)
        // Engine-aware WebView age check (a Cromite swap reports the stale OEM package version).
        val h = pageHealth.healthInputs()
        val wv = h.webView
        val root = management.privilege.rootControlReady
        val installer = management.privilege.rootControlReady
        val su = management.privilege.directSuReady
        val displaySizing = managementObservations.densityCache.peek() ?: DisplaySizingObservation(
            current = management.densityCur,
            base = management.densityBase,
            fontScale = management.fontScale,
        )
        val companionHelper = managementObservations.companionHelperCache.get()
        // Same finding set as the dashboard banner (HealthAudit). Update findings are surfaced by the
        // Managed-components card below, so the top warnings show only the render-blocking states.
        val problems = pageHealth.healthFindings(h, wv.display, emptyList())
        // A missing dashboard app can be self-healed by installing the minimal HA Companion over root — a
        // Play-managed full Companion would already count as a renderer, so NO_RENDERER + root ⇒ safe.
        val canInstallCompanion = installer
        // Two warnings not modelled by HealthAudit (crash-looping dashboard, Companion blank internal_url)
        // — shared with the dashboard banner. Here (Install tab, install.js loaded) they get inline buttons.
        val powerAdvisory = powerSafetyAdvisory(management.privilege)
        val extra = powerSafetyBanner(
            powerAdvisory,
            inlineRepair = true,
            strings = strings,
        ) +
            adHocWarnings(
                config, catalogueLoader(), management.privilege.directSuReady,
                management.privilege.rootControlReady || appSizingReady(),
                radioStatus, dashboardRecoveryState,
                companion, inlineRepair = true, strings = strings,
            )
        val warnings = extra + problems.joinToString("") {
            installWarning(it, canInstallCompanion, strings, webViewPolicy = { profile.webViewPolicy }) { profile.id }
        }
        val allGood = if (h.homeAssistantConfigured && problems.isEmpty() && extra.isEmpty() && !powerAdvisory.assessment.warning) """<div class="card" data-layout-key="ready"><p class="note">✓ ${esc(strings.get("install.ready"))}</p></div>""" else ""
        val compPkg = CompanionInstaller.installedPkg(appContext)
        val compCur = compPkg?.let { AppInstaller.installedVersion(appContext, it) }?.takeIf { it.isNotBlank() }
        return installPageBody(
            strings = strings,
            warnings = warnings,
            allGood = allGood,
            components = componentsCardHtml(installer, strings, compPkg, compCur),
            apk = apkCardHtml(root, strings, config, directSu = su),
            uninstall = uninstallCardHtml(su, strings),
            vendor = tameCardHtml(root, strings) { tame.cardCandidates(config.tameVendorPackages, tameProfileCandidates) },
            display = displayCardHtml(
                management.privilege.rootControlReady || appSizingReady(),
                displaySizing, strings, recommendedDensity, recommendedFontScale,
            ),
            backup = backupCardHtml(
                companionHelper = companionHelper,
                companionInstalled = compPkg != null,
                strings = strings,
            ),
        )
    }
}
