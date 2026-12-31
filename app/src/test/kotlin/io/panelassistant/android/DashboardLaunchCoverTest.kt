package io.panelassistant.android

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.webkit.ValueCallback
import io.panelassistant.android.control.BuiltinDashboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What stands over the page while DashboardActivity's own load starts run, from launch to a later reload. */
class DashboardLaunchCoverTest {
    private val rig = DashboardRendererRig().apply {
        install()
        show(RecordingWebView("${DashboardRendererRig.HA}/lovelace"))
        phase = RendererPhase.NONE
    }
    private val frame: Bitmap = DashboardRendererRig.allocate(Bitmap::class.java)

    @After fun close() = rig.close()

    /** The one load start every page load, redirect and reload goes through. */
    private fun load() = rig.pace("loadStarted", DashboardRendererPacer.INITIAL_HANDSHAKE_MS, BuiltinDashboard.NO_RELOADS_SATISFIED)

    private fun shown() {
        rig.phase = RendererPhase.CONNECTED
        rig.covers.clear()
    }

    @Test fun theLoadingScreenStandsOverThePageWhateverTheFrameKeepsUnderIt() {
        load()
        assertEquals("the loading screen is not over the page", listOf(rig.pageCovers.loading), rig.covers)
    }

    @Test fun aSecondLoadBeforeTheDashboardShowsKeepsTheSameCover() {
        load()
        val first = rig.covers.single()
        rig.phase = RendererPhase.CONNECTED // connected, but the page has not drawn yet
        load()
        assertSame(first, rig.covers.single())
        assertEquals(1, rig.loadingScreensMade)
        assertTrue(rig.frameRequests.isEmpty())
    }

    @Test fun reloadingAShownDashboardHoldsItsOwnFrame() {
        shown()
        rig.pace("reload", "a settings change")
        assertTrue("nothing may cover it before the copy is ready", rig.covers.isEmpty())
        load() // a redirect inside the same reload asks again
        rig.frameRequests.single()(frame)
        assertTrue(rig.covers.single() is DashboardHeldFrame)
        assertEquals(0, rig.loadingScreensMade)
    }

    @Test fun aSecondRebuildUnderAHeldFrameKeepsThatFrame() {
        shown()
        load()
        rig.frameRequests.single()(frame)
        val held = rig.covers.single()
        rig.rebuild(page)
        load()
        assertSame(held, rig.covers.single())
        assertEquals(0, rig.loadingScreensMade)
    }

    @Test fun aRebuildDuringLaunchKeepsTheSameLoadingScreen() {
        load()
        val first = rig.covers.single()
        rig.rebuild(page)
        load()
        assertSame(first, rig.covers.single())
        assertEquals(1, rig.loadingScreensMade)
    }

    @Test fun aLoadThatFailsTakesItsCoverDown() {
        load()
        rig.page.on(RendererEvent.MAIN_FRAME_FAILED)
        assertTrue(rig.covers.isEmpty())
    }

    @Test fun aReloadWithNothingToCopyFallsBackToTheLoadingScreen() {
        shown()
        load()
        rig.frameRequests.single()(null)
        assertEquals(1, rig.loadingScreensMade)
        assertEquals(1, rig.covers.size)
    }

    @Test fun aLateCopyNeverCoversAPageThatIsAlreadyBack() {
        shown()
        load()
        rig.phase = RendererPhase.CONNECTED
        rig.frameRequests.single()(frame)
        assertTrue(rig.covers.isEmpty())
    }

    @Test fun aLateCopyNeverCoversAnActivityThatIsGone() {
        shown()
        load()
        rig.page.destroyed = true
        rig.frameRequests.single()(frame)
        assertTrue(rig.covers.isEmpty())
    }

    @Test fun aPageThatStoppedWorkingGetsTheLoadingScreen() {
        shown()
        rig.phase = RendererPhase.RECONNECTING
        load()
        assertTrue(rig.frameRequests.isEmpty())
        assertEquals(1, rig.loadingScreensMade)
        assertNotSame(DashboardHeldFrame::class.java, rig.covers.single().javaClass)
    }

    @Test fun aReloadInTheDarkHasNoPictureToHold() {
        shown()
        rig.setPaced("screenAwake", false)
        load()
        assertTrue(rig.frameRequests.isEmpty())
        assertEquals(listOf("opening dark"), rig.loadingScreenHeard)
    }

    @Test fun onlyAPageDrawnInThisWindowIsCopied() {
        shown()
        load()
        rig.frameRequests.single()(frame)
        rig.covers.clear()
        rig.show(java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DashboardSurface::class.java)) { _, _, _ -> null } as DashboardSurface)
        rig.phase = RendererPhase.CONNECTED
        load()
        assertEquals("[the WebView's page, the bundled engine's]", listOf(true, false), rig.copied.map { it != null })
    }

    @Test fun theLoadingScreenFollowsTheLoadBeneathIt() {
        rig.show(page)
        load()
        load()
        assertEquals("each load restarts its time limit", listOf("opening", "opening"), rig.loadingScreenHeard)
        rig.pace("onScreenChanged", false)
        assertEquals("dark", rig.loadingScreenHeard.last())
        rig.pace("onScreenChanged", true)
        assertTrue("lit" in rig.loadingScreenHeard)
        val generation = rig.generation
        rig.loader.onConnectionStatus(ExternalBusProtocol.ConnectionEvent.CONNECTED, generation, rig.bridge.beginDocument(page, rig.config, generation))
        assertEquals("connected", rig.loadingScreenHeard.last())
    }

    @Test fun thePageAfterTheLaunchScreenKeepsItUnlessTheLoginWasRefused() {
        rig.launchScreenUp()
        rig.mount(page)
        assertTrue(rig.covers.single() is DashboardLoadingScreen)

        rig.launchScreenUp()
        rig.phase = RendererPhase.AUTH_LATCHED
        rig.mount(page)
        assertTrue("the refused login's own notice is the only one", rig.covers.isEmpty())
    }

    // ---- when the cover lifts ---------------------------------------------------------------------

    private var cards = "0"
    private val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace", answerScripts = true) { cards }
    private val uncovered get() = page.calls.count { it == "uncover" }

    /** Home Assistant reports that it has loaded, whatever the page has drawn by then. */
    private fun loaded() {
        val generation = rig.generation
        rig.pageCovers.reveal(generation, rig.bridge.beginDocument(page, rig.config, generation))
    }

    private fun checkAgain() = rig.pageChecks.removeAt(0)()

    @Test fun aLoadedButEmptyDashboardStaysCoveredUntilItsFirstCard() {
        rig.show(page)
        load()
        loaded()
        checkAgain()
        assertEquals(0, uncovered)
        cards = "1"
        checkAgain()
        assertEquals(1, uncovered)
        assertTrue(rig.pageChecks.isEmpty())
    }

    @Test fun aHeldFrameStaysUntilThePageShowsAsMuchAsItDoes() {
        rig.show(page)
        shown()
        cards = "6"
        load()
        rig.frameRequests.single()(frame)
        cards = "2"
        loaded()
        assertEquals("a half-drawn page never replaces a full one", 0, uncovered)
        cards = "6"
        checkAgain()
        assertEquals(1, uncovered)
    }

    @Test fun aHeldFrameNeverGivesWayToAnEmptyDashboard() {
        rig.show(page)
        shown()
        cards = "0" // the page is asked while it is already on its way out
        load()
        rig.frameRequests.single()(frame)
        loaded()
        assertEquals(0, uncovered)
        cards = "1"
        checkAgain()
        assertEquals(1, uncovered)
    }

    @Test fun aPageThatIsNotADashboardIsUncoveredAtOnce() {
        rig.show(page)
        load()
        cards = "-1"
        loaded()
        assertEquals(1, uncovered)
    }

    @Test fun aDashboardThatNeverDrawsACardIsUncoveredInTheEnd() {
        android.os.SystemClock.beginSensorTest()
        try {
            rig.show(page)
            load()
            loaded()
            checkAgain()
            assertEquals(0, uncovered)
            android.os.SystemClock.advanceSensorTest(10_000)
            checkAgain()
            assertEquals(1, uncovered)
            assertTrue(rig.pageChecks.isEmpty())
        } finally {
            android.os.SystemClock.endSensorTest()
        }
    }

    @Test fun aLaterLoadEndsTheChecksOfTheOneBefore() {
        rig.show(page)
        load()
        loaded()
        rig.bridge.beginDocument(page, rig.config, rig.generation)
        cards = "3"
        checkAgain()
        assertEquals(0, uncovered)
    }

    @Test fun aCardCountThatArrivesAfterItsPageWasReplacedIsIgnored() {
        var answer: ValueCallback<String>? = null
        var destroyed = false
        // The engine still delivers an answer it owes a destroyed WebView, but refuses a new callback on it.
        val replaced = object : SystemDashboardSurface(ContextWrapper(null)) {
            override fun getUrl() = "${DashboardRendererRig.HA}/lovelace"
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                if ("ha-card" in script) answer = resultCallback
            }
            override fun destroy() { super.destroy(); destroyed = true }
            override fun postVisualStateCallback(requestId: Long, callback: VisualStateCallback) {
                check(!destroyed) { "insertVisualStateCallback cannot be called after the WebView has been destroyed" }
                callback.onComplete(requestId)
            }
        }
        rig.show(replaced)
        load()
        rig.pageCovers.reveal(rig.generation, rig.bridge.beginDocument(replaced, rig.config, rig.generation))
        val covers = rig.covers.toList()
        rig.call("teardownWeb")
        assertTrue(destroyed)
        checkNotNull(answer).onReceiveValue("1")
        assertEquals(covers, rig.covers)
    }
}
