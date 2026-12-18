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
 * a test panel, 2026-12-18). A page that is not connected keeps the reload, which is the only thing that recovers it.
 */
internal class DashboardButtonHomeReturnTest {
    @After fun clear() {
        BuiltinDashboard.consumeHomeReturn()
        BuiltinDashboard.consumeReloadRequest()
        BuiltinDashboard.consumeReloadReason()
        BuiltinDashboard.navPath = null
    }

    private fun press(connected: Boolean, request: () -> Unit): Pair<List<String>, List<String>> =
        DashboardRendererRig().use { rig ->
            val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace/other", answerScripts = true)
            rig.set("idleReturnLatch", DashboardIdleReturnPolicy.ReturnLatch())
            rig.show(page)
            rig.admitted(HOME)
            rig.phase = if (connected) RendererPhase.CONNECTED else RendererPhase.RECONNECTING
            request()
            rig.relaunch(Intent())
            val loads = page.calls.filter { it.startsWith("loadUrl ") }
                .map { it.removePrefix("loadUrl ${DashboardRendererRig.HA}/").substringBefore('?') }
            loads to listOfNotNull(rig.get("appNavigatedDashboardRoute") as String?) + rig.reloadNotices.map { "notice" }
        }

    @Test(timeout = 120_000)
    fun aConnectedPageGoesHomeWithoutALoad() {
        val (loads, seen) = press(connected = true) { BuiltinDashboard.requestHomeReturn() }
        assertEquals("no page load", emptyList<String>(), loads)
        assertEquals("aimed at home over the bus, with no restart notice", listOf(HOME), seen)
    }

    @Test(timeout = 120_000)
    fun controlAReloadStillLoadsTheHomePage() {
        val (loads, seen) = press(connected = true) { BuiltinDashboard.requestExplicitReload("") }
        assertEquals(listOf(HOME), loads)
        assertTrue("a reload announces itself", "notice" in seen)
    }

    private companion object {
        const val HOME = "lovelace/home"
    }
}
