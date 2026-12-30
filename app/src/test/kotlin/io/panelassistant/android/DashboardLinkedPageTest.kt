package io.panelassistant.android

import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What becomes of a page a dashboard link opened on the owner's own Home Assistant. The taps and the page's
 * progress reach the app through the WebView client it installs; the panel's clock is virtual.
 */
class DashboardLinkedPageTest {
    private val rig = DashboardRendererRig(DashboardRendererRig.SIGNED_IN + ("device_local_setup_ever_completed" to true))
    private val home = "$HA/lovelace/0"
    private val web = Browser()

    /** What the owner would see happen to the page by itself, in order. */
    private val interruptions
        get() = web.calls.filter { it == "reload" || it == "destroy" || it.startsWith("load") } + rig.blocked.map { "notice $it" }

    @Before fun aDashboardIsShowing() {
        SystemClock.beginSensorTest()
        Uri.beginAddressTest()
        rig.activity.withDensity(1f)
        rig.install()
        rig.show(web)
        rig.admitted()
        rig.phase = RendererPhase.NONE
        rig.loader.open(web, rig.config, home)
        rig.pacer.loadStarted()
        SystemClock.advanceSensorTest(2_000)
        assertEquals("the dashboard is up", RendererPhase.CONNECTED, rig.phase)
        rig.covers.clear() // the loading screen has lifted; the JVM's views cannot take themselves down
        web.calls.clear()
    }

    @After fun close() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        BuiltinDashboard.consumeNavPath()
        RendererAdmissionRuntime.reset()
        rig.close()
    }

    /** A page or picture from Home Assistant's www folder has no frontend in it, and nothing is wrong with it. */
    @Test fun aPageStoredInHomeAssistantStaysOpenWhenALinkOpensIt() {
        tap("$HA/local/floorplan.html", hasFrontend = false)
        rig.frameRequests.last().invoke(null)
        SystemClock.advanceSensorTest(2_000)
        assertEquals("the old frame has lifted", 0, rig.covers.size)
        assertFalse("the page did not claim a dashboard connection", rig.phase == RendererPhase.CONNECTED)
        rig.pacer.onScreenChanged(false)
        rig.pacer.onScreenChanged(true)
        SystemClock.advanceSensorTest(60_000)
        assertEquals("the page is left alone", emptyList<String>(), interruptions)
        assertEquals("$HA/local/floorplan.html", rig.shownPage.shown)
    }

    @Test fun aLocalPageStaysOpenWhenTheBundledEngineReportsItsStartBeforeAskingToLoad() {
        val local = "$HA/local/floorplan.html"
        val engine = rig.engineEvents()
        engine.pageStarted(web, local)
        assertTrue(engine.loadAllowed(web, local, true))
        engine.pageShown(web, local)
        engine.pageFinished(web)
        SystemClock.advanceSensorTest(60_000)
        assertEquals("the local page is left alone", emptyList<String>(), interruptions)
        assertEquals(local, rig.shownPage.shown)
        assertEquals("the previous dashboard has lifted", 0, rig.covers.size)
    }

    @Test fun aLocalPageShowingAnHttpErrorIsRetriedAndStaysOpenWhenTheServerRecovers() {
        recoverLocalPage()
        SystemClock.advanceSensorTest(30_000)
        assertEquals("only the failed response needs a retry", listOf("reload"), interruptions)
    }

    @Test fun aRecoveredLocalPageClearsTheReloadCardWithoutAFrontendConnection() {
        // The next card's painter receives the previous card if it is still on screen.
        val replacedCard = mutableListOf<Boolean>()
        val paint: (AppCompatActivity, View?, String) -> View = { _, previous, _ ->
            replacedCard += previous != null
            DashboardRendererRig.allocate(View::class.java)
        }
        DashboardStatusScreens::class.java.getDeclaredField("paintReloadCard").apply { isAccessible = true }
            .set(rig.statusScreens, paint)

        recoverLocalPage()
        assertFalse("no dashboard connected", rig.phase == RendererPhase.CONNECTED)
        rig.statusScreens.announceDeliberateRestart("next reload")
        assertEquals("the retry card was taken down before the next notice", listOf(false, false), replacedCard)
    }

    @Test fun theDashboardAfterARecoveredLocalPageGetsItsOwnRetry() {
        recoverLocalPage()
        web.calls.clear()
        tap("$HA/dashboard-kitchen/0", hasFrontend = false)
        SystemClock.advanceSensorTest(30_000)
        assertEquals("a first stall gets a reload", listOf("reload"), interruptions)
        SystemClock.advanceSensorTest(10_000)
        assertEquals(
            "the normal second deadline still applies",
            listOf("reload", "notice ${AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED}"),
            interruptions,
        )
    }

    private fun recoverLocalPage() {
        val local = "$HA/local/floorplan.html"
        tap(local, hasFrontend = false, failedRequest = Link(local))
        SystemClock.advanceSensorTest(30_000)
        assertEquals(listOf("reload"), interruptions)
        assertEquals(local, rig.shownPage.shown)
    }

    @Test fun anHttpErrorForAnImageLeavesTheLocalPageAlone() {
        val local = "$HA/local/floorplan.html"
        tap(local, hasFrontend = false, failedRequest = Link("$HA/local/image.png", mainFrame = false))
        SystemClock.advanceSensorTest(60_000)
        assertEquals(emptyList<String>(), interruptions)
        assertEquals(local, rig.shownPage.shown)
    }

    @Test fun leavingTheLocalPageRestoresDashboardRecovery() {
        tap("$HA/local/floorplan.html", hasFrontend = false)
        SystemClock.advanceSensorTest(2_000)
        tap("$HA/dashboard-kitchen/0?from=/local/example", hasFrontend = false)
        SystemClock.advanceSensorTest(60_000)
        assertEquals(listOf("reload", "notice ${AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED}"), interruptions)
    }

    @Test fun aLateLocalCommitCannotStopRecoveryForTheNextDashboard() {
        val client = rig.webViewClient()
        val local = "$HA/local/floorplan.html"
        assertFalse(client.shouldOverrideUrlLoading(web, Link(local)))
        client.onPageStarted(web, local, null)
        tap("$HA/dashboard-kitchen/0", hasFrontend = false)
        client.onPageCommitVisible(web, local)
        SystemClock.advanceSensorTest(60_000)
        assertEquals(listOf("reload", "notice ${AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED}"), interruptions)
    }

    @Test fun anotherDashboardStaysOpenWhenALinkOpensIt() {
        tap("$HA/dashboard-kitchen/0", hasFrontend = true)
        SystemClock.advanceSensorTest(60_000)
        assertEquals("the page is left alone", emptyList<String>(), interruptions)
        assertEquals("$HA/dashboard-kitchen/0", rig.shownPage.shown)
    }

    /** The recovery the page above must not lose for dashboards: one that is drawn but never speaks is broken. */
    @Test fun aDashboardWhoseFrontendNeverSpeaksIsStillRetriedAndReported() {
        tap(home, hasFrontend = false)
        SystemClock.advanceSensorTest(60_000)
        assertEquals(listOf("reload", "notice ${AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED}"), interruptions)
    }

    private fun tap(url: String, hasFrontend: Boolean, failedRequest: Link? = null) {
        assertFalse("the link opens on the panel", rig.webViewClient().shouldOverrideUrlLoading(web, Link(url)))
        web.go(url, hasFrontend, failedRequest)
    }

    /** The engine's side: every load it is asked for draws and finishes, and only a frontend then connects. */
    private inner class Browser : RecordingWebView(null) {
        private val engine: Handler = DashboardRendererRig.allocate(Handler::class.java)
        private var address = home
        private var hasFrontend = true

        override fun getUrl() = address
        override fun loadUrl(url: String) { super.loadUrl(url); go(url, hasFrontend = true) }
        override fun reload() { super.reload(); go(address, hasFrontend) }

        fun go(url: String, hasFrontend: Boolean, failedRequest: Link? = null) {
            address = url
            this.hasFrontend = hasFrontend
            engine.postDelayed({
                val client = rig.webViewClient()
                client.onPageStarted(this, url, null)
                if (failedRequest != null) client.onReceivedHttpError(this, failedRequest, Unavailable())
                client.doUpdateVisitedHistory(this, url, false)
                client.onPageCommitVisible(this, url)
                client.onPageFinished(this, url)
                if (hasFrontend) rig.connected()
            }, 1_000)
        }
    }

    private class Unavailable : WebResourceResponse("text/html", "utf-8", null) {
        override fun getStatusCode() = 503
    }

    private class Link(private val url: String, private val mainFrame: Boolean = true) : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }
}
