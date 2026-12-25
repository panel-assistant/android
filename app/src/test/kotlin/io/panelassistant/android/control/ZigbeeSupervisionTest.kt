package io.panelassistant.android.control

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.platform.HELPER_ZIGBEE_DIRECTORY
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.ZigbeeReadFixture
import io.panelassistant.android.util.zigbeeStateWire
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

internal class ZigbeeSupervisionTest : PanelRuntimeRig() {
    private val root = FakeRootShell()
    private val wire = ZigbeeReadFixture().apply {
        version = "HELPER version=1.25.0 proto=1.25"
        replies["ZIGBEESTATE"] = zigbeeStateWire(running = true, guardRunning = true)
    }
    private val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)

    @Test fun helperOlderThanProtocol125IsTreatedAsUnsupportedWithoutSendingVerb() {
        wire.version = "HELPER version=1.24.0 proto=1.24"
        var sentSupervise = false
        wire.onSupervision = { sentSupervise = true; reply("READY") }
        assertFalse(controller.supervisionAvailable())
        assertFalse(sentSupervise, "helpers before protocol 1.25 must never receive ZIGBEESUPERVISE")
    }

    @Test fun liveApplyWakesSupervisionImmediatelyForOptInAndOptOut() {
        val changes = LinkedBlockingQueue<String>()
        wire.onSupervision = { command ->
            changes.add(command)
            when (command) {
                "ZIGBEESUPERVISE STATUS" -> reply("READY")
                "ZIGBEESUPERVISE RENEW" -> reply("ACTIVE")
                "ZIGBEESUPERVISE RELEASE" -> reply("IDLE")
                else -> error("unexpected command: $command")
            }
        }
        var supervision: ZigbeeSupervision? = null
        val runtime = rig(
            zigbee = controller,
            onZigbeeSupervisionChanged = { supervision?.reconcileNow() },
        )
        runtime.config.setZigbeeRouterEnabled(true)
        val owner = ZigbeeSupervision(
            controller,
            { runtime.config.zigbeeRouterConfigured && runtime.config.zigbeeRouterEnabled },
            { runtime.config.zigbeeSupervisionEnabled },
            { true },
            intervalMs = 60_000,
        )
        supervision = owner
        owner.start()
        try {
            assertNull(changes.poll(120, TimeUnit.MILLISECONDS))
            assertEquals(
                io.panelassistant.android.LiveSettingApplyResult.APPLIED,
                runtime.commands.applySetting(SettingsRegistry.ZIGBEE_SUPERVISION_KEY, "true"),
            )
            assertTrue(runtime.config.zigbeeSupervisionEnabled)
            assertEquals("ZIGBEESUPERVISE STATUS", changes.next())
            assertEquals("ZIGBEESUPERVISE RENEW", changes.next())
            assertEquals(
                io.panelassistant.android.LiveSettingApplyResult.APPLIED,
                runtime.commands.applySetting(SettingsRegistry.ZIGBEE_SUPERVISION_KEY, "false"),
            )
            assertFalse(runtime.config.zigbeeSupervisionEnabled)
            assertEquals("ZIGBEESUPERVISE RELEASE", changes.next())
        } finally {
            assertTrue(owner.stop(MonotonicDeadline(2_000)))
            runtime.close()
        }
    }

    @Test fun vendorNativeContainmentDisarmsSupervisionBeforeZigbeeContain() {
        val sequence = mutableListOf<String>()
        wire.replies["ZIGBEESTATE"] = zigbeeStateWire(setOf("guard_process.sh", "zgateway", "mosquitto"), running = true, guardRunning = true)
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        wire.onSupervision = { command ->
            sequence += command
            if (command == "ZIGBEESUPERVISE OFF") reply("IDLE") else reply("READY")
        }
        wire.onSend = { cmd -> sequence += cmd }
        val source = AndroidZigbeeGatewayHealthSource(HELPER_ZIGBEE_DIRECTORY, controller, root, wire.client) { null }
        assertEquals(ZigbeeContainmentResult.COMPLETE, source.contain(ZigbeeGatewayLayout.VENDOR_NATIVE))
        assertEquals(listOf("ZIGBEESUPERVISE OFF", "ZIGBEECONTAIN"), sequence)
    }

    @Test fun configuredRouterAloneNeverAcquiresAndUnsupportedHelpersKeepTheExistingStopRoute() {
        val stopped = CountDownLatch(1)
        val root = FakeRootShell(onRun = { stopped.countDown() })
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
        val runtime = rig(zigbee = controller)
        val config = runtime.config
        config.setZigbeeRouterEnabled(true)
        val leaseAttempted = CountDownLatch(1)
        val supervision = ZigbeeSupervision(
            controller, { config.zigbeeRouterConfigured && config.zigbeeRouterEnabled },
            { config.zigbeeSupervisionEnabled }, { true }, intervalMs = 20,
        )
        wire.onSupervision = {
            if (it == "ZIGBEESUPERVISE RENEW") leaseAttempted.countDown()
            "ERR\n".toByteArray()
        }
        try {
            supervision.start()
            assertFalse(config.zigbeeSupervisionEnabled)
            assertFalse(leaseAttempted.await(180, TimeUnit.MILLISECONDS))
            runtime.commands.handleZigbee(false)
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            assertTrue(root.ran.single().endsWith("run_guard_process.sh stop"))
        } finally {
            assertTrue(supervision.stop(MonotonicDeadline(2_000)))
            runtime.close()
        }
    }

    @Test fun capabilityRequiresBothTheClassifiedLayoutAndAnExactEligibleHelperReply() {
        val spec = requireNotNull(SettingsRegistry.spec(SettingsRegistry.ZIGBEE_SUPERVISION_KEY))
        var status: ByteArray? = "ZIGBEESUPERVISE READY\n".toByteArray()
        val commands = mutableListOf<String>()
        wire.onSupervision = { command -> commands += command; status }
        fun offered() = spec.availableWhen(Capabilities(zigbeeSupervision = controller.supervisionAvailable()))
        assertEquals("false", spec.default)
        assertTrue(offered())
        status = "ZIGBEESUPERVISE ACTIVE\n".toByteArray()
        assertTrue(offered())
        for (reply in listOf(null, "ERR\n", "ZIGBEESUPERVISE UNSUPPORTED\n", "ZIGBEESUPERVISE READY\nextra\n")) {
            status = reply?.toByteArray()
            assertFalse(offered(), reply)
        }
        val readCount = commands.size
        for (files in listOf(setOf("zgateway"), setOf("run.sh", "zgateway", "mosquitto"))) {
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(files, running = true)
            assertFalse(offered())
        }
        assertEquals(readCount, commands.size)
        assertTrue(root.ran.isEmpty())
    }

    @Test fun bootRenewsAnAlreadyRunningStockGatewayAndServiceStopSettlesStockHandback() {
        val changes = LinkedBlockingQueue<String>()
        val releaseAttempts = AtomicInteger()
        wire.onSupervision = { command ->
            changes.add(command)
            when (command) {
                "ZIGBEESUPERVISE STATUS" -> reply("READY")
                "ZIGBEESUPERVISE RENEW" -> reply("ACTIVE")
                "ZIGBEESUPERVISE RELEASE" -> reply(if (releaseAttempts.incrementAndGet() == 1) "ACTIVE" else "IDLE")
                else -> error("unexpected command: $command")
            }
        }
        val supervision = ZigbeeSupervision(controller, { true }, { true }, { true }, intervalMs = 20)
        supervision.start()
        try {
            assertEquals("ZIGBEESUPERVISE STATUS", changes.next())
            repeat(2) { assertEquals("ZIGBEESUPERVISE RENEW", changes.next()) }
        } finally {
            assertTrue(supervision.stop(MonotonicDeadline(2_000)))
        }
        assertEquals(2, releaseAttempts.get())
        assertEquals("ZIGBEESUPERVISE RELEASE", changes.last())
        assertTrue(root.ran.isEmpty(), "a healthy vendor gateway never needs another stock launch")
    }

    @Test fun optingOutWhileFirstRenewalIsStartingStillHandsBackAndKeepsTheRouterOn() {
        val optedIn = AtomicBoolean(true)
        val starting = CountDownLatch(1)
        val acknowledgeRenew = CountDownLatch(1)
        val changes = LinkedBlockingQueue<String>()
        wire.onSupervision = { command ->
            changes.add(command)
            when (command) {
                "ZIGBEESUPERVISE STATUS" -> reply("READY")
                "ZIGBEESUPERVISE RENEW" -> {
                    starting.countDown()
                    assertTrue(acknowledgeRenew.await(2, TimeUnit.SECONDS))
                    reply("READY")
                }
                "ZIGBEESUPERVISE RELEASE" -> reply("IDLE")
                else -> error("unexpected command: $command")
            }
        }
        val supervision = ZigbeeSupervision(controller, { true }, optedIn::get, { true }, intervalMs = 30)
        supervision.start()
        try {
            assertTrue(starting.await(2, TimeUnit.SECONDS))
            optedIn.set(false)
            acknowledgeRenew.countDown()
            assertEquals("ZIGBEESUPERVISE STATUS", changes.next())
            assertEquals("ZIGBEESUPERVISE RENEW", changes.next())
            assertEquals("ZIGBEESUPERVISE RELEASE", changes.next())
            assertNull(changes.poll(160, TimeUnit.MILLISECONDS))
        } finally {
            acknowledgeRenew.countDown()
            assertTrue(supervision.stop(MonotonicDeadline(2_000)))
        }
        assertTrue(root.ran.isEmpty())
    }

    @Test fun routerOffAndRunawayContainmentDisarmEvenWhenTheRenewalReplyWasLost() {
        for (contain in listOf(false, true)) {
            val routerOn = AtomicBoolean(true)
            val changes = LinkedBlockingQueue<String>()
            val offAttempts = AtomicInteger()
            val renewed = CountDownLatch(1)
            val finishRenew = CountDownLatch(1)
            val root = FakeRootShell(onRun = {
                assertEquals(2, offAttempts.get(), "a legacy stop must follow native disarm")
                wire.replies["ZIGBEESTATE"] = zigbeeStateWire()
            })
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(running = true, guardRunning = true)
            wire.onSupervision = { command ->
                changes.add(command)
                when (command) {
                    "ZIGBEESUPERVISE STATUS" -> reply("READY")
                    "ZIGBEESUPERVISE RENEW" -> {
                        renewed.countDown()
                        assertTrue(finishRenew.await(2, TimeUnit.SECONDS))
                        null
                    }
                    "ZIGBEESUPERVISE OFF" -> {
                        if (offAttempts.incrementAndGet() == 1) {
                            null
                        } else {
                            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(running = true, guardRunning = true)
                            reply("IDLE")
                        }
                    }
                    else -> error("unexpected command: $command")
                }
            }
            val supervision = ZigbeeSupervision(controller, routerOn::get, { true }, { true }, intervalMs = 5_000)
            supervision.start()
            try {
                assertTrue(renewed.await(2, TimeUnit.SECONDS))
                routerOn.set(false)
                wire.replies.remove("ZIGBEESTATE")
                finishRenew.countDown()
                if (contain) {
                    val source = AndroidZigbeeGatewayHealthSource(HELPER_ZIGBEE_DIRECTORY, controller, root, wire.client) { null }
                    assertEquals(ZigbeeContainmentResult.COMPLETE, source.contain(ZigbeeGatewayLayout.MANAGED))
                } else {
                    assertTrue(controller.reconcile(false))
                }
            } finally {
                finishRenew.countDown()
                assertTrue(supervision.stop(MonotonicDeadline(2_000)))
            }
            assertEquals(
                listOf("ZIGBEESUPERVISE STATUS", "ZIGBEESUPERVISE RENEW", "ZIGBEESUPERVISE OFF", "ZIGBEESUPERVISE OFF"),
                changes.toList(),
            )
            assertTrue(root.ran.single().endsWith("run_guard_process.sh stop"))
        }
    }

    @Test fun routerOnDuringSupervisionOffSettlesShutdownRestoresGuardAndReacquiresSupervision() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        val guardAlive = AtomicBoolean(true)
        val gatewayAlive = AtomicBoolean(true)
        val custodyActive = AtomicBoolean(false)
        val offShuttingDown = AtomicBoolean(false)
        val offSawFirstCall = CountDownLatch(1)
        val allowOffDrain = CountDownLatch(1)
        val reacquired = CountDownLatch(1)
        val events = LinkedBlockingQueue<String>()
        val activeCount = AtomicInteger()

        fun refreshState() {
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(
                nativeFiles,
                running = gatewayAlive.get(),
                guardRunning = guardAlive.get(),
            )
        }
        refreshState()
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        wire.onSend = { cmd -> events.add(cmd) }

        val root = FakeRootShell(onRun = { cmd ->
            events.add("ROOT:$cmd")
            if ("guard_process.sh" in cmd) {
                assertFalse(offShuttingDown.get(), "guard must not relaunch while helper SHUT_DOWN is still removing it")
                guardAlive.set(true)
                refreshState()
            }
        })
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
        var supervision: ZigbeeSupervision? = null
        val runtime = rig(
            zigbee = controller,
            onZigbeeSupervisionChanged = { supervision?.reconcileNow() },
        )
        runtime.config.setZigbeeRouterEnabled(true)
        assertEquals(
            io.panelassistant.android.LiveSettingApplyResult.APPLIED,
            runtime.commands.applySetting(SettingsRegistry.ZIGBEE_SUPERVISION_KEY, "true"),
        )

        val initialActive = CountDownLatch(1)
        wire.onSupervision = { command ->
            events.add(command)
            when (command) {
                "ZIGBEESUPERVISE STATUS" -> {
                    when {
                        offShuttingDown.get() -> reply("ERROR")
                        custodyActive.get() -> reply("ACTIVE")
                        guardAlive.get() && gatewayAlive.get() -> reply("READY")
                        else -> reply("UNSUPPORTED")
                    }
                }
                "ZIGBEESUPERVISE RENEW" -> {
                    if (offShuttingDown.get()) {
                        reply("ERROR")
                    } else if (!custodyActive.get() && (!guardAlive.get() || !gatewayAlive.get())) {
                        reply("UNSUPPORTED")
                    } else {
                        custodyActive.set(true)
                        if (activeCount.incrementAndGet() == 1) initialActive.countDown()
                        else if (allowOffDrain.count == 0L && guardAlive.get()) reacquired.countDown()
                        reply("ACTIVE")
                    }
                }
                "ZIGBEESUPERVISE OFF" -> {
                    if (custodyActive.compareAndSet(true, false)) {
                        offShuttingDown.set(true)
                        offSawFirstCall.countDown()
                        assertTrue(allowOffDrain.await(2, TimeUnit.SECONDS))
                        reply("ACTIVE")
                    } else if (offShuttingDown.compareAndSet(true, false)) {
                        // Helper's SHUT_DOWN removes guard_process.sh while leaving zgateway alive.
                        guardAlive.set(false)
                        refreshState()
                        reply("IDLE")
                    } else {
                        reply("IDLE")
                    }
                }
                "ZIGBEESUPERVISE RELEASE" -> {
                    custodyActive.set(false)
                    reply("IDLE")
                }
                else -> error("unexpected command: $command")
            }
        }
        val owner = ZigbeeSupervision(
            controller,
            { runtime.config.zigbeeRouterConfigured && runtime.config.zigbeeRouterEnabled },
            { runtime.config.zigbeeSupervisionEnabled },
            { true },
            intervalMs = 40,
        )
        supervision = owner
        owner.start()
        try {
            assertTrue(initialActive.await(2, TimeUnit.SECONDS), "initial supervision must become ACTIVE")
            // Toggle OFF; helper receives OFF and commits SHUT_DOWN.
            runtime.commands.handleZigbee(false)
            assertTrue(offSawFirstCall.await(2, TimeUnit.SECONDS), "OFF must reach helper")
            // Owner flips ON while OFF is mid-poll; OFF's current() cancels immediately.
            runtime.commands.handleZigbee(true)
            allowOffDrain.countDown()
            assertTrue(reacquired.await(4, TimeUnit.SECONDS), "ON after cancelled OFF must restore guard and re-acquire ACTIVE")
            assertTrue(guardAlive.get(), "stock guard_process.sh must be running again")
            assertTrue(gatewayAlive.get(), "live zgateway must stay running")
            val transcript = events.toList()
            assertFalse("ZIGBEECONTAIN" in transcript, "cancelled OFF must not stop the live gateway: $transcript")
            val guardLaunchIdx = transcript.indexOfFirst { it.startsWith("ROOT:") && "guard_process.sh" in it }
            val lastOffIdx = transcript.indexOfLast { it == "ZIGBEESUPERVISE OFF" }
            assertTrue(guardLaunchIdx > lastOffIdx && lastOffIdx >= 0, "guard relaunch must occur after SHUT_DOWN settles: $transcript")
        } finally {
            allowOffDrain.countDown()
            assertTrue(owner.stop(MonotonicDeadline(2_000)))
            runtime.close()
        }
    }

    @Test fun routerOnAfterOffSettledBeforeContainmentRestoresGuardAndReacquiresSupervision() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        val guardAlive = AtomicBoolean(true)
        val custodyActive = AtomicBoolean(false)
        val offSettled = AtomicBoolean(false)
        val routerDesiredOn = AtomicBoolean(false)
        val root = FakeRootShell(onRun = { cmd ->
            if ("guard_process.sh" in cmd) {
                guardAlive.set(true)
                wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = true)
            }
        })
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
        wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = true)
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        val contained = AtomicBoolean(false)
        wire.onSend = { cmd -> if (cmd == "ZIGBEECONTAIN") contained.set(true) }
        wire.onSupervision = { command ->
            when (command) {
                "ZIGBEESUPERVISE STATUS" -> when {
                    custodyActive.get() -> reply("ACTIVE")
                    guardAlive.get() -> reply("READY")
                    else -> reply("UNSUPPORTED")
                }
                "ZIGBEESUPERVISE RENEW" -> if (guardAlive.get()) {
                    custodyActive.set(true)
                    reply("ACTIVE")
                } else reply("UNSUPPORTED")
                "ZIGBEESUPERVISE OFF" -> {
                    if (custodyActive.compareAndSet(true, false)) {
                        reply("ACTIVE")
                    } else {
                        guardAlive.set(false)
                        wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = false)
                        offSettled.set(true)
                        // Simulate ON arriving right after OFF settled to IDLE, before ZIGBEECONTAIN runs.
                        routerDesiredOn.set(true)
                        reply("IDLE")
                    }
                }
                else -> error("unexpected command: $command")
            }
        }
        // Acquire supervision first.
        controller.reconcileSupervision({ true }, { true }, { true })
        assertTrue(custodyActive.get())
        // OFF settles SHUT_DOWN (killing guard), then aborts before ZIGBEECONTAIN because ON arrived.
        assertFalse(controller.reconcile(desiredOn = false, current = { !routerDesiredOn.get() }))
        assertTrue(offSettled.get())
        assertFalse(contained.get())
        assertFalse(guardAlive.get())
        // Subsequent ON must relaunch guard_process.sh despite running=true so supervision can resume.
        assertTrue(controller.reconcile(desiredOn = true, current = { routerDesiredOn.get() }))
        assertTrue(guardAlive.get())
        assertTrue(root.singleAttempts.any { "guard_process.sh" in it })
        controller.reconcileSupervision({ true }, { true }, { true })
        assertTrue(custodyActive.get(), "supervision must re-acquire ACTIVE after guard restoration")
    }

    @Test fun routerOffAfterGatewayLossBeforeNextSampleStillContainsOrphanBroker() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        for (appRestarted in listOf(false, true)) {
            val guardAlive = AtomicBoolean(true)
            val brokerAlive = AtomicBoolean(true)
            val custodyActive = AtomicBoolean(true)
            val sequence = mutableListOf<String>()
            val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
            // Start with supervision ACTIVE and gateway running, then gateway dies before next sample.
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = true)
            wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
            wire.onSend = { cmd ->
                sequence += cmd
                if (cmd == "ZIGBEECONTAIN") brokerAlive.set(false)
            }
            wire.onSupervision = { command ->
                sequence += command
                when (command) {
                    "ZIGBEESUPERVISE STATUS" -> reply(if (custodyActive.get()) "ACTIVE" else "UNSUPPORTED")
                    "ZIGBEESUPERVISE RENEW" -> {
                        custodyActive.set(true)
                        reply("ACTIVE")
                    }
                    "ZIGBEESUPERVISE OFF" -> {
                        if (custodyActive.compareAndSet(true, false)) {
                            // Helper SHUT_DOWN stops only guard_process.sh; mosquitto stays alive on 1883.
                            guardAlive.set(false)
                            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = false, guardRunning = false)
                            reply("ACTIVE")
                        } else {
                            reply("IDLE")
                        }
                    }
                    else -> error("unexpected command: $command")
                }
            }
            if (!appRestarted) {
                controller.reconcileSupervision({ true }, { true }, { true })
                sequence.clear()
            }
            // Gateway dies before helper's next sample: running=0 while guard is still paused and broker is alive.
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = false, guardRunning = guardAlive.get())
            assertTrue(controller.reconcile(false), "appRestarted=$appRestarted")
            assertFalse(brokerAlive.get(), "OFF must run ZIGBEECONTAIN to stop orphan mosquitto (appRestarted=$appRestarted): $sequence")
            assertEquals(
                listOf("ZIGBEESUPERVISE OFF", "ZIGBEESUPERVISE OFF", "ZIGBEECONTAIN"),
                sequence,
                "appRestarted=$appRestarted",
            )
        }
    }

    @Test fun bootReconcileAfterAppLossFollowingOffRestoresMissingGuardAndSupervision() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        for (shutdownStillDraining in listOf(false, true)) {
            val guardAlive = AtomicBoolean(shutdownStillDraining)
            val draining = AtomicBoolean(shutdownStillDraining)
            val custodyActive = AtomicBoolean(false)
            val reacquired = CountDownLatch(1)
            val root = FakeRootShell(onRun = { cmd ->
                if ("guard_process.sh" in cmd) {
                    assertFalse(draining.get(), "guard must not launch while previous SHUT_DOWN is still draining")
                    guardAlive.set(true)
                    wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = true)
                }
            })
            val freshController = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = guardAlive.get())
            var supervision: ZigbeeSupervision? = null
            val runtime = rig(
                zigbee = freshController,
                onZigbeeSupervisionChanged = { supervision?.reconcileNow() },
            )
            runtime.config.setZigbeeRouterEnabled(true)
            assertEquals(
                io.panelassistant.android.LiveSettingApplyResult.APPLIED,
                runtime.commands.applySetting(SettingsRegistry.ZIGBEE_SUPERVISION_KEY, "true"),
            )
            wire.onSupervision = { command ->
                when (command) {
                    "ZIGBEESUPERVISE STATUS" -> when {
                        draining.getAndSet(false) -> {
                            // Previous app's SHUT_DOWN removes guard_process.sh as it finishes.
                            guardAlive.set(false)
                            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = false)
                            reply("ERROR")
                        }
                        custodyActive.get() -> reply("ACTIVE")
                        guardAlive.get() -> reply("READY")
                        else -> reply("UNSUPPORTED")
                    }
                    "ZIGBEESUPERVISE RENEW" -> if (guardAlive.get()) {
                        custodyActive.set(true)
                        reacquired.countDown()
                        reply("ACTIVE")
                    } else reply("UNSUPPORTED")
                    "ZIGBEESUPERVISE RELEASE" -> {
                        custodyActive.set(false)
                        reply("IDLE")
                    }
                    else -> reply("IDLE")
                }
            }
            val owner = ZigbeeSupervision(
                freshController,
                { runtime.config.zigbeeRouterConfigured && runtime.config.zigbeeRouterEnabled },
                { runtime.config.zigbeeSupervisionEnabled },
                { true },
                intervalMs = 40,
            )
            supervision = owner
            owner.start()
            try {
                runtime.core.ensureCapabilityChannels(Capabilities(zigbeePresent = true, zigbeeSupervision = true))
                runtime.commands.reconcileZigbeeBoot()
                assertTrue(
                    reacquired.await(4, TimeUnit.SECONDS),
                    "boot reconcile after app loss must restore guard and re-acquire supervision (draining=$shutdownStillDraining)",
                )
                assertTrue(guardAlive.get(), "draining=$shutdownStillDraining")
                assertTrue(root.singleAttempts.any { "guard_process.sh" in it }, "draining=$shutdownStillDraining")
            } finally {
                assertTrue(owner.stop(MonotonicDeadline(2_000)))
                runtime.close()
            }
        }
    }

    @Test fun bootReconcileRestoresGuardWhenShutdownFinishesAtWorkerStatus() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        for (terminal in listOf("UNSUPPORTED", "IDLE")) {
            val guardAlive = AtomicBoolean(true)
            val custodyActive = AtomicBoolean(false)
            val statusCalls = AtomicInteger(0)
            val workerStatusHandled = CountDownLatch(1)
            val renewals = AtomicInteger(0)
            val threeRenewals = CountDownLatch(3)
            val root = FakeRootShell(onRun = { cmd ->
                if ("guard_process.sh" in cmd) {
                    guardAlive.set(true)
                    wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = true)
                }
            })
            val freshController = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = true)
            var supervision: ZigbeeSupervision? = null
            val runtime = rig(
                zigbee = freshController,
                onZigbeeSupervisionChanged = { supervision?.reconcileNow() },
            )
            runtime.config.setZigbeeRouterEnabled(true)
            assertEquals(
                io.panelassistant.android.LiveSettingApplyResult.APPLIED,
                runtime.commands.applySetting(SettingsRegistry.ZIGBEE_SUPERVISION_KEY, "true"),
            )
            wire.onSupervision = { command ->
                when (command) {
                    "ZIGBEESUPERVISE STATUS" -> when (statusCalls.incrementAndGet()) {
                        1 -> reply("ERROR") // boot check sees SHUT_DOWN still draining with guard alive
                        2 -> {
                            // SHUT_DOWN finishes and removes guard_process.sh after worker's first ZIGBEESTATE read.
                            guardAlive.set(false)
                            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = true, guardRunning = false)
                            workerStatusHandled.countDown()
                            reply(terminal)
                        }
                        else -> when {
                            custodyActive.get() -> reply("ACTIVE")
                            guardAlive.get() -> reply("READY")
                            else -> reply(terminal)
                        }
                    }
                    "ZIGBEESUPERVISE RENEW" -> if (guardAlive.get()) {
                        custodyActive.set(true)
                        renewals.incrementAndGet()
                        threeRenewals.countDown()
                        reply("ACTIVE")
                    } else reply(terminal)
                    "ZIGBEESUPERVISE RELEASE" -> {
                        custodyActive.set(false)
                        reply("IDLE")
                    }
                    else -> reply("IDLE")
                }
            }
            val owner = ZigbeeSupervision(
                freshController,
                { runtime.config.zigbeeRouterConfigured && runtime.config.zigbeeRouterEnabled },
                { runtime.config.zigbeeSupervisionEnabled },
                { true },
                intervalMs = 40,
            )
            supervision = owner
            try {
                runtime.core.ensureCapabilityChannels(Capabilities(zigbeePresent = true, zigbeeSupervision = true))
                runtime.commands.reconcileZigbeeBoot()
                assertTrue(workerStatusHandled.await(4, TimeUnit.SECONDS), "worker must run STATUS ($terminal)")
                owner.start()
                assertTrue(
                    threeRenewals.await(4, TimeUnit.SECONDS),
                    "worker must refresh stale guard state on $terminal and restore supervision (renewals=${renewals.get()})",
                )
                assertTrue(guardAlive.get(), "guard must be restored ($terminal)")
                assertTrue(root.singleAttempts.any { "guard_process.sh" in it }, "guard launch expected ($terminal)")
            } finally {
                assertTrue(owner.stop(MonotonicDeadline(2_000)))
                runtime.close()
            }
        }
    }

    @Test fun reconcileOnRefreshesStaleGuardStateWhenGatewayStoppedAndShutdownFinishesBeforeStatus() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        for (terminal in listOf("UNSUPPORTED", "IDLE")) {
            val guardAlive = AtomicBoolean(true)
            val root = FakeRootShell(onRun = { cmd ->
                if ("guard_process.sh" in cmd) {
                    guardAlive.set(true)
                    wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = false, guardRunning = true)
                }
            })
            val freshController = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
            wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = false, guardRunning = true)
            wire.onSupervision = { command ->
                if (command == "ZIGBEESUPERVISE STATUS") {
                    guardAlive.set(false)
                    wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = false, guardRunning = false)
                    reply(terminal)
                } else reply("IDLE")
            }
            assertTrue(freshController.reconcile(true), terminal)
            assertTrue(guardAlive.get(), "guard must launch after stale guard state refreshed ($terminal)")
            assertTrue(root.singleAttempts.any { "guard_process.sh" in it }, terminal)
        }
    }

    @Test fun bootReconcileAfterAppLossFollowingOffWithDeadGatewayContainsOrphanBroker() {
        val nativeFiles = setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto")
        val brokerAlive = AtomicBoolean(true)
        val contained = CountDownLatch(1)
        val freshController = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, wire.client)
        wire.replies["ZIGBEESTATE"] = zigbeeStateWire(nativeFiles, running = false, guardRunning = false)
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        wire.onSupervision = { command ->
            when (command) {
                "ZIGBEESUPERVISE STATUS" -> reply("UNSUPPORTED")
                "ZIGBEESUPERVISE OFF" -> reply("IDLE")
                else -> reply("IDLE")
            }
        }
        wire.onSend = { cmd ->
            if (cmd == "ZIGBEECONTAIN") {
                brokerAlive.set(false)
                contained.countDown()
            }
        }
        val runtime = rig(zigbee = freshController)
        try {
            runtime.config.setZigbeeRouterEnabled(false)
            runtime.core.ensureCapabilityChannels(Capabilities(zigbeePresent = true))
            runtime.commands.reconcileZigbeeBoot()
            assertTrue(contained.await(4, TimeUnit.SECONDS), "boot reconcile with saved OFF must contain orphan mosquitto")
            assertFalse(brokerAlive.get())
        } finally {
            runtime.close()
        }
    }

    private fun LinkedBlockingQueue<String>.next(): String? = poll(2, TimeUnit.SECONDS)
    private fun reply(state: String) = "ZIGBEESUPERVISE $state\n".toByteArray()
}
