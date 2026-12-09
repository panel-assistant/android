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
        policy.started(DEBOUNCE, GENERATION, launchesBefore = 0)
        assertNull(policy.admit(setOf("calendar.gone"), HOUR - 1))
        assertEquals(DEBOUNCE, policy.admit(setOf("calendar.gone"), HOUR))
    }

    @Test fun syncsStartedByUnknownReadsStayTheSpacingApart() {
        val policy = refresh()
        policy.admit(setOf("calendar.one"), 0)
        policy.started(DEBOUNCE, GENERATION, launchesBefore = 0)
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

    @Test fun theIdsASyncWasStartedForAreReplayedOnceWhenASyncLaunchedAfterThemSucceeds() {
        val policy = refresh()
        policy.admit(setOf("calendar.computed"), 0)
        policy.started(DEBOUNCE, GENERATION, launchesBefore = 4)
        assertEquals("a sync already running when the reads arrived is not theirs", emptySet<String>(), policy.replayAfter(4, GENERATION))
        assertEquals(setOf("calendar.computed"), policy.replayAfter(5, GENERATION))
        assertEquals("each id is replayed once", emptySet<String>(), policy.replayAfter(6, GENERATION))
    }

    @Test fun readsArmedForAnEarlierTargetAreNeverReplayed() {
        val policy = refresh()
        policy.admit(setOf("calendar.old_target"), 0)
        policy.started(DEBOUNCE, GENERATION, launchesBefore = 0)
        assertEquals(emptySet<String>(), policy.replayAfter(1, GENERATION + 1))
        assertEquals(emptySet<String>(), policy.replayAfter(2, GENERATION))
    }

    @Test fun forgettingDropsWaitingAndArmedReads() {
        val policy = refresh()
        policy.admit(setOf("calendar.armed"), 0)
        policy.started(DEBOUNCE, GENERATION, launchesBefore = 0)
        policy.admit(setOf("calendar.waiting"), DEBOUNCE + 1)
        policy.forget()
        policy.started(DEBOUNCE + SPACING, GENERATION, launchesBefore = 1)
        assertEquals(emptySet<String>(), policy.replayAfter(2, GENERATION))
    }

    private companion object {
        const val GENERATION = 7L
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
