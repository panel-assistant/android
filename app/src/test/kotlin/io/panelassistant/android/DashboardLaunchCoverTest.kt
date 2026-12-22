package io.panelassistant.android

import android.graphics.Bitmap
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

    @Test fun aPageThatStoppedWorkingGetsTheLoadingScreen() {
        shown()
        rig.phase = RendererPhase.RECONNECTING
        load()
        assertTrue(rig.frameRequests.isEmpty())
        assertEquals(1, rig.loadingScreensMade)
        assertNotSame(DashboardHeldFrame::class.java, rig.covers.single().javaClass)
    }
}
