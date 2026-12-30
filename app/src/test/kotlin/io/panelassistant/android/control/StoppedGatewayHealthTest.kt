package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HELPER_ZIGBEE_DIRECTORY
import io.panelassistant.android.platform.HelperZigbeeHealth
import io.panelassistant.android.platform.HelperZigbeeProcess
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import org.junit.Assert.assertEquals
import org.junit.Test

class StoppedGatewayHealthTest {
    @Test fun retainedNetworkFileCannotKeepAStoppedGatewayHealthy() = stopGateway(guardPid = null)

    @Test fun aSurvivingGuardCannotKeepAStoppedGatewayHealthy() = stopGateway(guardPid = 301)

    private fun stopGateway(guardPid: Int?) {
        var now = 1L
        var running = true
        val daemon = object : Daemon by FakeDaemon() {
            fun current() = HelperZigbeeState(setOf("run.sh", "zgateway", "mosquitto"), running, guardPid != null, null)
            override fun zigbeeStateRead() = HelperZigbeeStateRead.Read(current())
            override fun zigbeeRole(): String? = if (running) "Repeater" else null
            override fun zigbeeHealth() = HelperZigbeeHealth(
                state = current(),
                gateway = if (running) HelperZigbeeProcess(302, 100, 125) else null,
                guard = guardPid?.let { HelperZigbeeProcess(it, 1, 1) },
                totalJiffies = now * 100,
                recursiveWatchdogAssignment = false,
                netInfo = """{"roleType":7,"nodeId":123,"panId":4660}""",
            )
        }
        val root = FakeRootShell()
        val dir = HELPER_ZIGBEE_DIRECTORY
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, daemon)
        val source = AndroidZigbeeGatewayHealthSource(dir, controller, root, daemon) { "4.0.0" }
        val published = mutableListOf<ZigbeeHealthSnapshot>()
        val policy = ZigbeeHealthPolicy().apply { resetGrace(now) }
        val monitor = ZigbeeHealthMonitor(
            configuredOn = { true },
            source = source,
            onContain = { error("No crash loop") },
            onSnapshot = { snapshot, _ -> published.add(snapshot) },
            nowMs = { now },
            policy = policy,
        )
        try {
            monitor.sample()
            assertEquals(ZigbeeHealthState.STARTING, published.last().state)
            now += ZigbeeHealthPolicy.STARTUP_GRACE_MS
            monitor.sample()
            assertEquals(true, controller.running())
            assertEquals(ZigbeeHealthState.HEALTHY, published.last().state)
            assertEquals(true, published.last().joined)

            running = false
            repeat(16) {
                now += ZigbeeHealthMonitor.SAMPLE_INTERVAL_MS
                monitor.sample()
            }
            assertEquals(false, controller.running())
            val last = published.last()
            assertEquals("a heartbeat after exit", true, last.observedAtMs > ZigbeeHealthPolicy.STARTUP_GRACE_MS + 1)
            assertEquals("health after the gateway stopped", ZigbeeHealthState.DEGRADED_UNJOINED, last.state)
            assertEquals(false, last.joined)
        } finally {
            monitor.stop()
        }
    }
}
