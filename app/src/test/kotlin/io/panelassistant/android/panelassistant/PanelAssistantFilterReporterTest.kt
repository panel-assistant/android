package io.panelassistant.android.panelassistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelAssistantFilterReporterTest {
    @Test fun aDayResetCannotRepeatAlreadyAcknowledgedLoss() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a"), dropped = 7)
        val old = h.next()
        h.reporter.resetDay()
        h.ack(old)
        val next = h.next(now = 10_000)
        assertEquals(setOf("sensor.a"), ids(next, "read"))
        assertEquals(0L, next.getLong("dropped"))
    }

    @Test fun reportsObservedEvidenceWithItsEmbodiedFilterAndNeverClaimsCompletion() {
        val h = Harness()
        val applied = PanelAssistantFilterReporter.Applied(
            hash = "0123456789abcdef", count = 2, authority = "panel", stream = "held",
            pending = "fedcba9876543210",
        )
        val load = h.load("demo-board", "heating", applied)
        assertTrue(h.reporter.record(load, listOf("sensor.a", "sensor.a"), listOf("light.b"), 3))
        val report = h.next(now = 100)
        assertEquals("panel_assistant/filter_report", report.getString("type"))
        assertEquals(TOKEN, report.getString("session"))
        assertEquals("demo-board", report.getString("dashboard"))
        assertEquals("heating", report.getString("view"))
        assertEquals(setOf("sensor.a"), ids(report, "read"))
        assertEquals(setOf("light.b"), ids(report, "missing"))
        assertEquals(3L, report.getLong("dropped"))
        assertFalse(report.getBoolean("complete"))
        assertEquals("held", report.getJSONObject("applied").getString("stream"))
        assertEquals("0123456789abcdef", report.getJSONObject("applied").getString("hash"))
        assertEquals("fedcba9876543210", report.getJSONObject("applied").getString("pending"))
        listOf("context", "loaded_source", "lifecycle").forEach { assertFalse(it, report.has(it)) }
    }

    @Test fun retiringTheCurrentLoadFencesCallbacksWhileOutstandingAndPendingEvidenceDrainInTheirOriginalScope() {
        val h = Harness()
        val load = h.load("demo-board", "original-view")
        h.reporter.record(load, listOf("sensor.submitted"))
        val submitted = h.next(now = 0)
        h.reporter.record(load, listOf("sensor.pending"))
        assertTrue(h.reporter.retireObservedLoad(load))
        assertFalse(h.reporter.record(load, listOf("sensor.late")))
        assertNull("retirement does not release the outstanding request", h.reporter.next(80, 1))
        h.ack(submitted)
        val retained = h.next(now = 10_000)
        assertEquals("demo-board", retained.getString("dashboard"))
        assertEquals("original-view", retained.getString("view"))
        assertEquals(setOf("sensor.pending"), ids(retained, "read"))
        assertTrue(ids(retained, "missing").isEmpty())
        h.ack(retained)
        assertNull(h.reporter.next(81, 20_000))
        assertEquals(0, h.reporter.snapshot().trackedIds)
        assertFalse(h.reporter.retireObservedLoad(load))
    }

    @Test fun retiringAStaleLoadCannotFenceItsSuccessor() {
        val h = Harness()
        val old = h.load("old-board", "old")
        assertTrue(h.reporter.retireObservedLoad(old))
        val current = h.load("new-board", "new")
        assertFalse(h.reporter.retireObservedLoad(old))
        assertTrue(h.reporter.record(current, listOf("sensor.current")))
        val seen = mutableSetOf<String>()
        for (index in 0..2) {
            val raw = h.reporter.next(index.toLong() + 1, index * 10_000L) ?: continue
            val frame = JSONObject(raw)
            if (frame.getString("dashboard") == "new-board") seen.addAll(ids(frame, "read"))
            h.ack(frame)
        }
        assertEquals(setOf("sensor.current"), seen)
        assertTrue(h.reporter.retireObservedLoad(current))
    }

    @Test fun retirementOfADrainedLoadCreatesNoSyntheticObservationScopeOrStatus() {
        val h = Harness()
        val load = h.load()
        h.ack(h.next())
        assertTrue(h.reporter.retireObservedLoad(load))
        assertFalse(h.reporter.retireObservedLoad(load))
        assertNull(h.reporter.next(80, 0))
        assertFalse(h.reporter.record(load, listOf("sensor.late")))
        assertNull(h.reporter.next(81, 10_000))
        assertTrue("retiring a page does not close the native session", h.reporter.snapshot().active)
        assertEquals(0, h.reporter.snapshot().trackedIds)
        val successor = h.load()
        assertTrue(h.reporter.record(successor, listOf("sensor.fresh")))
        assertEquals(setOf("sensor.fresh"), ids(h.next(now = 10_000), "read"))
    }

    @Test fun closedReporterHasNoPublishableLoadAndOnlyGrantedSessionCanOpenIt() {
        val reporter = PanelAssistantFilterReporter()
        assertNull(reporter.beginObservedLoad("lovelace", "", PanelAssistantFilterReporter.Applied()))
        assertNull(reporter.next(1, 0))
        reporter.open(TOKEN)
        val load = requireNotNull(reporter.beginObservedLoad("lovelace", "", PanelAssistantFilterReporter.Applied()))
        reporter.close()
        assertFalse(reporter.record(load, listOf("sensor.a")))
        assertNull(reporter.next(2, 0))
        assertFalse(reporter.snapshot().active)
    }

    @Test fun invalidRoutesAreNotReportedAndEntityIdsFollowThePanelWireRule() {
        val h = Harness()
        listOf("", "Uppercase", "with/path", "a".repeat(65)).forEach {
            assertNull(it, h.reporter.beginObservedLoad(it, "", PanelAssistantFilterReporter.Applied()))
        }
        assertNull(h.reporter.beginObservedLoad("lovelace", "v".repeat(256), PanelAssistantFilterReporter.Applied()))
        val valid = "sensor." + "a".repeat(248)
        val load = h.load()
        h.reporter.record(load, listOf(valid, "sensor.a", "Sensor.a", "no_domain", "sensor.a.b", valid + "a"))
        assertEquals(setOf(valid, "sensor.a"), ids(h.next(), "read"))
    }

    @Test fun successfulAggregateZeroAcknowledgesEverySubmittedIdInSeparatePresentAndMissingScopes() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a"))
        h.ack(h.next(), accepted = 0)
        h.reporter.record(load, listOf("sensor.a"), listOf("sensor.a"))
        val missing = h.next(now = 1)
        assertTrue(ids(missing, "read").isEmpty())
        assertEquals(setOf("sensor.a"), ids(missing, "missing"))
        h.ack(missing, accepted = 0)
        h.reporter.record(load, emptyList(), listOf("sensor.a"))
        assertNull("an acknowledged miss cannot create another urgent report", h.reporter.next(90, 2))
        val activity = h.next(now = 10_000)
        assertTrue(ids(activity, "read").isEmpty())
        assertTrue(ids(activity, "missing").isEmpty())
    }

    @Test fun ordinaryCadenceAndNewMissingUrgencyShareOneOutstandingRequest() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a"))
        val first = h.next(now = 0)
        h.reporter.record(load, listOf("sensor.b"), listOf("sensor.missing"))
        assertNull(h.reporter.next(80, 1))
        h.ack(first)
        val urgent = h.next(now = 1)
        assertEquals(setOf("sensor.missing"), ids(urgent, "missing"))
        assertTrue("urgent misses cannot accelerate ordinary present reads", ids(urgent, "read").isEmpty())
        h.ack(urgent)
        h.reporter.record(load, emptyList(), listOf("sensor.missing"))
        assertNull("a repeated acknowledged miss does not bypass cadence", h.reporter.next(81, 2))
        assertNull(h.reporter.next(82, 9_999))
        assertNotNull(h.reporter.next(83, 10_000))
    }

    @Test fun aDueOrdinaryReportWithANovelMissStillStartsTheNextOrdinaryInterval() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a"))
        h.ack(h.next(now = 0))
        h.reporter.record(load, listOf("sensor.b"), listOf("sensor.missing"))
        val mixed = h.next(now = 10_000)
        assertEquals(setOf("sensor.b"), ids(mixed, "read"))
        assertEquals(setOf("sensor.missing"), ids(mixed, "missing"))
        h.ack(mixed)
        h.reporter.record(load, listOf("sensor.c"))
        assertNull(h.reporter.next(80, 10_001))
        assertNull(h.reporter.next(81, 19_999))
        assertEquals(setOf("sensor.c"), ids(h.next(now = 20_000), "read"))
    }

    @Test fun duplicateInFlightMissingDoesNotQueueAnotherUrgentFrame() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, emptyList(), listOf("sensor.missing"))
        val first = h.next(now = 0)
        h.reporter.record(load, emptyList(), listOf("sensor.missing", "sensor.missing"))
        h.ack(first)
        assertNull(h.reporter.next(90, 1))
        val activity = h.next(now = 10_000)
        assertTrue(ids(activity, "missing").isEmpty())
    }

    @Test fun newLoadCanPublishPureStatusBeforeCadenceWithoutSmugglingItsEvidence() {
        val h = Harness()
        h.reporter.record(h.load(), listOf("sensor.old"))
        h.ack(h.next(now = 0))
        val load = h.load("kitchen", "new-view")
        h.reporter.record(load, listOf("sensor.new"), dropped = 4)
        val status = h.next(now = 1)
        assertEquals("kitchen", status.getString("dashboard"))
        assertTrue(ids(status, "read").isEmpty())
        assertTrue(ids(status, "missing").isEmpty())
        assertEquals(0L, status.getLong("dropped"))
        h.ack(status)
        assertNull(h.reporter.next(80, 9_999))
        val evidence = h.next(now = 10_000)
        assertEquals(setOf("sensor.new"), ids(evidence, "read"))
        assertEquals(4L, evidence.getLong("dropped"))
    }

    @Test fun retiringAHandlePreservesOldPendingEvidenceAndDoesNotSuppressTheNewLoad() {
        val h = Harness()
        val old = h.load("office", "same")
        h.reporter.record(old, listOf("sensor.shared"))
        val current = h.load("kitchen", "same")
        assertFalse(h.reporter.record(old, listOf("sensor.late")))
        h.reporter.record(current, listOf("sensor.shared"))
        val observed = mutableMapOf<String, MutableSet<String>>()
        for (index in 0..4) {
            val raw = h.reporter.next(100L + index, index * 10_000L) ?: continue
            val frame = JSONObject(raw)
            observed.getOrPut(frame.getString("dashboard")) { mutableSetOf() }.addAll(ids(frame, "read"))
            h.ack(frame)
        }
        assertEquals(setOf("sensor.shared"), observed["office"])
        assertEquals(setOf("sensor.shared"), observed["kitchen"])
    }

    @Test fun aFreshObservedLoadOfTheSameRouteStartsANewDifferenceScope() {
        val h = Harness()
        h.reporter.record(h.load(), listOf("sensor.same"), listOf("sensor.absent"))
        h.ack(h.next())
        h.reporter.record(h.load(), listOf("sensor.same"), listOf("sensor.absent"))
        val next = h.next(now = 10_000)
        assertEquals(setOf("sensor.same"), ids(next, "read"))
        assertEquals(setOf("sensor.absent"), ids(next, "missing"))
    }

    @Test fun aRepeatedPresentReadAfterSubmissionRemainsActivityAfterTheOldBatchIsAcknowledged() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.same"))
        val old = h.next()
        h.reporter.record(load, listOf("sensor.same"))
        h.ack(old)
        assertNull(h.reporter.next(80, 9_999))
        val later = h.next(now = 10_000)
        assertTrue(ids(later, "read").isEmpty())
        assertTrue(ids(later, "missing").isEmpty())
        assertEquals(0L, later.getLong("dropped"))
    }

    @Test fun anOldBatchAcknowledgementCannotRetireLaterLoss() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.same"))
        val old = h.next()
        h.reporter.record(load, emptyList(), dropped = 7)
        h.ack(old)
        val later = h.next(now = 10_000)
        assertTrue(ids(later, "read").isEmpty())
        assertEquals(7L, later.getLong("dropped"))
    }

    @Test fun resettingTheDayDuringFlightPreventsItsOldAcknowledgementSuppressingNewObservations() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.same"), listOf("sensor.absent"))
        val old = h.next()
        h.reporter.resetDay()
        assertTrue(h.reporter.record(load, listOf("sensor.same"), listOf("sensor.absent")))
        assertNull(h.reporter.next(70, 1))
        h.ack(old)
        val current = h.next(now = 10_000)
        assertEquals(setOf("sensor.same"), ids(current, "read"))
        assertEquals(setOf("sensor.absent"), ids(current, "missing"))
    }

    @Test fun aDailyResetWithoutNewReadsDoesNotReplayAlreadyAcknowledgedEvidence() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a"), listOf("sensor.missing"))
        h.ack(h.next())
        h.reporter.resetDay()
        assertNull("resetting suppression does not invent fresh observations", h.reporter.next(80, 10_000))
        h.reporter.record(load, listOf("sensor.a"), listOf("sensor.missing"))
        val fresh = h.next(now = 10_000)
        assertEquals(setOf("sensor.a"), ids(fresh, "read"))
        assertEquals(setOf("sensor.missing"), ids(fresh, "missing"))
    }

    @Test fun aLoadRefusedForCapacityStillRetiresTheOldObservationCallback() {
        val h = Harness(PanelAssistantFilterReporter.Limits(maxLoads = 1))
        val old = h.load("old-board", "old")
        h.reporter.record(old, listOf("sensor.pending"))
        assertNull(h.reporter.beginObservedLoad("new-board", "new", PanelAssistantFilterReporter.Applied()))
        assertFalse(h.reporter.record(old, listOf("sensor.stale")))
        val retained = h.next()
        assertEquals("old-board", retained.getString("dashboard"))
        assertEquals(setOf("sensor.pending"), ids(retained, "read"))
    }

    @Test fun drainingAnOlderLoadRestoresTheCurrentLoadsPureStatus() {
        val h = Harness()
        val old = h.load("old-board", "old")
        h.reporter.record(old, listOf("sensor.initial"))
        h.ack(h.next(now = 0))
        h.reporter.record(old, listOf("sensor.pending"))
        val current = h.load("new-board", "new")
        h.reporter.record(current, emptyList(), listOf("sensor.missing"))
        val urgent = h.next(now = 2)
        assertEquals("new-board", urgent.getString("dashboard"))
        assertEquals(setOf("sensor.missing"), ids(urgent, "missing"))
        h.ack(urgent)
        val drain = h.next(now = 10_000)
        assertEquals("old-board", drain.getString("dashboard"))
        assertEquals(setOf("sensor.pending"), ids(drain, "read"))
        h.ack(drain)
        val status = h.next(now = 10_001)
        assertEquals("new-board", status.getString("dashboard"))
        assertTrue(ids(status, "read").isEmpty())
        assertTrue(ids(status, "missing").isEmpty())
        assertEquals(0L, status.getLong("dropped"))
        h.ack(status)
        assertNull(h.reporter.next(80, 20_000))
    }

    @Test fun sessionReplacementInvalidatesHandlesAndLateResultsCannotAcknowledgeTheNewBatch() {
        val h = Harness()
        val oldLoad = h.load()
        h.reporter.record(oldLoad, listOf("sensor.same"))
        val old = h.next()
        h.reporter.open("replacement-token")
        assertFalse(h.reporter.record(oldLoad, listOf("sensor.late")))
        h.reporter.record(h.load(), listOf("sensor.same"))
        val current = h.next()
        assertEquals("replacement-token", current.getString("session"))
        assertEquals(PanelAssistantFilterReporter.Result.UNCLAIMED, h.reporter.onResult(result(old)))
        assertTrue(h.reporter.snapshot().outstanding)
        h.ack(current)
        assertFalse(h.reporter.snapshot().outstanding)
    }

    @Test fun longIdsAreChunkedByTheExactUtf8EnvelopeIncludingSessionAndMultibyteView() {
        val h = Harness(PanelAssistantFilterReporter.Limits(frameBytes = 1_800), "s".repeat(128))
        val view = "温度🌡".repeat(35)
        val expected = (0 until 30).map { "sensor." + "a".repeat(240) + it.toString().padStart(3, '0') }.toSet()
        h.reporter.record(h.load("office", view), expected)
        val received = mutableSetOf<String>()
        var frames = 0
        for (index in 0..30) {
            val raw = h.reporter.next(index.toLong() + 1, index * 10_000L) ?: break
            assertTrue("${raw.toByteArray(Charsets.UTF_8).size} bytes: $raw", raw.toByteArray(Charsets.UTF_8).size <= 1_800)
            val frame = JSONObject(raw)
            assertEquals(view, frame.getString("view"))
            val chunk = ids(frame, "read")
            assertTrue("chunks must not repeat acknowledged IDs", received.intersect(chunk).isEmpty())
            received.addAll(chunk)
            assertEquals(0L, frame.getLong("dropped"))
            h.ack(frame)
            frames++
        }
        assertTrue(frames > 1)
        assertEquals(expected, received)
        assertEquals(0L, h.reporter.snapshot().lost)
    }

    @Test fun arrayCardinalityIsBoundedEvenWhenTheFrameHasRoom() {
        val h = Harness()
        val expected = (0 until 1_050).map { "sensor.e$it" }.toSet()
        h.reporter.record(h.load(), expected)
        val first = h.next()
        assertTrue(first.getJSONArray("read").length() <= 1_024)
        h.ack(first)
        val second = h.next(now = 10_000)
        assertEquals(expected, ids(first, "read") + ids(second, "read"))
    }

    @Test fun finiteAcknowledgementBookkeepingShedsExplicitlyInsteadOfForgettingSuppressionSilently() {
        val h = Harness(PanelAssistantFilterReporter.Limits(maxTrackedIds = 3, maxTrackedBytes = 100))
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a", "sensor.b", "sensor.c"))
        h.ack(h.next())
        h.reporter.record(load, listOf("sensor.d", "sensor.e"))
        val state = h.reporter.snapshot()
        assertTrue(state.trackedIds <= 3)
        assertTrue(state.trackedBytes <= 100)
        assertEquals(2L, state.lost)
        assertEquals(2L, h.next(now = 10_000).getLong("dropped"))
    }

    @Test fun byteCapacityAndPendingLoadCapacityAlsoHaveExplicitLoss() {
        val h = Harness(PanelAssistantFilterReporter.Limits(maxTrackedBytes = 20, maxLoads = 1))
        val load = h.load()
        h.reporter.record(load, listOf("sensor." + "x".repeat(40)))
        assertTrue(h.reporter.snapshot().trackedBytes <= 20)
        assertTrue(h.reporter.snapshot().lost >= 1)
        h.reporter.record(load, listOf("sensor.a"))
        assertNull(h.reporter.beginObservedLoad("other", "", PanelAssistantFilterReporter.Applied()))
        assertTrue(h.reporter.snapshot().lost >= 1)
    }

    @Test fun unansweredResultHasOneFatalDeadlineAndNeverRetriesTheBatch() {
        val h = Harness()
        val load = h.load()
        h.reporter.record(load, listOf("sensor.a"))
        val batch = h.next(now = 100)
        assertEquals(15_100L, h.reporter.nextDeadline(100))
        assertFalse(h.reporter.expire(15_099))
        assertTrue(h.reporter.expire(15_100))
        assertFalse(h.reporter.snapshot().active)
        assertTrue(h.reporter.snapshot().lost >= 1)
        assertNull(h.reporter.next(90, 100_000))
        assertEquals(PanelAssistantFilterReporter.Result.UNCLAIMED, h.reporter.onResult(result(batch)))
        assertFalse(h.reporter.record(load, listOf("sensor.b")))
    }

    @Test fun unrelatedResultsDoNotConsumeOutstandingEvidence() {
        val h = Harness()
        h.reporter.record(h.load(), listOf("sensor.a"))
        val batch = h.next()
        listOf(
            result(batch).put("id", batch.getLong("id") + 1),
            result(batch).put("id", "${batch.getLong("id")}"),
            result(batch).put("id", batch.getLong("id").toDouble() + 0.5),
            result(batch).put("id", true),
            result(batch).put("id", 9_007_199_254_740_992L),
        ).forEach {
            assertEquals(it.toString(), PanelAssistantFilterReporter.Result.UNCLAIMED, h.reporter.onResult(it))
            assertTrue(h.reporter.snapshot().outstanding)
            assertTrue(h.reporter.snapshot().active)
        }
        h.ack(batch)
    }

    @Test fun matchingRefusalStopsPublishingAndCountsUnacknowledgedEvidence() {
        val h = Harness()
        h.reporter.record(h.load(), listOf("sensor.a"))
        val batch = h.next()
        val refusal = JSONObject().put("type", "result").put("id", batch.getLong("id"))
            .put("success", false).put("error", JSONObject().put("code", "invalid_format"))
        assertEquals(PanelAssistantFilterReporter.Result.REFUSED, h.reporter.onResult(refusal))
        assertFalse(h.reporter.snapshot().active)
        assertTrue(h.reporter.snapshot().lost >= 1)
        assertNull(h.reporter.next(80, 100_000))
    }

    @Test fun malformedMatchingSuccessCannotAcknowledgeAndStopsThePublisher() {
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { it.put("type", "event") },
            { it.put("success", "true") },
            { it.remove("success") },
            { it.put("result", JSONObject()) },
            { it.getJSONObject("result").put("accepted", "1") },
            { it.getJSONObject("result").put("accepted", true) },
            { it.getJSONObject("result").put("accepted", -1) },
            { it.getJSONObject("result").put("accepted", 2) },
            { it.getJSONObject("result").put("accepted", 0.5) },
            { it.getJSONObject("result").put("accepted", 1.0) },
            { it.getJSONObject("result").put("audit", JSONObject().put("status", "complete").put("reason", "evidence_only")) },
            { it.getJSONObject("result").getJSONObject("audit").put("reason", "") },
            { it.getJSONObject("result").getJSONObject("audit").put("reason", "invented_reason") },
        )
        mutations.forEachIndexed { index, mutate ->
            val h = Harness()
            h.reporter.record(h.load(), listOf("sensor.a"))
            val frame = result(h.next())
            mutate(frame)
            assertEquals("case $index: $frame", PanelAssistantFilterReporter.Result.MALFORMED, h.reporter.onResult(frame))
            assertFalse("case $index", h.reporter.snapshot().active)
            assertTrue("case $index", h.reporter.snapshot().lost >= 1)
        }
    }

    @Test fun acceptedCountCannotExceedDistinctIdsAcrossTheTwoArrays() {
        val h = Harness()
        h.reporter.record(h.load(), listOf("sensor.same"), listOf("sensor.same"))
        val batch = h.next()
        assertEquals(PanelAssistantFilterReporter.Result.MALFORMED, h.reporter.onResult(result(batch, 2)))
    }

    private class Harness(
        limits: PanelAssistantFilterReporter.Limits = PanelAssistantFilterReporter.Limits(),
        token: String = TOKEN,
    ) {
        val reporter = PanelAssistantFilterReporter(limits).also { it.open(token) }
        private var nextId = 1L
        fun load(
            dashboard: String = "lovelace", view: String = "",
            applied: PanelAssistantFilterReporter.Applied = PanelAssistantFilterReporter.Applied(),
        ): PanelAssistantFilterReporter.Load = requireNotNull(reporter.beginObservedLoad(dashboard, view, applied))
        fun next(now: Long = 0): JSONObject = JSONObject(requireNotNull(reporter.next(nextId++, now)))
        fun ack(frame: JSONObject, accepted: Int = ids(frame, "read").union(ids(frame, "missing")).size) {
            assertEquals(PanelAssistantFilterReporter.Result.ACKNOWLEDGED, reporter.onResult(result(frame, accepted)))
        }
    }

    companion object {
        private const val TOKEN = "session-token"
        private fun ids(frame: JSONObject, key: String): Set<String> = strings(frame.getJSONArray(key))
        private fun strings(array: JSONArray): Set<String> = (0 until array.length()).map { array.getString(it) }.toSet()
        private fun result(frame: JSONObject, accepted: Int = ids(frame, "read").union(ids(frame, "missing")).size): JSONObject =
            JSONObject().put("type", "result").put("id", frame.getLong("id")).put("success", true)
                .put("result", JSONObject().put("accepted", accepted).put("audit", JSONObject()
                    .put("status", "incomplete").put("reason", "evidence_only")))
    }
}
