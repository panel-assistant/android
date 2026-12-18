package io.panelassistant.android.dashboard

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
        assertNull(policy.admit(setOf("calendar.gone"), HOUR - 1))
        assertEquals(DEBOUNCE, policy.admit(setOf("calendar.gone"), HOUR))
    }

    @Test fun syncsStartedByUnknownReadsStayTheSpacingApart() {
        val policy = refresh()
        policy.admit(setOf("calendar.one"), 0)
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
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
        policy.started(DEBOUNCE, TARGET, launchesBefore = 4)
        assertEquals("a sync already running when the reads arrived is not theirs", emptySet<String>(), policy.replayAfter(4, TARGET) { it == TARGET })
        assertEquals(setOf("calendar.computed"), policy.replayAfter(5, TARGET) { it == TARGET })
        assertEquals("each id is replayed once", emptySet<String>(), policy.replayAfter(6, TARGET) { it == TARGET })
    }

    @Test fun readsArmedForAnEarlierTargetAreNeverReplayed() {
        val policy = refresh()
        policy.admit(setOf("calendar.old_target"), 0)
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
        val next = TARGET.copy(generation = TARGET.generation + 1)
        assertEquals(emptySet<String>(), policy.replayAfter(1, next) { it == next })
        assertEquals(emptySet<String>(), policy.replayAfter(2, TARGET) { it == TARGET })
    }

    @Test fun aScopeSwitchWithinOneGenerationDropsTheOldDashboardsReads() {
        val policy = refresh()
        val switched = TARGET.copy(path = "/other-dashboard")
        policy.admit(setOf("calendar.old_scope"), 0)
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
        assertEquals("the old scope's own sync finishing after the switch replays nothing",
            emptySet<String>(), policy.replayAfter(1, TARGET) { it == switched })
        assertEquals(emptySet<String>(), policy.replayAfter(2, TARGET) { it == TARGET })
    }

    @Test fun aSyncOfAnotherTargetNeitherReplaysNorDropsTheCurrentTargetsReads() {
        val policy = refresh()
        val stale = TARGET.copy(generation = TARGET.generation - 1)
        policy.admit(setOf("calendar.current"), 0)
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
        assertEquals(emptySet<String>(), policy.replayAfter(1, stale) { it == TARGET })
        assertEquals(setOf("calendar.current"), policy.replayAfter(2, TARGET) { it == TARGET })
    }

    @Test fun forgettingDropsWaitingAndArmedReads() {
        val policy = refresh()
        policy.admit(setOf("calendar.armed"), 0)
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
        policy.admit(setOf("calendar.waiting"), DEBOUNCE + 1)
        policy.forget()
        policy.started(DEBOUNCE + SPACING, TARGET, launchesBefore = 1)
        assertEquals(emptySet<String>(), policy.replayAfter(2, TARGET) { it == TARGET })
    }

    @Test fun aSyncThatAdoptedTheSameHomeAssistantsUuidKeepsItsReadsUnderTheNewKey() {
        val policy = refresh()
        val adopted = TARGET.copy(instance = "stable-key")
        val other = TARGET.copy(path = "/other-dashboard")
        policy.admit(setOf("calendar.computed"), 0)
        policy.started(DEBOUNCE, TARGET, launchesBefore = 0)
        policy.admit(setOf("calendar.elsewhere"), DEBOUNCE + SPACING)
        policy.started(DEBOUNCE + SPACING, other, launchesBefore = 0)
        policy.rekey(TARGET, adopted)
        assertEquals(setOf("calendar.computed"), policy.replayAfter(1, adopted) { it == adopted || it == other })
        assertEquals("another target's reads were not re-keyed", setOf("calendar.elsewhere"),
            policy.replayAfter(1, other) { it == other })
    }

    @Test fun aVerifiedMetricBeforeDrainKeepsTheOneShotRendererMiss() = runTest {
        val policy = refresh()
        val stable = TARGET.copy(instance = "verified")
        val buffer = EntityTelemetryAccumulator(8)
        val missing = EntityLearningProtocol.parseAccessBatch("""{"missing":["calendar.mealie"]}""")
        val metrics = EntityLearningProtocol.parseMetricEnvelope("""{"sensor.room":[3,120]}""").metrics
        val votes = mutableSetOf<String>()
        val pipeline = EntityTelemetryPipeline(
            scope = this,
            accumulator = buffer,
            hasPending = { it.size() > 0 },
            dispatcher = StandardTestDispatcher(testScheduler),
            drain = {
                val batch = checkNotNull(buffer.drain())
                assertEquals(stable, batch.target)
                assertEquals(metrics, batch.metrics)
                assertEquals(DEBOUNCE, policy.admit(batch.missing, 0))
                policy.started(DEBOUNCE, stable, launchesBefore = 0)
                votes += policy.replayAfter(1, stable) { it == stable }
            },
        )
        fun send(block: (EntityTelemetryAccumulator) -> EntityTelemetryAdmission) =
            pipeline.admit({ assertEquals(0L, block(it).dropped) }, { error("closed") })
        send { it.admit(TARGET, missing.first, missing.second, emptyMap()) }
        buffer.rekey(TARGET, stable)
        send { it.admit(stable, emptyMap(), emptySet(), metrics) }
        // A producer that captured the URL before verification can arrive last.
        send { it.admit(TARGET, mapOf("light.lamp" to 1L), emptySet(), emptyMap()) }
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("calendar.mealie"), votes)
        for (other in listOf(stable.copy(path = "/other"), stable.copy(generation = 6), stable.copy(instance = "other"))) {
            buffer.admit(TARGET, missing.first, missing.second, emptyMap())
            assertEquals(1L, buffer.admit(other, emptyMap(), emptySet(), metrics).dropped)
            assertTrue(checkNotNull(buffer.drain()).missing.isEmpty())
        }
    }

    private companion object {
        val TARGET = EntityTelemetryTarget(generation = 7L, instance = "instance-a", path = "/dashboard-a")
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
