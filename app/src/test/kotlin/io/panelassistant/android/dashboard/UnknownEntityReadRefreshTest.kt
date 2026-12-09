package io.panelassistant.android.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnknownEntityReadRefreshTest {
    private fun refresh(capacity: Int = 8) =
        UnknownEntityReadRefresh(recheckMs = HOUR, spacingMs = SPACING, debounceMs = DEBOUNCE, capacity = capacity)

    @Test fun aCardReadingAnEntityTheCatalogueLacksAsksForOneSyncAfterTheDebounce() {
        val policy = refresh()
        assertEquals(DEBOUNCE, policy.admit(setOf("calendar.mealie_dinner"), 1_000))
        assertNull("the same read every 2 s does not ask again", policy.admit(setOf("calendar.mealie_dinner"), 3_000))
    }

    @Test fun anIdStillMissingAfterItsSyncIsLookedForAgainOnlyAfterTheRecheckInterval() {
        val policy = refresh()
        policy.admit(setOf("calendar.gone"), 0)
        policy.started(DEBOUNCE)
        assertNull(policy.admit(setOf("calendar.gone"), HOUR - 1))
        assertEquals(DEBOUNCE, policy.admit(setOf("calendar.gone"), HOUR))
    }

    @Test fun syncsStartedByUnknownReadsStayTheSpacingApart() {
        val policy = refresh()
        policy.admit(setOf("calendar.one"), 0)
        policy.started(DEBOUNCE)
        assertEquals(SPACING - 1_000, policy.admit(setOf("calendar.two"), DEBOUNCE + 1_000))
        assertEquals(DEBOUNCE, policy.admit(setOf("calendar.three"), DEBOUNCE + SPACING))
    }

    @Test fun onlyNewIdsInAMixedBatchCountAndTheMemoryIsBounded() {
        val policy = refresh(capacity = 2)
        policy.admit(setOf("calendar.a", "calendar.b"), 0)
        assertNull(policy.admit(setOf("calendar.a", "calendar.b"), 10))
        policy.admit(setOf("calendar.c"), 20)
        assertEquals("the oldest id was evicted, so it may be looked for again", DEBOUNCE, policy.admit(setOf("calendar.a"), 30))
    }

    @Test fun aWaitCancelledByATargetChangeLeavesItsIdsToBeLookedForAgain() {
        val policy = refresh()
        policy.admit(setOf("calendar.one"), 0)
        policy.forget()
        assertEquals(DEBOUNCE, policy.admit(setOf("calendar.one"), 1_000))
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
