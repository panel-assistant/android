package io.panelassistant.android

import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import androidx.annotation.StringRes
import io.panelassistant.android.DashboardActivity.Companion.TAG
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.util.DashboardPath

/**
 * How the dashboard's page loads and recovers: every load the app starts in the page it holds, what the page's
 * engine reports of a load, the connection Home Assistant's frontend makes over it, and what is tried when that
 * connection does not come or the login is refused.
 *
 * [DashboardRendererPacer] decides when to try again; this decides what. A new page is the activity's to build.
 * Either engine may report a page's start more than once for one load, or before it asks whether the page may
 * load, so nothing here counts starts.
 */
internal class DashboardLoader(
    private val page: DashboardPage,
    private val bridge: DashboardFrontendBridge,
    private val home: DashboardHome,
    private val covers: DashboardCovers,
    private val screens: DashboardStatusScreens,
    private val pacer: DashboardRendererPacer,
    private val settings: DashboardShownSettings,
    private val host: Host,
    private val readConfig: () -> Config,
) : DashboardRendererPacer.Host {
    interface Host {
        /** Build a page for [config]'s home dashboard, through admission. */
        fun build(config: Config)

        /** Take the page down. */
        fun tearDown()

        /** Show why there is no dashboard, in place of the page. */
        fun block(@StringRes title: Int, @StringRes detail: Int, outcome: AdmissionOutcome)

        /** Read the theme the connected page is drawn in. */
        fun readTheme(generation: Long, session: ExternalBusController.Session)

        /** A document has loaded in [surface]: give it again what each document starts without. */
        fun pageFinished(surface: DashboardSurface)
    }

    // Auth-failure latch. A terminal login-settings rejection (refresh token/client id, repeated
    // auth-invalid from the frontend) must not become an infinite reload loop on an unattended panel —
    // no unchanged retry can repair it. Latch: stop the retry machinery and show a clear on-panel
    // message naming the fix. Unlatched by a new load (reload/navigate, config change) or a
    // successful connect. Transient failures (HA down) never count toward the latch.
    private var authInvalids = 0
    private var refreshRejects = 0
    /** The connected load has had its login pages dropped from the history and its cookies saved. */
    private var clearedThisLoad = false
    /** A link was let through and no page has come of it yet. */
    private var linkOpening = false
    /** Only the current main frame can finish a load without a frontend handshake. */
    private var startedPage: String? = null

    // --- loads the app starts ---

    /** Load [homePath], or the navigation waiting for it, in the page just built. */
    fun loadFirst(surface: DashboardSurface, config: Config, homePath: String) {
        if (page.authLatched) {
            // The refusal survived the rebuild (a renderer crash, a route failover): the new WebView shows
            // the latch page, not a dashboard load the latch would leave uncovered and unretried.
            covers.showLoginRefused()
            if (!pacer.screenAwake) pacer.scheduleDarkSettle()
            return
        }
        // A reload accepted after this page is chosen keeps its own relaunch.
        val observedReloads = BuiltinDashboard.reloadRequests()
        val target = targetUrl(config, homePath)
        startedPage = null
        bridge.expectPageStart(target)
        surface.loadUrl(target)
        pacer.loadStarted(satisfiesReloadsUpTo = observedReloads)
        // A build is reached from service-triggered singleTask intents and renderer recovery as
        // well as initial startup. Own dark settling here so no caller can leave a replacement WebView
        // running indefinitely behind a sleeping display while it waits for a connection callback.
        if (!pacer.screenAwake) pacer.scheduleDarkSettle()
    }

    /** Load [url] in the page on screen; false when a native screen took over instead. The caller says when the
     *  load started ([DashboardRendererPacer.loadStarted]): nothing times or covers it until then. */
    fun open(surface: DashboardSurface, config: Config, url: String): Boolean {
        if (!rotate(surface, config, page.generation)) return false
        bridge.expectPageStart(url)
        surface.loadUrl(url)
        return true
    }

    /** Load the home held now afresh in the page on screen, for a correction the bus could not make and for a
     *  frontend that never answered: the same rotate + load + watchdog route every other fresh navigation uses. */
    fun loadHome() {
        val w = page.surface ?: return
        val config = readConfig()
        // Unresolved here means the credential or home setting has just changed; its rebuild loads the new home.
        val homePath = home.path(config) ?: return
        if (!rotate(w, config, page.generation)) return
        val target = targetUrl(config, homePath)
        bridge.expectPageStart(target)
        w.loadUrl(target)
        pacer.loadStarted()
    }

    /** Re-load the dashboard: a plain reload normally, but a fresh loadUrl of the real dashboard when
     *  the WebView is currently showing the "Reconnecting…" interstitial (reloading THAT would just
     *  re-show the interstitial forever), and of the new home while the page is on its way there. */
    override fun reloadTarget(): Boolean {
        val w = page.surface ?: return false
        val config = readConfig()
        val fresh = page.shown.needsFreshLoad(config.haEffectiveUrl, page.reconnecting, dashboardRenderer = !page.signInShown)
        // Only a fresh load needs the home dashboard; unresolved, admission loads it instead.
        val homePath = if (fresh) {
            home.path(config) ?: run {
                readmitForHome("reload over the reconnecting page")
                return false
            }
        } else home.movingTo
        if (!rotate(w, config, page.generation)) return false
        if (homePath != null) {
            val target = targetUrl(config, homePath)
            bridge.expectPageStart(target)
            w.loadUrl(target)
        } else {
            w.getUrl()?.let(bridge::expectPageStart)
            w.reload()
        }
        return true
    }

    /** A load of the home dashboard was asked for while none is resolved for the current owner: hand the
     *  panel back to admission, which resolves it (launch cache first, then live) and loads home itself.
     *  The same teardown-and-rebuild an authority change takes. */
    fun readmitForHome(why: String) {
        Log.i(TAG, "$why before the home dashboard resolved — re-entering admission")
        host.tearDown()
        host.build(readConfig())
    }

    /** The URL to load now: a pending navigate path (consumed — one-shot, so crash rebuilds and
     *  interstitial recoveries return to home rather than replaying a stale navigate), else the
     *  resolved home dashboard [homePath]. The home is told which of them the page is sent to. */
    private fun targetUrl(config: Config, homePath: String): String {
        val path = BuiltinDashboard.consumeNavPath() ?: homePath
        home.sentTo(path)
        return ExternalAuthProtocol.dashboardUrl(config.haEffectiveUrl, path)
    }

    private fun rotate(view: DashboardSurface, config: Config, generation: Long): Boolean = try {
        bridge.openDocumentForNavigation(view, config, generation)
        startedPage = null
        true
    } catch (error: ExternalV2BridgeUnavailable) {
        Log.e(TAG, "secure V2 listener attachment failed", error)
        host.block(R.string.home_assistant_stopped_loading, R.string.home_assistant_lost_by_viewer_detail, AdmissionOutcome.BRIDGE_ATTACH_FAILED)
        false
    }

    // --- what the page's engine reports, whichever engine draws it: a surface no longer the current one is ignored ---

    /**
     * Whether [url] may load in [surface]. Navigation stays on the dashboard authority (the panel has no
     * browser): a same-host HTTP dashboard may upgrade to HTTPS behind a proxy/HSTS, but an HTTPS dashboard
     * may never downgrade and hand its external-auth bridge to cleartext content.
     */
    fun loadAllowed(
        surface: DashboardSurface,
        config: Config,
        generation: Long,
        url: String,
        mainFrame: Boolean,
    ): Boolean {
        if (!page.current(generation, surface)) return false
        val allowed = dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))
        if (allowed && mainFrame) {
            // Ownership transfers when the navigation BEGINS. The history callback alone is too late: a
            // correction completing between the two would overwrite a navigation the user had already started.
            home.pageWentTo(url)
            // The bundled engine starts before asking permission. Keep only that same pending
            // start across rotation. WebView reports its start after permission instead.
            val alreadyStarted = startedPage == url
            if (!rotate(surface, config, generation)) return false
            if (alreadyStarted) startedPage = url else bridge.expectPageStart(url)
            pacer.loadStarted()
            linkOpening = true
        }
        return allowed
    }

    fun pageStarted(surface: DashboardSurface, config: Config, generation: Long, url: String) {
        if (!page.current(generation, surface)) return

        Log.d(TAG, "page load started (ha=${dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))})")
        startedPage = url
        val expected = bridge.consumeExpectedPageStart()
        if (!dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))) {
            // Native recovery/auth-latch documents are intentionally bridge-free. Their
            // loadData navigation also reaches this callback, so never let the redirect
            // backstop reattach either V2 object to an opaque/local document.
            covers.loading?.dismiss()
            bridge.suspend(surface)
            return
        }
        if (expected == url) return
        // Redirects and renderer-initiated reloads can bypass shouldOverrideUrlLoading. They
        // are real navigations that were previously only claimed at doUpdateVisitedHistory,
        // leaving a window in which a delayed correction could still win; claim here too.
        // `expected == url` above already returned for echoes of app-issued loads.
        home.pageWentTo(url)
        // Rotate only the typed document context here; both listeners were attached before the
        // first load and remain installed throughout this navigation.
        runCatching { bridge.beginDocument(surface, config, generation) }
            .onSuccess { pacer.loadStarted() }
            .onFailure {
                Log.e(TAG, "secure V2 document rotation failed", it)
                host.block(R.string.home_assistant_stopped_loading, R.string.home_assistant_lost_by_viewer_detail, AdmissionOutcome.BRIDGE_ATTACH_FAILED)
            }
    }

    /**
     * The page now on screen. A page start is documented as a load STARTING, and a load that hangs leaves
     * the previous page drawn; this fires only once that previous page will no longer be drawn, so a hung
     * load can never make a retry believe Home Assistant is showing.
     */
    fun pageShown(surface: DashboardSurface, config: Config, generation: Long, url: String) {
        if (!page.current(generation, surface)) return
        linkOpening = false
        page.shown.onCommitVisible(url)
        reportRoute(config, url)
        // A committed /local/ page is the document the owner requested. It runs without the
        // Home Assistant frontend, so uncover it without reporting a dashboard connection.
        if (startedPage == url) {
            startedPage = null
            if (page.phase == RendererPhase.LOADING && isLocalPage(config, url)) {
                pacer.disarmWatchdog()
                pacer.retryPolicy.reset()
                bridge.resetHandshake()
                screens.clearReloadNotice()
                page.on(RendererEvent.LOCAL_PAGE_SHOWN)
            }
        }
        // The bus session is suspended for any other document (the reconnecting page, by the cover that shows
        // it), so only a Home Assistant document can commit here.
        bridge.commitDocument(generation)
        Log.d(TAG, "page shown (ha=${dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))})")
    }

    /**
     * Real navigation inside Home Assistant's own frontend — a tapped link, a back gesture, or an SPA
     * history change that never starts a page load. The launch-cache correction must observe THIS, not
     * only the app's own dispatch sites: a user who walks away from the provisional dashboard while the
     * background answer is still pending would otherwise be yanked back by the delayed correction.
     */
    fun historyChanged(surface: DashboardSurface, config: Config, generation: Long, url: String) {
        if (!page.current(generation, surface)) return
        home.pageHistory(url)
        reportRoute(config, url)
    }

    private fun reportRoute(config: Config, url: String) = BuiltinDashboard.setShownRoute(
        page.owner,
        url.takeIf { dashboardNavigationAllowed(config.haEffectiveUrl, it, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config)) }
            ?.let { DashboardPath.shareable(android.net.Uri.parse(it).path) },
    )

    private fun isLocalPage(config: Config, url: String): Boolean {
        val base = config.haEffectiveUrl
        if (!dashboardNavigationAllowed(base, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))) return false
        val prefix = java.net.URI(base.trim()).rawPath.orEmpty().trimEnd('/')
        return java.net.URI(url.trim()).rawPath?.startsWith("$prefix/local/") == true
    }

    /** Stop the pull-to-refresh spinner once the (main-frame) load settles, success or error, so it never
     *  spins forever on a hung reload. */
    fun pageFinished(surface: DashboardSurface, generation: Long) {
        if (!page.current(generation, surface)) return
        bridge.finishDocument(generation)
        page.pull?.isRefreshing = false
        host.pageFinished(surface)
    }

    /** The main-frame load failed: replace the engine's own error page with the reconnecting screen, and
     *  the handshake watchdog retries it. Engines deliver this on the UI thread. */
    fun loadFailed(surface: DashboardSurface, generation: Long, description: String) {
        if (!page.current(generation, surface)) return
        page.pull?.isRefreshing = false
        mainFrameFailed(description)
    }

    /** The link last let through opened a file. The page on screen stays, but its connection was let go when the
     *  link was; load it again now instead of when the watchdog notices. */
    fun fileArrived(surface: DashboardSurface, generation: Long) {
        if (!page.current(generation, surface) || !linkOpening) return
        linkOpening = false
        pacer.reload("a link opened a file, not a page")
    }

    /** An HTTP error body can still become visible. It must leave the watchdog free to retry. */
    fun httpError(surface: DashboardSurface, generation: Long, status: Int) {
        if (!page.current(generation, surface)) return
        startedPage = null
        page.pull?.isRefreshing = false
        covers.loading?.dismiss()
        Log.w(TAG, "main-frame HTTP $status")
    }

    /** A main-frame load failed (HA down / network out / DNS): replace Android's native gray error page
     *  with a branded dark "reconnecting" screen while the handshake watchdog keeps retrying behind it.
     *  The native error page can't be styled or suppressed any other way, and a wall panel showing
     *  `net::ERR_CONNECTION_REFUSED` between retries reads as broken rather than waiting. */
    private fun mainFrameFailed(detail: String) {
        if (page.destroyed || page.phase.after(RendererEvent.MAIN_FRAME_FAILED) != RendererPhase.RECONNECTING || page.reconnecting) return
        page.on(RendererEvent.MAIN_FRAME_FAILED)
        Log.w(TAG, "main-frame load error ($detail) — showing reconnecting page")
        pacer.onMainFrameFailed()
        covers.drawReconnecting(detail)
    }

    // --- the frontend's connection ---

    /** Fired from the external-bus `connection-status` message: the frontend telling us it connected or
     *  dropped its websocket. Posted onto the main thread, so it can race onDestroy — guard on [DashboardPage.destroyed]. */
    fun onConnectionStatus(
        event: ExternalBusProtocol.ConnectionEvent,
        generation: Long,
        session: ExternalBusController.Session,
    ) {
        if (!bridge.current(generation, session)) return
        if (event == ExternalBusProtocol.ConnectionEvent.CONNECTED) {
            page.on(RendererEvent.CONNECTED)
            covers.loading?.connected()
            settings.connected()
            val config = readConfig()
            config.synchronizedTransaction {
                if (!bridge.current(generation, session)) return@synchronizedTransaction
                // The page's own route, current here under the configuration lock: setup's proof belongs to it.
                BuiltinDashboard.recordConnected(SystemClock.elapsedRealtime(), page.route?.epoch ?: BuiltinDashboard.NO_ROUTE_EPOCH) // TTI: load-start → interactive
                // A subsequent unfinished setup journey is a repair once the panel has rendered.
                if (!config.setupEverCompleted) config.recordBuiltinSetupCompletion()
            }
            screens.clearReloadNotice()
            authInvalids = 0; refreshRejects = 0 // auth demonstrably works
            pacer.onConnected(generation)
            if (!clearedThisLoad) {
                // Drop the auth/redirect history entries so Back can't reach a stale login page, and
                // persist cookies so an unclean process death right after login doesn't lose the session.
                page.surface?.clearHistory(); clearedThisLoad = true
                runCatching { CookieManager.getInstance().flush() }
            }
            host.readTheme(generation, session)
            Log.i(TAG, "frontend connected")
            bridge.connected(session)
        } else {
            val wasConnected = page.connected
            page.on(RendererEvent.DISCONNECTED)
            // auth-invalid is the frontend saying HA refused its token. One can be a race around a token
            // refresh; several in a row mean the credential is dead — latch instead of reload-looping.
            if (event == ExternalBusProtocol.ConnectionEvent.AUTH_INVALID && ++authInvalids >= AUTH_INVALID_LATCH) {
                refuseLogin("repeated auth-invalid")
                return
            }
            bridge.disconnected(session)
            pacer.onDisconnected(wasConnected, event)
        }
    }

    /** The token refresher got a terminal rejection from HA. One could be a freak intermediary event;
     *  two consecutive responses mean the unchanged login settings cannot recover — latch. */
    fun onAuthRejected(generation: Long) {
        if (!page.current(generation) || page.authLatched) return
        if (++refreshRejects >= REFRESH_REJECT_LATCH) refuseLogin("login settings rejected by HA")
    }

    /** Stop the retry machinery and show a clear on-panel message naming the fix — a panel retrying a
     *  rejected login settings forever is churn with no exit, and a silent blank is a never-blank violation.
     *  The `:8888` health warnings surface the same state off-panel via [BuiltinDashboard.authLatched]. */
    private fun refuseLogin(why: String) {
        if (page.authLatched) return
        page.on(RendererEvent.LOGIN_REFUSED)
        covers.showLoginRefused()
        Log.e(TAG, "auth latched ($why) — showing fix instructions, no further retries until reload/reconfig")
    }

    /** A navigate, an explicit reload or a configuration change: consent to try again. It restarts the
     *  handshake cadence and clears a refused login or a reconnecting page; the caller then loads or rebuilds. */
    fun consentToRetry(why: String) {
        authInvalids = 0; refreshRejects = 0
        pacer.retryPolicy.reset()
        if (page.authLatched) {
            // A latched page runs no automatic retry, so reaching here is a deliberate reload or change:
            // that consent also lets the shared credential authority ask Home Assistant once more.
            HaCredentialManager.forgetRefusal()
            Log.i(TAG, "auth latch cleared ($why)")
        }
        page.on(RendererEvent.CONSENT)
    }

    // --- what the pacer asks for ---

    override fun loadStarting() {
        val shown = covers.dashboardShown
        page.on(RendererEvent.LOAD_STARTED)
        if (page.phase == RendererPhase.LOADING) covers.coverLoad(shown)
        settings.loadStarted()
        clearedThisLoad = false
    }

    override fun woke() = home.touched()

    override fun handshakeTimedOut(): Boolean = bridge.handshakeTimedOut()

    override fun blockHandshakeMissed() =
        host.block(R.string.home_assistant_unresponsive, R.string.home_assistant_did_not_start_detail, AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED)

    /** Shown for every retry, read out for the first one only, and not when the reconnecting cover has said it. */
    override fun recoveryStarting() = screens.announceDeliberateRestart(
        RECONNECT_RELOAD_REASON,
        spoken = pacer.retryPolicy.consecutiveMisses <= 1 && !page.reconnecting,
    )

    /**
     * A reload has already failed [DashboardRetryPolicy.consecutiveMisses] times in a row, so do more
     * than reload. [HandshakeRecoveryStep.FRESH_LOAD] loads the dashboard target afresh into the held
     * WebView (a new bus and auth document, never `reload()`) and re-runs the authenticated dashboard
     * resolution behind it, which corrects the page if the answer changed. [HandshakeRecoveryStep.RECREATE_WEBVIEW]
     * replaces the WebView as well, through the same teardown and build a settings change uses. Neither
     * touches the crash budget or relaunches anything: the renderer crash path stays the only owner of
     * both.
     */
    override fun escalate(step: HandshakeRecoveryStep) {
        val misses = pacer.retryPolicy.consecutiveMisses
        if (step == HandshakeRecoveryStep.FRESH_LOAD) {
            Log.w(
                TAG,
                "frontend handshake missed $misses times in a row — escalating: fresh dashboard resolution " +
                    "and load, then WebView recreation, with backoff",
            )
        }
        val config = readConfig()
        // The resolution the page is showing, if it still belongs to the current credential and path. It
        // goes back to provisional, so the resolution below refreshes it live instead of reusing it.
        val resolved = home.demote(config)
        val recreate = step == HandshakeRecoveryStep.RECREATE_WEBVIEW || !resolved || page.surface == null
        Log.w(
            TAG,
            "frontend handshake watchdog fired (miss $misses) — " +
                if (recreate) "recreating the dashboard WebView" else "fresh dashboard load",
        )
        // Same reason as the reload: this load now owns recovery.
        pacer.wakeMediaRecovery.invalidate()
        if (recreate) {
            host.tearDown()
            host.build(config)
        } else {
            loadHome()
            // A failed bus rotation already replaced the page with a blocked screen; resolving now would
            // build a renderer over it.
            if (page.surface != null) home.resolve(config)
        }
        // No renderer means a native screen took over and owns its own recovery.
        if (page.surface == null) return
        BuiltinDashboard.recordRendererReload(SystemClock.elapsedRealtime()) // involuntary: handshake stalled
        // The new load armed the cold-start window; keep it no shorter than the reload it replaced.
        pacer.armWatchdog(maxOf(DashboardRendererPacer.INITIAL_HANDSHAKE_MS, pacer.retryPolicy.afterRetry()))
    }

    private companion object {
        const val AUTH_INVALID_LATCH = 3                // consecutive auth-invalid events → latch
        const val REFRESH_REJECT_LATCH = 2              // consecutive definitive refresh rejections → latch
    }
}
