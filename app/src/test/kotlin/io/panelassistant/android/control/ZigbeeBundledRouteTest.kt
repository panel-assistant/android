package io.panelassistant.android.control

import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** The Zigbee router on the bundled profiles drives the panel's own vendor gateway. */
class ZigbeeBundledRouteTest {
    private val fourXFiles = setOf("run.sh", "zgateway", "mosquitto")

    private class RadioDaemon(
        val vendor: HelperZigbeeState,
        val effects: FakeDaemon = FakeDaemon(mapOf("ZIGBEECONTAIN" to "OK")),
    ) : Daemon by effects {
        override fun zigbeeStateRead() = HelperZigbeeStateRead.Read(vendor)
        override fun zigbeeRole(): String = "Repeater"
    }

    private fun bundled(id: String) = BundledProfileFixtures.bundledById.getValue(id).profile()

    @Test fun bundledNspanelProRouterOnStartsTheVendorGateway() {
        val daemon = RadioDaemon(HelperZigbeeState(fourXFiles, running = false, guardRunning = false, packageVersion = null))
        val root = FakeRootShell()
        val controller = ZigbeeController(bundled("nspanel-pro"), root, daemon)

        assertTrue(controller.reconcile(desiredOn = true))

        assertTrue(root.singleAttempts.any { "run.sh" in it }, "the vendor 4.x gateway is started: ${root.singleAttempts}")
        assertFalse("ZIGBEECONTAIN" in daemon.effects.sent)
    }

    @Test fun routerOnFromTheMaintenanceReleaseLeavesARunningVendorGatewayAlone() {
        val daemon = RadioDaemon(
            HelperZigbeeState(fourXFiles, running = true, guardRunning = false, packageVersion = null),
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(bundled("nspanel-pro"), root, daemon)

        assertEquals(true, controller.running())
        assertTrue(controller.reconcile(desiredOn = true))

        assertEquals(emptyList(), daemon.effects.sent)
        assertTrue(root.singleAttempts.none { "run.sh" in it })
        assertTrue(root.ran.none { "guard_process" in it || "zgateway" in it })
    }

    @Test fun bundledGen2AndTpa10OfferNoRouterAsInTheMaintenanceRelease() {
        for (id in listOf("nspanel-pro-gen2", "tpa10")) {
            val daemon = RadioDaemon(HelperZigbeeState(emptySet(), running = false, guardRunning = false, packageVersion = null))
            val root = FakeRootShell()
            val profile = bundled(id)
            val controller = ZigbeeController(profile, root, daemon)

            assertFalse(profile.hasZigbeeRadio, id)
            assertFalse(controller.reconcile(desiredOn = true), id)
            assertTrue(root.ran.isEmpty() && root.singleAttempts.isEmpty(), id)
        }
    }
}
