package io.panelassistant.android.dashboard

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.dashboardEntityDashboardPath
import io.panelassistant.android.dashboardEntityInstanceUuid
import io.panelassistant.android.util.DashboardPath

/**
 * Whether this process has established what `Auto` currently resolves to.
 *
 * Scheduling a startup scan fixes eventual convergence, not the window before it answers. `Auto` names
 * no dashboard, so a filter retained for the dashboard the panel used to show is not evidence about the
 * one it is opening now — and document-start interception happens on activity, watchdog and HOME
 * relaunches, any of which can land before an asynchronous resolution returns. Until a live read says
 * otherwise, the retained allow-list must be treated as belonging to an unknown dashboard.
 *
 * Deliberately process-scoped and never persisted: the fact being tracked is "has THIS process asked",
 * and a stored answer would reintroduce exactly the stale-across-restart trust this closes.
 */
internal object AutoScopeVerification {

    @Volatile
    private var verifiedFor: String? = null

    private data class CentralHome(val route: HaConnectionRoute, val entry: String, val uuid: String, val home: String, val path: String)
    @Volatile private var central: CentralHome? = null
    private data class RendererHome(val route: HaConnectionRoute, val configured: String, val path: String?)
    @Volatile private var lastRendererHome: RendererHome? = null
    /** Identity exposes an ABA change without treating identical confirmed refreshes as a change. */
    fun rendererFence(): Any? = lastRendererHome

    /** Called under the accepted owner and configuration locks after both Core reads succeeded. */
    fun confirmCentral(route: HaConnectionRoute, entry: String, uuid: String, home: String, path: String) {
        central = CentralHome(route, entry, uuid, home, path)
    }

    fun centralHomeVerified(config: Config): Boolean {
        if (!DashboardPath.followsAccountDefault(config.homeDashboard)) return true
        val proof = central ?: return false
        return proof.home == config.homeDashboard && proof.path == config.dashboardEntityDashboardPath &&
            proof.uuid == config.dashboardEntityInstanceUuid && HaConnectionRoutes.isCurrent(config, proof.route) &&
            HaConnectionRoutes.panelAssistantEntryId(config) == proof.entry
    }

    /** A newer completed Activity read may supersede an earlier granted hello's scope. */
    fun rendererResolved(config: Config, path: String?) {
        val answer = RendererHome(HaConnectionRoutes.current(config), config.homeDashboard, path?.let(DashboardPath::root))
        if (answer != lastRendererHome) lastRendererHome = answer
        val proof = central ?: return
        if (centralHomeVerified(config) && proof.path != answer.path) central = null
    }

    fun forgetCentral() { central = null }

    /** Record that a live resolution answered for [configuredHomeDashboard]. */
    fun markVerified(configuredHomeDashboard: String) {
        verifiedFor = configuredHomeDashboard.trim()
    }

    /** Drop the verification when the question changes — a new endpoint or setting re-opens it. */
    fun invalidate() {
        verifiedFor = null
    }

    /**
     * True while [configuredHomeDashboard] is `Auto` and no live resolution has answered for it yet.
     *
     * An explicitly configured dashboard is never unverified: its scope is configured rather than
     * discovered, so there is nothing a live read could add.
     */
    fun unverified(configuredHomeDashboard: String): Boolean {
        val configured = configuredHomeDashboard.trim()
        return homeDashboardResolutionMustBeLive(configured) && verifiedFor != configured
    }
}
