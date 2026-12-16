package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.platform.HelperEzspJoinReply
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
        var joinReply: HelperEzspJoinReply? = HelperEzspJoinReply("searching", 1L),
        var stopResult: Boolean = true,
        var vendorState: HelperZigbeeState? = null,
        var vendorRole: String? = null,
        val effects: FakeDaemon = FakeDaemon(mapOf("ZIGBEECONTAIN" to "OK")),
        var releasesBusyOnContain: Boolean = true,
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

        override fun ezspJoin(): HelperEzspJoinReply? {
            ezspCalls += "EZSPJOIN"
            return joinReply
        }

        override fun ezspStop(): Boolean {
            ezspCalls += "EZSPSTOP"
            if (stopResult && ezspStatus?.state != HelperEzspState.BUSY) {
                ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE)
            }
            return stopResult
        }

        override fun sendLong(command: String, timeoutMs: Long): io.panelassistant.android.platform.DaemonLongResult {
            val result = effects.sendLong(command, timeoutMs)
            if (command == "ZIGBEECONTAIN" &&
                result is io.panelassistant.android.platform.DaemonLongResult.Reply &&
                result.value == "OK" &&
                releasesBusyOnContain &&
                ezspStatus?.state == HelperEzspState.BUSY
            ) {
                ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE)
            }
            return result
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

    @Test fun tpa10PureNativeEzspObservesPassivelyAndStartsStopsWithZeroRootShellCalls() {
        val daemon = EzspTestDaemon(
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

        // Routine stopped observation and presence checks are strictly passive (never call EZSPPROBE).
        val stoppedObs = controller.observe(includeRole = true)
        assertTrue(stoppedObs.probeSucceeded && stoppedObs.present)
        assertEquals(ZigbeeGatewayLayout.NATIVE_EZSP, stoppedObs.layout)
        assertEquals("native-ezsp · stopped", stoppedObs.status)
        assertTrue(controller.present())
        assertTrue(daemon.ezspCalls.isEmpty(), "routine reads must never open UART via EZSPPROBE")

        assertTrue(controller.enable())
        assertEquals(true, controller.running())
        assertEquals(listOf("EZSPSTART AUTO"), daemon.ezspCalls)

        assertTrue(controller.disable())
        assertEquals(false, controller.running())
        assertEquals(listOf("EZSPSTART AUTO", "EZSPSTOP"), daemon.ezspCalls)
        assertTrue(root.ran.isEmpty(), "TPA10 native EZSP never calls root shell")
        assertNoZigbeeRootReads(root)
    }

    @Test fun unconfiguredDualCapablePanelObservesRunningVendorGatewayWithoutProbingUart() {
        for (passiveState in listOf(HelperEzspState.STOPPED, HelperEzspState.BUSY)) {
            val daemon = EzspTestDaemon(
                ezspStatus = HelperEzspStatus(passiveState, joinState = HelperEzspJoinState.IDLE),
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
            assertEquals(listOf("ZIGBEECONTAIN"), daemon.effects.sent, "all vendor layouts including managed use verified ZIGBEECONTAIN")
            assertTrue(root.ran.isEmpty(), "never invokes root stop scripts or mosquitto")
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
            ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, mode = "115200_XON", ezspVersion = 14, joined = true, role = "router"),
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
        val absent = EzspTestDaemon(ezspStatus = HelperEzspStatus(HelperEzspState.UNAVAILABLE))
        val ctrlAbsent = ZigbeeController(fakeProfile(ezspMode = EzspSerialMode.AUTO), FakeRootShell(), absent)
        assertEquals("none", ctrlAbsent.observe(includeRole = false).status)
        assertFalse(ctrlAbsent.present())
        assertTrue(absent.ezspCalls.isEmpty(), "absent check is passive via EZSPSTATUS")

        val offline = EzspTestDaemon(ezspStatus = null)
        val ctrlOffline = ZigbeeController(fakeProfile(ezspMode = EzspSerialMode.AUTO), FakeRootShell(), offline)
        assertEquals("gateway · status unavailable", ctrlOffline.observe(includeRole = false).status)
        assertNull(ctrlOffline.running())
    }

    @Test fun explicitOffFailsClosedWhenDualCapableVendorStateIsUnreadable() {
        val daemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joined = true, role = "router"),
            vendorState = null,
        )
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON),
            FakeRootShell(),
            daemon,
        )
        assertFalse(controller.disable(), "EZSPSTOP OK alone cannot prove vendor gateway/guard stopped when ZIGBEESTATE is unreadable")
        assertEquals(listOf("EZSPSTOP"), daemon.ezspCalls)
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

    @Test fun managedContainmentUsesVerifiedZigbeeContainAndMapsPartialAndFailure() {
        val failedDaemon = EzspTestDaemon(
            vendorState = vendorState(managedZigbeeFiles, running = true),
            effects = FakeDaemon(mapOf("ZIGBEECONTAIN" to "ERR")),
        )
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, failedDaemon)
        val source = AndroidZigbeeGatewayHealthSource(dir, controller, root, failedDaemon) { null }
        assertEquals(ZigbeeContainmentResult.FAILED, source.contain(ZigbeeGatewayLayout.MANAGED))
        assertEquals(listOf("ZIGBEECONTAIN"), failedDaemon.effects.sent)
        assertTrue(root.ran.isEmpty())
        assertNoZigbeeRootReads(root)

        val partialDaemon = EzspTestDaemon(
            vendorState = vendorState(managedZigbeeFiles, running = true),
            effects = FakeDaemon(mapOf("ZIGBEECONTAIN" to "PARTIAL")),
        )
        val partialSource = AndroidZigbeeGatewayHealthSource(
            dir,
            ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, partialDaemon),
            root,
            partialDaemon,
        ) { null }
        assertEquals(ZigbeeContainmentResult.PARTIAL, partialSource.contain(ZigbeeGatewayLayout.MANAGED))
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
        daemon.ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, mode = "115200_XON", role = "router", joined = true)
        val nativeRunning = requireNotNull(controller.readDesiredMatcher())
        assertTrue(nativeRunning(true))
        assertFalse(nativeRunning(false))

        daemon.ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE)
        val bothStopped = requireNotNull(controller.readDesiredMatcher())
        assertFalse(bothStopped(true))
        assertTrue(bothStopped(false))
    }

    @Test fun nativeOnlyTransientFaultsRemainPresentInBothControllerAndHealthMonitor() {
        for (fault in listOf(HelperEzspState.RADIO_UNRESPONSIVE, HelperEzspState.ERROR, HelperEzspState.BUSY)) {
            val daemon = EzspTestDaemon(ezspStatus = HelperEzspStatus(fault, joinState = HelperEzspJoinState.IDLE))
            val controller = ZigbeeController(fakeProfile(ezspMode = EzspSerialMode.AUTO), FakeRootShell(), daemon)
            val healthSource = AndroidZigbeeGatewayHealthSource(
                dir = null,
                controller = controller,
                daemon = daemon,
                ezspMode = EzspSerialMode.AUTO,
            ) { null }
            assertTrue(controller.present(), "controller must keep capability alive across transient $fault")
            assertTrue(healthSource.observe().present, "health monitor must agree on capability across transient $fault")
            assertTrue(daemon.ezspCalls.isEmpty(), "transient fault observation never invokes EZSPPROBE")
        }
    }

    @Test fun retainedPre121HelperPreservesStoppedAndRunningVendorFallbackAcrossControllerAndHealth() {
        val wire = io.panelassistant.android.util.ZigbeeReadFixture().apply {
            version = "HELPER version=1.20.0 proto=1.20"
            replies["ZIGBEESTATE"] = io.panelassistant.android.util.zigbeeStateWire(files = fourXFiles, running = false)
            replies["ZIGBEEHEALTH"] = io.panelassistant.android.util.zigbeeHealthWire(files = fourXFiles, pid = null)
            replies["EZSPSTOP"] = "OK\n".toByteArray()
            replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        }
        val profile = fakeProfile(zigbeeGatewayDir = dir, ezspMode = EzspSerialMode.MODE_115200_XON)
        val controller = ZigbeeController(profile, FakeRootShell(), wire.client)
        val healthSource = AndroidZigbeeGatewayHealthSource(
            dir = dir,
            controller = controller,
            daemon = wire.client,
            ezspMode = EzspSerialMode.MODE_115200_XON,
            productVersion = { null },
        )

        // Stopped vendor gateway on retained 1.20 helper: both controller and health report present + stopped,
        // yet readDesiredMatcher()(false) MUST be false because a 1.20 native EZSP worker may still be active
        // and must receive EZSPSTOP on saved OFF.
        val stoppedObs = controller.observe(includeRole = false)
        assertTrue(stoppedObs.probeSucceeded && stoppedObs.present)
        assertEquals(ZigbeeGatewayLayout.VENDOR_4X, stoppedObs.layout)
        assertFalse(stoppedObs.running)
        assertEquals(false, controller.running())
        assertTrue(healthSource.observe().present)
        val stoppedMatch = requireNotNull(controller.readDesiredMatcher())
        assertFalse(stoppedMatch(false), "stopped vendor on retained 1.20 cannot prove native EZSP is OFF")
        assertFalse(stoppedMatch(true))

        // On a pre-1.20 helper (no EZSP at all), stopped vendor genuinely matches saved OFF.
        wire.version = "HELPER version=1.19.0 proto=1.19"
        val pre120Match = requireNotNull(controller.readDesiredMatcher())
        assertTrue(pre120Match(false), "pre-1.20 helper has no EZSP worker so stopped vendor proves OFF")
        assertFalse(pre120Match(true))
        wire.version = "HELPER version=1.20.0 proto=1.20"

        // Running vendor gateway on retained 1.20 helper: enable fails closed without touching UART or ZIGBEECONTAIN;
        // disable stops any 1.20 worker (EZSPSTOP) and contains vendor via ZIGBEECONTAIN.
        wire.replies["ZIGBEESTATE"] = io.panelassistant.android.util.zigbeeStateWire(files = fourXFiles, running = true)
        wire.replies["ZIGBEEHEALTH"] = io.panelassistant.android.util.zigbeeHealthWire(files = fourXFiles, pid = 42)
        val runningObs = controller.observe(includeRole = false)
        assertTrue(runningObs.probeSucceeded && runningObs.present && runningObs.running)
        assertEquals(true, controller.running())
        assertTrue(healthSource.observe().present)
        val runningMatch = requireNotNull(controller.readDesiredMatcher())
        assertFalse(runningMatch(false))
        assertFalse(controller.enable(), "retained 1.20 helper must not launch 1.21 EZSPSTART")
        assertTrue(wire.rawCommands.none { it == "ZIGBEECONTAIN" }, "failed enable on retained helper leaves vendor untouched")
        assertTrue(controller.disable())
        assertTrue("ZIGBEECONTAIN" in wire.rawCommands)
        assertTrue(wire.bytes.any { it.second == "EZSPSTOP" })
        assertTrue(wire.bytes.none { it.second.startsWith("EZSPSTART") || it.second.startsWith("EZSPSTATUS") })
    }

    @Test fun bundledNspanelProProfilesSelectPerGenerationUartFlowControl() {
        val gen1Daemon = EzspTestDaemon(
            startReply = HelperEzspStatus(
                HelperEzspState.RUNNING,
                mode = "115200_RTS",
                ezspVersion = 14,
                stackVersion = "8020",
                joined = true,
                role = "router",
            ),
            vendorState = HelperZigbeeState(fourXFiles, running = false, guardRunning = false, packageVersion = null),
        )
        val gen1 = ZigbeeController(
            io.panelassistant.android.device.profile.BundledProfileFixtures.profile("nspanel-pro"),
            FakeRootShell(),
            gen1Daemon,
        )
        assertTrue(gen1.enable())
        assertEquals(listOf("EZSPSTART 115200_RTS"), gen1Daemon.ezspCalls)

        val gen2Daemon = EzspTestDaemon(
            startReply = HelperEzspStatus(
                HelperEzspState.RUNNING,
                mode = "115200_XON",
                ezspVersion = 14,
                stackVersion = "8020",
                joined = true,
                role = "router",
            ),
        )
        val gen2 = ZigbeeController(
            io.panelassistant.android.device.profile.BundledProfileFixtures.profile("nspanel-pro-gen2"),
            FakeRootShell(),
            gen2Daemon,
        )
        assertTrue(gen2.enable())
        assertEquals(listOf("EZSPSTART 115200_XON"), gen2Daemon.ezspCalls)
    }

    @Test fun retainedWrongModeWorkerTriggersModeSwitchWhileMatchingAndAutoStayRunning() {
        val rtsReply = HelperEzspStatus(
            HelperEzspState.RUNNING,
            mode = "115200_RTS",
            ezspVersion = 14,
            stackVersion = "8020",
            joined = true,
            role = "router",
        )
        val gen1Profile = io.panelassistant.android.device.profile.BundledProfileFixtures.profile("nspanel-pro")

        // Retained XON worker on Gen 1 (now 115200_RTS): desired ON must switch to 115200_RTS;
        // desired OFF still sees it as running (must stop); enable() calls EZSPSTART 115200_RTS.
        val mismatchDaemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, mode = "115200_XON", ezspVersion = 14, stackVersion = "8020", joined = true, role = "router"),
            startReply = rtsReply,
        )
        val mismatchCtrl = ZigbeeController(gen1Profile, FakeRootShell(), mismatchDaemon)
        val mismatchMatcher = requireNotNull(mismatchCtrl.readDesiredMatcher())
        assertFalse(mismatchMatcher(true), "retained XON worker must not satisfy desired ON for 115200_RTS profile")
        assertFalse(mismatchMatcher(false), "running worker must still require stop for desired OFF")
        assertTrue(mismatchCtrl.enable())
        assertEquals(listOf("EZSPSTART 115200_RTS"), mismatchDaemon.ezspCalls)
        assertTrue(mismatchDaemon.effects.sent.isEmpty(), "live native mode switch does not invoke ZIGBEECONTAIN")

        // Control: worker already running in matching 115200_RTS stays untouched.
        val matchMatcher = requireNotNull(mismatchCtrl.readDesiredMatcher())
        assertTrue(matchMatcher(true), "matching 115200_RTS worker satisfies desired ON")
        assertFalse(matchMatcher(false))
        assertTrue(mismatchCtrl.enable())
        assertEquals(listOf("EZSPSTART 115200_RTS"), mismatchDaemon.ezspCalls)

        // AUTO profile accepts whatever mode the helper negotiated.
        val autoDaemon = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.RUNNING, mode = "115200_XON", ezspVersion = 14, stackVersion = "8020", joined = true, role = "router"),
        )
        val autoCtrl = ZigbeeController(fakeProfile(ezspMode = EzspSerialMode.AUTO), FakeRootShell(), autoDaemon)
        val autoMatcher = requireNotNull(autoCtrl.readDesiredMatcher())
        assertTrue(autoMatcher(true), "AUTO accepts negotiated running mode")
        assertFalse(autoMatcher(false))
        assertTrue(autoCtrl.enable())
        assertTrue(autoDaemon.ezspCalls.isEmpty())
    }

    @Test fun gen2BusyUartQuiescesStockVendorBridgeBeforeEzspStartAndFailsClosedOnThirdParty() {
        val gen2Profile = io.panelassistant.android.device.profile.BundledProfileFixtures.profile("nspanel-pro-gen2")

        // 1. Stock 4.x/Gen 2 Termux bridge-cube holds /dev/ttyS5 (EZSPSTATUS=busy): explicit ON
        //    invokes ZIGBEECONTAIN before EZSPSTART 115200_XON and succeeds.
        val stockBusy = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.BUSY),
            startReply = HelperEzspStatus(
                HelperEzspState.RUNNING,
                mode = "115200_XON",
                ezspVersion = 14,
                stackVersion = "8020",
                joined = false,
                role = "router",
            ),
        )
        val gen2Ctrl = ZigbeeController(gen2Profile, FakeRootShell(), stockBusy)
        assertTrue(gen2Ctrl.reconcile(true))
        assertEquals(listOf("ZIGBEECONTAIN"), stockBusy.effects.sent)
        assertEquals(listOf("EZSPSTART 115200_XON"), stockBusy.ezspCalls)

        // 2. Third-party Termux bridge (ZIGBEECONTAIN refuses with ERR): fails closed without EZSPSTART.
        val thirdPartyBusy = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.BUSY),
            effects = FakeDaemon(mapOf("ZIGBEECONTAIN" to "ERR")),
        )
        val thirdPartyCtrl = ZigbeeController(gen2Profile, FakeRootShell(), thirdPartyBusy)
        assertFalse(thirdPartyCtrl.reconcile(true, requestJoin = true))
        assertEquals(listOf("ZIGBEECONTAIN"), thirdPartyBusy.effects.sent)
        assertTrue(thirdPartyBusy.ezspCalls.isEmpty(), "must not start EZSP when containment refused")
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, thirdPartyCtrl.lastJoin?.outcome)

        // 3. Explicit OFF while UART is BUSY: readDesiredMatcher() must NOT treat BUSY as already
        //    OFF (so PanelCommandDispatcher.reconcileZigbeeBoot() does not skip persisted-OFF
        //    containment on boot), and reconcile(false) stops native EZSP and invokes ZIGBEECONTAIN.
        val offBusy = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.BUSY),
        )
        val offCtrl = ZigbeeController(gen2Profile, FakeRootShell(), offBusy)
        val offMatcher = requireNotNull(offCtrl.readDesiredMatcher())
        assertFalse(offMatcher(false), "BUSY UART must not satisfy persisted-OFF desired matcher")
        assertFalse(offMatcher(true), "BUSY UART must not satisfy desired ON matcher")
        assertTrue(offCtrl.reconcile(false))
        assertEquals(listOf("EZSPSTOP"), offBusy.ezspCalls)
        assertEquals(listOf("ZIGBEECONTAIN"), offBusy.effects.sent)

        // 4. Unrelated UART holder: ZIGBEECONTAIN returns OK (stock layout present, no allowlisted
        //    PIDs holding /dev/ttyS5) but post-containment EZSPSTATUS still reports BUSY. Both ON
        //    and OFF must fail closed (never start EZSP or falsely report OFF).
        val unrelatedBusy = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.BUSY),
            releasesBusyOnContain = false,
        )
        val unrelatedCtrl = ZigbeeController(gen2Profile, FakeRootShell(), unrelatedBusy)
        assertFalse(unrelatedCtrl.reconcile(true, requestJoin = true), "must fail closed when UART stays BUSY after ZIGBEECONTAIN")
        assertEquals(listOf("ZIGBEECONTAIN"), unrelatedBusy.effects.sent)
        assertTrue(unrelatedBusy.ezspCalls.isEmpty(), "must not start EZSP when UART remains BUSY")
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, unrelatedCtrl.lastJoin?.outcome)

        assertFalse(unrelatedCtrl.reconcile(false), "OFF must fail closed when UART remains BUSY after ZIGBEECONTAIN")
        assertEquals(listOf("EZSPSTOP"), unrelatedBusy.ezspCalls)
        assertEquals(listOf("ZIGBEECONTAIN", "ZIGBEECONTAIN"), unrelatedBusy.effects.sent)

        // 5. Gen 2 boot with persisted OFF while UART is temporarily STOPPED (before the 60s
        //    eWeLinkControlPanel watchdog respawns bridge-cube): readDesiredMatcher()(false) MUST
        //    be false until ZIGBEECONTAIN succeeds, explicit disable() invokes ZIGBEECONTAIN even
        //    on STOPPED, and failed containment fails closed without marking the watchdog quiesced.
        val stoppedBootFail = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE),
            effects = FakeDaemon(mapOf("ZIGBEECONTAIN" to "ERR")),
        )
        val stoppedFailCtrl = ZigbeeController(gen2Profile, FakeRootShell(), stoppedBootFail)
        assertFalse(requireNotNull(stoppedFailCtrl.readDesiredMatcher())(false), "unquiesced Gen 2 STOPPED must not skip persisted-OFF boot containment")
        assertFalse(stoppedFailCtrl.reconcile(false), "failed ZIGBEECONTAIN on Gen 2 STOPPED must fail closed")
        assertEquals(listOf("EZSPSTOP"), stoppedBootFail.ezspCalls)
        assertEquals(listOf("ZIGBEECONTAIN"), stoppedBootFail.effects.sent)
        assertFalse(requireNotNull(stoppedFailCtrl.readDesiredMatcher())(false), "failed containment must not mark Gen 2 watchdog quiesced")

        val stoppedBootOk = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE),
        )
        val stoppedOkCtrl = ZigbeeController(gen2Profile, FakeRootShell(), stoppedBootOk)
        assertFalse(requireNotNull(stoppedOkCtrl.readDesiredMatcher())(false), "unquiesced Gen 2 STOPPED requires boot containment for persisted OFF")
        assertTrue(stoppedOkCtrl.reconcile(false))
        assertEquals(listOf("EZSPSTOP"), stoppedBootOk.ezspCalls)
        assertEquals(listOf("ZIGBEECONTAIN"), stoppedBootOk.effects.sent)
        assertTrue(requireNotNull(stoppedOkCtrl.readDesiredMatcher())(false), "quiesced Gen 2 STOPPED satisfies persisted OFF on subsequent reconnects")
    }

    @Test fun tpa10QuiescesVendorHolderOnBusyAndStoppedAndFailsClosedOnRefusal() {
        val tpa10Profile = io.panelassistant.android.device.profile.BundledProfileFixtures.profile("tpa10")

        // 1. BUSY UART (com.smartos.xinch.hardware holding /dev/ttyS5): ON runs ZIGBEECONTAIN then EZSPSTART AUTO.
        val busyOk = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.BUSY),
            startReply = HelperEzspStatus(
                HelperEzspState.RUNNING,
                mode = "115200_RTS",
                ezspVersion = 14,
                stackVersion = "8020",
                joined = false,
                role = "router",
            ),
        )
        val busyCtrl = ZigbeeController(tpa10Profile, FakeRootShell(), busyOk)
        assertTrue(busyCtrl.reconcile(true))
        assertEquals(listOf("ZIGBEECONTAIN"), busyOk.effects.sent)
        assertEquals(listOf("EZSPSTART AUTO"), busyOk.ezspCalls)

        // 2. Containment refusal on BUSY: fails closed without EZSPSTART.
        val busyErr = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.BUSY),
            effects = FakeDaemon(mapOf("ZIGBEECONTAIN" to "ERR")),
        )
        val busyErrCtrl = ZigbeeController(tpa10Profile, FakeRootShell(), busyErr)
        assertFalse(busyErrCtrl.reconcile(true, requestJoin = true))
        assertEquals(listOf("ZIGBEECONTAIN"), busyErr.effects.sent)
        assertTrue(busyErr.ezspCalls.isEmpty())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, busyErrCtrl.lastJoin?.outcome)

        // 3. Unquiesced STOPPED UART on boot with persisted OFF: must run ZIGBEECONTAIN before matching OFF.
        val stoppedOk = EzspTestDaemon(
            ezspStatus = HelperEzspStatus(HelperEzspState.STOPPED, joinState = HelperEzspJoinState.IDLE),
        )
        val stoppedCtrl = ZigbeeController(tpa10Profile, FakeRootShell(), stoppedOk)
        assertFalse(requireNotNull(stoppedCtrl.readDesiredMatcher())(false), "unquiesced TPA10 STOPPED requires boot containment for persisted OFF")
        assertTrue(stoppedCtrl.reconcile(false))
        assertEquals(listOf("EZSPSTOP"), stoppedOk.ezspCalls)
        assertEquals(listOf("ZIGBEECONTAIN"), stoppedOk.effects.sent)
        assertTrue(requireNotNull(stoppedCtrl.readDesiredMatcher())(false), "quiesced TPA10 STOPPED satisfies persisted OFF on reconnect")
    }
}
