package io.panelassistant.android

import android.os.SystemClock
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the renderer's phase decides at its own entry points: the memory-ceiling check, the handshake
 * watchdog fire and the teardown every rebuild runs. Each case is a defect the three flags the phase
 * replaced allowed; see [DashboardRendererRig] for how the activity runs on the JVM.
 */
class DashboardRendererPhaseTest {
    private val rig = DashboardRendererRig()

    @After fun release() {
        SystemClock.endSensorTest()
        rig.close()
    }

    /** What the page was told of the screen, and what was done to its running, without its other scripts. */
    private val RecordingWebView.pacing get() = calls.filter { it != "evaluateJavascript" }

    /** A connected dashboard whose screen has just gone dark, on a clock the test moves. */
    private fun darkened(): RecordingWebView {
        SystemClock.beginSensorTest()
        val page = RecordingWebView("$HA/lovelace")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        rig.pace("onScreenChanged", false)
        return page
    }

    /**
     * A connected page froze at screen-off; hours later the memory ceiling reloads it behind the dark
     * screen. A WebView with its timers paused cannot load, so the reload runs live through the settle
     * window, as every other dark load does, instead of leaving the panel to wake onto a page that only
     * then starts loading.
     */
    @Test fun aDarkMemoryReloadOfAFrozenDashboardRunsLive() {
        val page = RecordingWebView("$HA/lovelace/0")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        rig.setPaced("screenAwake", false)
        // Past the six-hour ceiling: elapsedRealtime reads 0 on the JVM.
        rig.setPaced("lastFullLoadAt", -(6 * 60 * 60 * 1000L + 1))

        rig.pace("onPeriodicCheck")

        assertEquals("the reload, then the page let run", listOf("reload", "onResume", "resumeTimers"), page.calls)
    }

    /**
     * The on-panel sign-in has no handshake to wait for. A watchdog fire over it used to reload it,
     * discarding whatever the person had typed, and then again on every backoff.
     */
    @Test fun aWatchdogFireLeavesTheOnPanelSignInAlone() {
        val signIn = RecordingWebView("http://127.0.0.1:8888/ha-oauth/start")
        rig.signInUrl = HA
        rig.phase = RendererPhase.SIGN_IN
        rig.show(signIn, committed = null)

        rig.pace("onWatchdogTimeout")

        assertEquals("nothing reached the sign-in page", emptyList<String>(), signIn.calls)
    }

    /**
     * Every rebuild tears the WebView down first (a route change, a re-admission for the home dashboard, an
     * admission retry, the sign-in, a status screen). One that ran under the reconnecting cover kept the
     * reconnecting state, so the rebuilt page's first network error could not raise the cover again and
     * Chromium's own error page stayed on the panel until the next watchdog retry.
     */
    @Test fun aTeardownUnderTheReconnectingCoverEndsIt() {
        rig.show(RecordingWebView("data:text/html,"))
        rig.phase = RendererPhase.RECONNECTING
        rig.coverShown()

        rig.call("teardownWeb")

        assertEquals(
            "after the teardown: [still reconnecting, old cover still standing]",
            listOf(false, false),
            listOf(rig.phase == RendererPhase.RECONNECTING, rig.coverUp),
        )
    }

    /**
     * The settings pages read which settings the dashboard does not show yet. A value the connected load
     * carried leaves the report; one the WebView was never built with stays in it.
     */
    @Test fun aConnectedLoadTakesWhatItCarriedOutOfThePendingReport() {
        val page = RecordingWebView("$HA/lovelace")
        rig.show(page)
        rig.phase = RendererPhase.LOADING
        rig.pace("loadStarted", 25_000L, BuiltinDashboard.reloadRequests())
        val session = rig.bridge.beginDocument(page, rig.config, rig.generation)

        rig.loader.onConnectionStatus(ExternalBusProtocol.ConnectionEvent.CONNECTED, rig.generation, session)

        val pending = requireNotNull(BuiltinDashboard.pendingRendererSettings()) { "the renderer publishes a report" }
        assertTrue("the zoom the load carried is on screen: $pending", "dashboard_zoom" !in pending)
        assertTrue("the theme this WebView was not built with is not: $pending", "dashboard_theme" in pending)
    }

    /** A refused login belongs to the credential, not to the WebView: a rebuild keeps it until consent. */
    @Test fun aTeardownKeepsARefusedLogin() {
        rig.show(RecordingWebView("data:text/html,"))
        rig.phase = RendererPhase.AUTH_LATCHED
        BuiltinDashboard.setActivityAuthLatched(rig.owner, true)

        rig.call("teardownWeb")

        assertEquals(RendererPhase.AUTH_LATCHED, rig.phase)
        assertTrue("the health warning still reports the refused login", BuiltinDashboard.authLatched)
    }

    /**
     * `resumeTimers()` is process-wide. When Android overlaps two dashboard activities in the dark, the old
     * one is destroyed after its replacement froze its own page; the old teardown used to unfreeze that page
     * for the rest of the night.
     */
    @Test fun aSupersededTeardownLeavesItsReplacementsTimersAlone() {
        val page = RecordingWebView("$HA/lovelace")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        val replacement = BuiltinDashboard.acquireActivityOwner()
        try {
            rig.call("teardownWeb")

            assertTrue("the old WebView went: ${page.calls}", "destroy" in page.calls)
            assertFalse("the replacement's frozen page stayed frozen: ${page.calls}", "resumeTimers" in page.calls)
        } finally {
            BuiltinDashboard.releaseActivityOwner(replacement)
        }
    }

    /** The last renderer still unfreezes on its way out, or the next WebView in this process starts frozen. */
    @Test fun theLastRenderersTeardownUnfreezesTimers() {
        val page = RecordingWebView("$HA/lovelace")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        // onDestroy gives up the renderer before it tears the WebView down.
        BuiltinDashboard.releaseActivityOwner(rig.owner)

        rig.call("teardownWeb")

        assertTrue("timers unfrozen for the next renderer: ${page.calls}", "resumeTimers" in page.calls)
    }

    /**
     * With no predecessor left to unfreeze them, a load the new owner starts while the screen is on runs its
     * own timers: one frozen by the old activity in the dark would otherwise hold the page until a wake that
     * already happened.
     */
    @Test fun anAwakeLoadRunsItsOwnTimers() {
        val page = RecordingWebView("$HA/lovelace")
        rig.show(page)
        rig.phase = RendererPhase.LOADING

        rig.pace("loadStarted", 25_000L, BuiltinDashboard.reloadRequests())

        assertTrue("the load's timers run: ${page.calls}", "resumeTimers" in page.calls)
    }

    /**
     * A screen-off over a page that connected freezes it: nothing churns behind a dark screen. Its timers run
     * on until every camera card has had time to close its stream; frozen at once, a WebRTC card streamed to
     * the dark panel for hours with its own five-second disconnect still pending.
     */
    @Test fun aScreenOffFreezesAConnectedPageOnceItsCardsHaveClosed() {
        val page = darkened()

        SystemClock.advanceSensorTest(61_000) // Home Assistant's own players waited 60 s, from 2026.9 to 2026.11.2
        assertEquals("still running", listOf("told hidden"), page.pacing)

        SystemClock.advanceSensorTest(DashboardRendererPacer.CARD_CLOSE_MS - 61_000)
        assertEquals(listOf("told hidden", "onPause", "pauseTimers"), page.pacing)
    }

    /** A wake before the freeze cancels it, or the page would freeze in front of someone. */
    @Test fun aWakeBeforeTheFreezeCancelsIt() {
        val page = darkened()
        SystemClock.advanceSensorTest(5_000)
        rig.pace("onScreenChanged", true)
        SystemClock.advanceSensorTest(1_000)
        rig.pace("onScreenChanged", false)

        SystemClock.advanceSensorTest(DashboardRendererPacer.CARD_CLOSE_MS - 1_000)

        assertEquals("the second dark spell gets its own full wait", listOf("told hidden", "resumeTimers", "onResume", "told shown", "told hidden"), page.pacing)
    }

    /** A load sent to a panel just gone dark still gets its whole settle window, then its cards' own wait. */
    @Test fun aDarkLoadBeforeTheFreezeRunsItsWholeSettleWindow() {
        val page = darkened()
        SystemClock.advanceSensorTest(DashboardRendererPacer.CARD_CLOSE_MS - 1_000)
        rig.pace("loadStarted", 25_000L, BuiltinDashboard.reloadRequests())

        SystemClock.advanceSensorTest(29_000)
        assertEquals(listOf("told hidden", "onResume", "resumeTimers"), page.pacing)

        SystemClock.advanceSensorTest(2_000 + DashboardRendererPacer.CARD_CLOSE_MS)
        assertEquals(listOf("told hidden", "onResume", "resumeTimers", "told hidden", "onPause", "pauseTimers"), page.pacing)
    }

    /** `pauseTimers()` is process-wide: a replaced activity's pending freeze must not reach its successor. */
    @Test fun aReplacedRendererNeverFreezesItsSuccessor() {
        val page = darkened()
        val replacement = BuiltinDashboard.acquireActivityOwner()
        try {
            SystemClock.advanceSensorTest(DashboardRendererPacer.CARD_CLOSE_MS)
            assertEquals(listOf("told hidden"), page.pacing)
        } finally {
            BuiltinDashboard.releaseActivityOwner(replacement)
        }
    }

    /** A screen-off during a load leaves it live, so it can still draw and connect behind the dark screen. */
    @Test fun aScreenOffLeavesALoadInFlightLive() {
        val page = RecordingWebView("$HA/lovelace")
        rig.show(page)
        rig.phase = RendererPhase.LOADING

        rig.pace("onScreenChanged", false)

        assertEquals(emptyList<String>(), page.calls)
    }

    /** A screen-off past the memory ceiling sheds it with a reload the dark screen hides, run live. */
    @Test fun aScreenOffPastTheMemoryCeilingReloadsQuietly() {
        val page = RecordingWebView("$HA/lovelace/0")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        rig.setPaced("lastFullLoadAt", -(6 * 60 * 60 * 1000L + 1))

        rig.pace("onScreenChanged", false)

        assertEquals(listOf("reload", "onResume", "resumeTimers"), page.calls)
    }

    /**
     * The frontend reports connected once its websocket authenticates, before the dashboard has drawn. A dark
     * load frozen at that moment left the rest of the load to run in plain view at the next wake. It keeps
     * running until the settle window ends, and the window still freezes it once it has connected.
     */
    @Test fun aDarkLoadRunsOnPastConnectingUntilTheSettleWindowFreezesIt() {
        val page = RecordingWebView("$HA/lovelace/0")
        SystemClock.beginSensorTest()
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        rig.setPaced("lastFullLoadAt", -(6 * 60 * 60 * 1000L + 1))
        rig.pace("onScreenChanged", false)
        val generation = rig.generation
        val session = rig.bridge.beginDocument(page, rig.config, generation)

        rig.loader.onConnectionStatus(ExternalBusProtocol.ConnectionEvent.CONNECTED, generation, session)

        val loaded = page.pacing
        assertEquals("still live once connected", listOf("reload", "onResume", "resumeTimers"), loaded)

        SystemClock.advanceSensorTest(31_000 + DashboardRendererPacer.CARD_CLOSE_MS) // two waits, and real time counts between them

        assertEquals("the settle window froze it", listOf("told hidden", "onPause", "pauseTimers"), page.pacing.drop(loaded.size))
    }

    /**
     * A camera whose picture stops while its stream stays live never recovers by itself, so the periodic
     * check reloads the dashboard when the page reports one, and leaves a healthy or dark page alone.
     */
    @Test fun aVideoThatStoppedPaintingReloadsTheDashboardOnlyWhileTheScreenIsOn() {
        fun reloadsAfterCheck(answer: String, awake: Boolean): Int {
            val page = RecordingWebView("$HA/lovelace/0", answerScripts = true, scriptAnswer = answer)
            rig.show(page)
            rig.phase = RendererPhase.CONNECTED
            rig.setPaced("lastFullLoadAt", android.os.SystemClock.elapsedRealtime())
            rig.pace("onScreenChanged", awake)
            val before = page.calls.count { it == "reload" }
            (DashboardRendererPacer::class.java.getDeclaredField("frozenMediaCheck").apply { isAccessible = true }.get(rig.pacer) as Runnable).run()
            return page.calls.count { it == "reload" } - before
        }
        assertEquals("a healthy page is left alone", 0, reloadsAfterCheck("0", awake = true))
        assertEquals("a dark page is not sampled", 0, reloadsAfterCheck("1", awake = false))
        assertEquals("a frozen picture reloads once", 1, reloadsAfterCheck("1", awake = true))
    }
}
