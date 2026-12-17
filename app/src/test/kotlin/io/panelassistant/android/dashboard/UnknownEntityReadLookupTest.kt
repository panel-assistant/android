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
        /** The dashboard scope; Home Dashboard Auto can rebind it without a new generation. */
        var path = "/dashboard-a"
        /** The instance key: the origin's hash until a sync adopts Home Assistant's UUID. */
        var instance = "origin-key"
        val target get() = EntityTelemetryTarget(generation, instance, path)
        /** Reads handed back after a sync: the target they were bound to, and whether the check was held. */
        val replayed = mutableListOf<Pair<EntityTelemetryTarget, Set<String>>>()
        var replayHeldTheLock = true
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
            current = { it == target && open && !heldElsewhere },
            launches = { launches },
            startSync = {
                syncHeldTheLock = syncHeldTheLock && Thread.holdsLock(lock)
                syncsAt += scope.testScheduler.currentTime
                launches++
            },
        )

        /** Sync number [launch] of [synced] succeeded; returns the ids it handed back. */
        fun syncSucceeded(launch: Long, committed: EntityTelemetryTarget = target): Set<String> {
            val before = replayed.size
            lookup.replayAfter(launch, committed) { bound, ids ->
                replayHeldTheLock = replayHeldTheLock && Thread.holdsLock(lock)
                replayed += bound to ids
            }
            return replayed.drop(before).flatMap { it.second }.toSet()
        }
    }

    @Test fun aCardsUnknownReadStartsOneSyncAfterTheDebounceWithTheCheckHeld() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.mealie_dinner"), panel.target)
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
            panel.lookup.onUnknownReads(setOf("calendar.rotating_$step"), panel.target)
            advanceTimeBy(DEBOUNCE / 5); runCurrent()
        }
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals("every id read before the sync started is replayed after it",
            (0 until 5).map { "calendar.rotating_$it" }.toSet(), panel.syncSucceeded(1))
    }

    @Test fun aReportFromBeforeATargetChangeArmsNothing() = runTest {
        val panel = Panel(this)
        val stale = panel.target
        panel.generation++
        panel.lookup.onUnknownReads(setOf("calendar.old_target"), stale)
        advanceTimeBy(HOUR); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
    }

    @Test fun aLateReportFromAnEarlierTargetLeavesTheCurrentWaitAlone() = runTest {
        val panel = Panel(this)
        val earlier = panel.target
        panel.generation++
        panel.lookup.onUnknownReads(setOf("calendar.current"), panel.target)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        // A batch the observer admitted before the target changed is flushed now.
        panel.lookup.onUnknownReads(setOf("calendar.old_target"), earlier)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals(setOf("calendar.current"), panel.syncSucceeded(1))
    }

    @Test fun aWaitThatEndsWhileTheFilterIsNotLocalLetsItsIdsBeLookedForAgainOnTheSameTarget() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.target)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        panel.heldElsewhere = true
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
        panel.heldElsewhere = false
        val rearmedAt = currentTime
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals("nothing was looked for, so the same id arms a sync within the hour",
            listOf(rearmedAt + DEBOUNCE), panel.syncsAt)
    }

    @Test fun aTargetChangeDuringTheWaitStartsNoSyncAndItsIdsMayBeLookedForAgain() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.target)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        panel.generation++
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
        val rearmedAt = currentTime
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(rearmedAt + DEBOUNCE), panel.syncsAt)
    }

    @Test fun aClosedManagerStartsNoSync() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.one"), panel.target)
        panel.open = false
        advanceTimeBy(HOUR); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
    }

    @Test fun aSyncAlreadyRunningWhenTheLookupFiredDoesNotConsumeItsReads() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        // The lookup's own sync is launch 1; a sync already running when its reads arrived (launch 0) found
        // nothing they could use, so it does not consume them.
        assertEquals(emptySet<String>(), panel.syncSucceeded(0))
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(1))
        assertEquals(emptySet<String>(), panel.syncSucceeded(2))
    }

    @Test fun aScopeSwitchWithinOneGenerationReplaysNoneOfTheOldDashboardsReads() = runTest {
        val panel = Panel(this)
        val oldScope = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.old_scope"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        // The sync resolves Home Dashboard Auto to another dashboard and rebinds the scope in place.
        panel.path = "/dashboard-b"
        assertEquals(emptySet<String>(), panel.syncSucceeded(1, oldScope))
        assertEquals("nothing was carried into the new scope", emptyList<Pair<EntityTelemetryTarget, Set<String>>>(), panel.replayed)
        panel.path = "/dashboard-a"
        assertEquals("and the old scope's reads were dropped, not kept for later", emptySet<String>(), panel.syncSucceeded(2, oldScope))
    }

    @Test fun aLatchedRerunLaunchedAfterAScopeSwitchReplaysNothingOfTheOldScope() = runTest {
        val panel = Panel(this)
        panel.launches = 3 // a scan is running: the lookup's request is latched as its rerun
        panel.lookup.onUnknownReads(setOf("calendar.old_scope"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        panel.path = "/dashboard-b"
        // The latched rerun launches only after the running scan, under the target current by then.
        assertEquals(emptySet<String>(), panel.syncSucceeded(5, panel.target))
        assertEquals(emptyList<Pair<EntityTelemetryTarget, Set<String>>>(), panel.replayed)
    }

    @Test fun replayedReadsGoBackBoundToTheSyncedTargetUnderTheLockThatCheckedIt() = runTest {
        val panel = Panel(this)
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(1))
        assertEquals(listOf(panel.target to setOf("calendar.computed")), panel.replayed)
        assertTrue(panel.replayHeldTheLock)
    }

    @Test fun aLateReportFromAnotherScopeOfTheSameGenerationArmsNothing() = runTest {
        val panel = Panel(this)
        val oldScope = panel.target
        panel.path = "/dashboard-b"
        panel.lookup.onUnknownReads(setOf("calendar.old_scope"), oldScope)
        advanceTimeBy(HOUR); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
    }

    @Test fun aOnceReadSurvivesTheFirstUuidAdoptionOfTheSameHomeAssistant() = runTest {
        val panel = Panel(this)
        val atLaunch = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        // The lookup's sync authenticates, adopts the same HA's UUID (re-keying the lookup in the same
        // step, as the manager does) and commits under the stable key.
        panel.instance = "stable-key"
        panel.lookup.rekey(atLaunch, panel.target)
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(1, panel.target))
        assertEquals(listOf(panel.target to setOf("calendar.computed")), panel.replayed)
    }

    @Test fun anAdoptionDoesNotCarryReadsAcrossATargetThatChangedAfterIt() = runTest {
        val panel = Panel(this)
        val atLaunch = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        panel.instance = "stable-key"
        val adopted = panel.target
        panel.lookup.rekey(atLaunch, adopted)
        panel.generation++
        assertEquals(emptySet<String>(), panel.syncSucceeded(1, adopted))
        assertEquals(emptyList<Pair<EntityTelemetryTarget, Set<String>>>(), panel.replayed)
    }

    @Test fun aWaitArmedBeforeAnotherSyncAdoptsTheUuidStillStartsItsSync() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        panel.syncSucceeded(0, panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(1))
    }

    @Test fun aReportUnderTheNewKeyDuringTheAdoptingSyncKeepsTheOnceRead() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        // Mid-scan the sync adopts the UUID: the key is published and the lookup re-keyed in one step.
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        panel.lookup.onUnknownReads(setOf("sensor.other_card"), panel.target)
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(1, panel.target))
    }

    @Test fun aWaitThatEndsAfterAnAdoptionAndBeforeTheSyncFinishesKeepsTheOnceRead() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.launches = 1 // a scan is already running; it will adopt the UUID
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        advanceTimeBy(DEBOUNCE / 2); runCurrent()
        assertEquals("the re-keyed wait still requests its sync", listOf(DEBOUNCE), panel.syncsAt)
        assertEquals("the running scan began before these reads", emptySet<String>(), panel.syncSucceeded(1, panel.target))
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(2))
    }

    @Test fun aRekeyThatIsNotAnInPlaceAdoptionIsRefused() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        panel.path = "/dashboard-b"
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        assertEquals(emptySet<String>(), panel.syncSucceeded(1, panel.target))
        assertEquals(emptyList<Pair<EntityTelemetryTarget, Set<String>>>(), panel.replayed)
    }

    @Test fun aRekeyAcrossANewGenerationIsRefused() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.computed"), panel.target)
        advanceTimeBy(DEBOUNCE); runCurrent()
        panel.generation++
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        assertEquals(emptySet<String>(), panel.syncSucceeded(1, panel.target))
    }

    @Test fun aReadQueuedUnderTheOldKeyAndFlushedAfterTheAdoptionStillStartsItsLookup() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        // Another sync adopts the UUID while the renderer's batch, admitted under the origin key, waits to flush.
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        panel.lookup.onUnknownReads(setOf("calendar.computed"), legacy)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals(setOf("calendar.computed"), panel.syncSucceeded(1))
        assertEquals(listOf(panel.target to setOf("calendar.computed")), panel.replayed)
    }

    @Test fun aReadQueuedUnderTheOldKeyIsRefusedOnceTheTargetReallyChanged() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.instance = "stable-key"
        panel.lookup.rekey(legacy, panel.target)
        panel.generation++
        panel.lookup.onUnknownReads(setOf("calendar.computed"), legacy)
        advanceTimeBy(HOUR); runCurrent()
        assertEquals(emptyList<Long>(), panel.syncsAt)
    }

    @Test fun verificationDuringDebounceKeepsTheTimerAndBothKindsOfRead() = runTest {
        val panel = Panel(this)
        val legacy = panel.target
        panel.lookup.onUnknownReads(setOf("calendar.first"), legacy)
        panel.instance = "verified"
        panel.lookup.rekey(legacy, panel.target)
        panel.lookup.onUnknownReads(setOf("calendar.second"), panel.target)
        // A batch admitted under the origin key before verification is flushed during the same wait.
        panel.lookup.onUnknownReads(setOf("calendar.delayed"), legacy)
        advanceTimeBy(DEBOUNCE); runCurrent()
        assertEquals(listOf(DEBOUNCE), panel.syncsAt)
        assertEquals(setOf("calendar.first", "calendar.second", "calendar.delayed"), panel.syncSucceeded(1))
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
