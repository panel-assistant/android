package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import io.panelassistant.android.util.assertNoZigbeeRootReads
import io.panelassistant.android.util.managedZigbeeFiles
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Read preconditions use the helper; only explicitly requested mutations, and the reads that record an
 *  explicit Request join's outcome, may use root. */
class ZigbeeControllerTest {
    private val dir = "/vendor/bin/siliconlabs_host"
    private val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
    private val fourXFiles = setOf("run.sh", "zgateway", "mosquitto")

    private class GatewayDaemon(
        var state: HelperZigbeeState? = null,
        var role: String? = null,
        val effects: FakeDaemon = FakeDaemon(mapOf("ZIGBEECONTAIN" to "OK")),
    ) : Daemon by effects {
        var roleReads = 0
        override fun zigbeeStateRead() =
            state?.let(HelperZigbeeStateRead::Read) ?: HelperZigbeeStateRead.Unavailable()
        override fun zigbeeRole(): String? { roleReads++; return role }
    }

    private fun state(files: Set<String> = managedZigbeeFiles, running: Boolean = false, guard: Boolean = false, version: String? = null) =
        HelperZigbeeState(files, running, guard, version)

    @Test fun capturedLayoutsKeepTheirStatusAndDriverLabels() {
        for ((files, layout, label) in listOf(
            Triple(managedZigbeeFiles, ZigbeeGatewayLayout.MANAGED, "sonoff 3.5.0"),
            Triple(nativeFiles, ZigbeeGatewayLayout.VENDOR_NATIVE, "vendor-native"),
            Triple(fourXFiles, ZigbeeGatewayLayout.VENDOR_4X, "vendor-native 4.x"),
        )) {
            val daemon = GatewayDaemon(state(files, running = true, version = "sonoff-v3.5.4:sonoff-3.5.0"), "Repeater")
            val root = FakeRootShell()
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
            val observed = controller.observe(includeRole = true)
            assertEquals(layout, observed.layout)
            assertEquals("$label · running · Repeater", observed.status)
            assertEquals(1, daemon.roleReads)
            assertNoZigbeeRootReads(root)
        }
    }

    @Test fun stoppedAndAbsentMetadataSkipRole() {
        val daemon = GatewayDaemon(state(nativeFiles), "Coordinator")
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        assertEquals("vendor-native · stopped", controller.observe(includeRole = true).status)
        daemon.state = state(emptySet())
        assertEquals("none", controller.observe(includeRole = true).status)
        assertEquals(0, daemon.roleReads)
        assertNoZigbeeRootReads(root)
    }

    @Test fun unknownFootprintNamesTheSeenFilesButRefusesActions() {
        val daemon = GatewayDaemon(state(setOf("zgateway")))
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        assertEquals("gateway · unknown layout: zgateway", controller.observe(includeRole = false).status)
        assertFalse(controller.enable())
        assertFalse(controller.disable())
        assertFalse(controller.reconcile(true))
        assertTrue(root.ran.isEmpty())
        assertTrue(daemon.effects.sent.isEmpty())
        assertNoZigbeeRootReads(root)
    }

    @Test fun unsupportedProfileDirectoryIsUnknownWithoutSubmittingAPath() {
        val daemon = GatewayDaemon(state(running = true))
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = "/vendor/other"), root, daemon)
        assertEquals("gateway · status unavailable", controller.observe(includeRole = true).status)
        assertNull(controller.running())
        assertNull(controller.role())
        assertFalse(controller.enable())
        assertFalse(controller.disable())
        assertEquals(0, daemon.roleReads)
        assertTrue(root.ran.isEmpty())
        assertNoZigbeeRootReads(root)
    }

    @Test fun capturedLayoutsDispatchExplicitStartAndStopThroughTheirOwnMechanisms() {
        for (files in listOf(managedZigbeeFiles, nativeFiles, fourXFiles)) {
            val daemon = GatewayDaemon(state(files), "Repeater")
            val root = FakeRootShell()
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
            assertTrue(controller.enable())
            assertTrue(controller.disable())
            when (files) {
                managedZigbeeFiles -> {
                    assertTrue("sh $dir/run_guard_process.sh" in root.ran)
                    assertTrue("sh $dir/run_guard_process.sh stop" in root.ran)
                }
                nativeFiles -> {
                    assertTrue(root.ran.any { "nohup sh $dir/guard_process.sh" in it })
                    assertEquals(listOf("ZIGBEECONTAIN"), daemon.effects.sent)
                    assertFalse(root.ran.any { "kill" in it })
                }
                else -> {
                    assertTrue(root.ran.any { "sh $dir/run.sh" in it })
                    assertEquals(listOf("ZIGBEECONTAIN"), daemon.effects.sent)
                }
            }
            assertNoZigbeeRootReads(root)
        }
    }

    @Test fun runningGatewayReassertsKnownCoordinatorRoleWithoutSpawningAnotherGuard() {
        val daemon = GatewayDaemon(state(nativeFiles, running = true, guard = true), "Coordinator")
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        assertTrue(controller.reconcile(true))
        assertTrue(root.ran.single().contains("network-role/switch"))
        assertNoZigbeeRootReads(root)
    }

    private fun publish(topic: String, payload: String) =
        "export LD_LIBRARY_PATH=$dir; $dir/mosquitto_pub -h 127.0.0.1 -p 1883 -i hapaneld_zp -t $topic -m '$payload'"
    // The search goes out in the vendor app's MQTT v5 envelope; its sequence is the request's wall time.
    private val search = "export LD_LIBRARY_PATH=$dir; $dir/mosquitto_pub -h 127.0.0.1 -p 1883 -i hapaneld_zp -V 5 " +
        "-D publish user-property reqClientId hapaneld_zp -D publish user-property reqSequence ${JoinTestClock.WALL} " +
        "-t zigbee/system/pair -m '{\"pair\":true}'"
    private fun controller(root: FakeRootShell, daemon: Daemon) =
        ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon, JoinTestClock(), { it.run() })
    private val repeater = publish("zigbee/system/network-role/switch", """{"role":"Repeater"}""")

    @Test fun aFourXJoinRequestAsksTheGatewayToSearchOnce() {
        val daemon = GatewayDaemon(state(fourXFiles, running = true), "Repeater")
        val root = FakeRootShell()
        assertTrue(controller(root, daemon).reconcile(true, requestJoin = true))
        assertEquals(listOf(search), root.ran)
    }

    @Test fun aFourXJoinRequestSetsRepeaterBeforeTheSearch() {
        val daemon = GatewayDaemon(state(fourXFiles, running = true), "Coordinator")
        val root = FakeRootShell()
        assertTrue(controller(root, daemon).reconcile(true, requestJoin = true))
        assertEquals(listOf(repeater, search), root.ran)
    }

    @Test fun theSearchTakesTheSingleAttemptPathThatNeverReplays() {
        val daemon = GatewayDaemon(state(fourXFiles, running = true), "Coordinator")
        val root = FakeRootShell()
        assertTrue(controller(root, daemon).reconcile(true, requestJoin = true))
        // run() can replay a command whose completion it missed; the search must reach the broker once.
        assertEquals(listOf(search), root.singleAttempts)
    }

    @Test fun aFourXReconcileWithoutAJoinRequestNeverSearches() {
        val daemon = GatewayDaemon(state(fourXFiles, running = true), "Repeater")
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        assertTrue(controller.reconcile(true))
        assertTrue(controller.enable())
        assertTrue(root.ran.isEmpty())
        assertNoZigbeeRootReads(root)
    }

    @Test fun otherLayoutsKeepTheRoleOnlyJoin() {
        for (files in listOf(managedZigbeeFiles, nativeFiles)) {
            val daemon = GatewayDaemon(state(files, running = true, guard = true), "Coordinator")
            val root = FakeRootShell()
            assertTrue(ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon).reconcile(true, requestJoin = true))
            assertEquals(listOf(repeater), root.ran)
        }
    }

    @Test fun aJoinRequestTheBrokerRefusesIsAFailedReconcile() {
        val daemon = GatewayDaemon(state(fourXFiles, running = true), "Repeater")
        val root = FakeRootShell(runResult = false)
        val controller = controller(root, daemon)
        assertFalse(controller.reconcile(true, requestJoin = true))
        assertEquals(listOf(search), root.ran)
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, controller.lastJoin?.outcome)
    }

    @Test fun stockGatewayOffRequiresConfirmedHelperContainment() {
        for (reply in listOf(
            DaemonLongResult.Reply("FAILED"), DaemonLongResult.NotSubmitted,
            DaemonLongResult.Indeterminate, DaemonLongResult.Reply("OK"),
        )) {
            val effects = FakeDaemon(longOutcomes = mapOf("ZIGBEECONTAIN" to reply))
            val daemon = GatewayDaemon(state(nativeFiles, running = true, guard = true), effects = effects)
            val root = FakeRootShell()
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)

            assertEquals(reply == DaemonLongResult.Reply("OK"), controller.reconcile(false), reply.toString())
            assertEquals(listOf("ZIGBEECONTAIN"), effects.sent)
            assertEquals(listOf(10_000L), effects.longTimeouts)
            assertTrue(root.ran.isEmpty())
        }
    }

    @Test fun anOffReconcileIgnoresAJoinRequest() {
        val daemon = GatewayDaemon(state(fourXFiles, running = true), "Repeater")
        val root = FakeRootShell()
        assertTrue(ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon).reconcile(false, requestJoin = true))
        assertTrue(root.ran.isEmpty())
        assertEquals(listOf("ZIGBEECONTAIN"), daemon.effects.sent)
    }

    @Test fun stockGuardLaunchIsNotReplayedWhenItsReplyIsLost() {
        val daemon = GatewayDaemon(state(nativeFiles))
        // The guard started, but the shell never confirmed the launch.
        val root = FakeRootShell(runResult = false, onRun = { daemon.state = state(nativeFiles, guard = true) })
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)

        assertFalse(controller.reconcile(desiredOn = true))
        assertTrue(controller.reconcile(desiredOn = true))
        assertEquals(listOf("nohup sh $dir/guard_process.sh >/dev/null 2>&1 &"), root.ran)
        assertEquals(root.ran, root.singleAttempts)
    }

    @Test fun guardStartupInFlightNeverSpawnsASecondSupervisor() {
        val daemon = GatewayDaemon(state(nativeFiles, guard = true))
        val root = FakeRootShell()
        assertTrue(ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon).reconcile(true))
        assertTrue(root.ran.isEmpty())
        assertNoZigbeeRootReads(root)
    }

    @Test fun explicitOnRetainsBestEffortRepeaterNudgeWhenStartupBrokerIsUnavailable() {
        val daemon = GatewayDaemon(state(nativeFiles, running = true, guard = true))
        val root = FakeRootShell()
        assertTrue(ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon).reconcile(true))
        assertTrue(root.ran.single().contains("network-role/switch"))
        assertNoZigbeeRootReads(root)
    }

    @Test fun managedContainmentRequiresBothGuardAndGatewayToStop() {
        for ((after, result) in listOf(
            state(guard = true) to ZigbeeContainmentResult.FAILED,
            state(running = true) to ZigbeeContainmentResult.FAILED,
            state() to ZigbeeContainmentResult.COMPLETE,
        )) {
            val daemon = GatewayDaemon(state(guard = true))
            val root = FakeRootShell(onRun = { daemon.state = after })
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
            val source = AndroidZigbeeGatewayHealthSource(dir, controller, root, daemon) { null }
            assertEquals(result, source.contain(ZigbeeGatewayLayout.MANAGED), after.toString())
            assertEquals(listOf("sh $dir/run_guard_process.sh stop"), root.ran)
        }
    }

    @Test fun unknownReadBackCannotProveManagedContainmentComplete() {
        val daemon = GatewayDaemon(state())
        val root = FakeRootShell(onRun = { daemon.state = null })
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        val source = AndroidZigbeeGatewayHealthSource(dir, controller, root, daemon) { null }
        assertEquals(ZigbeeContainmentResult.FAILED, source.contain(ZigbeeGatewayLayout.MANAGED))
        assertNoZigbeeRootReads(root)
    }
}
