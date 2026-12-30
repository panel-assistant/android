package io.panelassistant.android

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity

import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.OfflineRelayAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * What stands over the dashboard's page: the launch's loading screen, the page's own last frame while it loads
 * again, and the notice that covers a page with nothing of Home Assistant's to show, reconnecting or refused.
 *
 * A load is covered from its start until its cards are drawn, or until a tap or a time limit takes the cover away,
 * so a reload does not show an empty dashboard. A phase that has no place for a cover or a notice takes it down
 * ([phaseMoved]); what goes up is decided here.
 */
internal class DashboardCovers(
    private val activity: AppCompatActivity,
    private val main: Handler,
    private val page: DashboardPage,
    private val bridge: DashboardFrontendBridge,
    private val pacer: DashboardRendererPacer,
    private val screens: DashboardStatusScreens,
    private val readConfig: () -> Config,
    /** Where the reconnecting clock's next tick goes: [main] on a panel. */
    postClock: (Runnable, Long) -> Unit,
    private val later: (() -> Unit, Long) -> Unit = { action, delayMs -> main.postDelayed(action, delayMs) },
    private val copyFrame: (Activity, View?, (Bitmap?) -> Unit) -> Unit = ::copyDashboardFrame,
    private val newLoadingScreen: (AppCompatActivity, Config) -> DashboardCover = ::DashboardLoadingScreen,
    private val dark: () -> Boolean = { StatusSurface.darkFor(activity, readConfig()) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val offlineRelays: () -> OfflineRelayAccess? = { BuiltinDashboard.offlineRelays() },
) {
    private var holdingFrame = false
    /** How many cards the held frame shows. */
    private var heldCards = 1

    // A reconnecting notice stays over the page while the watchdog loads it again.
    private val webCover = DashboardWebCover(activity, main, screenAwake = { pacer.screenAwake }, post = postClock)
    /** When the reconnecting cover first went up, for its "unreachable for" hero; 0 while it is down. */
    private var reconnectingSinceMs = 0L
    val reconnectingCoverUp: Boolean get() = reconnectingSinceMs != 0L
    /** The detail last shown on the reconnect page, so a theme change can redraw it unchanged. */
    private var reconnectingDetail = ""

    /** The cover over a load. It sits immediately above the page, below lifecycle and network notices. */
    val loading: DashboardCover? get() = page.root?.run { getChildAt(overPage()) } as? DashboardCover

    /** A connected dashboard with nothing over it. */
    val dashboardShown: Boolean get() = page.connected && loading == null

    /** The page's phase moved, or an event left it where it was: take down what no longer belongs over it. */
    fun phaseMoved(event: RendererEvent) {
        val phase = page.phase
        // A rebuilt WebView loads under the cover its predecessor had.
        if (phase != RendererPhase.LOADING && phase != RendererPhase.CONNECTED && event != RendererEvent.TORN_DOWN) {
            loading?.let { page.root?.removeView(it) }
        }
        // Retry behind the same relay buttons and clock. Consent explicitly replaces this screen.
        if (phase == RendererPhase.LOADING && reconnectingCoverUp && event != RendererEvent.CONSENT) return
        if (phase != RendererPhase.RECONNECTING) reconnectingSinceMs = 0L
        if (phase != RendererPhase.RECONNECTING && phase != RendererPhase.AUTH_LATCHED) webCover.hide()
        // The next outage, or a login just refused, is news again; one more failed retry is not.
        if (phase == RendererPhase.CONNECTED || event == RendererEvent.LOGIN_REFUSED) webCover.said = null
    }

    fun screenChanged(awake: Boolean) {
        webCover.screenChanged(awake)
        (loading ?: page.root as? DashboardLoadingScreen)?.screenChanged(awake)
    }

    /** Make [container] the page's root, still under whatever covers the launch screen or page it replaces. */
    fun carryTo(container: FrameLayout) {
        val cover = page.root as? DashboardLoadingScreen ?: loading
        cover?.dismiss()
        if (cover != null && !page.authLatched) container.addView(cover, container.overPage())
        page.root = container
    }

    fun reveal(generation: Long, session: ExternalBusController.Session) {
        val screen = loading ?: return
        revealWhenDrawn(generation, session, screen, SystemClock.elapsedRealtime() + CARDS_WAIT_MS)
    }

    /**
     * Home Assistant says it has loaded while the dashboard is still empty, for several seconds on a slow panel.
     * Uncover it once a card is drawn, or, under its own held frame, once as many are drawn as the frame shows.
     */
    private fun revealWhenDrawn(generation: Long, session: ExternalBusController.Session, screen: DashboardCover, deadline: Long) {
        val view = page.surface ?: return
        if (!bridge.current(generation, session) || screen !== loading) return
        view.evaluate(DRAWN_CARDS_JS) { result ->
            val drawn = result?.toIntOrNull() ?: NOT_A_DASHBOARD
            val wanted = if (screen is DashboardHeldFrame) heldCards else 1
            if (drawn in 0 until wanted && SystemClock.elapsedRealtime() < deadline) {
                later({ revealWhenDrawn(generation, session, screen, deadline) }, CARDS_POLL_MS)
            } else {
                // The page can precede the compositor. Only uncover this document once it can draw.
                view.whenDrawable { if (bridge.current(generation, session) && screen === loading) screen.reveal() }
            }
        }
    }

    /**
     * Cover the load that just started. A dashboard already [shown] stays on screen as its own last frame,
     * whatever reloads it; the flower stands only where there is no dashboard to keep.
     */
    fun coverLoad(shown: Boolean) {
        if (reconnectingCoverUp) return
        val screen = loading
        when {
            screen != null -> screen.opening(pacer.screenAwake)
            shown && pacer.screenAwake -> holdFrame() // a dark screen has no picture to hold
            !holdingFrame -> addCover(newLoadingScreen(activity, readConfig()))
        }
        loading?.retrying = pacer.retryPolicy.consecutiveMisses > 0
    }

    private fun addCover(cover: DashboardCover) {
        val root = page.root ?: return
        root.addView(cover, root.overPage())
        cover.opening(pacer.screenAwake)
    }

    /** Copy the page on screen, then cover the load, or the rebuilt WebView, that replaces it with that copy. */
    fun holdFrame() {
        holdingFrame = true
        heldCards = 1
        val held = page.root
        page.surface?.evaluate(DRAWN_CARDS_JS) { result -> result?.toIntOrNull()?.takeIf { it > 0 }?.let { heldCards = it } }
        // The bundled engine draws on its own surface, which a copy of this window would show as a hole.
        copyFrame(activity, page.pull.takeIf { page.surface is WebView }) { frame ->
            holdingFrame = false
            // A rebuild that is still preparing leaves the old page's root up, to hand its cover to the new one.
            val rebuilding = page.phase == RendererPhase.NONE && page.root === held
            if (!page.destroyed && (page.phase == RendererPhase.LOADING || rebuilding) && loading == null) {
                addCover(frame?.let { DashboardHeldFrame(activity, it) } ?: newLoadingScreen(activity, readConfig()))
            }
        }
    }

    /**
     * Draw the terminal sign-in page, separately from latching.
     *
     * Latching is one-way and guards its own re-entry, so a theme change could not redraw this page
     * through it — the guard returned before any drawing happened and the page kept the palette and
     * artwork it was first built with.
     */
    fun showLoginRefused() {
        if (!page.authLatched) return
        pacer.disarmWatchdog()
        page.surface?.let(bridge::suspend)
        // Panel Assistant's own screen, and for the sharpest reason on any of them: the line names Home
        // Assistant, the browser behind it normally shows Home Assistant, and the decision being reported —
        // stop retrying — is entirely the panel's.
        blankWebDocument()
        val phoneUrl = configureQrPath(AdmissionOutcome.CREDENTIAL_REFUSED)?.let { path ->
            screens.provenSignInUrl(path) { if (page.authLatched) showLoginRefused() }
        }
        showNotice { cover ->
            val notice = cover.notice
            val configure = if (phoneUrl == null) notice.actions(
                notice.action(activity.getString(R.string.configure)) {
                    activity.startActivity(Intent(activity, ConfigActivity::class.java).putExtra("path", "/configure"))
                },
            ) else null
            cover.setBody(
                activity.getString(R.string.notice_pill_action_needed),
                phoneUrl?.let { notice.qr(it, activity.getString(R.string.config_qr_description, it), activity.getString(R.string.notice_qr_sign_in_again)) },
                notice.line(activity.getString(R.string.sign_in_rejected_title)),
                notice.footer(activity.getString(R.string.sign_in_rejected_terminal_detail)),
                configure,
                // Without an address a phone can open, the fix is on this screen, behind Configure.
                notice.footer(phoneUrl?.let { activity.getString(R.string.sign_in_rejected_fix, it.substringBefore('#')) }
                    ?: activity.getString(R.string.ha_sign_in_needed_detail)),
            )
        }
    }

    /**
     * Replace whatever the WebView was drawing with an empty page in the panel's background, so neither a
     * stale dashboard nor Android's grey error page sits behind the cover or shows through a rebuild.
     */
    private fun blankWebDocument() {
        val background = statusPalette(dark()).background
        page.surface?.showHtml("<!doctype html><html><body style=\"background:$background;margin:0\"></body></html>")
    }

    /** Draw the notice that is up again, for a new theme or shape. Not a new outage: the time unreachable carries on. */
    fun redraw() {
        if (page.authLatched) showLoginRefused() else if (page.reconnecting) drawReconnecting(reconnectingDetail)
    }

    /** Cover a page whose main-frame load failed, and count how long Home Assistant has been unreachable. */
    fun drawReconnecting(detail: String) {
        screens.clearReloadNotice() // the reconnecting screen says it better
        reconnectingDetail = detail
        page.surface?.let(bridge::suspend)
        // Whatever was on screen is being replaced by a page that is not Home Assistant; until this one is
        // drawn and reported, a retry must not trust an earlier Home Assistant page as the one showing.
        page.shown.forget()
        blankWebDocument()
        if (reconnectingSinceMs == 0L) reconnectingSinceMs = SystemClock.elapsedRealtime()
        showNotice { cover ->
            val notice = cover.notice
            val hero = notice.hero("")
            webCover.countUp(hero, reconnectingSinceMs)
            cover.setBody(
                activity.getString(R.string.notice_pill_reconnecting),
                hero,
                notice.line(activity.getString(R.string.dashboard_reconnecting)),
                OfflineRelayControls.attach(activity, notice, scope, readConfig, offlineRelays),
                notice.footer(activity.getString(R.string.dashboard_connection_advice)),
                notice.footer(detail, small = true),
            )
        }
    }

    private fun showNotice(fill: (StatusSurface) -> Unit) = webCover.show(page.pull?.parent as? ViewGroup, dark(), fill)

    private companion object {
        const val CARDS_POLL_MS = 250L
        const val CARDS_WAIT_MS = 10_000L               // a dashboard with no cards, or fewer than before, still shows
        const val NOT_A_DASHBOARD = -1
        /** How many cards the page draws in view, or [NOT_A_DASHBOARD] where Home Assistant shows another panel. */
        const val DRAWN_CARDS_JS =
            "(function(){var m=document.querySelector('home-assistant'),n=0;" +
                "m=m&&m.shadowRoot&&m.shadowRoot.querySelector('home-assistant-main');" +
                "var p=m&&m.shadowRoot&&m.shadowRoot.querySelector('ha-panel-lovelace');if(!p)return -1;" +
                "(function walk(r){r.querySelectorAll('*').forEach(function(e){" +
                "if(e.localName==='ha-card'){var b=e.getBoundingClientRect();if(b.width&&b.height&&b.bottom>0&&b.top<innerHeight)n++;}" +
                "else if(e.shadowRoot)walk(e.shadowRoot);});})(p.shadowRoot||p);return n;})()"
    }
}
