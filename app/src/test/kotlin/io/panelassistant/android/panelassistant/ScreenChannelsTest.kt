package io.panelassistant.android.panelassistant

import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.platform.DashboardSnapshotCapture
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** What the state core says about the panel's screen: the page on it, and whether a picture can be asked for. */
internal class ScreenChannelsTest : PanelRuntimeRig() {
    @Test fun thePageIsTheRunningDashboardsAndThePictureNeedsACaptureRoute() {
        var capture = false
        val rig = rig(
            navigation = InteractiveController(
                canSu = false, root = FakeRootShell(available = false, runResult = false), daemon = FakeDaemon(available = false), allowSuFallback = false,
                dashboardSnapshot = object : DashboardSnapshotCapture {
                    override fun canOffer(builtinDashboardConfigured: Boolean?) = capture
                },
            ),
        )
        val dashboard = BuiltinDashboard.acquireActivityOwner()
        try {
            val seen = ConcurrentHashMap<String, Observation>()
            rig.core.addStateSink { key, value -> seen[key] = value }
            BuiltinDashboard.setShownRoute(dashboard, "/lovelace/kitchen")
            rig.core.publishCurrentRoute()
            rig.core.reconcile("screenshot")
            drainStatePump()
            assertEquals(Observation.Known("/lovelace/kitchen"), seen["current_route"])
            assertEquals("no route can capture", Observation.Unavailable, seen["screenshot"])

            capture = true
            BuiltinDashboard.releaseActivityOwner(dashboard)
            rig.core.publishCurrentRoute()
            rig.core.reconcile("screenshot")
            drainStatePump()
            assertEquals("no dashboard runs", Observation.NoReading(NoReadingReason.NOT_READABLE), seen["current_route"])
            assertEquals(Observation.Known("ON"), seen["screenshot"])
        } finally {
            BuiltinDashboard.releaseActivityOwner(dashboard)
            rig.close()
        }
    }
}
