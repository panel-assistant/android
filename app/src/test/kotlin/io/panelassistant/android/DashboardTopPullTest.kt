package io.panelassistant.android

import android.os.SystemClock
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardTopPullTest {
    // Start with nonzero uptime so the first pull cannot look like a rapid second pull.
    @Before fun startClock() = SystemClock.beginSensorTest()
    @After fun stopClock() = SystemClock.endSensorTest()

    @Test fun oneTopPullReloadsTheConnectedPage() {
        DashboardRendererRig().use { rig ->
            val view = RecordingWebView("${DashboardRendererRig.HA}/lovelace/lights")
            rig.show(view)
            rig.admitted()
            rig.phase = RendererPhase.CONNECTED
            rig.set("idleReturnLatch", DashboardIdleReturnPolicy.ReturnLatch())
            rig.call("onTopPull")
            assertEquals(1, view.calls.count { it == "reload" })
        }
    }
}
