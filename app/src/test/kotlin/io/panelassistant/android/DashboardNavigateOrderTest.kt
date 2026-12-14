package io.panelassistant.android

import android.content.Intent
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Invariant: on the built-in dashboard, the page the renderer loads is the outcome of the most recent accepted
 * `navigate` or `reload` command: the newest navigation's page, or home after a reload. Taking the pending target
 * and handing it back to a rebuild never brings back a target that a later command replaced or cleared.
 *
 * Every command goes through the HA-facing production dispatcher. The renderer side is its own intent handling
 * (`handleNewIntent`) with no WebView, which takes the pending target and hands it back to the build in progress; the
 * page that build loads is then read from the renderer's own `currentUrl`, which every admitted load uses. The later
 * commands arrive while the deliberate-restart notice is painted, which runs between the take and the hand-back.
 */
internal class DashboardNavigateOrderTest : PanelRuntimeRig() {
    private data class Case(val name: String, val reload: Boolean, val later: List<Pair<String, String>>, val loads: String)

    @Test(timeout = 120_000)
    fun theRendererLoadsTheOutcomeOfTheNewestCommand() {
        val navigateB = "navigate" to "/lovelace/b"
        val reload = "reload" to "PRESS"
        val cases = listOf(
            Case("a newer navigation arrives during a reload with no WebView", reload = true, later = listOf(navigateB), loads = "/lovelace/b"),
            Case("a newer navigation and then a reload arrive", reload = true, later = listOf(navigateB, reload), loads = HOME),
            Case("a reload arrives", reload = true, later = listOf(reload), loads = HOME),
            Case("control: a reload with nothing newer keeps the target", reload = true, later = emptyList(), loads = "/lovelace/a"),
            Case("control: a navigation alone with no WebView keeps the target", reload = false, later = emptyList(), loads = "/lovelace/a"),
        )
        val outcomes = cases.map { case ->
            val panel = rig()
            panel.start()
            try {
                DashboardRendererRig(setupQuestion = true).use { rig ->
                    val paint = DashboardStatusScreens::class.java.getDeclaredField("paintReloadCard").apply { isAccessible = true }
                    @Suppress("UNCHECKED_CAST")
                    val painted = paint.get(rig.statusScreens) as (androidx.appcompat.app.AppCompatActivity, android.view.View?, String) -> android.view.View
                    paint.set(rig.statusScreens, { a: androidx.appcompat.app.AppCompatActivity, v: android.view.View?, r: String ->
                        for ((channel, payload) in case.later) submitNative(panel, channel, payload) // Home Assistant's later commands
                        painted(a, v, r)
                    })
                    rig.phase = RendererPhase.NONE // a native status or admission screen owns the display
                    if (case.reload) submitNative(panel, "reload", "PRESS")
                    assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(panel, "navigate", "/lovelace/a"))
                    rig.relaunch(Intent()) // reaches the build, which reopens the setup question here
                    val currentUrl = DashboardActivity::class.java.getDeclaredMethod("currentUrl", Config::class.java, String::class.java)
                        .apply { isAccessible = true }
                    val url = currentUrl.invoke(rig.activity, rig.config, HOME.removePrefix("/")) as String
                    case.name to "/" + url.substringAfter("${DashboardRendererRig.HA}/").substringBefore('?')
                }
            } finally {
                panel.close()
                BuiltinDashboard.consumeReloadRequest()
                BuiltinDashboard.consumeReloadReason()
                BuiltinDashboard.navPath = null
            }
        }
        assertEquals(cases.map { it.name to it.loads }, outcomes)
    }

    private data class LiveCase(
        val name: String,
        val first: List<Pair<String, String>>,
        val later: List<Pair<String, String>>,
        val loads: List<String>,
        /** Commands accepted after the first page connected, before their relaunch arrives. */
        val beforeRelaunch: List<Pair<String, String>> = emptyList(),
        /** Android reports low memory in that window, and the renderer refreshes the page it shows. */
        val lowMemory: Boolean = false,
    )

    /**
     * The same invariant with the dashboard page live: each relaunch the commands cause is delivered to the
     * renderer's own intent handling, and the result is every `loadUrl` the page received. A reload accepted
     * while an older load is being chosen keeps its own relaunch: the older load does not satisfy it.
     */
    @Test(timeout = 120_000)
    fun aLivePageLoadsTheOutcomeOfTheNewestCommand() {
        val navigateA = "navigate" to "/lovelace/a"
        val reload = "reload" to "PRESS"
        val cases = listOf(
            LiveCase("a reload arrives while a navigation's load is chosen", first = listOf(reload, navigateA), later = listOf(reload),
                loads = listOf("/lovelace/a", HOME)),
            LiveCase("control: a reload after a navigation", first = listOf(navigateA, reload), later = emptyList(), loads = listOf(HOME)),
            LiveCase("control: a navigation after a reload", first = listOf(reload, navigateA), later = emptyList(), loads = listOf("/lovelace/a")),
            LiveCase("a low-memory refresh runs before a newer reload's relaunch", first = listOf(reload, navigateA), later = emptyList(),
                beforeRelaunch = listOf(reload), lowMemory = true, loads = listOf("/lovelace/a", HOME)),
            LiveCase("control: a newer reload's relaunch with no refresh", first = listOf(reload, navigateA), later = emptyList(),
                beforeRelaunch = listOf(reload), loads = listOf("/lovelace/a", HOME)),
        )
        val outcomes = cases.map { case ->
            val panel = rig()
            panel.start()
            try {
                DashboardRendererRig().use { rig ->
                    val page = RecordingWebView("${DashboardRendererRig.HA}$HOME", answerScripts = true)
                    rig.show(page)
                    rig.admitted(HOME.removePrefix("/"))
                    rig.phase = RendererPhase.CONNECTED
                    val paint = DashboardStatusScreens::class.java.getDeclaredField("paintReloadCard").apply { isAccessible = true }
                    @Suppress("UNCHECKED_CAST")
                    val painted = paint.get(rig.statusScreens) as (androidx.appcompat.app.AppCompatActivity, android.view.View?, String) -> android.view.View
                    var later = case.later
                    paint.set(rig.statusScreens, { a: androidx.appcompat.app.AppCompatActivity, v: android.view.View?, r: String ->
                        val now = later; later = emptyList()
                        for ((channel, payload) in now) submitNative(panel, channel, payload) // Home Assistant's later commands
                        painted(a, v, r)
                    })
                    for ((channel, payload) in case.first) submitNative(panel, channel, payload)
                    rig.relaunch(Intent()) // the first command's relaunch
                    rig.phase = RendererPhase.CONNECTED // the chosen page connected
                    for ((channel, payload) in case.beforeRelaunch) submitNative(panel, channel, payload)
                    if (case.lowMemory) rig.pace("onLowMemory") // the activity forwards Android's report here; the panel is dark
                    rig.phase = RendererPhase.CONNECTED
                    rig.relaunch(Intent()) // the later command's relaunch
                    case.name to page.calls.filter { it.startsWith("loadUrl ") }
                        .map { "/" + it.removePrefix("loadUrl ${DashboardRendererRig.HA}/").substringBefore('?') }
                }
            } finally {
                panel.close()
                BuiltinDashboard.consumeReloadRequest()
                BuiltinDashboard.consumeReloadReason()
                BuiltinDashboard.navPath = null
            }
        }
        assertEquals(cases.map { it.name to it.loads }, outcomes)
    }

    private companion object {
        const val HOME = "/lovelace/home"
    }
}
