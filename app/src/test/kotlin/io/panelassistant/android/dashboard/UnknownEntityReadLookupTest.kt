package io.panelassistant.android.dashboard

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lookup a card's unknown read arms, under the test clock: when its sync starts, what a target change
 * or close does to it, and which reads a later sync replays. The manager supplies [current] and starts the
 * sync with `syncNow`; here both are recorded instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnknownEntityReadLookupTest {
    private class Panel(scope: TestScope) {
        val lock = Any()
        var generation = 1L
        var open = true
        /** The panel stops filtering locally (server-managed or held) without a new filter target. */
        var heldElsewhere = false
        var launches = 0L
        val syncsAt = mutableListOf<Long>()
        var syncHeldTheLock = true
        val lookup = UnknownEntityReadLookup(
            UnknownEntityReadRefresh(recheckMs = HOUR, spacingMs = SPACING, debounceMs = DEBOUNCE, capacity = 1_024),
            scope = scope.backgroundScope,
            lock = lock,
            clock = { scope.testScheduler.currentTime },
            current = { it == generation && open && !heldElsewhere },
            launches = { launches },
            startSync = {
                syncHeldTheLock = syncHeldTheLock && Thread.holdsLock(lock)
                syncsAt += scope.testScheduler.currentTime
                launches++
            },
        )
    }

    @Test fun aCardsUnknownReadStartsOneSyncAfterTheDebounceWithTheCheckHeld() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.mealie_dinner"), panel.generation)
        advanceTimeBy(DEBOUNCE - 1); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertTrue("the sync is requested under the lock that checked the target", panel.syncHeldTheLock)
    }

    @Test fun reportsArrivingDuringTheWaitJoinItWithoutMovingItsDeadline() = runTest {
        val panel = Panel(this)
        // New unknown ids every few seconds, as a busy dashboard reports them; more than the debounce in all.
        for (step in 0 until 6) {
            panel.lookup.onUnknownReads(setOf("calendar.rotating_$step"), panel.generation)
            advanceTimeBy(DEBOUNCE / 5); runCurrent()
        }
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals("every id read before the sync started is replayed after it",
            (0 until 5).map { "calendar.rotating_$it" }.toSet(), panel.lookup.replayAfter(1, panel.generation))
    }

    @Test fun aReportFromBeforeATargetChangeArmsNothing() = runTest {
        val panel = Panel(this)
        val stale = panel.generation
        panel.generation++
        panel.lookup.onUnknownReads(setOf("calendar.old_target"), stale)
        advanceTimeBy(HOUR); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
    }

    @Test fun aLateReportFromAnEarlierTargetLeavesTheCurrentWaitAlone() = runTest {
        val panel = Panel(this)
        val earlier = panel.generation
        panel.generation++
        panel.lookup.onUnknownReads(setOf("calendar.current"), panel.generation)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        // A batch the observer admitted before the target changed is flushed now.
        panel.lookup.onUnknownReads(setOf("calendar.old_target"), earlier)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals(setOf("calendar.current"), panel.lookup.replayAfter(1, panel.generation))
    }

    @Test fun aWaitThatEndsWhileTheFilterIsNotLocalLetsItsIdsBeLookedForAgainOnTheSameTarget() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.generation)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        panel.heldElsewhere = true
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
        panel.heldElsewhere = false
        val rearmedAt = currentTime
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.generation)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals("nothing was looked for, so the same id arms a sync within the hour",
            listOf(rearmedAt + DEBOUNCE), panel.syncsAt)
    }

    @Test fun aTargetChangeDuringTheWaitStartsNoSyncAndItsIdsMayBeLookedForAgain() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.generation)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        panel.generation++
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
        val rearmedAt = currentTime
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.generation)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(rearmedAt + DEBOUNCE), panel.syncsAt)
    }

    @Test fun aClosedManagerStartsNoSync() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.generation)
        panel.open = false
        advanceTimeBy(HOUR); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
    }

    @Test fun aSyncAlreadyRunningWhenTheLookupFiredDoesNotConsumeItsReads() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.generation)
        advanceTimeBy(DEBOUNCE); runCurrent()
        // The lookup's own sync is launch 1; a sync already running when its reads arrived (launch 0) found
        // nothing they could use, so it does not consume them.
        assertEquals(emptySet<String>(), panel.lookup.replayAfter(0, panel.generation))
        assertEquals(setOf("calendar.computed"), panel.lookup.replayAfter(1, panel.generation))
        assertEquals(emptySet<String>(), panel.lookup.replayAfter(2, panel.generation))
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
