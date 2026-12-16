package io.panelassistant.android

import android.content.SharedPreferences
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeJoinOutcome
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.LatestDispatcher
import io.panelassistant.android.util.ZigbeeReadFixture
import io.panelassistant.android.util.ezspWire
import io.panelassistant.android.util.zigbeeStateWire
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Native EZSP Request join through the production command dispatcher: only the owner's explicit
 * request calls `EZSPJOIN`, and only once; OFF / containment / boot-reconcile races never leak a
 * cancelled join or resurrect a stopped radio.
 */
internal class ZigbeeJoinRequestTest : PanelRuntimeRig() {

    private class NativeEzspPanel(
        val root: FakeRootShell = FakeRootShell(),
        initiallyRunning: Boolean = false,
        observeLater: (Runnable) -> Unit = {},
        profile: io.panelassistant.android.device.DeviceProfile = fakeProfile(
            zigbeeGatewayDir = "/vendor/bin/siliconlabs_host",
            ezspMode = EzspSerialMode.MODE_115200_XON,
        ),
        initialMode: String = "115200_XON",
    ) {
        val runningWire = ezspWire(
            verb = "EZSPSTATUS", state = "running", mode = initialMode, ezsp = 14, joined = "1", role = "router", join = "idle",
        )
        val stoppedWire = ezspWire(verb = "EZSPSTATUS", state = "stopped", join = "idle")
        var userOnRead: (String) -> Unit = {}

        val joinSeq = AtomicInteger(1)
        val wire = ZigbeeReadFixture().apply {
            version = "HELPER version=1.21.0 proto=1.21"
            replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = false)
            replies["EZSPSTATUS"] = if (initiallyRunning) runningWire else stoppedWire
            for (mode in listOf("115200_XON", "115200_RTS")) {
                replies["EZSPSTART $mode"] = ezspWire(
                    verb = "EZSPSTART", state = "running", mode = mode, ezsp = 14, joined = "1", role = "router",
                )
            }
            replies["EZSPJOIN"] = "EZSPJOIN state=searching seq=1\n".toByteArray()
            replies["EZSPSTOP"] = "OK\n".toByteArray()
            onRead = { cmd ->
                userOnRead(cmd)
                when {
                    cmd.startsWith("EZSPSTART ") -> {
                        val startedMode = cmd.removePrefix("EZSPSTART ")
                        replies["EZSPSTATUS"] = ezspWire(
                            verb = "EZSPSTATUS", state = "running", mode = startedMode, ezsp = 14, joined = "1", role = "router", join = "idle",
                        )
                    }
                    cmd == "EZSPSTOP" -> replies["EZSPSTATUS"] = stoppedWire
                    cmd == "EZSPJOIN" -> replies["EZSPJOIN"] = "EZSPJOIN state=searching seq=${joinSeq.incrementAndGet()}\n".toByteArray()
                }
            }
        }
        val controller = ZigbeeController(
            profile,
            root,
            wire.client,
            observeLater = observeLater,
        )

        fun commands(): List<String> = synchronized(wire.bytes) { ArrayList(wire.bytes).map { it.second } }
        fun starts(): Int = commands().count { it.startsWith("EZSPSTART ") }
        fun joins(): Int = commands().count { it == "EZSPJOIN" }
        fun stops(): Int = commands().count { it == "EZSPSTOP" }
    }

    private fun Rig.install(panel: NativeEzspPanel) {
        for (owner in listOf(core, commands)) {
            owner.javaClass.getDeclaredField("zigbee").apply { isAccessible = true }.set(owner, panel.controller)
        }
    }

    @Test fun aSwitchOnNeverJoinsAndAJoinRequestCallsEzspJoinOnceWithNoRootShell() {
        val rig = rig()
        val panel = NativeEzspPanel()
        rig.install(panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { panel.starts() >= 1 }, "ON started native EZSP")
            assertEquals(0, panel.joins(), "plain ON must never invoke EZSPJOIN")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { panel.joins() >= 1 }, "explicit join invoked EZSPJOIN")
            assertEquals(1, panel.joins())
            assertTrue(panel.root.ran.isEmpty(), "native EZSP never runs mosquitto or root shell commands")
        } finally { rig.close() }
    }

    /** A panel whose first ON run is held in `EZSPSTART`, so later submissions queue behind it. */
    private class HeldFirstOn {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val holdFirstStart = AtomicBoolean(true)
        val panel = NativeEzspPanel().apply {
            userOnRead = { cmd ->
                if (cmd == "EZSPSTART 115200_XON" && holdFirstStart.getAndSet(false)) {
                    entered.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
            }
        }
    }

    @Test fun anOffThatALaterOnCoalescesAwayStillEndsTheOpenLook() {
        val rig = rig()
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val looked = CountDownLatch(1)
        val heldEntered = CountDownLatch(1)
        val releaseHeld = CountDownLatch(1)
        val holdNextWorkerStatus = AtomicBoolean(false)
        val firstJoinPoll = AtomicBoolean(true)
        val lookThread = AtomicReference<Thread?>()
        val panel = NativeEzspPanel(
            initiallyRunning = false,
            observeLater = { look ->
                Thread {
                    lookThread.set(Thread.currentThread())
                    look.run()
                    looked.countDown()
                }.start()
            },
        )
        panel.userOnRead = { cmd ->
            if (cmd == "EZSPSTATUS" && Thread.currentThread() === lookThread.get() && firstJoinPoll.getAndSet(false)) {
                readEntered.countDown()
                releaseRead.await(20, TimeUnit.SECONDS)
            } else if (cmd == "EZSPSTATUS" && Thread.currentThread() !== lookThread.get() &&
                holdNextWorkerStatus.getAndSet(false)
            ) {
                heldEntered.countDown()
                releaseHeld.await(20, TimeUnit.SECONDS)
            }
        }
        rig.install(panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { panel.starts() >= 1 }, "first ON ran")
            panel.wire.replies["EZSPSTATUS"] = ezspWire(
                verb = "EZSPSTATUS", state = "running", mode = "115200_XON", ezsp = 14, joined = "1", role = "router", pan = "0x573f", channel = 15, join = "joined", joinSeq = 1L,
            )
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(readEntered.await(20, TimeUnit.SECONDS), "the look is blocked in its status read")
            holdNextWorkerStatus.set(true)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(heldEntered.await(20, TimeUnit.SECONDS), "second ON holds the actuator")
            // OFF then ON while busy: OFF is coalesced away in the worker slot, yet must end the open join look.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            releaseHeld.countDown()
            assertTrue(awaitCondition { panel.commands().count { it == "EZSPSTATUS" } >= 4 }, "coalesced ON ran")
            releaseRead.countDown()
            assertTrue(looked.await(20, TimeUnit.SECONDS), "the look ended")
            assertEquals(1, panel.joins())
            assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, panel.controller.lastJoin?.outcome)
        } finally {
            releaseHeld.countDown()
            releaseRead.countDown()
            rig.close()
        }
    }

    @Test fun aJoinCancelledByAnOffNeverJoinsEvenWhenALaterOnReplacesThatOff() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS), "first ON is held in EZSPSTART")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            held.release.countDown()
            // Fresh join request acts as the serial barrier after the coalesced ON finishes.
            assertTrue(awaitCondition { held.panel.commands().count { it == "EZSPSTATUS" } >= 3 }, "final ON ran")
            assertEquals(0, held.panel.joins(), "cancelled join never ran")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { held.panel.joins() >= 1 }, "fresh request joined")
            assertEquals(1, held.panel.joins())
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
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.joins() >= 1 }, "the join survived the later ON")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { held.panel.joins() >= 2 })
            assertEquals(2, held.panel.joins())
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinAcceptedWhileAnOffRunsIsServedOnceByTheNextOn() {
        val rig = rig()
        val panel = NativeEzspPanel(initiallyRunning = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdStop = AtomicBoolean(true)
        panel.userOnRead = { cmd ->
            if (cmd == "EZSPSTOP" && holdStop.getAndSet(false)) {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        }
        rig.install(panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertTrue(entered.await(20, TimeUnit.SECONDS), "OFF run is held in EZSPSTOP")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(rig.commands.requestZigbeeJoin())
            release.countDown()
            assertTrue(awaitCondition { panel.joins() >= 1 }, "join reached native driver after OFF")
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { panel.joins() >= 2 })
            assertEquals(2, panel.joins())
        } finally {
            release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinTheClosedWorkerRefusesNeverJoinsFromTheRunningOn() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            val worker = rig.commands.javaClass.getDeclaredField("zigbeeWorker").apply { isAccessible = true }
                .get(rig.commands) as LatestDispatcher<*, *>
            worker.close()
            assertFalse(rig.commands.requestZigbeeJoin(), "closed worker refuses join")
            held.release.countDown()
            assertTrue(worker.awaitTermination(20_000))
            assertEquals(0, held.panel.joins())
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinReplacedByOffIsDroppedNotCarriedToTheNextOn() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.stops() >= 1 }, "OFF replaced the join")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(awaitCondition { held.panel.starts() >= 2 })
            assertEquals(0, held.panel.joins())
            assertTrue(rig.commands.requestZigbeeJoin())
            assertTrue(awaitCondition { held.panel.joins() >= 1 })
            assertEquals(1, held.panel.joins())
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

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
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            pauseNextRetry.set(true)
            val join = executor.submit<Boolean> { rig.commands.requestZigbeeJoin() }
            assertTrue(retryEntered.await(20, TimeUnit.SECONDS))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertFalse(rig.config.zigbeeRouterEnabled)
            resumeRetry.countDown()
            val accepted = join.get(20, TimeUnit.SECONDS)
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.joins() != 0 || held.panel.stops() != 0 })
            assertEquals(Triple(false, true, 0), Triple(accepted, held.panel.stops() > 0, held.panel.joins()))
        } finally {
            resumeRetry.countDown()
            held.release.countDown()
            executor.shutdownNow()
            rig.close()
        }
    }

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
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            val join = executor.submit<Boolean> { joinThread.set(Thread.currentThread()); rig.commands.requestZigbeeJoin() }
            assertTrue(paused.await(20, TimeUnit.SECONDS))
            val off = executor.submit<PanelAssistantCommandResult> { submitNative(rig, "zigbee_router", "OFF") }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (rig.config.zigbeeRouterEnabled && System.nanoTime() < deadline) Thread.sleep(10)
            resume.countDown()
            assertTrue(join.get(20, TimeUnit.SECONDS))
            assertEquals(PanelAssistantCommandResult.Applied, off.get(20, TimeUnit.SECONDS))
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.joins() != 0 || held.panel.stops() != 0 })
            assertEquals(Pair(true, 0), Pair(held.panel.stops() > 0, held.panel.joins()))
        } finally {
            resume.countDown()
            held.release.countDown()
            executor.shutdownNow()
            rig.close()
        }
    }

    private class HeldBootRead(panel: NativeEzspPanel, private val rig: Rig) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val thread = AtomicReference<Thread?>()
        private val executor = Executors.newSingleThreadExecutor()
        init {
            val prior = panel.userOnRead
            panel.userOnRead = { cmd ->
                prior(cmd)
                if (cmd == "EZSPSTATUS" && Thread.currentThread() === thread.get()) {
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
            rig.config.setZigbeeRouterEnabled(false)
            held.panel.wire.replies["EZSPSTATUS"] = held.panel.runningWire
            val bootRun = boot.start()
            assertTrue(boot.entered.await(20, TimeUnit.SECONDS))
            held.panel.wire.replies["EZSPSTATUS"] = held.panel.stoppedWire
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            assertTrue(rig.commands.requestZigbeeJoin())
            boot.release.countDown()
            bootRun.get(20, TimeUnit.SECONDS)
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.joins() != 0 || held.panel.stops() != 0 })
            assertEquals(Pair(false, 1), Pair(held.panel.stops() > 0, held.panel.joins()))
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
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            val bootRun = boot.start()
            assertTrue(boot.entered.await(20, TimeUnit.SECONDS))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            boot.release.countDown()
            bootRun.get(20, TimeUnit.SECONDS)
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.stops() > 0 }, "owner OFF ran after held ON")
            assertFalse(rig.config.zigbeeRouterEnabled)
        } finally {
            boot.close()
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun aJoinQueuedBeforeContainmentNeverJoins() {
        val rig = rig()
        val held = HeldFirstOn()
        rig.install(held.panel)
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(held.entered.await(20, TimeUnit.SECONDS))
            assertTrue(rig.commands.requestZigbeeJoin())
            rig.config.setZigbeeRouterEnabled(false)
            held.release.countDown()
            assertTrue(awaitCondition { held.panel.commands().count { it == "EZSPSTATUS" } >= 3 })
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertTrue(awaitCondition { held.panel.stops() > 0 })
            assertEquals(0, held.panel.joins(), "join waiting past containment never called EZSPJOIN")
        } finally {
            held.release.countDown()
            rig.close()
        }
    }

    @Test fun serviceStopPreservesHelperEzspRouterAndReplacementReattachesWithoutRestart() {
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val looked = CountDownLatch(1)
        val firstJoinPoll = AtomicBoolean(true)
        val lookThread = AtomicReference<Thread?>()
        val panel = NativeEzspPanel(
            initiallyRunning = false,
            observeLater = { look ->
                Thread {
                    lookThread.set(Thread.currentThread())
                    look.run()
                    looked.countDown()
                }.start()
            },
        )
        panel.userOnRead = { cmd ->
            if (cmd == "EZSPSTATUS" && Thread.currentThread() === lookThread.get() && firstJoinPoll.getAndSet(false)) {
                readEntered.countDown()
                releaseRead.await(20, TimeUnit.SECONDS)
            }
        }

        val rig1 = rig()
        rig1.install(panel)
        try {
            rig1.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig1, "zigbee_router", "ON"))
            assertTrue(awaitCondition { panel.starts() == 1 }, "first service started helper EZSP router")
            panel.wire.replies["EZSPSTATUS"] = ezspWire(
                verb = "EZSPSTATUS", state = "running", mode = "115200_XON", ezsp = 14, joined = "0", role = "none", join = "searching", joinSeq = 1L,
            )
            assertTrue(rig1.commands.requestZigbeeJoin())
            assertTrue(readEntered.await(20, TimeUnit.SECONDS), "join look is polling")
            // Service shutdown retires app worker and ends join poll without sending EZSPSTOP.
            rig1.close()
            releaseRead.countDown()
            assertTrue(looked.await(20, TimeUnit.SECONDS), "join poll exited after service stop")
            assertEquals(0, panel.stops(), "service shutdown intentionally keeps helper EZSP router alive on /dev/ttyS5")
            assertEquals(ZigbeeJoinOutcome.UNOBSERVED, panel.controller.lastJoin?.outcome)

            // Replacement service re-attaches via reconcileZigbeeBoot() with zero EZSPSTOP/EZSPSTART churn.
            val rig2 = rig()
            rig2.config.setZigbeeRouterEnabled(true)
            val panel2 = NativeEzspPanel(initiallyRunning = true)
            rig2.install(panel2)
            try {
                rig2.start()
                rig2.core.ensureCapabilityChannels(Capabilities(zigbeePresent = panel2.controller.present()))
                rig2.commands.reconcileZigbeeBoot()
                assertTrue(panel2.commands().contains("EZSPSTATUS"), "replacement checked live helper status")
                assertEquals(0, panel2.starts(), "replacement re-attaches without restarting running helper")
                assertEquals(0, panel2.stops(), "replacement never stops running helper when desired ON")
            } finally {
                rig2.close()
            }
        } finally {
            releaseRead.countDown()
            rig1.close()
        }
    }

    @Test fun bootAndEnableWithRetained120HelperPreserveVendorFallbackAndFailClosedOnNativeStart() {
        val rig = rig()
        val panel = NativeEzspPanel(initiallyRunning = false)
        panel.wire.version = "HELPER version=1.20.0 proto=1.20"
        panel.wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = true)
        panel.wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        rig.install(panel)
        try {
            rig.start()
            assertTrue(panel.controller.present(), "retained 1.20 helper still establishes vendor Zigbee capability")
            rig.core.ensureCapabilityChannels(Capabilities(zigbeePresent = panel.controller.present()))
            // Desired OFF on boot with retained 1.20 helper still contains boot-started vendor gateway + EZSPSTOP.
            rig.config.setZigbeeRouterEnabled(false)
            rig.commands.reconcileZigbeeBoot()
            assertTrue(awaitCondition { panel.wire.rawCommands.contains("ZIGBEECONTAIN") }, "boot OFF contained vendor on retained 1.20 helper")
            assertTrue(panel.stops() >= 1, "boot OFF sent compatible EZSPSTOP to retained 1.20 helper")
            assertEquals(0, panel.starts(), "retained 1.20 helper never receives 1.21 EZSPSTART")

            // Subsequent explicit ON fails closed without sending 1.21 EZSPSTART on the retained 1.20 wire.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertFalse(panel.controller.enable())
            assertEquals(0, panel.starts(), "explicit ON fails closed on retained 1.20 helper")
        } finally {
            rig.close()
        }
    }

    @Test fun savedOffOnRetained120HelperStillSendsEzspStopEvenWhenVendorIsStopped() {
        val rig = rig()
        val panel = NativeEzspPanel(initiallyRunning = false)
        panel.wire.version = "HELPER version=1.20.0 proto=1.20"
        // Vendor zgateway is stopped while a retained 1.20 helper may still hold an active native EZSP worker.
        panel.wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files = setOf("run.sh", "zgateway", "mosquitto"), running = false)
        rig.install(panel)
        try {
            rig.start()
            assertTrue(panel.controller.present())
            rig.core.ensureCapabilityChannels(Capabilities(zigbeePresent = panel.controller.present()))
            rig.config.setZigbeeRouterEnabled(false)
            rig.commands.reconcileZigbeeBoot()
            assertTrue(
                awaitCondition { panel.stops() >= 1 },
                "saved OFF on retained 1.20 helper must still invoke disable() and send EZSPSTOP when vendor is stopped",
            )
            assertEquals(0, panel.starts(), "retained 1.20 helper never receives 1.21 EZSPSTART")
        } finally {
            rig.close()
        }
    }

    @Test fun bootReconcileSwitchesRetainedGen1XonWorkerToRtsWhileMatchingRtsStaysRunning() {
        val gen1Profile = io.panelassistant.android.device.profile.BundledProfileFixtures.profile("nspanel-pro")

        // Retained Gen 1 worker running in old 115200_XON mode after profile upgrade to 115200_RTS.
        val rigSwitch = rig()
        rigSwitch.config.setZigbeeRouterEnabled(true)
        val retainedXon = NativeEzspPanel(initiallyRunning = true, profile = gen1Profile, initialMode = "115200_XON")
        rigSwitch.install(retainedXon)
        try {
            rigSwitch.start()
            rigSwitch.core.ensureCapabilityChannels(Capabilities(zigbeePresent = retainedXon.controller.present()))
            rigSwitch.commands.reconcileZigbeeBoot()
            assertTrue(
                awaitCondition { retainedXon.commands().contains("EZSPSTART 115200_RTS") },
                "boot reconciliation must restart retained XON worker into 115200_RTS",
            )
            assertEquals(0, retainedXon.stops(), "helper handles mode switch in EZSPSTART without separate EZSPSTOP")
            assertTrue(retainedXon.wire.rawCommands.none { it == "ZIGBEECONTAIN" })
        } finally {
            rigSwitch.close()
        }

        // Control: Gen 1 worker already running in matching 115200_RTS stays untouched.
        val rigMatch = rig()
        rigMatch.config.setZigbeeRouterEnabled(true)
        val matchingRts = NativeEzspPanel(initiallyRunning = true, profile = gen1Profile, initialMode = "115200_RTS")
        rigMatch.install(matchingRts)
        try {
            rigMatch.start()
            rigMatch.core.ensureCapabilityChannels(Capabilities(zigbeePresent = matchingRts.controller.present()))
            rigMatch.commands.reconcileZigbeeBoot()
            assertTrue(matchingRts.commands().contains("EZSPSTATUS"))
            assertEquals(0, matchingRts.starts(), "matching 115200_RTS worker must not be restarted")
            assertEquals(0, matchingRts.stops())
        } finally {
            rigMatch.close()
        }
    }
}
