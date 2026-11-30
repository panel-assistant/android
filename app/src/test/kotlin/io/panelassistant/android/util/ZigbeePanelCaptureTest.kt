package io.panelassistant.android.util

import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeGatewayLayout
import io.panelassistant.android.control.fakeProfile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Exact helper replies captured on 2026-11-30 with helper 1.17 on two Sonoff panels, read through
 * [ZigbeeController.observe] the way the service reads them. Before the helper fix every Sonoff panel
 * answered `ERR` (zygote's NUL-padded cmdline failed the process scan), which is the unknown case below.
 */
class ZigbeePanelCaptureTest {
    private val version = "HELPER version=1.17.0 proto=1.17"

    private fun observe(reply: String): Pair<io.panelassistant.android.control.ZigbeeObservation, ZigbeeReadFixture> {
        val wire = ZigbeeReadFixture().also { it.version = version; it.replies["ZIGBEESTATE"] = reply.toByteArray() }
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = "/vendor/bin/siliconlabs_host"), root, wire.client)
        return controller.observe(includeRole = false).also { assertNoZigbeeRootReads(root) } to wire
    }

    @Test fun firmware156ManagedGatewayReadsRunning() {
        // NSPanel 86, display firmware 1.5.6: NSPPT-managed layout, gateway and guard running.
        val (observed, _) = observe(
            "ZIGBEESTATE 1\nmanaged=1\nguard=1\nrun=1\nbinary=1\nbroker=1\npackage_marker=1\nrunning=1\n" +
                "guard_running=1\npackage=736f6e6f66662d76332e372e312e303a736f6e6f66662d332e372e31\nEND\n",
        )
        assertTrue(observed.probeSucceeded)
        assertTrue(observed.present)
        assertTrue(observed.running)
        assertEquals(ZigbeeGatewayLayout.MANAGED, observed.layout)
        assertEquals("sonoff 3.7.1", observed.driver)
    }

    @Test fun firmware4012VendorLayoutReadsStopped() {
        // NSPanel 86, display firmware 4.0.12: run.sh, zgateway and mosquitto only; nothing running.
        val (observed, _) = observe(
            "ZIGBEESTATE 1\nmanaged=0\nguard=0\nrun=1\nbinary=1\nbroker=1\npackage_marker=0\nrunning=0\n" +
                "guard_running=0\npackage=\nEND\n",
        )
        assertTrue(observed.probeSucceeded)
        assertTrue(observed.present)
        assertFalse(observed.running)
        assertEquals(ZigbeeGatewayLayout.VENDOR_4X, observed.layout)
        assertEquals("vendor-native 4.x", observed.driver)
    }

    @Test fun theRefusalEveryPanelSentBeforeTheFixStaysUnknown() {
        val (observed, wire) = observe("ERR\n")
        assertFalse(observed.probeSucceeded)
        assertEquals(listOf("ZIGBEESTATE"), wire.bytes.map { it.second })
    }
}
