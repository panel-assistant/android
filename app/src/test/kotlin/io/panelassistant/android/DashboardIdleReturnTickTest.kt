package io.panelassistant.android

import io.panelassistant.android.DashboardIdleReturnPolicy.Tick
import io.panelassistant.android.dashboard.EntityLearningProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The idle-return tick against an unresolved home dashboard. The reported crash: the tick read the home
 * dashboard before its switched-off guard, and the read threw "home dashboard used before
 * authenticated resolution" on panels that never enabled idle return.
 */
class DashboardIdleReturnTickTest {
    private val owner = owner("")
    private var reads = 0
    private val unresolved = { reads++; ownedHomeDashboardPath(null, owner) }
    private val noRoute: (String) -> String? = { fail("route computed without a due tick"); null }

    /** The tick's answer; a throw from the tick or the lookup is the reported crash, surfaced as a failure. */
    private fun tick(minutes: Int, idleMs: Long, home: () -> String?, route: (String) -> String? = noRoute) =
        runCatching { DashboardIdleReturnPolicy.tick(minutes, idleMs, home, route) }
            .getOrElse { fail("idle tick threw: $it"); error("unreachable") }

    @Test fun `idle return off never reads an unresolved home dashboard`() {
        assertEquals(Tick.Off, tick(0, HOUR, unresolved))
        assertEquals(0, reads)
    }

    @Test fun `idle return on but not idle long enough never reads the home dashboard`() {
        assertEquals(Tick.NotIdle, tick(5, 4 * MINUTE, unresolved))
        assertEquals(0, reads)
    }

    @Test fun `a due tick with an unresolved home dashboard waits for the resolution`() {
        assertEquals(Tick.Unresolved, tick(5, HOUR, unresolved))
        assertEquals(1, reads)
    }

    @Test fun `a resolution held for a superseded owner reads as unresolved`() {
        // A home_dashboard or credential write is visible to the tick before the activity rebuilds.
        val stale = resolved(owner("/old"), "lovelace/old")
        assertEquals(Tick.Unresolved, tick(5, HOUR, { ownedHomeDashboardPath(stale, owner) }))
    }

    @Test fun `a resolved due tick returns to the normalised home dashboard`() {
        val current = resolved(owner, "/lovelace/home/")
        var routedFrom: String? = null
        val result = tick(5, HOUR, { ownedHomeDashboardPath(current, owner) }) { home ->
            routedFrom = home
            DashboardIdleReturnPolicy.target("/other/view", null, home)
        }
        assertEquals("lovelace/home", routedFrom)
        assertEquals(Tick.Return("lovelace/home"), result)
    }

    @Test fun `a resolved due tick already at home stays put`() {
        val current = resolved(owner, "lovelace/home")
        val result = tick(5, HOUR, { ownedHomeDashboardPath(current, owner) }) { home ->
            DashboardIdleReturnPolicy.target("/lovelace/home", null, home)
        }
        assertEquals(Tick.AtHome, result)
    }

    @Test fun `owned lookup answers only for the current owner and a legal dashboard`() {
        val lookup = { resolution: OwnedHomeDashboardResolution? ->
            runCatching { ownedHomeDashboardPath(resolution, owner) }.getOrElse { fail("lookup threw: $it"); null }
        }
        assertEquals("lovelace/home", lookup(resolved(owner, "lovelace/home")))
        assertNull(lookup(null))
        assertNull(lookup(resolved(owner("/old"), "lovelace/old")))
        assertNull(lookup(resolved(owner, null)))
    }

    @Test fun `an unresolved episode is reported once and a resolved read starts a new one`() {
        val notice = DashboardIdleReturnPolicy.UnresolvedNotice()
        assertTrue(notice.shouldLog(Tick.Unresolved))
        assertFalse(notice.shouldLog(Tick.Unresolved))
        assertFalse(notice.shouldLog(Tick.Off))
        assertFalse(notice.shouldLog(Tick.NotIdle))
        assertFalse(notice.shouldLog(Tick.Unresolved))
        assertFalse(notice.shouldLog(Tick.AtHome))
        assertTrue(notice.shouldLog(Tick.Unresolved))
        assertFalse(notice.shouldLog(Tick.Return("lovelace/home")))
        assertTrue(notice.shouldLog(Tick.Unresolved))
    }

    /** The frontend accepts the return, lands on the root and redirects to its first view. */
    private fun landedOnFirstView() = DashboardIdleReturnPolicy.ReturnLatch().apply {
        assertTrue(admit(ROOT, "$HA_URL/dashboard-nspanel/lights"))
        pageAt("$HA_URL/dashboard-nspanel")
        completed("dashboard-nspanel", success = true)
        pageAt(FIRST_VIEW)
    }

    @Test fun `a confirmed return holds while the page stays where home resolved to`() {
        // PA-528846: home /dashboard-nspanel; the frontend settles on its first view's path, so target()
        // never reads the panel as home and every 60 s tick sent another bus navigate.
        val latch = landedOnFirstView()
        repeat(6) { assertFalse("tick ${it + 2} re-navigated", latch.admit(ROOT, FIRST_VIEW)) }
    }

    @Test fun `the answer may arrive after the redirect`() {
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(ROOT, OTHER_VIEW))
        latch.pageAt("$HA_URL/dashboard-nspanel")
        latch.pageAt(FIRST_VIEW)
        latch.completed("dashboard-nspanel", success = true)
        assertFalse(latch.admit(ROOT, FIRST_VIEW))
    }

    @Test fun `a move reported before the next due tick ends the hold`() {
        // A link, Back or a notification navigate between the confirmed return and the next tick,
        // with no touch and no bus navigate from Home Assistant.
        for (away in listOf("$HA_URL/dashboard-nspanel/lights", "$HA_URL/energy", "$HA_URL/dashboard-nspanel/0/x")) {
            val latch = landedOnFirstView()
            latch.pageAt(away)
            assertTrue("held on $away", latch.admit(ROOT, away))
        }
    }

    @Test fun `a redirect reported without its root landing still settles`() {
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(ROOT, OTHER_VIEW))
        latch.completed("dashboard-nspanel", success = true)
        latch.pageAt(FIRST_VIEW)
        latch.pageAt(FIRST_VIEW) // a repeated report of the same URL is no move
        assertFalse(latch.admit(ROOT, FIRST_VIEW))
    }

    @Test fun `a popup as the first child after a root landing is a move, not the redirect`() {
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(ROOT, OTHER_VIEW))
        latch.pageAt("$HA_URL/dashboard-nspanel")
        latch.completed("dashboard-nspanel", success = true)
        latch.pageAt("$FIRST_VIEW#popup")
        repeat(3) { assertTrue("held on the popup at tick ${it + 2}", latch.admit(ROOT, "$FIRST_VIEW#popup")) }
    }

    @Test fun `a query the return did not carry is a move, not the landing or the redirect`() {
        for (reports in listOf(listOf("$HA_URL/dashboard-nspanel?edit=1"), listOf("$HA_URL/dashboard-nspanel", "$FIRST_VIEW?edit=1"))) {
            val latch = DashboardIdleReturnPolicy.ReturnLatch()
            assertTrue(latch.admit(ROOT, OTHER_VIEW))
            latch.completed("dashboard-nspanel", success = true)
            reports.forEach(latch::pageAt)
            assertTrue("held on ${reports.last()}", latch.admit(ROOT, reports.last()))
        }
        // The return's own query is carried by the landing and the redirect.
        val themed = Tick.Return("dashboard-nspanel?theme=dark")
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(themed, OTHER_VIEW))
        latch.completed("dashboard-nspanel?theme=dark", success = true)
        latch.pageAt("$HA_URL/dashboard-nspanel?theme=dark")
        latch.pageAt("$FIRST_VIEW?theme=dark")
        assertFalse(latch.admit(themed, "$FIRST_VIEW?theme=dark"))
    }

    @Test fun `a popup or query opened on an explicit home after the landing is a move`() {
        for (later in listOf("$HA_URL/lovelace/0?theme=dark#popup", "$HA_URL/lovelace/0?theme=light")) {
            val home = Tick.Return("lovelace/0?theme=dark")
            val latch = DashboardIdleReturnPolicy.ReturnLatch()
            assertTrue(latch.admit(home, OTHER_VIEW))
            latch.pageAt("$HA_URL/lovelace/0?theme=dark")
            latch.completed("lovelace/0?theme=dark", success = true)
            assertFalse(latch.admit(home, "$HA_URL/lovelace/0?theme=dark"))
            latch.pageAt(later)
            assertTrue("held on $later", latch.admit(home, later))
        }
    }

    @Test fun `a second child redirect is a move, not the landing`() {
        val latch = landedOnFirstView()
        latch.pageAt("$HA_URL/dashboard-nspanel/lights")
        assertTrue(latch.admit(ROOT, "$HA_URL/dashboard-nspanel/lights"))
    }

    @Test fun `a page away from where the return landed is returned home even unreported`() {
        assertTrue(landedOnFirstView().admit(ROOT, OTHER_VIEW))
    }

    @Test fun `a move ends the hold so a later child of home is not taken for the landing`() {
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(ROOT, OTHER_VIEW))
        latch.pageAt("$HA_URL/dashboard-nspanel")
        latch.completed("dashboard-nspanel", success = true)
        latch.pageAt("$HA_URL/energy")
        latch.pageAt("$HA_URL/dashboard-nspanel/lights")
        assertTrue(latch.admit(ROOT, "$HA_URL/dashboard-nspanel/lights"))
    }

    @Test fun `an explicit home holds only while the page stays on it`() {
        val home = Tick.Return("lovelace/home")
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(home, OTHER_VIEW))
        latch.pageAt("$HA_URL/lovelace/home")
        latch.completed("lovelace/home", success = true)
        assertFalse(latch.admit(home, "$HA_URL/lovelace/home"))
        latch.pageAt(OTHER_VIEW)
        assertTrue(latch.admit(home, OTHER_VIEW))
    }

    @Test fun `another chosen navigation supersedes the held return`() {
        val latch = landedOnFirstView()
        latch.otherNavigation()
        assertTrue(latch.admit(ROOT, FIRST_VIEW))
    }

    @Test fun `a failed or unanswered return is sent again on the next due tick`() {
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        assertTrue(latch.admit(ROOT, OTHER_VIEW))
        latch.pageAt("$HA_URL/dashboard-nspanel")
        latch.pageAt(FIRST_VIEW)
        latch.completed("dashboard-nspanel", success = false) // a frontend error or the bus timeout
        assertTrue("a failed return is retried", latch.admit(ROOT, FIRST_VIEW))
        // No answer at all (no bus session when it was sent), though the page reported the root: retried.
        latch.pageAt("$HA_URL/dashboard-nspanel")
        assertTrue("an unanswered return is retried", latch.admit(ROOT, "$HA_URL/dashboard-nspanel"))
        latch.completed("other/path", success = true)
        assertTrue("another command's answer confirms nothing", latch.admit(ROOT, OTHER_VIEW))
    }

    @Test fun `ticks that need no return never send one`() {
        val latch = DashboardIdleReturnPolicy.ReturnLatch()
        listOf(Tick.Off, Tick.NotIdle, Tick.Unresolved, Tick.AtHome).forEach { assertFalse(latch.admit(it, OTHER_VIEW)) }
    }

    private fun resolved(owner: HomeDashboardResolutionOwner, path: String?) = OwnedHomeDashboardResolution(
        owner,
        EntityLearningProtocol.HomeDashboardResolution(path, EntityLearningProtocol.HomeDashboardSource.EXPLICIT),
    )

    private fun owner(path: String) = HomeDashboardResolutionOwner(
        authOwner = HaAuthOwner("https://ha.example", "refresh", "client", ""),
        configuredPath = path,
    )

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val HA_URL = "https://ha.example"
        const val FIRST_VIEW = "$HA_URL/dashboard-nspanel/0"
        const val OTHER_VIEW = "$HA_URL/other/view"
        val ROOT = Tick.Return("dashboard-nspanel")
    }
}
