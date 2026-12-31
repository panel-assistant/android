package io.panelassistant.android

import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.panelassistant.android.http.HA_OAUTH_CALLBACK_PATH
import io.panelassistant.android.http.HA_OAUTH_START_TOKEN_FIELD
import io.panelassistant.android.http.PanelSignInStartTokens
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * The client of the bare on-panel Home Assistant sign-in WebView: it keeps the page to the OAuth flow for
 * [haUrl], hands over once the callback reports success, and retries a failed page load quietly before
 * giving the panel's verdict after [LOAD_RETRIES_MAX] failures in a row. A callback that reports anything
 * but success (an expired or superseded link, or one the panel's server no longer knows after a restart)
 * starts the sign-in again from a fresh start page: its "back" link points at a page this WebView may not
 * open, so without the restart the panel would stay on that message for good.
 *
 * The system WebView tells this client each page's outcome. A bundled engine's surface reports no HTTP
 * status and cannot be read until its page has announced itself, so there the panel's own pages report
 * their outcome themselves ([reportFrom]) and [surfaceEvents] hears the rest.
 */
internal class PanelHaSignInClient(
    private val haUrl: String,
    private val httpPort: Int,
    private val host: Host,
    /** The panel host this sign-in was opened on ([panelSignInHost]); its callback comes back to it. */
    private val panelHost: String = PANEL_SIGN_IN_LOOPBACK_HOST,
    /** A one-time token from the in-process server; the start route admits no sign-in without one. */
    private val startToken: () -> String = PanelSignInStartTokens.shared::issue,
) : WebViewClient() {
    interface Host {
        /** Whether [view] is still the activity's current sign-in WebView. */
        fun isCurrent(view: DashboardSurface): Boolean

        /** Load [startUrl] into [view] again after [delayMs], if it is still current then. */
        fun retryLater(view: DashboardSurface, delayMs: Long)

        /** The sign-in page keeps failing to load: the panel's "sign-in page unavailable" screen. */
        fun showUnreachable()

        /** Home Assistant's callback reported the sign-in complete. */
        fun onSignedIn(view: DashboardSurface)
    }

    /** The sign-in start page for one load: the first and every restart, on the one host the callback is checked
     *  against. Each call carries a fresh one-time token, since the route consumes the token it admits. */
    fun startUrl(): String = panelHaOAuthStartUrl(haUrl, httpPort, panelHost, startToken())

    private var loadRetries = 0

    /** Callbacks that did not report success. Each restart needs the person to sign in again, so this
     *  bound only stops a callback that keeps failing on its own from restarting the sign-in for ever. */
    private var callbackRestarts = 0

    /** The current main frame failed. WebView then finishes loading its own error page in its place, so a
     *  finished page counts as working only when no error came first. */
    private var loadFailed = false

    /** The current main frame answered 403; the finished page's URL says whether it was this panel's start page. */
    private var refused = false

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (view !is DashboardSurface || !host.isCurrent(view)) return true
        return !panelHaOAuthNavigationAllowed(haUrl, request.url.toString(), httpPort, panelHost)
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (view !is DashboardSurface || !host.isCurrent(view)) return
        // A refused start page (its one-time token had expired, say) is not a page anyone can act on, so it is
        // retried from a fresh start, with a fresh token, like a page that failed to load. A refusal from
        // Home Assistant or a proxy in front of it stays on screen as before.
        if (refused && isPanelHaOAuthStart(url, httpPort, panelHost)) retryOrGiveUp(view)
        refused = false
        // A page that loaded restores the budget: it counts failures in a row, not every hiccup of a long
        // sign-in, whose verdict would throw away what the person had typed.
        if (!loadFailed) loadRetries = 0
        loadFailed = false
        if (!isPanelHaOAuthCallback(url, httpPort, panelHost)) return
        view.evaluateJavascript("document.body&&document.body.dataset?document.body.dataset.haOauthStatus:\"\"") { result ->
            if (host.isCurrent(view)) callbackReported(view, result?.trim('"'))
        }
    }

    private fun callbackReported(view: DashboardSurface, status: String?) {
        when (status) {
            "success" -> host.onSignedIn(view)
            "failure" -> restartAfterFailedCallback(view)
        }
    }

    private fun restartAfterFailedCallback(view: DashboardSurface) {
        if (callbackRestarts >= CALLBACK_RESTARTS_MAX) {
            host.showUnreachable()
            return
        }
        callbackRestarts++
        Log.i(DashboardActivity.TAG, "panel sign-in callback failed — fresh sign-in $callbackRestarts/$CALLBACK_RESTARTS_MAX")
        // Long enough to read why, short enough that nobody is left waiting on a dead end.
        host.retryLater(view, CALLBACK_RESTART_MS)
    }

    // The error is never read: which failure it was does not change the retry.
    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError?) {
        if (view !is DashboardSurface || !host.isCurrent(view) || !request.isForMainFrame) return
        retryOrGiveUp(view)
    }

    // Which page refused is read from the finished page's URL in onPageFinished.
    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse?) {
        if (view !is DashboardSurface || !host.isCurrent(view) || !request.isForMainFrame) return
        refused = errorResponse?.statusCode == 403
    }

    /** Android ends the whole app, the panel's HTTP server with it, unless this answers for the dead page. */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        Log.w(DashboardActivity.TAG, "panel sign-in page's renderer gone (crash=${detail.didCrash()})")
        val current = view is DashboardSurface && host.isCurrent(view)
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        if (current) host.showUnreachable()
        return true
    }

    // --- A bundled engine's surface ---------------------------------------------------------------------

    /**
     * Have this panel's own sign-in pages in [surface] report their outcome: the HTTP status the page came
     * with and the callback's verdict, once the document is parsed. Before the first load.
     */
    fun reportFrom(surface: DashboardSurface) {
        val origins = setOf(PANEL_SIGN_IN_LOOPBACK_HOST, "localhost", panelHost.lowercase()).mapTo(sortedSetOf()) { "http://$it:$httpPort" }
        surface.addMessageListener(PAGE_REPORT, origins) { from, data, _: Uri, isMainFrame, _ ->
            if (isMainFrame && host.isCurrent(from)) pageReported(from, data)
        }
        surface.addDocumentStartScript(PAGE_REPORT_SCRIPT, origins)
    }

    /** One of the panel's own pages finished parsing in [view] and said how it went. */
    private fun pageReported(view: DashboardSurface, data: String?) {
        val report = runCatching { JSONObject(data.orEmpty()) }.getOrNull() ?: return
        val url = view.getUrl() ?: return
        if (report.optInt("http") == 403 && isPanelHaOAuthStart(url, httpPort, panelHost)) {
            retryOrGiveUp(view)
            // No engine error page follows a refusal, so nothing else would clear this.
            loadFailed = false
            return
        }
        loadRetries = 0
        if (isPanelHaOAuthCallback(url, httpPort, panelHost)) callbackReported(view, report.optString("status"))
    }

    /** What a bundled engine's sign-in surface reports. The panel's own pages speak through [reportFrom]. */
    fun surfaceEvents(): DashboardSurfaceEvents = object : DashboardSurfaceEvents {
        override fun gone(surface: DashboardSurface, crashed: Boolean, release: () -> Unit) {
            val current = host.isCurrent(surface)
            release()
            if (current) host.showUnreachable()
        }

        override fun loadAllowed(surface: DashboardSurface, url: String, mainFrame: Boolean) =
            host.isCurrent(surface) && panelHaOAuthNavigationAllowed(haUrl, url, httpPort, panelHost)

        override fun pageStarted(surface: DashboardSurface, url: String) = Unit
        override fun pageShown(surface: DashboardSurface, url: String) = Unit
        override fun historyChanged(surface: DashboardSurface, url: String) = Unit

        override fun pageFinished(surface: DashboardSurface) {
            if (!host.isCurrent(surface)) return
            val url = surface.getUrl().orEmpty()
            val failed = loadFailed
            loadFailed = false
            // The panel's own pages count as working only once they have reported.
            if (failed || isPanelHaOAuthStart(url, httpPort, panelHost) || isPanelHaOAuthCallback(url, httpPort, panelHost)) return
            loadRetries = 0
        }

        override fun loadFailed(surface: DashboardSurface, description: String) {
            if (host.isCurrent(surface)) retryOrGiveUp(surface)
        }

        override fun fileArrived(surface: DashboardSurface) = Unit
        override fun alert(surface: DashboardSurface, message: String, done: () -> Unit) = done()
        override fun confirm(surface: DashboardSurface, message: String, answer: (Boolean) -> Unit) = answer(false)
        override fun captureRequested(surface: DashboardSurface, request: CaptureRequest) = request.deny()
    }

    private fun retryOrGiveUp(view: DashboardSurface) {
        loadFailed = true
        // A main-frame error here is usually TRANSIENT: the sign-in start page is served by this panel's own
        // local HTTP server, which restarts briefly during a config reconfigure — exactly when a first-run
        // user is mid-setup. On hardware review that produced a terminal "sign-in unavailable" over a sign-in
        // the user may have been in the middle of. Retry quietly first; only a persistent failure earns the
        // verdict.
        if (loadRetries < LOAD_RETRIES_MAX) {
            loadRetries++
            Log.i(DashboardActivity.TAG, "panel sign-in page load failed — retry $loadRetries/$LOAD_RETRIES_MAX")
            host.retryLater(view, LOAD_RETRY_MS)
            return
        }
        host.showUnreachable()
    }

    companion object {
        const val LOAD_RETRIES_MAX = 4
        const val LOAD_RETRY_MS = 4_000L
        const val CALLBACK_RESTARTS_MAX = 5
        const val CALLBACK_RESTART_MS = 5_000L

        /** The object a bundled engine's sign-in pages report through. */
        const val PAGE_REPORT = "__panelSignIn"

        private const val PAGE_REPORT_SCRIPT =
            "(function(){function report(){try{var n=performance.getEntriesByType('navigation')[0];" +
                "$PAGE_REPORT.postMessage(JSON.stringify({http:n&&n.responseStatus||0," +
                "status:document.body&&document.body.dataset&&document.body.dataset.haOauthStatus||''}))}catch(e){}}" +
                "if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',report);else report();})()"
    }
}

/** The loopback host the on-panel sign-in falls back to when the panel has no LAN IPv4 address to name. */
internal const val PANEL_SIGN_IN_LOOPBACK_HOST = "127.0.0.1"

/**
 * The host the on-panel sign-in is opened on. Home Assistant's sign-in page names the address it hands the
 * credential to, so on 127.0.0.1 the owner read "You're about to give http://127.0.0.1:8888 access", which says
 * nothing about which device is asking. The panel's LAN IPv4 address names the panel when it has one.
 */
internal fun panelSignInHost(lanIpv4: String?): String =
    lanIpv4?.trim()?.takeIf(::isIpv4Literal) ?: PANEL_SIGN_IN_LOOPBACK_HOST

/** A dotted-quad IPv4 literal, never a host name. */
internal fun isIpv4Literal(host: String): Boolean {
    val parts = host.split('.')
    return parts.size == 4 && parts.all { part -> part.length in 1..3 && part.all(Char::isDigit) && part.toInt() <= 255 }
}

internal fun panelHaOAuthStartUrl(
    haUrl: String,
    httpPort: Int,
    panelHost: String = PANEL_SIGN_IN_LOOPBACK_HOST,
    startToken: String,
): String =
    "http://$panelHost:$httpPort$PANEL_SIGN_IN_START_PATH?ha_url=${URLEncoder.encode(haUrl.trim().trimEnd('/'), "UTF-8")}" +
        "&$HA_OAUTH_START_TOKEN_FIELD=${URLEncoder.encode(startToken, "UTF-8")}"

internal fun panelHaOAuthNavigationAllowed(
    configuredUrl: String,
    candidateUrl: String,
    httpPort: Int,
    panelHost: String = PANEL_SIGN_IN_LOOPBACK_HOST,
): Boolean = dashboardNavigationAllowed(configuredUrl, candidateUrl) || isPanelHaOAuthCallback(candidateUrl, httpPort, panelHost)

/** The panel's own callback, on the host the sign-in was started on (or loopback) and the current port. */
internal fun isPanelHaOAuthCallback(
    candidateUrl: String,
    httpPort: Int,
    panelHost: String = PANEL_SIGN_IN_LOOPBACK_HOST,
): Boolean = isPanelSignInPage(candidateUrl, httpPort, panelHost, HA_OAUTH_CALLBACK_PATH)

/** The panel's own sign-in start page, on the host the sign-in was started on (or loopback) and the current port. */
internal fun isPanelHaOAuthStart(
    candidateUrl: String,
    httpPort: Int,
    panelHost: String = PANEL_SIGN_IN_LOOPBACK_HOST,
): Boolean = isPanelSignInPage(candidateUrl, httpPort, panelHost, PANEL_SIGN_IN_START_PATH)

private const val PANEL_SIGN_IN_START_PATH = "/api/v1/ha/oauth/panel-start"

private fun isPanelSignInPage(candidateUrl: String, httpPort: Int, panelHost: String, path: String): Boolean = runCatching {
    val uri = URI(candidateUrl.trim())
    val scheme = uri.scheme?.lowercase() ?: return@runCatching false
    val host = uri.host?.lowercase() ?: return@runCatching false
    scheme == "http" &&
        host in setOf(PANEL_SIGN_IN_LOOPBACK_HOST, "localhost", panelHost.lowercase()) &&
        uri.port == httpPort &&
        uri.path == path
}.getOrDefault(false)
