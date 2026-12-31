package io.panelassistant.android

import android.os.SystemClock
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.gesture.PanelGestureDispatcher
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import org.junit.Assert.assertEquals
import org.junit.Test

class LowMemorySignInTest {
    @Test fun lowMemoryPreservesSignInThroughActivityCallback() {
        DashboardRendererRig(prefs = mapOf("ha_url" to HA)).use { rig ->
            val page = RecordingWebView("$HA/auth/authorize?client_id=http%3A%2F%2F127.0.0.1%3A8888%2F")
            rig.signInUrl = HA
            rig.phase = RendererPhase.SIGN_IN
            rig.show(page, committed = null)
            rig.setPaced("screenAwake", false)
            rig.set("maintenanceFence", GuardDbActivityMaintenanceFence())
            rig.activity.onLowMemory()
            assertEquals(emptyList<String>(), page.calls)
            assertEquals(RendererPhase.SIGN_IN, rig.phase)
        }
    }

    @Test fun sameSignInIsPreservedBySiblingTrimCallback() {
        DashboardRendererRig(prefs = mapOf("ha_url" to HA)).use { rig ->
            val page = RecordingWebView("$HA/auth/authorize")
            rig.signInUrl = HA
            rig.phase = RendererPhase.SIGN_IN
            rig.show(page, committed = null)
            rig.setPaced("screenAwake", false)
            rig.set("maintenanceFence", GuardDbActivityMaintenanceFence())
            rig.pacer.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
            assertEquals(emptyList<String>(), page.calls)
        }
    }

    @Test fun dashboardStillReloadsUnderSameLowMemoryCallback() {
        DashboardRendererRig().use { rig ->
            val page = RecordingWebView("$HA/lovelace/0")
            rig.show(page)
            rig.phase = RendererPhase.CONNECTED
            rig.setPaced("screenAwake", false)
            rig.set("maintenanceFence", GuardDbActivityMaintenanceFence())
            rig.activity.onLowMemory()
            assertEquals(listOf("reload", "onResume", "resumeTimers"), page.calls)
        }
    }

    /** What a wave bound to Reload does to the page: it runs while the screen is off, whatever page is up. */
    private fun reloadWave(signIn: Boolean): List<String> {
        SystemClock.beginSensorTest() // the gesture is posted to the main thread
        try {
            DashboardRendererRig().use { rig ->
                val page = RecordingWebView(if (signIn) "$HA/auth/authorize" else "$HA/lovelace/0")
                if (signIn) rig.signInUrl = HA
                rig.phase = if (signIn) RendererPhase.SIGN_IN else RendererPhase.CONNECTED
                rig.show(page, committed = if (signIn) null else page.getUrl())
                rig.setPaced("screenAwake", false)
                val gestures = DashboardActivity::class.java.getDeclaredMethod("createGesturePage")
                    .apply { isAccessible = true }.invoke(rig.activity) as PanelGestureDispatcher.Page
                PanelGestureRuntime.setPage(rig.owner, gestures)
                try {
                    PanelGestureRuntime.dispatch(PanelGestures.WAVE, PanelGestures.RELOAD)
                    SystemClock.advanceSensorTest(1)
                } finally {
                    PanelGestureRuntime.clearPage(rig.owner)
                }
                return page.calls
            }
        } finally {
            SystemClock.endSensorTest()
        }
    }

    @Test fun aReloadWaveKeepsAHalfTypedSignIn() = assertEquals(emptyList<String>(), reloadWave(signIn = true))

    @Test fun aReloadWaveReloadsADashboard() = assertEquals("reload", reloadWave(signIn = false).firstOrNull())
}
