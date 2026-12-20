package io.panelassistant.android

import android.content.Intent
import io.panelassistant.android.control.BuiltinDashboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: the Overview's Dashboard button pressed while a connected built-in page is in front sends that page to
 * its home dashboard over the bus and never reloads it (a reload took about 4 s to cards and up to 10 s to cameras on
 * a test panel, 2026-12-18). The activity decides from its own page, so a page that is not connected keeps the
 * reload, which is the only thing that recovers it, and a full reload already pending is never softened.
 */
internal class DashboardButtonHomeReturnTest {
    @After fun clear() {
        BuiltinDashboard.consumeReloadRequest()
        BuiltinDashboard.consumeReloadReason()
        BuiltinDashboard.navPath = null
    }

    private class Outcome(val loads: List<String>, val busSends: List<String>, val notices: List<String>)

    /** [liveBus]: give the bridge a live bus session, so a navigation sent to the frontend is seen. The rig cannot run
     *  a full load on a live session (the new document's bus rotation needs resources), so only the bus case has one. */
    private fun press(
        connected: Boolean,
        liveBus: Boolean = false,
        surface: (RecordingWebView) -> DashboardSurface = { it },
        requests: () -> Unit,
    ): Outcome = DashboardRendererRig().use { rig ->
        val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace/other", answerScripts = true)
        // A bridge with a live bus session, so a navigation that reaches the frontend is seen as a script sent to it.
        val scripts = mutableListOf<String>()
        val busView = object : SystemDashboardSurface(android.content.ContextWrapper(null)) {
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                scripts += script
            }
        }
        val host = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "rendererCurrent", "routeCurrent" -> true
                "currentWeb" -> busView
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as DashboardFrontendBridge.Host
        val bridge = DashboardFrontendBridge(
            rig.get("main") as android.os.Handler, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()), host,
        )
        fun field(name: String) = DashboardFrontendBridge::class.java.getDeclaredField(name).apply { isAccessible = true }
        val bus = field("externalBus").get(bridge) as ExternalBusController
        field("session").set(bridge, bus.beginDocument(rendererGeneration = 1L, kioskEnabled = false))
        if (liveBus) rig.set("bridge", bridge)
        rig.set("idleReturnLatch", DashboardIdleReturnPolicy.ReturnLatch())
        rig.show(surface(page))
        rig.admitted(HOME)
        rig.phase = if (connected) RendererPhase.CONNECTED else RendererPhase.RECONNECTING
        requests()
        rig.relaunch(Intent())
        Outcome(
            loads = page.calls.filter { it.startsWith("loadUrl ") }
                .map { it.removePrefix("loadUrl ${DashboardRendererRig.HA}/").substringBefore('?') },
            busSends = scripts.filter { "navigate" in it },
            notices = rig.reloadNotices.toList(),
        )
    }

    private fun dashboardButton() = BuiltinDashboard.requestExplicitReload("", homeOverBus = true)

    @Test(timeout = 120_000)
    fun aNewerDestinationWinsOverTheButtonOnAConnectedPage() {
        val destination = "lovelace/kitchen"
        val out = press(connected = true, liveBus = true) {
            dashboardButton()
            BuiltinDashboard.navPath = destination
        }
        assertEquals("no page load", emptyList<String>(), out.loads)
        assertTrue(destination in out.busSends.single())
        assertTrue(out.notices.isEmpty())
    }

    @Test(timeout = 120_000)
    fun aPressKeepsThePendingLearningReloadReason() {
        val out = press(connected = true) {
            BuiltinDashboard.requestExplicitReload(BuiltinDashboard.LEARNING_RELOAD_REASON)
            dashboardButton()
        }
        assertEquals(listOf(HOME), out.loads)
        assertEquals(listOf(BuiltinDashboard.LEARNING_RELOAD_REASON), out.notices)
    }

    @Test(timeout = 120_000)
    fun aConnectedPageGoesHomeOverTheBusWithoutALoad() {
        val out = press(connected = true, liveBus = true) { dashboardButton() }
        assertEquals("no page load", emptyList<String>(), out.loads)
        assertEquals("one navigation sent to the frontend", 1, out.busSends.size)
        assertTrue(HOME in out.busSends.single())
        assertEquals("no restart notice", 0, out.notices.size)
    }

    @Test(timeout = 120_000)
    fun aPageThatIsNotConnectedIsReloadedHome() {
        val out = press(connected = false) { dashboardButton() }
        assertEquals(listOf(HOME), out.loads)
        assertTrue("a reload announces itself", out.notices.isNotEmpty())
    }

    @Test(timeout = 120_000)
    fun aPressNeverSoftensAFullReloadAlreadyPending() {
        val out = press(connected = true) { BuiltinDashboard.requestExplicitReload(""); dashboardButton() }
        assertEquals("the full reload still loads home", listOf(HOME), out.loads)
    }

    @Test(timeout = 120_000)
    fun controlAReloadStillLoadsTheHomePage() {
        val out = press(connected = true) { BuiltinDashboard.requestExplicitReload("") }
        assertEquals(listOf(HOME), out.loads)
        assertTrue("a reload announces itself", out.notices.isNotEmpty())
    }

    /** A bundled engine's surface is no WebView: the reload must not treat it as one. */
    private class BundledEngineSurface(page: RecordingWebView) : DashboardSurface by page

    @Test(timeout = 120_000)
    fun aReloadLoadsHomeOnASurfaceThatIsNotAWebView() {
        val out = press(connected = false, surface = ::BundledEngineSurface) { dashboardButton() }
        assertEquals(listOf(HOME), out.loads)
    }

    private companion object {
        const val HOME = "lovelace/home"
    }
}
