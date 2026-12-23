package io.panelassistant.android

import io.panelassistant.android.control.BuiltinDashboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which callbacks may still act on the page: the rule every timer, page event and finished read asks. */
class DashboardPageTest {
    private val owner = BuiltinDashboard.acquireActivityOwner()
    private val route = HaConnectionRoute(HaAuthOwner("http://ha.test:8123", "", "", "token"), "http://ha.test:8123", 1L)
    private val page = heldPage(owner)

    @After fun release() = BuiltinDashboard.releaseActivityOwner(owner)

    @Test fun aLaterBuildAndATeardownEachEndTheEarlierPagesCallbacks() {
        val first = page.openDashboard(route)
        assertTrue(page.current(first))
        val second = page.openDashboard(route)
        assertFalse("a rebuilt page's predecessor may still act", page.current(first))
        page.retire()
        assertFalse("a page being torn down may still act", page.current(second))
    }

    /** Back and the view gesture act on "the dashboard": while the sign-in is up there is none. */
    @Test fun theSignInIsCurrentButIsNotTheDashboard() {
        page.openDashboard(route)
        val signIn = page.openSignIn("http://ha.test:8123")
        assertTrue(page.current(signIn))
        assertFalse("the sign-in passed for the dashboard", page.current(page.generation))
        assertEquals(RendererPhase.SIGN_IN, page.phase)
    }

    @Test fun nothingIsCurrentOnceAnotherActivityHoldsTheRendererOrThisOneIsDestroyed() {
        val generation = page.openDashboard(route)
        val later = BuiltinDashboard.acquireActivityOwner()
        assertFalse("a replaced activity still acts on its page", page.held || page.current(generation))
        BuiltinDashboard.releaseActivityOwner(later)

        val again = DashboardPage { _, _ -> }.also { it.owner = BuiltinDashboard.acquireActivityOwner() }
        val live = again.openDashboard(route)
        assertTrue(again.current(live))
        again.destroyed = true
        assertFalse("a destroyed activity still acts on its page", again.held || again.current(live))
        BuiltinDashboard.releaseActivityOwner(again.owner)
    }

    @Test fun onlyTheSurfaceOnScreenIsCurrentAndItsPictureGoesWithIt() {
        val generation = page.openDashboard(route)
        val shown = RecordingWebView("http://ha.test:8123/lovelace")
        page.surface = shown
        page.shown.onCommitVisible("http://ha.test:8123/lovelace")
        assertTrue(page.current(generation, shown))
        assertFalse("another surface passed for the page", page.current(generation, RecordingWebView(null)))
        page.gone()
        assertFalse("a released surface may still act", page.current(generation, shown))
        assertNull("a rebuilt page would be taken for the old one's", page.shown.shown)
    }

    @Test fun whatHearsAMoveSeesWhereThePageWasAndWhereItIs() {
        val seen = mutableListOf<Pair<RendererPhase, RendererPhase>>()
        lateinit var heard: DashboardPage
        heard = DashboardPage { was, _ -> seen += was to heard.phase }
        heard.on(RendererEvent.LOAD_STARTED)
        heard.on(RendererEvent.CONNECTED)
        heard.gone()
        assertEquals(
            listOf(
                RendererPhase.NONE to RendererPhase.LOADING,
                RendererPhase.LOADING to RendererPhase.CONNECTED,
                RendererPhase.CONNECTED to RendererPhase.NONE,
            ),
            seen,
        )
    }
}
