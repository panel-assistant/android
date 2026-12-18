package io.panelassistant.android

import android.content.SharedPreferences
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.LatestDispatcher
import io.panelassistant.android.util.ZigbeeReadFixture
import io.panelassistant.android.util.zigbeeRoleWire
import io.panelassistant.android.util.zigbeeStateWire
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
            // The vendor app's MQTT v5 envelope, its sequence the request's wall time.
            assertTrue(
                Regex("""export LD_LIBRARY_PATH=$dir; $dir/mosquitto_pub -h 127\.0\.0\.1 -p 1883 -i hapaneld_zp -V 5 """ +
                    """-D publish user-property reqClientId hapaneld_zp -D publish user-property reqSequence \d+ """)
                    .containsMatchIn(root.commands().single { search in it }),
            )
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

    /** A 4.x panel whose join look blocks in its first log read until [releaseRead], and whose look ends on [looked]. */
    private class BlockedLook {
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val looked = CountDownLatch(1)
        val heldEntered = CountDownLatch(1)
        val releaseHeld = CountDownLatch(1)
        private val roleSwitches = java.util.concurrent.atomic.AtomicInteger()
        val fake = FakeRootShell(onRun = { cmd ->
            // The third ON run is held in its role switch, so the OFF and ON after it share the pending slot.
            if ("-t zigbee/system/network-role/switch" in cmd && roleSwitches.incrementAndGet() == 3) {
                heldEntered.countDown()
                releaseHeld.await(20, TimeUnit.SECONDS)
            }
        })
        val root = object : io.panelassistant.android.platform.RootShell by fake {
            override fun runOutputIsolatedBounded(cmd: String, maxBytes: Long, timeoutMs: Long): String? = when {
                cmd.startsWith("{ wc -c") -> "100"
                "tail -c" in cmd -> {
                    readEntered.countDown()
                    releaseRead.await(20, TimeUnit.SECONDS)
                    val seq = ArrayList(fake.ran).firstNotNullOf { Regex("reqSequence (\\d+)").find(it)?.groupValues?.get(1) }
                    val ours = "property: reqClientId:hapaneld_zp, reqSequence:$seq"
                    "mqtt_sub : topic: zigbee/system/pair, payload: {\"pair\":true}, $ours\n" +
                        "mqtt_pub : topic: zigbee/system/pairing, payload: {\"pairing\":true,\"countdown\":180}, $ours\n" +
                        "mqtt_pub : topic: zigbee/system/paired, payload: {\"panID\":\"573f\",\"channel\":15}, property: reqClientId:zigbee, reqSequence:1"
                }
                else -> ""
            }
        }
        val wire = ZigbeeReadFixture().apply {
            replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = true)
            replies["ZIGBEEROLE"] = zigbeeRoleWire("""{"role":"Coordinator"}""")
        }
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = "/vendor/bin/siliconlabs_host"), root, wire.client,
            observeLater = { look -> Thread { look.run(); looked.countDown() }.start() },
        )
    }

    @Test fun anOffThatALaterOnCoalescesAwayStillEndsTheOpenLook() {
        val rig = rig()
        val panel = BlockedLook()
        for (owner in listOf(rig.core, rig.commands)) {
            owner.javaClass.getDeclaredField("zigbee").apply { isAccessible = true }.set(owner, panel.controller)
        }
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { ArrayList(panel.fake.ran).count { roleSwitch in it } >= 1 }, "the ON ran")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(panel.readEntered.await(20, TimeUnit.SECONDS), "the look is blocked in its log read")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(panel.heldEntered.await(20, TimeUnit.SECONDS), "an ON run holds the actuator")
            // OFF then ON while the actuator is busy: both are saved, and the ON replaces the OFF in the pending slot.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            panel.releaseHeld.countDown()
            assertTrue(awaitCondition { ArrayList(panel.fake.ran).count { roleSwitch in it } >= 4 }, "the coalesced ON ran")
            panel.releaseRead.countDown()
            assertTrue(panel.looked.await(20, TimeUnit.SECONDS), "the look ended")
            assertEquals(1, ArrayList(panel.fake.ran).count { search in it }, "one search, no OFF actuated")
            assertEquals(io.panelassistant.android.control.ZigbeeJoinOutcome.UNOBSERVED, panel.controller.lastJoin!!.outcome)
        } finally {
            panel.releaseHeld.countDown()
            panel.releaseRead.countDown()
            rig.close()
        }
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

    private fun FourXPanel.contained() = "ZIGBEECONTAIN" in ArrayList(wire.rawCommands)

    @Test fun anOffPersistedWhileAJoinPreparesRefusesTheJoin() {
        val retryEntered = CountDownLatch(1)
        val resumeRetry = CountDownLatch(1)
        val pauseNextRetry = AtomicBoolean(false)
        val rig = rig(onZigbeeExplicitRetry = {
            if (pauseNextRetry.getAndSet(false)) {
                retryEntered.countDown()
                check(resumeRetry.await(20, TimeUnit.SECONDS))
            }
        })
        val held = HeldFirstOn()
        val executor = Executors.newSingleThreadExecutor()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            // The join passed its first check and is in its retry when the owner switches the router OFF.
            pauseNextRetry.set(true)
            val join = executor.submit<Boolean> { rig.commands.requestZigbeeJoin() }
            assertTrue(retryEntered.await(20, TimeUnit.SECONDS))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertFalse(rig.config.zigbeeRouterEnabled)
            resumeRetry.countDown()
            val accepted = join.get(20, TimeUnit.SECONDS)
            held.release.countDown()
            assertTrue(awaitCondition { held.root.searches() != 0 || held.panel.contained() })
            assertEquals(
                Triple(false, true, 0),
                Triple(accepted, held.panel.contained(), held.root.searches()),
                "join admission, OFF containment, searches",
            )
        } finally {
            resumeRetry.countDown()
            held.release.countDown()
            executor.shutdownNow()
            rig.close()
        }
    }

    /** Preferences that report each read of the router setting, on the reading thread. */
    private class RouterReads(private val base: SharedPreferences) : SharedPreferences by base {
        @Volatile var onRouterRead: () -> Unit = {}
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            base.getBoolean(key, defValue).also { if (key == "zigbee_router") onRouterRead() }
    }

    @Test fun anOffDuringAJoinsAdmissionRunsAfterTheJoin() {
        val prefs = RouterReads(proxy(ConcurrentHashMap()))
        val joinThread = AtomicReference<Thread?>()
        val armed = AtomicBoolean(false)
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        // After its retry, the join's next read of the setting is its admission check: hold the join there.
        prefs.onRouterRead = {
            if (Thread.currentThread() === joinThread.get() && armed.getAndSet(false)) {
                paused.countDown()
                resume.await(20, TimeUnit.SECONDS)
            }
        }
        val rig = rig(sharedConfig = Config(prefs), onZigbeeExplicitRetry = {
            if (Thread.currentThread() === joinThread.get()) armed.set(true)
        })
        val held = HeldFirstOn()
        val executor = Executors.newFixedThreadPool(2)
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            val join = executor.submit<Boolean> { joinThread.set(Thread.currentThread()); rig.commands.requestZigbeeJoin() }
            assertTrue(paused.await(20, TimeUnit.SECONDS), "the join read the setting ON for its admission")
            val off = executor.submit<PanelAssistantCommandResult> { submitNative(rig, "zigbee_router", "OFF") }
            // An OFF that nothing orders after the join persists within this second.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (rig.config.zigbeeRouterEnabled && System.nanoTime() < deadline) Thread.sleep(10)
            resume.countDown()
            assertTrue(join.get(20, TimeUnit.SECONDS), "the join was admitted before the OFF")
            assertEquals(PanelAssistantCommandResult.Applied, off.get(20, TimeUnit.SECONDS))
            held.release.countDown()
            assertTrue(awaitCondition { held.root.searches() != 0 || held.panel.contained() })
            assertEquals(Pair(true, 0), Pair(held.panel.contained(), held.root.searches()), "the later OFF replaced the join")
        } finally {
            resume.countDown()
            held.release.countDown()
            executor.shutdownNow()
            rig.close()
        }
    }

    /** Runs the boot reconcile on its own thread, held in its gateway read until [release]. */
    private class HeldBootRead(panel: FourXPanel, private val rig: Rig) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val thread = AtomicReference<Thread?>()
        private val executor = Executors.newSingleThreadExecutor()
        init {
            panel.wire.onRead = { cmd ->
                if (cmd == "ZIGBEESTATE" && Thread.currentThread() === thread.get()) {
                    entered.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
            }
        }
        fun start() = executor.submit {
            thread.set(Thread.currentThread())
            rig.core.ensureCapabilityChannels(Capabilities(zigbeePresent = true))
            rig.commands.reconcileZigbeeBoot()
        }
        fun close() { release.countDown(); executor.shutdownNow() }
    }

    @Test fun aBootReadThatAJoinOvertakesNeverCancelsTheJoin() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        val boot = HeldBootRead(held.panel, rig)
        try {
            rig.start()
            rig.config.setZigbeeRouterEnabled(false) // the owner's OFF; the gateway still reads running
            val bootRun = boot.start()
            assertTrue(boot.entered.await(20, TimeUnit.SECONDS), "the boot reconcile is reading the gateway")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the ON run is held in its role switch")
            assertTrue(rig.commands.requestZigbeeJoin())
            boot.release.countDown()
            bootRun.get(20, TimeUnit.SECONDS)
            held.release.countDown()
            assertTrue(awaitCondition { held.root.searches() != 0 || held.panel.contained() })
            assertEquals(Pair(false, 1), Pair(held.panel.contained(), held.root.searches()), "the boot's earlier OFF never ran")
            assertTrue(rig.config.zigbeeRouterEnabled)
        } finally {
            boot.close()
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aBootReadThatAnOffOvertakesNeverRestartsTheRouter() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        val boot = HeldBootRead(held.panel, rig)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the ON run is held in its role switch")
            // The boot reads a stopped gateway while the setting is ON, so it would queue an ON.
            held.panel.wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = false)
            val bootRun = boot.start()
            assertTrue(boot.entered.await(20, TimeUnit.SECONDS), "the boot reconcile is reading the gateway")
            held.panel.wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = true)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            boot.release.countDown()
            bootRun.get(20, TimeUnit.SECONDS)
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.contained() }, "the owner's OFF ran after the held ON")
            assertFalse(rig.config.zigbeeRouterEnabled)
        } finally {
            boot.close()
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun anOffAfterTheBootReadsTheSettingRunsAfterTheBootsAdmission() {
        val prefs = RouterReads(proxy(ConcurrentHashMap()))
        val bootThread = AtomicReference<Thread?>()
        val armed = AtomicBoolean(false)
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        // The boot's one read of the setting comes after its gateway read: hold the boot right there.
        prefs.onRouterRead = {
            if (Thread.currentThread() === bootThread.get() && armed.getAndSet(false)) {
                paused.countDown()
                resume.await(20, TimeUnit.SECONDS)
            }
        }
        val rig = rig(sharedConfig = Config(prefs))
        val held = HeldFirstOn()
        val executor = Executors.newFixedThreadPool(2)
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the ON run is held in its role switch")
            // The boot reads a stopped gateway while the setting is ON, so it queues an ON.
            held.panel.wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = false)
            val boot = executor.submit {
                bootThread.set(Thread.currentThread())
                rig.core.ensureCapabilityChannels(Capabilities(zigbeePresent = true))
                armed.set(true)
                rig.commands.reconcileZigbeeBoot()
            }
            assertTrue(paused.await(20, TimeUnit.SECONDS), "the boot read the setting ON")
            held.panel.wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = true)
            val off = executor.submit<PanelAssistantCommandResult> { submitNative(rig, "zigbee_router", "OFF") }
            // An OFF that nothing orders after the boot's admission persists within this second.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (rig.config.zigbeeRouterEnabled && System.nanoTime() < deadline) Thread.sleep(10)
            resume.countDown()
            boot.get(20, TimeUnit.SECONDS)
            assertEquals(PanelAssistantCommandResult.Applied, off.get(20, TimeUnit.SECONDS))
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.contained() }, "the owner's OFF replaced the boot's ON")
            assertFalse(rig.config.zigbeeRouterEnabled)
        } finally {
            resume.countDown()
            held.release.countDown()
            executor.shutdownNow()
            rig.close()
        }
    }

    @Test fun aJoinQueuedBeforeContainmentNeverSearches() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "the first ON run is held in its role switch")
            assertTrue(rig.commands.requestZigbeeJoin())
            // Health containment persists OFF directly; it queues nothing behind the join.
            rig.config.setZigbeeRouterEnabled(false)
            held.release.countDown()
            assertTrue(awaitCondition { held.root.commands().count { roleSwitch in it } >= 2 }, "the queued join ran")
            // The barrier: an OFF queued now runs after the join's run, which recorded any search it made.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertTrue(awaitCondition { held.panel.contained() })
            assertEquals(0, held.root.searches(), "a join that waited past containment never searched")
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    private fun assertOffThenOnCancelsInFlightJoin(pauseCommand: (String) -> Boolean, label: String) {
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val pauseOnce = AtomicBoolean(true)
        val fake = FakeRootShell()
        val root = object : io.panelassistant.android.platform.RootShell by fake {
            override fun runOutputIsolatedBounded(cmd: String, maxBytes: Long, timeoutMs: Long): String? {
                if (pauseCommand(cmd) && pauseOnce.getAndSet(false)) {
                    readEntered.countDown()
                    releaseRead.await(20, TimeUnit.SECONDS)
                }
                return when {
                    "zigbee/system/availability" in cmd -> """{"online":true}"""
                    cmd.startsWith("{ wc -c") -> "100"
                    else -> ""
                }
            }
        }
        val wire = ZigbeeReadFixture().apply {
            replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = true)
            replies["ZIGBEEROLE"] = zigbeeRoleWire("""{"role":"Repeater"}""")
        }
        val controller = ZigbeeController(
            fakeProfile(zigbeeGatewayDir = dir), root, wire.client,
            observeLater = {},
        )
        val rig = rig()
        for (owner in listOf(rig.core, rig.commands)) {
            owner.javaClass.getDeclaredField("zigbee").apply { isAccessible = true }.set(owner, controller)
        }
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { ArrayList(wire.bytes).count { it.second == "ZIGBEEROLE" } >= 1 }, "initial ON ran ($label)")
            assertTrue(rig.commands.requestZigbeeJoin(), "initial join accepted ($label)")
            assertTrue(readEntered.await(20, TimeUnit.SECONDS), "join paused in bounded read ($label)")
            // OFF ends the join look (advancing joinGeneration) and ON restores the enabled Boolean before the read resumes.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            releaseRead.countDown()
            // Wait for the coalesced ON to run after the paused join returns, confirming the cancelled join sent zero pair commands.
            assertTrue(awaitCondition { ArrayList(wire.bytes).count { it.second == "ZIGBEEROLE" } >= 3 }, "coalesced ON ran ($label)")
            assertEquals(0, fake.searches(), "cancelled join must send zero pair commands ($label)")
            // A fresh explicit request sends exactly one pair command.
            assertTrue(rig.commands.requestZigbeeJoin(), "fresh join accepted ($label)")
            assertTrue(awaitCondition { fake.searches() >= 1 }, "fresh join published pair command ($label)")
            assertEquals(1, fake.searches(), "fresh explicit join sends exactly one pair command ($label)")
        } finally {
            releaseRead.countDown()
            rig.close()
        }
    }

    @Test fun anOffThenOnWhileReadingAvailabilityCancelsThePendingJoin() {
        assertOffThenOnCancelsInFlightJoin({ "zigbee/system/availability" in it }, "availability")
    }

    @Test fun anOffThenOnWhileReadingLogOffsetsCancelsThePendingJoin() {
        assertOffThenOnCancelsInFlightJoin({ it.startsWith("{ wc -c") }, "offsets")
    }
}
