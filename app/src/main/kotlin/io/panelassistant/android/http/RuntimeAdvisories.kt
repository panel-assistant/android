package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.PanelStatus
import io.panelassistant.android.control.CompanionDb
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.i18n.Strings as AppStrings

/** Render-blocking warnings not modelled by HealthAudit: a crash-looping dashboard app, and Companion
 *  server inspection/blank-internal-URL findings — the latter only when Companion is the active renderer
 *  ([CompanionDb.warningApplies]). Shown on BOTH the dashboard
 *  banner and the Install tab as high-severity (`crit`). [inlineRepair] adds the one-tap repair button
 *  (Install tab, where install.js is loaded); the dashboard links to the Install tab for the action. */
internal fun adHocWarnings(
    config: Config,
    catalogueLoader: CatalogueLoader,
    directSuReady: Boolean,
    densityControllable: Boolean,
    radioStatus: () -> ZigbeeHealthSnapshot?,
    dashboardRecoveryState: () -> PanelStatus.DashboardRecoveryState,
    companion: CompanionDb.ServerObservation?,
    inlineRepair: Boolean,
    strings: AppStrings = catalogueLoader.strings(AppLocale.ENGLISH),
    haTime: () -> io.panelassistant.android.panelassistant.HaTimeSyncSnapshot =
        io.panelassistant.android.panelassistant.HaTimeSyncStatus::snapshot,
): String = buildString {
    radioStatus()?.let { z ->
        zigbeeNotice(z, config.zigbeeRouterConfigured && config.zigbeeRouterEnabled, strings)?.let { append(it.html(strings)) }
    }
    if (io.panelassistant.android.control.BuiltinDashboard.authLatched) append(
        notice(
            NoticeSeverity.ACTION_NEEDED, strings,
            title = esc(strings.get("dashboard.banner.auth_rejected.title")),
            detail = """${esc(strings.get("dashboard.banner.auth_rejected.explanation"))} """ +
                """<a href="${localizedHref("configure#cfg-ha-oauth", strings)}">${esc(strings.get("dashboard.banner.auth_rejected.action"))}</a>; """ +
                esc(strings.get("dashboard.banner.auth_rejected.reload_suffix")),
            action = haSignInAction(strings),
        ),
    )
    recoveryNotice(dashboardRecoveryState(), strings)?.let { append(it.html(strings)) }
    haTimeNotice(config.haTimeSyncEnabled, haTime(), strings)?.let { append(it.html(strings)) }
    videoCostNotice(io.panelassistant.android.dashboard.VideoCost.warning(), strings)?.let { append(it.html(strings)) }
    // Shared companion internal-URL decision (CompanionDb.warning); this surface renders it as a banner
    // with the one-tap repair button ([inlineRepair], Install tab) or an Install-tab link (dashboard).
    when (val w = CompanionDb.warning(config.dashboardPackage, companion, directSuReady)) {
        is CompanionDb.Warning.NeedsRepair -> {
            val action = if (inlineRepair)
                """<button class="pbtn" onclick="repairCompUrl(this)">${esc(strings.get("dashboard.banner.companion_url.repair"))}</button> <span id="cu-fix" class="muted" role="status"></span>"""
            else """<a href="${localizedHref("install", strings)}">${esc(strings.get("dashboard.banner.companion_url.install_action"))}</a>"""
            val summaryKey = if (w.affected == 1) {
                "dashboard.banner.companion_url.summary_one"
            } else {
                "dashboard.banner.companion_url.summary_many"
            }
            append(
                notice(
                    NoticeSeverity.ACTION_NEEDED, strings,
                    title = esc(strings.get("dashboard.banner.companion_url.title")),
                    detail = """${esc(formattedString(strings, summaryKey, "count" to w.affected.toString()))} """ +
                        """<i>"Missing 'Host' header"</i>. ${esc(strings.get("dashboard.banner.companion_url.explanation"))}""",
                    action = action,
                ),
            )
        }
        CompanionDb.Warning.ProbeFailed -> append(
            notice(
                NoticeSeverity.WARNING, strings,
                title = esc(strings.get("dashboard.banner.companion_probe_failed.title")),
                detail = esc(strings.get("dashboard.banner.companion_probe_failed.explanation")),
            ),
        )
        null -> {}
    }
    // Built-in renderer zoomed off 100% (usually carried over from the Companion's "Page zoom"). App
    // zoom is a compatibility lever; the cleaner way to size the dashboard is the panel display density
    // — so we only nudge when a route can actually set density (root control, or app sizing granted).
    // Otherwise app zoom is the only sizing tool, so stay quiet. A readable density base is not enough:
    // the app route always reports one, even when it cannot write.
    val zoom = config.dashboardZoom
    if ((config.dashboardPackage.isBlank() || config.dashboardPackage == SystemController.BUILTIN_DASHBOARD) && zoom != 100 && densityControllable) {
        // Reset is a plain form POST (no JS), so it works on the dashboard banner too — not just the
        // Install tab. The message already links to the Display-sizing card.
        append(
            notice(
                NoticeSeverity.WARNING, strings,
                title = esc(formattedString(strings, "dashboard.banner.zoom.title", "zoom" to zoom.toString())),
                detail = """${esc(strings.get("dashboard.banner.zoom.explanation"))} """ +
                    """<a href="${localizedHref("install#cfg-display", strings)}">${esc(strings.get("dashboard.banner.zoom.display_density"))}</a>, """ +
                    esc(strings.get("dashboard.banner.zoom.action_suffix")),
                action = """<form method="post" action="api/v1/config" style="display:inline">""" +
                    """<input type="hidden" name="dashboard_zoom" value="100">""" +
                    """<button class="pbtn" type="submit">${esc(strings.get("dashboard.banner.zoom.reset"))}</button></form>""",
            ),
        )
    }
}
