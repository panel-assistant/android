package io.panelassistant.android.control

import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.platform.HelperEzspJoinReply
import io.panelassistant.android.platform.HelperEzspState
import io.panelassistant.android.platform.HelperEzspStatus
import io.panelassistant.android.platform.HelperEzspStatusRead
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/**
 * The Zigbee router on the bundled profiles drives the panel's own vendor gateway. The helper's native
 * EZSP router is never started, and one left running by an earlier build is stopped so the vendor
 * gateway can have the radio back.
 */
class ZigbeeBundledRouteTest {
    private val fourXFiles = setOf("run.sh", "zgateway", "mosquitto")

    private class RadioDaemon(
        var vendor: HelperZigbeeState,
        var native: HelperEzspStatusRead = HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.STOPPED)),
        val effects: FakeDaemon = FakeDaemon(mapOf("ZIGBEECONTAIN" to "OK")),
    ) : Daemon by effects {
        val nativeCalls = mutableListOf<String>()
        override fun zigbeeStateRead() = HelperZigbeeStateRead.Read(vendor)
        override fun zigbeeRole(): String = "Repeater"
        override fun ezspStatusRead(): HelperEzspStatusRead = native
        override fun ezspStart(mode: EzspSerialMode): HelperEzspStatus? {
            nativeCalls += "EZSPSTART"
            return HelperEzspStatus(HelperEzspState.RUNNING, mode = mode.wireValue).also {
                native = HelperEzspStatusRead.Read(it)
            }
        }
        override fun ezspProbe(mode: EzspSerialMode): HelperEzspStatus? { nativeCalls += "EZSPPROBE"; return null }
        override fun ezspJoin(): HelperEzspJoinReply? { nativeCalls += "EZSPJOIN"; return null }
        override fun ezspStop(): Boolean {
            nativeCalls += "EZSPSTOP"
            native = HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.STOPPED))
            return true
        }
    }

    private fun bundled(id: String) = BundledProfileFixtures.bundledById.getValue(id).profile()

    @Test fun bundledNspanelProRouterOnStartsTheVendorGatewayAndNeverTheNativeRouter() {
        val daemon = RadioDaemon(HelperZigbeeState(fourXFiles, running = false, guardRunning = false, packageVersion = null))
        val root = FakeRootShell()
        val controller = ZigbeeController(bundled("nspanel-pro"), root, daemon)

        assertTrue(controller.reconcile(desiredOn = true))

        assertEquals(emptyList(), daemon.nativeCalls)
        assertTrue(root.singleAttempts.any { "run.sh" in it }, "the vendor 4.x gateway is started: ${root.singleAttempts}")
        assertFalse("ZIGBEECONTAIN" in daemon.effects.sent)
    }

    @Test fun routerOnFromTheMaintenanceReleaseLeavesARunningVendorGatewayAlone() {
        val daemon = RadioDaemon(
            HelperZigbeeState(fourXFiles, running = true, guardRunning = false, packageVersion = null),
            native = HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.BUSY)),
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(bundled("nspanel-pro"), root, daemon)

        assertEquals(true, controller.running())
        assertTrue(controller.reconcile(desiredOn = true))

        assertEquals(emptyList(), daemon.nativeCalls)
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
            assertEquals(emptyList(), daemon.nativeCalls, id)
            assertTrue(root.ran.isEmpty() && root.singleAttempts.isEmpty(), id)
        }
    }

    @Test fun nativeRouterLeftByAnEarlierBuildIsStoppedBeforeTheVendorGatewayStarts() {
        val events = mutableListOf<String>()
        val daemon = RadioDaemon(
            HelperZigbeeState(fourXFiles, running = false, guardRunning = false, packageVersion = null),
            native = HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.RUNNING, mode = "115200_RTS")),
        )
        val root = FakeRootShell(onRun = { if ("run.sh" in it) events += "vendor start" })
        val controller = ZigbeeController(bundled("nspanel-pro"), root, object : Daemon by daemon {
            override fun ezspStop(): Boolean { events += "EZSPSTOP"; return daemon.ezspStop() }
        })

        assertTrue(controller.reconcile(desiredOn = true))

        assertEquals(listOf("EZSPSTOP", "vendor start"), events)
        assertEquals(listOf("EZSPSTOP"), daemon.nativeCalls)
    }

    @Test fun releaseStopsOnlyARouterTheHelperRunsOrMayRun() {
        val stops = listOf(
            HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.RUNNING)),
            HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.STARTING)),
            HelperEzspStatusRead.Unavailable(HelperZigbeeStateRead.Reason.HelperTooOld("1.20.0")),
        )
        val leaves = listOf(
            HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.STOPPED)),
            HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.BUSY)),
            HelperEzspStatusRead.Read(HelperEzspStatus(HelperEzspState.UNAVAILABLE)),
            HelperEzspStatusRead.Unavailable(HelperZigbeeStateRead.Reason.HelperTooOld("1.17.0")),
            HelperEzspStatusRead.Unavailable(),
        )
        for ((reads, expected) in listOf(stops to listOf("EZSPSTOP"), leaves to emptyList())) {
            for (read in reads) {
                val daemon = RadioDaemon(
                    HelperZigbeeState(emptySet(), running = false, guardRunning = false, packageVersion = null),
                    native = read,
                )
                val root = FakeRootShell()
                // Every panel runs this at start, with or without a router.
                ZigbeeController(bundled("tpa10"), root, daemon).releaseNativeRouter()
                assertEquals(expected, daemon.nativeCalls, read.toString())
                assertTrue(root.ran.isEmpty() && daemon.effects.sent.isEmpty(), read.toString())
            }
        }
    }
}
