package io.panelassistant.android.dashboard

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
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

    @Test fun firstVerifiedUuidKeepsTheReadThatStartedDiscovery() {
        val policy = refresh()
        val ids = setOf("calendar.mealie")
        val stable = target.copy(instance = "verified")
        policy.admit(target, target, ids, 0)
        assertTrue(policy.start(target, target, DEBOUNCE))
        assertTrue(policy.confirmed(stable, ids, DEBOUNCE).isEmpty())
        policy.adopt(target, stable.instance)
        assertTrue(policy.confirmed(stable.copy(generation = 6), ids, DEBOUNCE).isEmpty())
        assertTrue(policy.confirmed(stable.copy(instance = "another"), ids, DEBOUNCE).isEmpty())
        assertEquals(mapOf("calendar.mealie" to 1L), policy.confirmed(stable, ids, DEBOUNCE))
    }

    @Test fun verificationDuringDebounceKeepsTheTimerAndBothKindsOfRead() {
        val policy = refresh()
        val stable = target.copy(instance = "verified")
        assertEquals(DEBOUNCE, policy.admit(target, target, setOf("calendar.first"), 0))
        policy.adopt(target, stable.instance)
        assertNull(policy.admit(stable, stable, setOf("calendar.second"), 1))
        assertNull(policy.admit(target, stable, setOf("calendar.delayed"), 2))
        assertFalse(policy.start(target, stable.copy(path = "/other"), DEBOUNCE))
        assertTrue(policy.start(target, stable, DEBOUNCE))
        val ids = setOf("calendar.first", "calendar.second", "calendar.delayed")
        assertEquals(ids, policy.confirmed(stable, ids, DEBOUNCE).keys)
    }

    @Test fun discoveryUsesOneElapsedClockForSpacingRechecksAndScanOrder() {
        var elapsed = 100L
        val policy = UnknownEntityReadRefresh(HOUR, SPACING, DEBOUNCE, 8) { elapsed }
        val first = setOf("calendar.first")
        val second = setOf("calendar.second")
        policy.admit(target, target, first)
        elapsed += DEBOUNCE
        assertTrue(policy.start(target, target))
        val beforeSecond = policy.elapsedMs()
        elapsed += 1_000
        assertEquals(SPACING - 1_000, policy.admit(target, target, second))
        policy.confirmed(target, emptySet(), beforeSecond)
        elapsed += SPACING - 1_000
        assertTrue(policy.start(target, target))
        assertEquals(second, policy.confirmed(target, second, policy.elapsedMs()).keys)
        elapsed = 100 + HOUR
        assertEquals(DEBOUNCE, policy.admit(target, target, first))
    }

    @Test fun aVerifiedMetricBeforeDrainKeepsTheOneShotRendererMiss() = runTest {
        val policy = refresh()
        val stable = target.copy(instance = "verified")
        val buffer = EntityTelemetryAccumulator(8, policy::canonical)
        val missing = EntityLearningProtocol.parseAccessBatch("""{"missing":["calendar.mealie"]}""")
        val metrics = EntityLearningProtocol.parseMetricEnvelope("""{"sensor.room":[3,120]}""").metrics
        val votes = mutableMapOf<String, Long>()
        val pipeline = EntityTelemetryPipeline(
            scope = this,
            accumulator = buffer,
            hasPending = { it.size() > 0 },
            dispatcher = StandardTestDispatcher(testScheduler),
            drain = {
                val batch = checkNotNull(buffer.drain())
                assertEquals(stable, batch.target)
                assertEquals(metrics, batch.metrics)
                assertEquals(DEBOUNCE, policy.admit(batch.target, stable, batch.missing, 0))
                assertTrue(policy.start(batch.target, stable, DEBOUNCE))
                votes.putAll(policy.confirmed(stable, setOf("calendar.mealie"), DEBOUNCE))
            },
        )
        fun send(block: (EntityTelemetryAccumulator) -> EntityTelemetryAdmission) =
            pipeline.admit({ assertEquals(0L, block(it).dropped) }, { error("closed") })
        send { it.admit(target, missing.first, missing.second, emptyMap()) }
        policy.adopt(target, stable.instance)
        send { it.admit(stable, emptyMap(), emptySet(), metrics) }
        // A producer that captured the URL before verification can arrive last.
        send { it.admit(target, mapOf("light.lamp" to 1L), emptySet(), emptyMap()) }
        testScheduler.advanceUntilIdle()
        assertEquals(mapOf("calendar.mealie" to 1L), votes)
        for (other in listOf(stable.copy(path = "/other"), stable.copy(generation = 6), stable.copy(instance = "other"))) {
            buffer.admit(target, missing.first, missing.second, emptyMap())
            assertEquals(1L, buffer.admit(other, emptyMap(), emptySet(), metrics).dropped)
            assertTrue(checkNotNull(buffer.drain()).missing.isEmpty())
        }
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SPACING = 300_000L
        const val DEBOUNCE = 20_000L
    }
}
