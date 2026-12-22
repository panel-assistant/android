package io.panelassistant.android.http

import io.panelassistant.android.control.AndroidZigbeeGatewayHealthSource
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeHealthMonitor
import io.panelassistant.android.control.ZigbeeHealthPolicy
import io.panelassistant.android.control.ZigbeeHealthState
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.ZigbeeReadFixture
import io.panelassistant.android.util.zigbeeHealthWire
import io.panelassistant.android.util.zigbeeStateWire
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Zigbee router's explicit enable and join request, through the production command dispatcher. */
internal class ZigbeeHealthSurfaceContractTest : PanelRuntimeRig() {
    @Test fun anExplicitZigbeeEnableRetriesTheGateway() {
        val retries = AtomicInteger()
        val rig = rig(onZigbeeExplicitRetry = { retries.incrementAndGet() })
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertEquals(1, retries.get())
            assertTrue(rig.config.zigbeeRouterEnabled)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "OFF"))
            assertEquals("disabling is not a retry", 1, retries.get())
        } finally { rig.close() }
    }

    @Test fun enablingDuringAnOffSampleKeepsTheSavedOn() = retryDuringBlockedObservation(initiallyOn = false)

    @Test fun retryingWhileOnAlsoProtectsTheSavedOn() = retryDuringBlockedObservation(initiallyOn = true)

    private fun retryDuringBlockedObservation(initiallyOn: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var now = 1L
        val wire = ZigbeeReadFixture().apply {
            version = "HELPER version=1.23.0 proto=1.23"
            replies["ZIGBEEHEALTH"] = zigbeeHealthWire(pid = null, guardPid = 499, netinfo = """{"panId":65535}""")
            replies["ZIGBEECRASHES"] = "ZIGBEECRASHES 0 1000 1000\n".toByteArray()
            replies["ZIGBEESTATE"] = zigbeeStateWire(guardRunning = true)
            onRead = { command ->
                if (command == "ZIGBEEHEALTH" && now > 1L) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        }
        val dir = "/vendor/bin/siliconlabs_host"
        val root = FakeRootShell()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, wire.client)
        lateinit var monitor: ZigbeeHealthMonitor
        val rig = rig(onZigbeeExplicitRetry = { monitor.explicitRetry() })
        monitor = ZigbeeHealthMonitor(
            configuredOn = { rig.config.zigbeeRouterConfigured && rig.config.zigbeeRouterEnabled },
            source = AndroidZigbeeGatewayHealthSource(dir, controller, root, wire.client) { null },
            onContain = { rig.config.setZigbeeRouterEnabled(false) },
            onSnapshot = { _, _ -> now = 1L + ZigbeeHealthPolicy.STARTUP_GRACE_MS },
            nowMs = { now },
            sampleIntervalMs = 20,
        )
        try {
            rig.start()
            rig.config.setZigbeeRouterEnabled(initiallyOn)
            monitor.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue(rig.config.zigbeeRouterEnabled)
            wire.replies["ZIGBEECRASHES"] = "ZIGBEECRASHES 3 1000 1000\n".toByteArray()
            release.countDown()
            assertTrue(monitor.awaitIdleForTest())
            // The queued retry can publish STARTING even after a stale stop has persisted OFF.
            assertTrue("the saved ON must survive the blocked sample", rig.config.zigbeeRouterEnabled)
            assertEquals(3, monitor.snapshot().crashes?.aborts10m)
            assertTrue(root.ran.isEmpty())
            assertEquals(ZigbeeHealthState.STARTING, monitor.snapshot().state)
        } finally {
            release.countDown()
            monitor.stop()
            rig.close()
        }
    }

    @Test fun bridgeJoinRequestUsesTheRouterAdmission() {
        val retries = AtomicInteger()
        val rig = rig(onZigbeeExplicitRetry = { retries.incrementAndGet() })
        try {
            rig.start()
            rig.config.setZigbeeRouterEnabled(false)
            assertFalse("a disabled router does not join", rig.commands.requestZigbeeJoin())
            assertEquals(0, retries.get())
            rig.config.setZigbeeRouterEnabled(true)
            assertTrue(rig.commands.requestZigbeeJoin())
            assertEquals(1, retries.get())
        } finally { rig.close() }
    }
}
