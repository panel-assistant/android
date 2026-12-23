package io.panelassistant.android

import android.net.Uri
import android.os.SystemClock
import android.webkit.DashboardRefusedWebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardRendererRefusedLoadTest {
    @Test fun refusedMainFrameRetriesWithAFreshDashboardLoadWithoutAWake() = Scenario().use { panel ->
        panel.finishHealthyLoad()
        panel.refuseMainFrame()
        assertEquals(listOf("loadData"), panel.navigations)

        panel.watchdog.advanceBy(4_999)
        assertEquals(listOf("loadData"), panel.navigations)
        panel.watchdog.advanceBy(1)
        assertEquals(
            "the watchdog should load Home Assistant instead of reloading the local reconnecting document",
            listOf("loadData", RETRY_NAVIGATION),
            panel.navigations,
        )
    }

    @Test fun refusalDoesNotMoveThePendingLoadDeadline() = Scenario().use { panel ->
        panel.rig.pacer.loadStarted()
        panel.web.calls.clear()
        panel.watchdog.advanceBy(10_000)
        panel.refuseMainFrame()
        panel.watchdog.advanceBy(14_999)
        assertEquals(listOf("loadData"), panel.navigations)

        panel.watchdog.advanceBy(1)
        assertEquals(listOf("loadData", RETRY_NAVIGATION), panel.navigations)
    }

    @Test fun refusalWhileDarkWaitsForWake() = Scenario().use { panel ->
        panel.finishHealthyLoad()
        panel.rig.pacer.onScreenChanged(false)
        panel.web.calls.clear()
        panel.refuseMainFrame()
        assertEquals("a dark refusal must not start a retry timer", 0, panel.watchdog.pending)

        panel.watchdog.advanceBy(60_000)
        assertEquals(listOf("loadData"), panel.navigations)
        panel.rig.pacer.onScreenChanged(true)
        panel.watchdog.advanceBy(25_000)

        assertEquals(listOf("loadData", RETRY_NAVIGATION), panel.navigations)
    }

    /** The page behind the notice is no longer Home Assistant's: nothing it still sends counts, and no retry reloads it. */
    @Test fun anOutageLetsGoOfThePageBehindIt() = Scenario().use { panel ->
        val session = panel.finishHealthyLoad()
        panel.client.onReceivedError(panel.web, Request(mainFrame = true), DashboardRefusedWebResourceError())
        assertNull(panel.rig.shownPage.shown)
        assertFalse(panel.rig.bridge.current(panel.rig.generation, session))
    }

    @Test fun aRefusedLoginLetsGoOfThePageBehindIt() = Scenario().use { panel ->
        val session = panel.finishHealthyLoad()
        panel.rig.withoutPhoneSignIn()
        panel.rig.call("latchAuthFailure", "test: login refused")
        assertEquals(listOf("loadData"), panel.navigations)
        assertFalse(panel.rig.bridge.current(panel.rig.generation, session))
    }

    /** The notice's own text cannot be drawn on the JVM; the blank page behind it is drawn with it. */
    @Test fun aNewThemeRedrawsThePageBehindTheNoticeWithoutRestartingTheOutage() = Scenario().use { panel ->
        SystemClock.beginSensorTest()
        try {
            SystemClock.advanceSensorTest(60_000)
            panel.finishHealthyLoad()
            panel.rig.statusScreens.convergeStatusTheme()
            assertEquals("Home Assistant's own page is not redrawn", emptyList<String>(), panel.navigations)

            panel.refuseMainFrame()
            val since = panel.rig.outageSince
            assertTrue(since > 0L)
            SystemClock.advanceSensorTest(30_000)
            panel.rig.statusScreens.convergeStatusTheme()
            assertEquals(listOf("loadData", "loadData"), panel.navigations)
            assertEquals(since, panel.rig.outageSince)

            panel.finishHealthyLoad()
            assertEquals("the next outage counts from its own start", 0L, panel.rig.outageSince)
        } finally {
            SystemClock.endSensorTest()
        }
    }

    @Test fun aRefusedSubresourceLeavesTheHealthyDashboardAlone() = Scenario().use { panel ->
        panel.finishHealthyLoad()
        panel.client.onReceivedError(panel.web, Request(mainFrame = false), DashboardRefusedWebResourceError())
        assertEquals(RendererPhase.CONNECTED, panel.rig.phase)
        assertEquals(emptyList<String>(), panel.navigations)
        assertEquals("a subresource error must not start a retry timer", 0, panel.watchdog.pending)

        panel.watchdog.advanceBy(60_000)
        assertEquals(emptyList<String>(), panel.navigations)
    }

    private class Scenario : AutoCloseable {
        val rig = DashboardRendererRig()
        val web = RecordingWebView("$HA/lovelace")
        val navigations: List<String>
            get() = web.calls.filter { it == "loadData" || it == "reload" || it.startsWith("loadUrl ") }
        val watchdog = WatchdogClock()
        private val generation = rig.generation
        val client: WebViewClient

        init {
            rig.phase = RendererPhase.NONE
            rig.setCover("dark", { true })
            rig.show(web)
            rig.admitted()
            rig.setPaced("postWatchdog", watchdog.post)
            rig.setPaced("cancelWatchdog", watchdog.cancel)
            client = rig.webViewClient()
        }

        fun finishHealthyLoad(): ExternalBusController.Session {
            rig.pacer.loadStarted()
            val session = rig.bridge.beginDocument(web, rig.config, generation)
            rig.call("onConnectionStatus", ExternalBusProtocol.ConnectionEvent.CONNECTED, generation, session)
            web.calls.clear()
            return session
        }

        fun refuseMainFrame() {
            client.onReceivedError(web, Request(mainFrame = true), DashboardRefusedWebResourceError())
            // WebView starts the replacement local document after the error callback.
            client.onPageStarted(web, "data:text/html,reconnecting", null)
            client.onPageCommitVisible(web, "data:text/html,reconnecting")
        }

        override fun close() = rig.close()
    }

    private class WatchdogClock {
        private var now = 0L
        private val tasks = mutableListOf<Pair<Runnable, Long>>()
        val pending: Int get() = tasks.size
        val post: (Runnable, Long) -> Boolean = { task, delay -> tasks.add(task to now + delay) }
        val cancel: (Runnable) -> Unit = { task -> tasks.removeAll { it.first === task } }

        fun advanceBy(elapsed: Long) {
            val end = now + elapsed
            while (true) {
                val next = tasks.minByOrNull { it.second }?.takeIf { it.second <= end } ?: break
                tasks.remove(next)
                now = next.second
                next.first.run()
            }
            now = end
        }
    }

    private companion object {
        const val RETRY_NAVIGATION = "loadUrl $HA/lovelace?external_auth=1"
    }

    private class Request(private val mainFrame: Boolean) : WebResourceRequest {
        override fun isForMainFrame() = mainFrame
        override fun getUrl(): Uri = error("The callback does not read the URL")
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

}
