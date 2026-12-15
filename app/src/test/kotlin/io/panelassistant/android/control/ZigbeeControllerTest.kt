package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.platform.HelperEzspJoinState
import io.panelassistant.android.platform.HelperEzspState
import io.panelassistant.android.platform.HelperEzspStatus
import io.panelassistant.android.platform.HelperEzspStatusRead
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import io.panelassistant.android.util.assertNoZigbeeRootReads
import io.panelassistant.android.util.managedZigbeeFiles
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Native zero-flash ASHv2/EZSP Zigbee router control and legacy vendor containment tests:
 *  - Native EZSP drives start/stop/join/status through helper protocol 1.20+ without mosquitto or zgateway launch.
 *  - Unconfigured panels with running vendor zgateway are observed read-only without probing or disturbing `/dev/ttyS5`.
 *  - Explicit enable on dual-capable panels (NSPanel Pro Gen 1) contains running vendor zgateway first.
 *  - Sandbox-walled TPA10 (`ezspMode = AUTO`, `zigbeeGatewayDir = null`) operates with zero root shell calls.
 */
class ZigbeeControllerTest {
    private val dir = "/vendor/bin/siliconlabs_host"
    private val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
    private val fourXFiles = setOf("run.sh", "zgateway", "mosquitto")

    private class EzspTestDaemon(
        var ezspStatus: HelperEzspStatus? = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE),
        var probeReply: HelperEzspStatus? = HelperEzspStatus(HelperEzspState.OK, mode = "115200_XON", ezspVersion = 14, stackVersion = "8020"),
        var startReply: HelperEzspStatus? = HelperEzspStatus(
            HelperEzspState.RUNNING,
            mode = "115200_XON",
            ezspVersion = 14,
            stackVersion = "8020",
            joined = true,
            role = "router",
            panId = "0x1a2b",
            channel = 15,
            nodeId = "0x1234",
            joinState = HelperEzspJoinState.IDLE,
        ),
        var joinReply: String? = "searching",
        var stopResult: Boolean = true,
        var vendorState: HelperZigbeeState? = null,
        var vendorRole: String? = null,
        val effects: FakeDaemon = FakeDaemon(mapOf("ZIGBEECONTAIN" to "OK")),
    ) : Daemon by effects {
        val ezspCalls = mutableListOf<String>()
        var roleReads = 0

        override fun ezspStatusRead(): HelperEzspStatusRead =
            ezspStatus?.let(HelperEzspStatusRead::Read) ?: HelperEzspStatusRead.Unavailable()

        override fun ezspProbe(mode: EzspSerialMode): HelperEzspStatus? {
            ezspCalls += "EZSPPROBE ${mode.wireValue}"
            return probeReply
        }

        override fun ezspStart(mode: EzspSerialMode): HelperEzspStatus? {
            ezspCalls += "EZSPSTART ${mode.wireValue}"
            return startReply?.also { if (it.running) ezspStatus = it }
        }

        override fun ezspJoin(): String? {
            ezspCalls += "EZSPJOIN"
            return joinReply
        }

        override fun ezspStop(): Boolean {
            ezspCalls += "EZSPSTOP"
            if (stopResult) ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE)
            return stopResult
        }

        override fun zigbeeStateRead(): HelperZigbeeStateRead =
            vendorState?.let(HelperZigbeeStateRead::Read) ?: HelperZigbeeStateRead.Unavailable()

        override fun zigbeeRole(): String? {
            roleReads++
            return vendorRole
        }
    }

    private fun vendorState(
        files: Set<String> = fourXFiles,
        running: Boolean = false,
        guard: Boolean = false,
        version: String? = null,
    ) = HelperZigbeeState(files, running, guard, version)

    @Test fun tpa10PureNativeEzspProbesStartsJoinsAndStopsWithZeroRootShellCalls() {
        val daemon = EzspTestDaemon(
            probeReply = HelperEzspStatus(HelperEzspState.OK, mode = "57600_XON", ezspVersion = 8, stackVersion = "6a10"),
            startReply = HelperEzspStatus(
                HelperEzspState.RUNNING,
                mode = "57600_XON",
                ezspVersion = 8,
                stackVersion = "6a10",
                joined = false,
                role = null,
                joinState = HelperEzspJoinState.IDLE,
            ),
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = null, ezspMode = EzspSerialMode.AUTO),
            root,
            daemon,
            JoinTestClock(),
            { it.run() },
        )

        val stoppedObs = controller.observe(includeRole = true)
        assertTrue(stoppedObs.probeSucceeded && stoppedObs.present)
        assertEquals(ZigbeeGatewayLayout.NATIVE_EZSP, stoppedObs.layout)
        assertEquals("native-ezsp v8 · stopped", stoppedObs.status)
        assertEquals(listOf("EZSPPROBE AUTO"), daemon.ezspCalls)
        // Cached probe avoids re-opening UART on repeated status renders while stopped.
        assertTrue(controller.present())
        assertEquals(listOf("EZSPPROBE AUTO"), daemon.ezspCalls)

        assertTrue(controller.enable())
        assertEquals(true, controller.running())
        assertEquals(listOf("EZSPPROBE AUTO", "EZSPSTART AUTO"), daemon.ezspCalls)

        assertTrue(controller.disable())
        assertEquals(false, controller.running())
        assertEquals(listOf("EZSPPROBE AUTO", "EZSPSTART AUTO", "EZSPSTOP"), daemon.ezspCalls)
        assertTrue(root.ran.isEmpty(), "TPA10 native EZSP never calls root shell")
        assertNoZigbeeRootReads(root)
    }

    @Test fun unconfiguredDualCapablePanelObservesRunningVendorGatewayWithoutProbingUart() {
        val daemon = EzspTestDaemon(
            vendorState = vendorState(fourXFiles, running = true),
            vendorRole = "Repeater",
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            root,
            daemon,
        )

        val obs = controller.observe(includeRole = true)
        assertEquals(ZigbeeGatewayLayout.VENDOR_4X, obs.layout)
        assertEquals("vendor-native 4.x · running · Repeater", obs.status)
        assertEquals(true, controller.running())
        assertTrue(daemon.ezspCalls.isEmpty(), "must not run EZSPPROBE while unconfigured vendor zgateway holds UART")
        assertTrue(root.ran.isEmpty())
        assertNoZigbeeRootReads(root)
    }

    @Test fun explicitEnableContainsRunningVendorGatewayBeforeStartingNativeEzspAndNeverRunsMosquitto() {
        for (files in listOf(managedZigbeeFiles, nativeFiles, fourXFiles)) {
            val daemon = EzspTestDaemon(vendorState = vendorState(files, running = true))
            val root = FakeRootShell()
            val controller = ZigbeeController(
                fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
                root,
                daemon,
            )

            assertTrue(controller.reconcile(true))
            assertEquals(listOf("EZSPSTART 115200_XON"), daemon.ezspCalls)
            if (files == managedZigbeeFiles) {
                assertEquals(listOf("sh $dir/run_guard_process.sh stop"), root.ran)
            } else {
                assertEquals(listOf("ZIGBEECONTAIN"), daemon.effects.sent)
                assertTrue(root.ran.isEmpty())
            }
            assertTrue(root.ran.none { "mosquitto" in it || "run.sh" in it || "guard_process.sh &" in it })
            assertNoZigbeeRootReads(root)
        }
    }

    @Test fun explicitEnableFailsClosedWhenVendorContainmentFailsOrUartIsBusy() {
        // 1. Vendor containment fails -> never calls EZSPSTART.
        val failedContain = EzspTestDaemon(
            vendorState = vendorState(fourXFiles, running = true),
            effects = FakeDaemon(mapOf("ZIGBEECONTAIN" to "ERR")),
        )
        val ctrl1 = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            FakeRootShell(),
            failedContain,
        )
        assertFalse(ctrl1.reconcile(true, requestJoin = true))
        assertTrue(failedContain.ezspCalls.isEmpty())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, ctrl1.lastJoin?.outcome)

        // 2. Third-party bridge holds /dev/ttyS5 (EZSPSTART returns state=busy) -> fails closed.
        val busy = EzspTestDaemon(
            vendorState = vendorState(fourXFiles, running = false),
            startReply = HelperEzspStatus(HelperEzspState.BUSY),
        )
        val ctrl2 = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            FakeRootShell(),
            busy,
        )
        assertFalse(ctrl2.reconcile(true, requestJoin = true))
        assertEquals(listOf("EZSPSTART 115200_XON"), busy.ezspCalls)
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, ctrl2.lastJoin?.outcome)
    }

    @Test fun explicitOffStopsNativeEzspAndContainsRunningVendorGatewayWithoutSearching() {
        val daemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joined = true, role = "router"),
            vendorState = vendorState(fourXFiles, running = true),
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            root,
            daemon,
        )
        assertTrue(controller.reconcile(false, requestJoin = true))
        assertEquals(listOf("EZSPSTOP"), daemon.ezspCalls)
        assertEquals(listOf("ZIGBEECONTAIN"), daemon.effects.sent)
        assertTrue(root.ran.isEmpty())
        assertNull(controller.lastJoin)
    }

    @Test fun nativeReconcileWithoutJoinNeverCallsEzspJoin() {
        val daemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joined = true, role = "router"),
            vendorState = vendorState(fourXFiles, running = false),
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            root,
            daemon,
        )
        assertTrue(controller.reconcile(true))
        assertTrue(controller.enable())
        assertTrue(daemon.ezspCalls.isEmpty())
        assertTrue(root.ran.isEmpty())
    }

    @Test fun absentHardwareOnTpa10ReportsNoneAndUnknownHelperReportsUnavailable() {
        val absent = EzspTestDaemon(probeReply = HelperEzspStatus(HelperEzspState.UNAVAILABLE))
        val ctrlAbsent = ZigbeeController(fakeProfile(ezspMode = EzspSerialMode.AUTO), FakeRootShell(), absent)
        assertEquals("none", ctrlAbsent.observe(includeRole = false).status)
        assertFalse(ctrlAbsent.present())

        val offline = EzspTestDaemon(ezspStatus = null)
        val ctrlOffline = ZigbeeController(fakeProfile(ezspMode = EzspSerialMode.AUTO), FakeRootShell(), offline)
        assertEquals("gateway · status unavailable", ctrlOffline.observe(includeRole = false).status)
        assertNull(ctrlOffline.running())
    }

    @Test fun legacyDirOnlyProfileStillObservesAndContainsWithoutLaunchingVendorGateway() {
        for ((files, layout, label) in listOf(
            Triple(managedZigbeeFiles, ZigbeeGatewayLayout.MANAGED, "sonoff 3.5.0"),
            Triple(nativeFiles, ZigbeeGatewayLayout.VENDOR_NATIVE, "vendor-native"),
            Triple(fourXFiles, ZigbeeGatewayLayout.VENDOR_4X, "vendor-native 4.x"),
        )) {
            val daemon = EzspTestDaemon(
                vendorState = vendorState(files, running = true, version = "sonoff-v3.5.4:sonoff-3.5.0"),
                vendorRole = "Repeater",
            )
            val root = FakeRootShell()
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
            val observed = controller.observe(includeRole = true)
            assertEquals(layout, observed.layout)
            assertEquals("$label · running · Repeater", observed.status)
            assertFalse(controller.enable(), "legacy vendor gateway is never launched")
            assertTrue(controller.disable())
            assertNoZigbeeRootReads(root)
        }
    }

    @Test fun unknownFootprintNamesSeenFilesAndRefusesActions() {
        val daemon = EzspTestDaemon(vendorState = vendorState(setOf("zgateway")))
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        assertEquals("gateway · unknown layout: zgateway", controller.observe(includeRole = false).status)
        assertFalse(controller.enable())
        assertFalse(controller.disable())
        assertFalse(controller.reconcile(true))
        assertTrue(root.ran.isEmpty())
        assertTrue(daemon.effects.sent.isEmpty())
    }

    @Test fun unsupportedProfileDirectoryIsUnknownWithoutSubmittingPath() {
        val daemon = EzspTestDaemon(vendorState = vendorState(running = true))
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = "/vendor/other"), root, daemon)
        assertEquals("gateway · status unavailable", controller.observe(includeRole = true).status)
        assertNull(controller.running())
        assertNull(controller.role())
        assertFalse(controller.enable())
        assertFalse(controller.disable())
        assertEquals(0, daemon.roleReads)
        assertTrue(root.ran.isEmpty())
    }

    @Test fun unknownReadBackCannotProveManagedContainmentComplete() {
        val daemon = EzspTestDaemon(vendorState = vendorState(managedZigbeeFiles, running = true))
        val root = FakeRootShell(onRun = { daemon.vendorState = null })
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        val source = AndroidZigbeeGatewayHealthSource(dir, controller, root, daemon) { null }
        assertEquals(ZigbeeContainmentResult.FAILED, source.contain(ZigbeeGatewayLayout.MANAGED))
        assertNoZigbeeRootReads(root)
    }

    @Test fun bootDesiredMatcherForcesCutoverWhenVendorBootStarted() {
        val daemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE),
            vendorState = vendorState(fourXFiles, running = true),
        )
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            FakeRootShell(),
            daemon,
        )
        val vendorBooted = requireNotNull(controller.readDesiredMatcher())
        assertFalse(vendorBooted(true), "desired ON must still cut over from boot-started vendor zgateway")
        assertFalse(vendorBooted(false), "desired OFF must still contain boot-started vendor zgateway")

        daemon.vendorState = vendorState(fourXFiles, running = false)
        daemon.ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, role = "router", joined = true)
        val nativeRunning = requireNotNull(controller.readDesiredMatcher())
        assertTrue(nativeRunning(true))
        assertFalse(nativeRunning(false))

        daemon.ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE)
        val bothStopped = requireNotNull(controller.readDesiredMatcher())
        assertFalse(bothStopped(true))
        assertTrue(bothStopped(false))
    }

    @Test fun transientBusyProbeIsNotPinnedInCache() {
        val daemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE),
            probeReply = HelperEzspStatus(HelperEzspState.BUSY),
        )
        val controller = ZigbeeController(
            fakeProfile(ezspMode = EzspSerialMode.AUTO),
            FakeRootShell(),
            daemon,
        )
        assertEquals("native-ezsp (busy) · stopped", controller.observe(includeRole = false).status)
        daemon.probeReply = HelperEzspStatus(HelperEzspState.OK, mode = "115200_XON", ezspVersion = 8)
        assertEquals("native-ezsp v8 · stopped", controller.observe(includeRole = false).status)
        assertEquals("native-ezsp v8 · stopped", controller.observe(includeRole = false).status)
        assertEquals(listOf("EZSPPROBE AUTO", "EZSPPROBE AUTO"), daemon.ezspCalls, "BUSY re-probes; OK caches while stopped")
    }
}
