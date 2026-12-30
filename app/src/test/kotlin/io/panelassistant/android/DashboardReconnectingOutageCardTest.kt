package io.panelassistant.android

import android.net.Uri
import android.os.SystemClock
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleRuntime
import io.panelassistant.android.sensors.HaLifecycleState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

/**
 * The reconnecting screen holds the relay buttons, the one way to switch the lights while Home Assistant is down.
 * The outage card is opaque, stands above that screen and starts at the same height, so the two must not be up
 * together. Home Assistant goes away through the page's own reports, the watchdog and the engine's failed load.
 */
class DashboardReconnectingOutageCardTest {
    private val rig = DashboardRendererRig(
        DashboardRendererRig.SIGNED_IN + mapOf("device_local_setup_ever_completed" to true),
    )
    private val page = RecordingWebView("$HA/lovelace/0")
    private val engine by lazy { rig.engineEvents() }
    private val loads get() = page.calls.filter { it == "reload" || it.startsWith("loadUrl $HA") }

    @Before fun open() {
        SystemClock.beginSensorTest()
        Uri.beginAddressTest()
        rig.install()
        rig.setCover("dark", { true })
        rig.show(page)
        rig.admitted()
        rig.set("builtAuthOwner", rig.config.haAuthSnapshot().stableOwner())
        rig.phase = RendererPhase.NONE
        // Home Assistant answered the compatibility check, as on any panel that starts while it is up.
        RendererAdmissionRuntime.record(rig.owner, RendererAdmissionState.ADMITTED, SystemClock.elapsedRealtime())
        rig.pace("reload", "test")
    }

    @After fun close() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        BuiltinDashboard.consumeNavPath()
        RendererAdmissionRuntime.reset()
        rig.close()
    }

    /** The line of the outage card over the page now, or null while no card is up: what the card reads on each tick. */
    private fun outageCard(snap: HaLifecycle.Snapshot? = HaLifecycleRuntime.snapshot()): Int? {
        val renderer = RendererAdmissionRuntime.current()?.takeIf { it.owner == rig.owner }
        val now = SystemClock.elapsedRealtime()
        val state = haLifecycleNoticeState(snap, renderer, now) ?: return null
        return haLifecycleDetail(haLifecycleCard(state, snap, renderer?.frontendConnected == true,
            dashboardLostMs = haDashboardLostMs(snap, renderer, now)))
    }

    /** The load last asked for cannot reach Home Assistant. */
    private fun loadFails() {
        engine.pageStarted(page, loads.last().substringAfter("loadUrl ", page.getUrl()!!))
        engine.loadFailed(page, "net::ERR_CONNECTION_REFUSED")
    }

    /** Run the clock until the watchdog loads the page again, at most five minutes. */
    private fun untilTheWatchdogLoadsAgain() {
        val before = loads.size
        repeat(300) { if (loads.size == before) SystemClock.advanceSensorTest(1_000) }
        assertEquals("the watchdog loaded the page again: $loads", before + 1, loads.size)
    }

    private fun assertReconnectingScreenUp() {
        assertEquals(RendererPhase.RECONNECTING, rig.phase)
        assertEquals(RendererPhase.RECONNECTING, RendererAdmissionRuntime.current()?.phase)
        assertNotEquals("the reconnecting screen was drawn", 0L, rig.outageSince)
    }

    private fun assertNothingOverTheRelayButtons() =
        assertEquals("the outage card stands over the reconnecting screen's relay buttons", null, outageCard())

    @Test fun anOutageUnderAConnectedDashboardLeavesTheRelayButtonsUncovered() {
        engine.pageStarted(page, page.getUrl()!!)
        engine.pageShown(page, page.getUrl()!!)
        rig.connected()
        assertEquals(RendererPhase.CONNECTED, rig.phase)

        // Home Assistant stops.
        rig.pageSays(ExternalBusProtocol.ConnectionEvent.DISCONNECTED)
        SystemClock.advanceSensorTest(HaLifecycle.OFFLINE_GRACE_MS + 1_000)
        assertEquals("over the stopped dashboard the card is the only word of the outage",
            R.string.ha_unreachable_retrying, outageCard())

        untilTheWatchdogLoadsAgain()
        loadFails()
        assertReconnectingScreenUp()
        assertNotNull("the drop is still on record", RendererAdmissionRuntime.current()?.frontendLostAtMs)

        assertNothingOverTheRelayButtons()
    }

    @Test fun aStartOnACachedVersionLeavesTheRelayButtonsUncovered() {
        RendererAdmissionRuntime.record(rig.owner, RendererAdmissionState.ADMITTED, SystemClock.elapsedRealtime(),
            admittedOnCachedVersion = true)
        assertEquals(R.string.ha_connection_trouble, outageCard())
        loadFails()
        assertReconnectingScreenUp()
        assertNothingOverTheRelayButtons()
    }

    @Test fun theWatchdogRetriesBehindTheRelayButtons() {
        loadFails()
        assertReconnectingScreenUp()
        rig.coverShown() // The JVM cannot inflate the notice, so stand in for its attached view.
        val since = rig.outageSince
        val screens = rig.loadingScreensMade
        val offline = HaLifecycle.Snapshot(HaLifecycleState.CONNECTION_LOST, 1L, 0L)
        untilTheWatchdogLoadsAgain()
        assertEquals(RendererPhase.LOADING, rig.phase)
        assertEquals("the retry leaves the reconnecting screen up", since, rig.outageSince)
        assertEquals(true, rig.coverUp)
        assertEquals(screens, rig.loadingScreensMade)
        assertEquals(emptyList<String>(), rig.reloadNotices)
        assertEquals("the outage card must not flash on a retry", null, outageCard(offline))
        loadFails()
        assertReconnectingScreenUp()
        assertEquals(null, outageCard(offline))

        untilTheWatchdogLoadsAgain()
        engine.pageStarted(page, page.getUrl()!!)
        engine.pageShown(page, page.getUrl()!!)
        rig.connected()
        assertEquals(RendererPhase.CONNECTED, rig.phase)
        assertEquals(0L, rig.outageSince)
        assertEquals(false, rig.coverUp)
    }

    @Test fun aPlannedRestartLeavesTheButtonsFreeUntilTheDashboardConnects() {
        val restart = HaLifecycle.Snapshot(HaLifecycleState.SHUTTING_DOWN, 1L, 0L,
            elapsedMs = 10_000L, expectedMs = 60_000L)
        assertEquals(R.string.ha_until_dashboard, outageCard(restart))
        loadFails()
        assertReconnectingScreenUp()
        for (state in listOf(HaLifecycleState.SHUTTING_DOWN, HaLifecycleState.STARTING, HaLifecycleState.BACK_ONLINE)) {
            assertEquals(state.name, null, outageCard(restart.copy(state = state)))
        }
    }
}
