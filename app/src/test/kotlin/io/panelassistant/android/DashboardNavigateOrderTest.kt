package io.panelassistant.android

import android.content.Intent
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Invariant: on the built-in dashboard, the page the renderer is left to load is the most recently accepted
 * `navigate`. Taking the pending target and handing it back to a rebuild never discards a newer target that
 * Home Assistant's command worker published in between.
 *
 * Each navigation goes through the HA-facing production dispatcher, which publishes the target and records it as the
 * panel's last navigation. The renderer side is its own intent handling with no WebView (a renderer being checked or rebuilt),
 * which takes the pending target and hands it back to the build in progress. A newer navigation arrives while
 * the deliberate-restart notice is painted, which runs between the take and the hand-back.
 */
internal class DashboardNavigateOrderTest : PanelRuntimeRig() {
    private data class Case(val name: String, val reload: Boolean, val newer: String?, val expected: String?)

    @Test(timeout = 120_000)
    fun theRendererIsLeftWithTheNewestAcceptedNavigation() {
        val cases = listOf(
            Case("a newer navigation arrives during a reload with no WebView", reload = true, newer = "/lovelace/b", expected = "/lovelace/b"),
            Case("control: a reload with nothing newer keeps the target", reload = true, newer = null, expected = "/lovelace/a"),
            Case("control: a navigation alone with no WebView keeps the target", reload = false, newer = null, expected = "/lovelace/a"),
        )
        val outcomes = cases.map { case ->
            val panel = rig()
            panel.start()
            try { DashboardRendererRig(setupQuestion = true).use { rig ->
                val paint = DashboardStatusScreens::class.java.getDeclaredField("paintReloadCard").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val painted = paint.get(rig.statusScreens) as (androidx.appcompat.app.AppCompatActivity, android.view.View?, String) -> android.view.View
                paint.set(rig.statusScreens, { a: androidx.appcompat.app.AppCompatActivity, v: android.view.View?, r: String ->
                    case.newer?.let { // Home Assistant's newer navigate, accepted by the command worker
                        assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(panel, "navigate", it))
                    }
                    painted(a, v, r)
                })
                rig.phase = RendererPhase.NONE // a native status or admission screen owns the display
                assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(panel, "navigate", "/lovelace/a"))
                if (case.reload) BuiltinDashboard.requestExplicitReload("test")
                rig.relaunch(Intent()) // reaches the build, which reopens the setup question here
                Triple(case.name, BuiltinDashboard.consumeNavPath(), panel.config.lastNavigate)
            } } finally {
                panel.close()
                BuiltinDashboard.consumeReloadRequest()
                BuiltinDashboard.consumeReloadReason()
            }
        }
        assertEquals(cases.map { Triple(it.name, it.expected, it.expected) }, outcomes)
    }
}
