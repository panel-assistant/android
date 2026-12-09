package io.panelassistant.android

import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.LatestDispatcher
import io.panelassistant.android.util.ZigbeeReadFixture
import io.panelassistant.android.util.zigbeeRoleWire
import io.panelassistant.android.util.zigbeeStateWire
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Request join on a stock 4.x gateway, through the production command dispatcher: only the owner's
 * explicit request asks the gateway to search for a network, and only once.
 */
internal class ZigbeeJoinRequestTest : PanelRuntimeRig() {
    private val dir = "/vendor/bin/siliconlabs_host"
    private val search = "-t zigbee/system/pair -m '{\"pair\":true}'"
    private val roleSwitch = "-t zigbee/system/network-role/switch"

    private class FourXPanel(root: FakeRootShell, role: String) {
        val wire = ZigbeeReadFixture().apply {
            replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = true)
            replies["ZIGBEEROLE"] = zigbeeRoleWire("""{"role":"$role"}""")
        }
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = "/vendor/bin/siliconlabs_host"), root, wire.client)
    }

    private fun Rig.install(panel: FourXPanel) {
        for (owner in listOf(core, commands)) {
            owner.javaClass.getDeclaredField("zigbee").apply { isAccessible = true }.set(owner, panel.controller)
        }
    }

    // The dispatcher's worker appends while the test reads: count over an array copy.
    private fun FakeRootShell.commands(): List<String> = ArrayList(ran)
    private fun FakeRootShell.searches() = commands().count { search in it }
    // The worker is serial, so a search published after the nth role switch belongs to that run or a
    // later one, and every earlier run's commands are already recorded.
    private fun FakeRootShell.searchedAfterRoleSwitch(n: Int): Boolean {
        val commands = commands()
        val at = commands.withIndex().filter { roleSwitch in it.value }.getOrNull(n - 1)?.index ?: return false
        return commands.drop(at + 1).any { search in it }
    }

    @Test fun aSwitchOnNeverSearchesAndAJoinRequestSearchesOnce() {
        val rig = rig()
        val root = FakeRootShell()
        val panel = FourXPanel(root, "Repeater")
        rig.install(panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { ArrayList(panel.wire.bytes).count { it.second == "ZIGBEEROLE" } >= 1 }, "the switch run read the role")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { root.searches() >= 1 }, "the join request reached the gateway")
            // The worker is serial: the switch's run finished before the join's run published its search.
            assertEquals(1, root.searches())
            assertEquals("${"export LD_LIBRARY_PATH=$dir; $dir/mosquitto_pub -h 127.0.0.1 -p 1883 -i hapaneld_zp "}$search",
                root.commands().single { search in it })
            assertEquals(1, ArrayList(root.singleAttempts).count { search in it }, "the search took the path that never replays")
        } finally { rig.close() }
    }

    /** A panel whose first ON run is held in its role switch, so later submissions queue behind it. */
    private class HeldFirstOn {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val holdFirstRoleSwitch = AtomicBoolean(true)
        val root = FakeRootShell(onRun = { cmd ->
            if ("-t zigbee/system/network-role/switch" in cmd && holdFirstRoleSwitch.getAndSet(false)) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        })
        // The role reads Coordinator, so every ON run publishes a role switch.
        val panel = FourXPanel(root, "Coordinator")
    }

    @Test fun aJoinCancelledByAnOffNeverSearchesEvenWhenALaterOnReplacesThatOff() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            // Join, OFF and ON all queue in the one pending slot before the held run ends: the OFF never runs.
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            held.release.countDown()
            assertTrue(awaitCondition { held.root.commands().count { roleSwitch in it } >= 2 }, "the final ON ran")
            // A fresh request is the barrier: its run publishes the third role switch and then its search,
            // and by then the final ON's run, with any search it made, is recorded.
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { held.root.searchedAfterRoleSwitch(3) }, "the fresh request searched")
            assertEquals(1, held.root.searches(), "only the fresh request searched; the cancelled join did not")
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinKeepsThroughALaterSwitchOnQueuedBehindIt() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            // A switch or boot ON that replaces the pending join must not erase it.
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            held.release.countDown()
            assertTrue(awaitCondition { held.root.searches() >= 1 }, "the join survived the later ON")
            // The barrier: a second request searches once more, so the first join was served exactly once.
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { held.root.searches() >= 2 })
            assertEquals(2, held.root.searches())
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinAcceptedWhileAnOffRunsIsServedOnceByTheNextOn() {
        val rig = rig()
        val root = FakeRootShell()
        val panel = FourXPanel(root, "Repeater")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdContain = AtomicBoolean(true)
        panel.wire.onSend = { cmd ->
            if (cmd == "ZIGBEECONTAIN" && holdContain.getAndSet(false)) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        }
        rig.install(panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertTrue(entered.await(20, TimeUnit.SECONDS), "the OFF run is held in its containment")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(rig.commands.requestZigbeeJoin())
            release.countDown()
            assertTrue(awaitCondition { root.searches() >= 1 }, "the join reached the gateway after the OFF")
            // The barrier: a second request searches once more, so the first join was served exactly once.
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { root.searches() >= 2 })
            assertEquals(2, root.searches())
        } finally {
            release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinTheClosedWorkerRefusesNeverSearchesFromTheRunningOn() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            val worker = rig.commands.javaClass.getDeclaredField("zigbeeWorker").apply { isAccessible = true }
                .get(rig.commands) as LatestDispatcher<*, *>
            worker.close() // polite: the held run is allowed to finish
            assertFalse(rig.commands.requestZigbeeJoin(), "a closed worker refuses the join")
            held.release.countDown()
            assertTrue(worker.awaitTermination(20_000), "the held ON run finished")
            assertEquals(0, held.root.searches(), "the running ON never took the refused join")
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinReplacedByOffIsDroppedNotCarriedToTheNextOn() {
        val rig = rig()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdFirstRoleSwitch = AtomicBoolean(true)
        // The role reads Coordinator, so every ON run publishes a role switch; the first one is held so
        // later submissions queue behind it in the single desired-state slot.
        val root = FakeRootShell(onRun = { cmd ->
            if (roleSwitch in cmd && holdFirstRoleSwitch.getAndSet(false)) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        })
        val panel = FourXPanel(root, "Coordinator")
        rig.install(panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            release.countDown()
            assertTrue(awaitCondition { ArrayList(panel.wire.rawCommands).contains("ZIGBEECONTAIN") }, "the OFF that replaced the join ran")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { root.commands().count { roleSwitch in it } >= 2 }, "the next ON ran")
            assertEquals(0, root.searches(), "a dropped join never searches on a later ON")
            // A fresh request is the barrier: once its search is published every earlier run has finished.
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { root.searches() >= 1 })
            assertEquals(1, root.searches())
        } finally {
            release.countDown()
            rig.close()
        }
    }
}
