package io.panelassistant.android

import android.content.ContextWrapper
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The on-panel sign-in's page is served by the panel's own HTTP server, which restarts briefly during a
 * reconfigure, so a failed load is retried quietly a few times before the panel says the sign-in page is
 * unavailable. That verdict replaces the sign-in, and whatever the person had typed with it, so it must
 * take failures in a row, not every hiccup since the sign-in first appeared.
 */
class PanelHaSignInClientTest {
    private val retries = mutableListOf<Long>()
    private var unreachable = 0
    private var current = true
    private val client = PanelHaSignInClient(HA, 8889, object : PanelHaSignInClient.Host {
        override fun isCurrent(view: DashboardSurface) = current
        override fun retryLater(view: DashboardSurface, delayMs: Long) { retries += delayMs }
        override fun showUnreachable() { unreachable++ }
        override fun onSignedIn(view: DashboardSurface) = error("no sign-in completes here")
    })
    private val start = panelHaOAuthStartUrl(HA, 8889, startToken = "t")
    private val page = RecordingWebView(start)
    private val mainFrame = Proxy.newProxyInstance(
        WebResourceRequest::class.java.classLoader,
        arrayOf(WebResourceRequest::class.java),
    ) { _, method, _ -> if (method.name == "isForMainFrame") true else null } as WebResourceRequest

    /** WebView reports the failed main frame, then finishes loading its own error page in its place. */
    private fun failedLoad() {
        client.onReceivedError(page, mainFrame, null)
        client.onPageFinished(page, start)
    }

    private fun cleanLoad() = client.onPageFinished(page, start)

    @Test fun onlyTheCurrentPortCallbackCanInspectSignInCompletion() {
        for (port in listOf(":8888", ":8890", "")) {
            client.onPageFinished(page, "http://127.0.0.1$port/api/v1/ha/oauth/callback?state=s&code=c")
        }
        assertEquals("other local servers cannot complete this sign-in", emptyList<String>(), page.calls)

        client.onPageFinished(page, "http://127.0.0.1:8889/api/v1/ha/oauth/callback?state=s&code=c")
        assertEquals(listOf("evaluateJavascript"), page.calls)
    }

    @Test fun hiccupsWithAWorkingPageBetweenThemDoNotAddUp() {
        repeat(4) { failedLoad() }
        cleanLoad()
        repeat(4) { failedLoad() }

        assertEquals("every failure retried quietly", 8, retries.size)
        assertEquals("the sign-in stayed", 0, unreachable)
    }

    private class Gone : RenderProcessGoneDetail() {
        override fun didCrash() = true
        override fun rendererPriorityAtExit() = 0
    }

    /** Android ends the whole app when a WebView's client does not answer for its dead page. */
    @Test fun aSignInPageThatDiesGivesTheVerdictAndTheAppLivesOn() {
        assertTrue("the app is not ended", client.onRenderProcessGone(page, Gone()))
        assertEquals("the dead page is released", listOf("destroy"), page.calls)
        assertEquals("sign-in page unavailable, with its Retry", 1, unreachable)
    }

    @Test fun aSignInPageAlreadyReplacedDiesQuietly() {
        current = false
        assertTrue("the app is not ended", client.onRenderProcessGone(page, Gone()))
        assertEquals("the page that replaced it stays", 0, unreachable)
    }

    /** The panel's server refused the start page: its one-time token had expired before the page loaded. */
    private class Refused(private val status: Int) : WebResourceResponse("text/plain", "utf-8", null) {
        override fun getStatusCode() = status
    }

    private fun refusedLoad(status: Int, url: String) {
        client.onReceivedHttpError(page, mainFrame, Refused(status))
        client.onPageFinished(page, url)
    }

    @Test fun aRefusedStartPageIsRetriedFromAFreshStartLikeAFailedLoad() {
        repeat(4) { refusedLoad(403, start) }
        assertEquals("each refusal retried quietly", List(4) { PanelHaSignInClient.LOAD_RETRY_MS }, retries)
        refusedLoad(403, start)
        assertEquals("a refusal that keeps coming gives the verdict, once", 1, unreachable)
    }

    @Test fun aRefusalFromHomeAssistantOrAnotherErrorStaysOnScreen() {
        refusedLoad(403, "$HA/auth/authorize?client_id=x")
        refusedLoad(403, "http://127.0.0.1:8888/api/v1/ha/oauth/panel-start?ha_url=x")
        refusedLoad(400, start)
        cleanLoad()
        assertEquals("no restart replaces the sign-in in progress", emptyList<Long>(), retries)
        assertEquals(0, unreachable)
    }

    @Test fun everyLoadOfTheStartPageCarriesAFreshToken() {
        var issued = 0
        val signIn = PanelHaSignInClient(HA, 8889, object : PanelHaSignInClient.Host {
            override fun isCurrent(view: DashboardSurface) = true
            override fun retryLater(view: DashboardSurface, delayMs: Long) = Unit
            override fun showUnreachable() = Unit
            override fun onSignedIn(view: DashboardSurface) = Unit
        }, startToken = { "token-${++issued}" })

        assertTrue(signIn.startUrl().endsWith("&start_token=token-1"))
        assertNotEquals(signIn.startUrl(), signIn.startUrl())
        assertEquals(3, issued)
    }

    @Test fun fiveFailuresInARowGiveTheVerdict() {
        repeat(5) { failedLoad() }

        assertEquals(List(4) { PanelHaSignInClient.LOAD_RETRY_MS }, retries)
        assertEquals("sign-in page unavailable, once", 1, unreachable)
    }

    /** A sign-in page whose callback reports [status] the way the panel's callback page marks it. */
    private class CallbackPage(private val status: String) : SystemDashboardSurface(ContextWrapper(null)) {
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            resultCallback?.onReceiveValue("\"$status\"")
        }
    }

    private val callback = "http://127.0.0.1:8889/api/v1/ha/oauth/callback?state=s&code=c"

    @Test fun aFailedCallbackStartsAFreshSignInInsteadOfStrandingThePanel() {
        // An install restarted the panel's server mid sign-in, so the callback no longer knows the link.
        client.onPageFinished(CallbackPage("failure"), callback)

        assertEquals("a fresh sign-in, after a moment to read why", listOf(PanelHaSignInClient.CALLBACK_RESTART_MS), retries)
        assertEquals(0, unreachable)
    }

    @Test fun aCallbackThatKeepsFailingStopsRestarting() {
        repeat(PanelHaSignInClient.CALLBACK_RESTARTS_MAX + 1) { client.onPageFinished(CallbackPage("failure"), callback) }

        assertEquals(List(PanelHaSignInClient.CALLBACK_RESTARTS_MAX) { PanelHaSignInClient.CALLBACK_RESTART_MS }, retries)
        assertEquals("then the panel's verdict, once", 1, unreachable)
    }

    /**
     * Home Assistant's sign-in page names the address it hands the credential to. Opened on 127.0.0.1 it told
     * the owner "You're about to give http://127.0.0.1:8888 access" (ha-integration #31), so the sign-in opens on
     * the panel's LAN address, and the callback that comes back there must complete it.
     */
    @Test fun aSignInOpenedOnThePanelsLanAddressCompletesThere() {
        var signedIn = 0
        val restarts = mutableListOf<Long>()
        val lan = PanelHaSignInClient(HA, 8889, object : PanelHaSignInClient.Host {
            override fun isCurrent(view: DashboardSurface) = true
            override fun retryLater(view: DashboardSurface, delayMs: Long) { restarts += delayMs }
            override fun showUnreachable() { unreachable++ }
            override fun onSignedIn(view: DashboardSurface) { signedIn++ }
        }, panelHost = panelSignInHost("192.168.1.20"))

        val lanStart = lan.startUrl()
        assertTrue(lanStart, lanStart.startsWith("http://192.168.1.20:8889/api/v1/ha/oauth/panel-start?"))

        val otherPanel = RecordingWebView(lanStart)
        lan.onPageFinished(otherPanel, "http://192.168.1.21:8889/api/v1/ha/oauth/callback?state=s&code=c")
        assertEquals("another address's callback is not this sign-in's", emptyList<String>(), otherPanel.calls)

        lan.onPageFinished(CallbackPage("success"), "http://192.168.1.20:8889/api/v1/ha/oauth/callback?state=s&code=c")
        assertEquals("the callback on the panel's own address completes the sign-in", 1, signedIn)
        assertEquals(emptyList<Long>(), restarts)
    }

    @Test fun aSuccessfulCallbackHandsOverWithoutRestarting() {
        var signedIn = 0
        val signingIn = PanelHaSignInClient(HA, 8889, object : PanelHaSignInClient.Host {
            override fun isCurrent(view: DashboardSurface) = true
            override fun retryLater(view: DashboardSurface, delayMs: Long) { retries += delayMs }
            override fun showUnreachable() { unreachable++ }
            override fun onSignedIn(view: DashboardSurface) { signedIn++ }
        })
        signingIn.onPageFinished(CallbackPage("success"), callback)

        assertEquals(1, signedIn)
        assertEquals(emptyList<Long>(), retries)
    }

    // --- A bundled engine's surface: its pages report their own outcome ---------------------------------

    /** A surface that keeps what the sign-in installed, so a test can speak as the page. */
    private class ReportingSurface(var page: String) : RecordingWebView(page) {
        var listener: SurfaceMessageListener? = null
        var origins = emptySet<String>()
        override fun getUrl() = page
        override fun addMessageListener(name: String, origins: Set<String>, listener: SurfaceMessageListener) {
            this.listener = listener
            this.origins = origins
        }
        override fun addDocumentStartScript(source: String, origins: Set<String>) = SurfaceScript { }
        fun report(http: Int, status: String = "", mainFrame: Boolean = true) =
            listener!!.onMessage(this, """{"http":$http,"status":"$status"}""", android.net.DashboardPageOrigin(page), mainFrame) { }
    }

    private fun bundled(url: String) = ReportingSurface(url).also(client::reportFrom)

    @Test fun onABundledEngineARefusedStartPageIsRetriedWhicheverOrderItsEventsArrive() {
        val surface = bundled(start)
        val events = client.surfaceEvents()
        repeat(2) { surface.report(403); events.pageFinished(surface) }
        repeat(2) { events.pageFinished(surface); surface.report(403) }
        assertEquals("each refusal retried quietly", List(4) { PanelHaSignInClient.LOAD_RETRY_MS }, retries)
        surface.report(403)
        assertEquals("a refusal that keeps coming gives the verdict, once", 1, unreachable)
    }

    @Test fun onABundledEngineFailuresCountInARowAndAWorkingPageRestoresTheBudget() {
        val surface = bundled(start)
        val events = client.surfaceEvents()
        fun failed() { events.loadFailed(surface, "error"); events.pageFinished(surface) }
        repeat(4) { failed() }
        surface.report(200); events.pageFinished(surface)
        repeat(4) { failed() }
        assertEquals(8, retries.size)
        assertEquals("the sign-in stayed", 0, unreachable)
        failed()
        assertEquals(1, unreachable)
    }

    @Test fun onABundledEngineOnlyTheCallbackPagesOwnTopFrameCompletesTheSignIn() {
        var signedIn = 0
        val signingIn = PanelHaSignInClient(HA, 8889, object : PanelHaSignInClient.Host {
            override fun isCurrent(view: DashboardSurface) = true
            override fun retryLater(view: DashboardSurface, delayMs: Long) { retries += delayMs }
            override fun showUnreachable() { unreachable++ }
            override fun onSignedIn(view: DashboardSurface) { signedIn++ }
        }, panelHost = "192.168.1.20")
        val surface = ReportingSurface(signingIn.startUrl()).also(signingIn::reportFrom)
        assertEquals(
            setOf("http://127.0.0.1:8889", "http://localhost:8889", "http://192.168.1.20:8889"), surface.origins,
        )

        surface.report(200, "success")
        assertEquals("the start page cannot claim the sign-in", 0, signedIn)
        surface.page = "http://192.168.1.20:8889/api/v1/ha/oauth/callback"
        surface.report(200, "success", mainFrame = false)
        assertEquals("nor can a frame inside the callback", 0, signedIn)
        surface.report(200, "success")
        assertEquals(1, signedIn)

        surface.report(400, "failure")
        assertEquals("a failed callback starts a fresh sign-in", listOf(PanelHaSignInClient.CALLBACK_RESTART_MS), retries)
    }

    @Test fun onABundledEngineTheSignInStaysOnHomeAssistantAndThePanelsCallback() {
        val surface = bundled(start)
        val events = client.surfaceEvents()
        assertTrue(events.loadAllowed(surface, "$HA/auth/authorize?client_id=x", mainFrame = true))
        assertTrue(events.loadAllowed(surface, callback, mainFrame = true))
        assertEquals(false, events.loadAllowed(surface, "https://example.com/", mainFrame = true))
    }
}
