package io.panelassistant.android.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class UnknownEntityReadRefreshTest {
    private val target = EntityTelemetryTarget(5, "home", "/dash")
    private fun refresh(capacity: Int = 8) =
        UnknownEntityReadRefresh(recheckMs = HOUR, spacingMs = SPACING, debounceMs = DEBOUNCE, capacity = capacity)

    @Test fun aCardReadingAnEntityTheCatalogueLacksAsksForOneSyncAfterTheDebounce() {
        val policy = refresh()
        assertEquals(DEBOUNCE, policy.admit(target, target, setOf("calendar.mealie_dinner"), 1_000))
        assertNull("the same read every 2 s does not ask again", policy.admit(target, target, setOf("calendar.mealie_dinner"), 3_000))
    }

    @Test fun anIdStillMissingAfterItsSyncIsLookedForAgainOnlyAfterTheRecheckInterval() {
        val policy = refresh()
        policy.admit(target, target, setOf("calendar.gone"), 0)
        assertTrue(policy.start(target, target, DEBOUNCE))
        assertNull(policy.admit(target, target, setOf("calendar.gone"), HOUR - 1))
        assertEquals(DEBOUNCE, policy.admit(target, target, setOf("calendar.gone"), HOUR))
    }

    @Test fun syncsStartedByUnknownReadsStayTheSpacingApart() {
        val policy = refresh()
        policy.admit(target, target, setOf("calendar.one"), 0)
        assertTrue(policy.start(target, target, DEBOUNCE))
        assertEquals(SPACING - 1_000, policy.admit(target, target, setOf("calendar.two"), DEBOUNCE + 1_000))
        assertTrue(policy.start(target, target, DEBOUNCE + SPACING))
        assertEquals(DEBOUNCE, policy.admit(target, target, setOf("calendar.three"), DEBOUNCE + 2 * SPACING))
    }

    @Test fun onlyNewIdsInAMixedBatchCountAndTheMemoryIsBounded() {
        val policy = refresh(capacity = 2)
        policy.admit(target, target, setOf("calendar.a", "calendar.b"), 0)
        assertNull(policy.admit(target, target, setOf("calendar.a", "calendar.b"), 10))
        policy.admit(target, target, setOf("calendar.c"), 20)
        assertTrue(policy.start(target, target, DEBOUNCE))
        assertEquals("the oldest id was evicted, so it may be looked for again", DEBOUNCE, policy.admit(target, target, setOf("calendar.a"), DEBOUNCE + SPACING))
    }

    @Test fun aSingleReadSuppliesRuntimeEvidenceOnlyForConfirmedIdsOnItsOwnDashboard() {
        val policy = refresh()
        val id = "calendar.mealie_dinner"
        policy.admit(target, target, setOf(id, "calendar.absent"), 0)
        assertTrue(policy.start(target, target, DEBOUNCE))
        val catalog = setOf(id, "calendar.unread")
        assertTrue(policy.confirmed(target.copy(path = "/other"), catalog, DEBOUNCE).isEmpty())
        assertEquals(mapOf(id to 1L), policy.confirmed(target, catalog, DEBOUNCE))
        assertTrue(policy.confirmed(target, catalog + "calendar.absent", HOUR).isEmpty())
    }

    @Test fun newIdsJoinTheFirstTimerWithoutMovingItsDeadline() {
        val policy = refresh()
        assertEquals(DEBOUNCE, policy.admit(target, target, setOf("calendar.first"), 0))
        assertNull(policy.admit(target, target, setOf("calendar.second"), DEBOUNCE - 1))
        assertTrue(policy.start(target, target, DEBOUNCE))
        assertEquals(setOf("calendar.first", "calendar.second"),
            policy.confirmed(target, setOf("calendar.first", "calendar.second"), DEBOUNCE).keys)
    }

    @Test fun aLateFlushOrResumedTimerCannotUseAReplacementTargetOrClosedManager() {
        val next = target.copy(generation = 6)
        val ids = setOf("calendar.first")
        for (current in listOf(next, null)) {
            val policy = refresh()
            assertNull(policy.admit(target, current, ids, 0))
            assertEquals(DEBOUNCE, policy.admit(target, target, ids, 1))
            assertFalse(policy.start(target, current, DEBOUNCE + 1))
            assertEquals(DEBOUNCE, policy.admit(next, next, ids, DEBOUNCE + 2))
            assertFalse(policy.start(target, next, DEBOUNCE + 3))
            assertTrue(policy.start(next, next, 2 * DEBOUNCE + 2))
        }
    }

    @Test fun anOlderScanCannotDiscardAReadWhileItsRerunIsQueued() {
        val policy = refresh()
        val ids = setOf("calendar.first")
        policy.admit(target, target, ids, 10)
        assertTrue(policy.start(target, target, DEBOUNCE + 10))
        assertTrue(policy.confirmed(target, emptySet(), 1).isEmpty())
        assertEquals(ids, policy.confirmed(target, ids, DEBOUNCE + 11).keys)
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
