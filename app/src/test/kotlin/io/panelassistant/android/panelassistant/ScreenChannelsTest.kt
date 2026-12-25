package io.panelassistant.android.panelassistant

import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.BuiltinDashboardSnapshot
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** What the state core says about the panel's screen: the page on it, and whether a picture can be taken now. */
internal class ScreenChannelsTest : PanelRuntimeRig() {
    @Test fun bothFollowTheDashboardOnScreen() {
        val rig = rig(
            navigation = InteractiveController(
                canSu = false, root = FakeRootShell(available = false, runResult = false), daemon = FakeDaemon(available = false),
                allowSuFallback = false,
                // As on a panel that can only copy its own dashboard window.
                dashboardSnapshot = BuiltinDashboardSnapshot({ true }, sdkInt = { 26 }),
            ),
        )
        rig.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
        val dashboard = BuiltinDashboard.acquireActivityOwner()
        val seen = ConcurrentHashMap<String, Observation>()
        rig.core.addStateSink { key, value -> seen[key] = value }
        BuiltinDashboard.setShownListener { rig.core.publishShown() }
        val unknown = Observation.NoReading(NoReadingReason.NOT_READABLE)
        try {
            BuiltinDashboard.setSnapshotCapture(dashboard) { ByteArray(1) }
            BuiltinDashboard.setShownRoute(dashboard, "/lovelace/kitchen")
            drainStatePump()
            assertEquals(Observation.Known("/lovelace/kitchen"), seen["current_route"])
            assertEquals("its window is not in front", Observation.Unavailable, seen["screenshot"])

            BuiltinDashboard.setActivityForeground(dashboard, true)
            drainStatePump()
            assertEquals(Observation.Known("ON"), seen["screenshot"])

            rig.config.setDashboardPackage("com.example.dashboard")
            rig.core.publishShown()
            drainStatePump()
            assertEquals("another dashboard app was chosen", unknown, seen["current_route"])

            rig.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
            BuiltinDashboard.releaseActivityOwner(dashboard)
            drainStatePump()
            assertEquals("no dashboard runs", unknown, seen["current_route"])
            assertEquals(Observation.Unavailable, seen["screenshot"])
        } finally {
            BuiltinDashboard.setShownListener(null)
            BuiltinDashboard.releaseActivityOwner(dashboard)
            rig.close()
        }
    }
}
