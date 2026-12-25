package io.panelassistant.android.control

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.HistoricalCatalogFixture
import io.panelassistant.android.dashboard.ambientHistory
import io.panelassistant.android.dashboard.recordAmbientHistory
import io.panelassistant.android.dashboard.use
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: an ambient flush or seed never deletes a stored minute only because it is ahead of the wall
 * clock, and the history the controller reads stops at the current minute. A clock that is behind cannot
 * tell real history from rows a fast clock wrote; seven-day retention and the row limit still apply.
 *
 * Every row drives the real [AmbientHistoryRuntime] over the real catalogue, with only the wall clock
 * injected, through the two unattended writers: the five-minute flush of live samples (here forced by
 * closing the runtime, which flushes the same way) and the seed of a newly selected HA source.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class AmbientHistoryAcrossWrongClockTest {
    private val context = HistoricalCatalogFixture.isolatedContext(
        ApplicationProvider.getApplicationContext<android.content.Context>(), "ambient-wrong-clock",
    )
    private val now = System.currentTimeMillis() / AMBIENT_MINUTE_MS * AMBIENT_MINUTE_MS
    private val nowMinute = now / AMBIENT_MINUTE_MS

    private enum class Writer { FLUSH, SEED }

    @Before fun cleanBefore() { context.deleteDatabase(EntityCatalogStore.DATABASE_NAME) }
    @After fun cleanAfter() { context.deleteDatabase(EntityCatalogStore.DATABASE_NAME) }

    @Test fun aWriteUnderAClockBehindStoredHistoryKeepsEveryPartition() {
        val rows = listOf(
            "starts on an old date, flushes" to (-30L * DAY_MS to Writer.FLUSH),
            "steps back two days, flushes" to (-2L * DAY_MS to Writer.FLUSH),
            "starts on an old date, seeds" to (-30L * DAY_MS to Writer.SEED),
            "steps back two days, seeds" to (-2L * DAY_MS to Writer.SEED),
        )
        val lost = rows.map { (name, row) ->
            val (offset, writer) = row
            cleanBefore()
            val original = populate()
            val wrong = now + offset
            runtime({ wrong }).also { runtime ->
                when (writer) {
                    Writer.FLUSH -> {
                        runtime.configure(CONTEXT, PANEL)
                        runtime.record(wrong, 40.0, 1_000L, baselineEligible = true)
                    }
                    Writer.SEED -> {
                        runtime.configure(CONTEXT, HA)
                        runtime.seed(listOf(aggregate(CONTEXT, HA, wrong / AMBIENT_MINUTE_MS)), CONTEXT, HA)
                    }
                }
                assertTrue("$name: the runtime did not finish its write", runtime.closeAndJoin(10_000L))
            }
            // The written minute proves the writer ran, so the kept history is not a write that never happened.
            val written = wrong / AMBIENT_MINUTE_MS in stored(CONTEXT to if (writer == Writer.FLUSH) PANEL else HA)
            Triple(name, original.count { (partition, minutes) -> !stored(partition).containsAll(minutes) }, written)
        }
        assertEquals(rows.map { Triple(it.first, 0, true) }, lost)
    }

    @Test fun rowsAFastClockWroteStayHiddenAfterTheClockIsCorrected() {
        val original = populate()
        val ahead = now + DAY_MS
        runtime({ ahead }).also { runtime ->
            runtime.configure(CONTEXT, PANEL)
            runtime.record(ahead, 900.0, 1_000L, baselineEligible = true)
            assertTrue(runtime.closeAndJoin(10_000L))
        }
        assertTrue("the fast clock's row was not written", ahead / AMBIENT_MINUTE_MS in stored(CONTEXT to PANEL))

        val read = runtime({ now }).let { runtime ->
            runtime.configure(CONTEXT, PANEL)
            assertTrue(runtime.closeAndJoin(10_000L))
            runtime.history().map { it.key.minute }
        }
        assertEquals(emptyList<Long>(), read.filter { it > nowMinute })
        assertEquals(original.getValue(CONTEXT to PANEL).sorted(), read)
    }

    /**
     * One live runtime, as the controller holds it, while its wall clock moves under it: the history it hands
     * the controller and the chart never shows a minute ahead of the clock, and a start on an old date gets the
     * week back once the clock recovers, without waiting for a write.
     */
    @Test fun aLiveRuntimeFollowsTheClockInBothDirections() {
        val outcomes = listOf("starts on an old date, recovers", "steps back two days", "a fast clock is corrected").map { name ->
            cleanBefore()
            val original = populate().getValue(CONTEXT to PANEL).sorted()
            val clock = java.util.concurrent.atomic.AtomicLong(now)
            val (from, marker) = when (name) {
                "starts on an old date, recovers" -> {
                    // A minute the old date can read, so the test knows the runtime's first read happened then.
                    val old = (now - 30L * DAY_MS) / AMBIENT_MINUTE_MS - 1L
                    insert(CONTEXT, PANEL, old)
                    now - 30L * DAY_MS to old
                }
                "a fast clock is corrected" -> {
                    val ahead = now + DAY_MS
                    runtime({ ahead }).also { runtime ->
                        runtime.configure(CONTEXT, PANEL)
                        runtime.record(ahead, 900.0, 1_000L, baselineEligible = true)
                        assertTrue(runtime.closeAndJoin(10_000L))
                    }
                    ahead to ahead / AMBIENT_MINUTE_MS
                }
                else -> now to original.last()
            }
            clock.set(from)
            val live = runtime(clock::get)
            try {
                live.configure(CONTEXT, PANEL)
                awaitHistory(live) { marker in it }
                val to = if (name == "steps back two days") now - 2L * DAY_MS else now
                clock.set(to)
                val toMinute = to / AMBIENT_MINUTE_MS
                val atOnce = live.history().map { it.key.minute }
                val settled = awaitHistory(live) { minutes -> minutes == original.filter { it <= toMinute } }
                Triple(name, atOnce.none { it > toMinute }, settled == original.filter { it <= toMinute })
            } finally { live.closeAndJoin(10_000L) }
        }
        assertEquals(outcomes.map { Triple(it.first, true, true) }, outcomes)
    }

    /** Control: a write at the right time still removes a minute older than the seven-day window. */
    @Test fun aWriteAtTheRightTimeStillExpiresMinutesOlderThanSevenDays() {
        val original = populate()
        val expired = nowMinute - AMBIENT_RETENTION_MINUTES - 60L
        insert(CONTEXT, PANEL, expired)
        assertTrue(expired in stored(CONTEXT to PANEL))
        runtime({ now }).also { runtime ->
            runtime.configure(CONTEXT, PANEL)
            runtime.record(now, 40.0, 1_000L, baselineEligible = true)
            assertTrue(runtime.closeAndJoin(10_000L))
        }
        val panel = stored(CONTEXT to PANEL)
        assertTrue("an expired minute survived", expired !in panel)
        assertTrue(panel.containsAll(original.getValue(CONTEXT to PANEL)))
    }

    /** A row the window filters would refuse, written straight to the catalogue. */
    private fun insert(contextId: String, sourceId: String, minute: Long) = EntityCatalogStore(context).use { store ->
        store.writableDatabase.execSQL(
            "INSERT INTO ambient_lux_minute(context_id,source_id,minute,min_lux,max_lux,last_lux) VALUES(?,?,?,1,1,1)",
            arrayOf<Any?>(contextId, sourceId, minute),
        )
    }

    /** Polls the runtime's history until [settled] holds, for up to ten seconds, and returns its minutes. */
    private fun awaitHistory(runtime: AmbientHistoryRuntime, settled: (List<Long>) -> Boolean): List<Long> {
        val deadline = android.os.SystemClock.uptimeMillis() + 10_000L
        var minutes = runtime.history().map { it.key.minute }
        while (!settled(minutes) && android.os.SystemClock.uptimeMillis() < deadline) {
            android.os.SystemClock.sleep(50L)
            minutes = runtime.history().map { it.key.minute }
        }
        return minutes
    }

    /** The runtime owns and closes its store, as the controller's does. The reset times stay out of the
     * process-wide app state, which would otherwise open this suite's catalogue for every later suite. */
    private fun runtime(clock: () -> Long) = AmbientHistoryRuntime(
        context, clock, EntityCatalogStore(context),
        resetMinutes = lazy { context.getSharedPreferences("ambient-wrong-clock", android.content.Context.MODE_PRIVATE) },
    )

    /** Hourly minutes over the last three days, written at the right time, in an active panel
     * partition, an active HA partition and an inactive location's panel partition. */
    private fun populate(): Map<Pair<String, String>, List<Long>> {
        val minutes = (0L until 72L).map { nowMinute - 1L - it * 60L }
        val partitions = listOf(CONTEXT to PANEL, CONTEXT to HA, INACTIVE to PANEL)
        EntityCatalogStore(context).use { store ->
            store.recordAmbientHistory(
                partitions.flatMap { (contextId, sourceId) -> minutes.map { aggregate(contextId, sourceId, it) } },
                now,
                activeContextId = CONTEXT,
                activeSourceId = PANEL,
            )
        }
        return partitions.associateWith { partition ->
            minutes.also { assertTrue("$partition was not written", stored(partition).containsAll(it)) }
        }
    }

    private fun stored(partition: Pair<String, String>): Set<Long> = EntityCatalogStore(context).use { store ->
        store.ambientHistory(partition.first, partition.second, 0L).map { it.key.minute }.toSet()
    }

    private fun aggregate(contextId: String, sourceId: String, minute: Long) =
        AmbientMinuteAggregate(AmbientHistoryKey(contextId, sourceId, minute)).also {
            it.add(25.0, 30_000L, baselineEligible = true)
        }

    private companion object {
        const val DAY_MS = 24L * 60L * 60_000L
        const val CONTEXT = "home"
        const val INACTIVE = "old-location"
        const val PANEL = "panel"
        const val HA = "ha:sensor.hall_lux"
    }
}
