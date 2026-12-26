package io.panelassistant.android

import android.widget.FrameLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import io.panelassistant.android.control.BuiltinDashboard

/**
 * The page the dashboard activity holds, and the activity's claim to hold it: the surface on screen, the
 * generation that owns it, the route it was built on, where it stands ([RendererPhase]) and what it last drew.
 *
 * Everything that acts later (a timer, a page callback, a finished read) asks this whether the page it meant
 * is still the one held, so the activity, its pacer, its covers, its entity gate and its status screens share one answer.
 * Changed on the main thread only. Reads that outlive a step there ask [current] or [held] from any thread.
 */
internal class DashboardPage(
    /** An event reached the page, moving its phase from `was` or leaving it there; [phase] is already the new one. */
    private val onPhase: (was: RendererPhase, event: RendererEvent) -> Unit,
) {
    /** The activity's lease on the renderer; 0 until it takes one. */
    var owner = 0L

    // Set in onDestroy. Bridge/network callbacks marshal onto the main thread, so one of their posts can
    // land AFTER onDestroy's removeCallbacksAndMessages and re-arm the self-perpetuating watchdog on a
    // dead activity. Every posted handler checks this first so nothing runs (or re-schedules) post-destroy.
    @Volatile var destroyed = false

    /** Whether this activity still holds the renderer: not destroyed, and not replaced by a later one. */
    val held: Boolean get() = !destroyed && BuiltinDashboard.ownsActivity(owner)

    /** What draws the page: a dashboard, or the on-panel sign-in. */
    var surface: DashboardSurface? = null

    /** The view the activity last installed as its content: the page with everything that stands on it, a status
     *  screen, or the launch's loading screen. */
    var root: FrameLayout? = null

    /** The pull-to-refresh layout a dashboard's surface sits in, inside [root]. */
    var pull: SwipeRefreshLayout? = null

    /** The main-frame document the surface is actually showing, or none before its first. A retry decides
     *  reload() versus a fresh load from this; see [retryNeedsFreshLoad]. */
    val shown = ShownPageTracker()

    private val generations = RendererGenerationGate()

    /** The last dashboard's generation. A sign-in's is never kept here, so [current] is false for this number
     *  while the sign-in is up: Back and the view gesture then find no dashboard to act on. */
    var generation = 0L
        private set

    /** The Home Assistant route the dashboard was built on. */
    var route: HaConnectionRoute? = null

    /** Endpoint the on-panel Home Assistant sign-in is currently showing, so a relaunch does not restart it. */
    var signInUrl: String? = null
    val signInShown: Boolean get() = signInUrl != null

    var phase = RendererPhase.NONE
        private set
    val connected: Boolean get() = phase == RendererPhase.CONNECTED
    val reconnecting: Boolean get() = phase == RendererPhase.RECONNECTING
    val authLatched: Boolean get() = phase == RendererPhase.AUTH_LATCHED

    /** Whether [generation] still owns the page, and [view], when given, is what draws it. */
    fun current(generation: Long, view: Any? = null): Boolean =
        held && generations.owns(generation) && (view == null || surface === view)

    /** A dashboard is about to be built on [route]: the generation its callbacks must name. */
    fun openDashboard(route: HaConnectionRoute): Long {
        generation = generations.open()
        this.route = route
        return generation
    }

    /** The on-panel sign-in for [url] is about to be built: the generation its callbacks must name. */
    fun openSignIn(url: String): Long {
        signInUrl = url
        on(RendererEvent.SIGN_IN_SHOWN)
        return generations.open()
    }

    /** From here on nothing the present surface reports is current. */
    fun retire() = generations.invalidate()

    /** The surface is gone, its engine released by the caller. */
    fun gone() {
        surface = null
        shown.forget()
        BuiltinDashboard.setShownRoute(owner, null)
        on(RendererEvent.TORN_DOWN)
    }

    /** The activity is being destroyed: no generation opens again. */
    fun close() = generations.close()

    fun on(event: RendererEvent) {
        val was = phase
        phase = was.after(event)
        onPhase(was, event)
    }
}
