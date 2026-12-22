package io.panelassistant.android.util

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.control.AndroidZigbeeGatewayHealthSource
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeHealthMonitor
import io.panelassistant.android.control.ZigbeeHealthPolicy
import io.panelassistant.android.control.ZigbeeHealthState
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.control.zigbeeHealthPresentation
import io.panelassistant.android.http.PaneldServerHttpFixture
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class ZigbeeCrashDiagnosticsTest {
    private val wire = ZigbeeReadFixture().apply { version = "HELPER version=1.23.0 proto=1.23" }
    private val root = FakeRootShell()
    private val dir = "/vendor/bin/siliconlabs_host"
    private val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, wire.client)
    private var on = false
    private var now = 1L
    private val events = mutableListOf<String>()
    private val monitor = ZigbeeHealthMonitor(
        configuredOn = { on },
        source = AndroidZigbeeGatewayHealthSource(dir, controller, root, wire.client) { null },
        onContain = { on = false; events += "off" },
        onSnapshot = { snapshot, _ -> events += snapshot.state.wireValue },
        nowMs = { now },
    )

    private fun sample(counts: String, pid: Int? = null, guard: Int? = 499, files: Set<String> = managedZigbeeFiles): String {
        wire.replies["ZIGBEEHEALTH"] = zigbeeHealthWire(
            files, pid, guardPid = guard, netinfo = """{"panId":65535}""",
        )
        wire.replies["ZIGBEECRASHES"] = "ZIGBEECRASHES $counts\n".toByteArray()
        monitor.sample()
        now += ZigbeeHealthMonitor.SAMPLE_INTERVAL_MS
        return monitor.snapshot().diagnosticLine()
    }

    @Test fun diagnosticsServeTheLatestLoopAndRecoveryOverAStaleReport() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWarmDiagnostics("[zigbee-health] stale\n", stopping = true)
            fixture.useRadioStatus(monitor::snapshot)
            testApplication {
                application { fixture.mount(this) }
                suspend fun liveLine(): String = client.get("/api/v1/diag").bodyAsText()
                    .lineSequence().single { it.startsWith("[zigbee-health]") }

                sample("4 55 55")
                val active = liveLine()
                assertTrue(active.contains("state=runaway") && active.contains("abort_loop=true"), active)
                assertTrue(active.contains("dropbox=55/55 dropbox_saturated=true"), active)
                now += ZigbeeHealthPolicy.CHURN_WINDOW_MS
                sample("0 54 55", guard = null)
                val stopped = liveLine()
                assertTrue(stopped.contains("state=off") && stopped.contains("abort_loop=false"), stopped)
                assertTrue(stopped.contains("dropbox=54/55 dropbox_saturated=false"), stopped)
            }
        }
    }

    @Test fun guardAloneBetweenAbortsReportsTheLoopWhileOffWithoutTakingOwnership() {
        val line = sample("3 1000 1000")
        assertTrue(line.contains("aborts_10m=3 abort_loop=true dropbox=1000/1000 dropbox_saturated=true"), line)
        assertEquals(listOf("runaway"), events)
        assertNull(zigbeeHealthPresentation(monitor.snapshot(), on))
        assertTrue(root.ran.isEmpty())
        assertNoZigbeeRootReads(root)
        val stopped = sample("3 1000 1000", guard = null)
        assertTrue(stopped.contains("state=off") && stopped.contains("dropbox_saturated=true"), stopped)
        assertTrue(sample("0 999 1000").contains("abort_loop=false dropbox=999/1000 dropbox_saturated=false"))
    }

    @Test fun onReportsDuringGraceAndContainsOnceOnlyOnAKnownLayout() {
        on = true
        val unknown = setOf("zgateway")
        val grace = sample("3 -1 -1")
        assertTrue(grace.contains("state=starting") && grace.contains("abort_loop=true dropbox=unknown"), grace)
        now += ZigbeeHealthPolicy.STARTUP_GRACE_MS
        assertTrue(sample("3 -1 -1", files = unknown).contains("state=runaway"))
        assertEquals(listOf("starting", "runaway"), events)
        assertNull(zigbeeHealthPresentation(monitor.snapshot(), on))
        val stock = setOf("guard_process.sh", "zgateway")
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        assertTrue(sample("2 1000 1000", files = stock).contains("state=degraded_unjoined"))
        repeat(2) { sample("3 1000 1000", files = stock) }
        assertEquals(listOf("starting", "runaway", "degraded_unjoined", "off", "contained"), events)
        assertEquals(listOf("ZIGBEECONTAIN"), wire.rawCommands)
    }

    @Test fun firstObservedOnStartsOneFreshGraceAfterALongOffPeriod() {
        val stock = setOf("guard_process.sh", "zgateway")
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        sample("0 1 1000", files = stock)
        now += ZigbeeHealthPolicy.STARTUP_GRACE_MS
        sample("3 1000 1000", files = stock)
        on = true
        val enabledAt = now
        sample("3 1000 1000", files = stock)
        now = enabledAt + ZigbeeHealthPolicy.STARTUP_GRACE_MS - 1
        sample("3 1000 1000", files = stock)
        assertTrue(on)
        assertEquals(ZigbeeHealthState.STARTING, monitor.snapshot().state)
        now = enabledAt + ZigbeeHealthPolicy.STARTUP_GRACE_MS
        sample("3 1000 1000", files = stock)
        assertEquals(ZigbeeHealthState.CONTAINED, monitor.snapshot().state)
        assertEquals(listOf("ZIGBEECONTAIN"), wire.rawCommands)
    }

    @Test fun anIdleRetryStartsGraceAtTheRetryWithoutExtendingItOnTheNextSample() {
        val stock = setOf("guard_process.sh", "zgateway")
        wire.replies["ZIGBEECONTAIN"] = "OK\n".toByteArray()
        on = true
        try {
            sample("0 1 1000", files = stock)
            now += ZigbeeHealthPolicy.STARTUP_GRACE_MS
            monitor.explicitRetry()
            assertTrue(monitor.awaitIdleForTest())
            val retryAt = now
            now += ZigbeeHealthMonitor.SAMPLE_INTERVAL_MS
            sample("3 1000 1000", files = stock)
            assertTrue(on)
            now = retryAt + ZigbeeHealthPolicy.STARTUP_GRACE_MS
            sample("3 1000 1000", files = stock)
            assertEquals(ZigbeeHealthState.CONTAINED, monitor.snapshot().state)
        } finally {
            monitor.stop()
        }
    }

    @Test fun olderHelpersStillExposeOffPidChurnAcrossGapsWithoutClaimingAborts() {
        wire.version = "HELPER version=1.22.0 proto=1.22"
        val line = listOf(100, null, 101, 102, 103).map { sample("4 1000 1000", it, files = setOf("zgateway")) }.last()
        assertTrue(line.contains("restarts_10m=3") && line.contains("aborts_10m=unknown"), line)
        assertEquals(ZigbeeHealthState.RUNAWAY, monitor.snapshot().state)
        assertTrue(wire.bytes.none { it.second == "ZIGBEECRASHES" })
        now += ZigbeeHealthPolicy.CHURN_WINDOW_MS
        assertTrue(sample("4 1000 1000", 103).contains("restarts_10m=0"))
    }

    @Test fun unreadableOrMalformedEvidenceNeverBecomesAHealthyCountOrAStop() {
        on = true
        sample("0 0 1000")
        now += ZigbeeHealthPolicy.STARTUP_GRACE_MS
        for (bad in listOf("3 10", "3 -1 1000", "3 10 0", "3 5 5\nextra", "999999999999 0 1")) {
            val line = sample(bad)
            assertTrue(line.contains("aborts_10m=unknown abort_loop=unknown dropbox=unknown dropbox_saturated=unknown"), line)
        }
        assertTrue(sample("-1 55 55").contains("abort_loop=unknown dropbox=55/55 dropbox_saturated=true"))
        assertEquals(listOf("starting", "degraded_unjoined"), events)
    }
}
