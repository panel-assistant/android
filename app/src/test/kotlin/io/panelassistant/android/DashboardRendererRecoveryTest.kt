package io.panelassistant.android

import android.net.Uri
import android.os.SystemClock
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * What a held page is asked to do when Home Assistant never answers the handshake, when a load cannot get its
 * secure bus, and when the bundled engine reports a reload in its own order. Each runs through the activity's
 * own watchdog, reload and engine callbacks; the panel's clock is virtual.
 */
class DashboardRendererRecoveryTest {
    private var builds = 0
    private val rig = DashboardRendererRig(
        DashboardRendererRig.SIGNED_IN + mapOf("dashboard_entity_learning" to true, "device_local_setup_ever_completed" to true),
        // A rebuild reaches the entity hold, whose work is only counted here.
        entityGateScope = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { builds++ }
        }),
    )
    private val page = RecordingWebView("$HA/lovelace/0")
    private val navigation get() = page.calls.filter { it == "reload" || it == "destroy" || it.startsWith("loadUrl $HA") }

    @Before fun load() {
        SystemClock.beginSensorTest()
        Uri.beginAddressTest()
        rig.show(page)
        rig.admitted()
        rig.set("builtAuthOwner", rig.config.haAuthSnapshot().stableOwner())
        rig.phase = RendererPhase.NONE
        rig.pacer.loadStarted()
        page.calls.clear()
    }

    @After fun release() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        BuiltinDashboard.consumeNavPath()
        RendererAdmissionRuntime.reset()
        rig.close()
    }

    /** Run the clock until the watchdog has acted on the page [times] more times, at most ten minutes. */
    private fun untilRecovered(times: Int) {
        val wanted = navigation.size + times
        repeat(600) { if (navigation.size < wanted) SystemClock.advanceSensorTest(1_000) }
        assertEquals("the watchdog acted: $navigation", wanted, navigation.size)
    }

    @Test fun aDashboardThatNeverConnectsIsReloadedTwiceThenLoadedAfreshThenReplaced() {
        untilRecovered(times = 3)
        assertEquals(
            "two reloads, then the home dashboard's own address",
            listOf("reload", "reload", "loadUrl $HA/lovelace?external_auth=1"),
            navigation,
        )
        assertEquals("the home dashboard is looked up again behind that load", "", rig.homeCheckingFor?.configuredPath)
        assertEquals("nothing is rebuilt yet", 0, builds)

        page.calls.clear()
        SystemClock.advanceSensorTest(24_000)
        assertEquals("the fresh load gets a cold start's time to connect", emptyList<String>(), navigation)
        untilRecovered(times = 3)

        assertEquals("two more reloads, then the WebView goes", listOf("reload", "reload", "destroy"), navigation)
        assertNull(rig.web)
        assertEquals("and one replacement is built", 1, builds)
    }

    /** A load that never starts has not used the navigation it was going to make: the build after it still does. */
    @Test fun aFreshLoadWithoutItsSecureBusKeepsTheWaitingNavigation() {
        val bare = RecordingWebView("$HA/lovelace/0")
        rig.web = bare // its bus listeners were never installed, and the JVM's WebView cannot install them
        rig.shownPage.forget() // nothing on screen to reload, so the reload loads the target afresh
        BuiltinDashboard.navPath = "lovelace/kitchen"

        rig.pace("reload", "test")

        assertEquals("the owner is told why", listOf(AdmissionOutcome.BRIDGE_ATTACH_FAILED), rig.blocked)
        assertEquals("nothing was loaded", emptyList<String>(), bare.calls.filter { it == "reload" || it.startsWith("loadUrl $HA") })
        assertEquals("the navigation still waits", "lovelace/kitchen", BuiltinDashboard.navPath)
    }

    /**
     * The bundled engine reports a page start before it asks whether the page may load, and it asks about the
     * app's own reloads too. Order read from the engine's source, not yet recorded on a panel.
     */
    @Test fun aReloadReportedInTheBundledEnginesOrderIsAllowedAndLoadsOnce() {
        val engine = rig.engineEvents()
        rig.pace("reload", "test")

        engine.pageStarted(page, page.getUrl()!!)
        val allowed = engine.loadAllowed(page, page.getUrl()!!, true)
        engine.pageShown(page, page.getUrl()!!)

        assertTrue("the engine may load the page", allowed)
        assertEquals("the app asked for one load", listOf("reload"), navigation)
        assertEquals(RendererPhase.LOADING, rig.phase)
        assertEquals("the page on screen is Home Assistant's", page.getUrl(), rig.shownPage.shown)
        untilRecovered(times = 1)
        assertEquals("the watchdog still covers it", listOf("reload", "reload"), navigation)
    }

    /**
     * Opening its session makes the bundled engine report a blank page before the first real one, and it does not
     * ask whether an address the app opens may load.
     */
    @Test fun aFirstLoadInTheBundledEnginesOrderConnectsAndIsLeftAlone() {
        val engine = rig.engineEvents()
        rig.bridge.expectPageStart(page.getUrl()!!)

        engine.pageStarted(page, "about:blank")
        engine.pageStarted(page, page.getUrl()!!)
        engine.pageShown(page, page.getUrl()!!)
        assertEquals(RendererPhase.LOADING, rig.phase)
        rig.connected()

        assertEquals(RendererPhase.CONNECTED, rig.phase)
        SystemClock.advanceSensorTest(120_000)
        assertEquals("a connected page is not loaded again", emptyList<String>(), navigation)
    }

    @Test fun aFirstLoadTheBundledEngineCannotMakeIsLoadedAfresh() {
        rig.setCover("dark", { true })
        val engine = rig.engineEvents()
        rig.bridge.expectPageStart(page.getUrl()!!)

        engine.pageStarted(page, "about:blank")
        engine.pageStarted(page, page.getUrl()!!)
        engine.loadFailed(page, "connection refused")
        assertEquals(RendererPhase.RECONNECTING, rig.phase)

        untilRecovered(times = 1)
        assertEquals("not a reload of the notice's own page", listOf("loadUrl $HA/lovelace?external_auth=1"), navigation)
    }

    /** The bundled engine cuts off the page being left as its replacement loads, and the app hears it as the new page's. */
    @Test fun aPageBeingLeftDoesNotChangeWhenItsReplacementIsRetried() {
        val engine = rig.engineEvents()
        rig.pace("reload", "test")
        engine.pageStarted(page, page.getUrl()!!)
        assertTrue(engine.loadAllowed(page, page.getUrl()!!, true))

        SystemClock.advanceSensorTest(4_000)
        rig.pageSays(ExternalBusProtocol.ConnectionEvent.DISCONNECTED)
        SystemClock.advanceSensorTest(18_000)
        assertEquals("the new page still has its time to connect", listOf("reload"), navigation)
        rig.pageSays(ExternalBusProtocol.ConnectionEvent.DISCONNECTED)
        SystemClock.advanceSensorTest(4_000)
        assertEquals("one that never connects is retried on time", listOf("reload", "reload"), navigation)
    }

    @Test fun aLoadWhoseLoginIsRefusedIsRetriedSoon() {
        rig.pace("reload", "test")
        rig.pageSays(ExternalBusProtocol.ConnectionEvent.AUTH_INVALID)
        SystemClock.advanceSensorTest(6_000)
        assertEquals(listOf("reload", "reload"), navigation)
    }
}
