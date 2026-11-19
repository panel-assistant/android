package io.panelassistant.android.panelassistant

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelAssistantFilterStatusRefreshTest {
    @Test fun oldAckPreservesNewStatusAndItsOwnEvidenceSnapshot() {
        val h = Harness()
        val load = requireNotNull(h.reporter.beginObservedLoad("lovelace", "main", FIRST))
        assertTrue(h.reporter.record(load, listOf("sensor.submitted"), listOf("sensor.missing"), 2))
        val submitted = h.report()
        assertTrue(h.reporter.updateApplied(load, SECOND))
        assertTrue(h.reporter.record(load, listOf("sensor.submitted", "sensor.pending"), listOf("sensor.missing"), 3))
        assertNull(h.reporter.next(h.id(), 1))
        h.ack(submitted)

        val status = h.report(1)
        assertApplied(FIRST, submitted)
        assertApplied(SECOND, status)
        assertEquals(emptyList<String>(), status.getJSONArray("read").strings())
        assertEquals(emptyList<String>(), status.getJSONArray("missing").strings())
        assertEquals(0L, status.getLong("dropped"))
        assertFalse(status.getBoolean("complete"))
        assertEquals(5L, h.reporter.snapshot().currentActivity)
        assertEquals(5L, h.reporter.snapshot().lost)
        h.ack(status)
        assertNull(h.reporter.next(h.id(), 9_999))

        val evidence = h.report(10_000)
        assertApplied(SECOND, evidence)
        assertEquals(listOf("sensor.pending"), evidence.getJSONArray("read").strings())
        assertEquals(emptyList<String>(), evidence.getJSONArray("missing").strings())
        assertEquals(3L, evidence.getLong("dropped"))
        h.ack(evidence)
        assertNull(h.reporter.next(h.id(), 20_000))
    }

    @Test fun equalityIsANoopAndOnlyTheLatestStatusRevisionCanBeAcknowledged() {
        val h = Harness()
        val load = requireNotNull(h.reporter.beginObservedLoad("lovelace", "main", FIRST))
        h.ack(h.report())
        assertTrue(h.reporter.updateApplied(load, FIRST.copy()))
        assertNull(h.reporter.next(h.id(), 1))
        assertTrue(h.reporter.updateApplied(load, SECOND))
        val oldStatus = h.report(1)
        assertTrue(h.reporter.updateApplied(load, FIRST))
        h.ack(oldStatus)
        val currentStatus = h.report(2)
        assertApplied(FIRST, currentStatus)
        h.ack(currentStatus)
        assertTrue(h.reporter.updateApplied(load, FIRST))
        assertNull(h.reporter.next(h.id(), 3))
    }

    @Test fun retiredClosedAndReplacedReporterLoadsCannotRefreshStatus() {
        val h = Harness()
        val old = requireNotNull(h.reporter.beginObservedLoad("lovelace", "old", FIRST))
        h.ack(h.report())
        assertTrue(h.reporter.retireObservedLoad(old))
        assertFalse(h.reporter.updateApplied(old, SECOND))
        assertNull(h.reporter.next(h.id(), 1))
        val current = requireNotNull(h.reporter.beginObservedLoad("lovelace", "current", FIRST))
        assertFalse(h.reporter.updateApplied(old, SECOND))
        assertTrue(h.reporter.updateApplied(current, SECOND))
        val report = h.report(1)
        assertEquals("current", report.getString("view"))
        assertApplied(SECOND, report)
        h.reporter.close()
        h.reporter.open(TOKEN)
        assertFalse(h.reporter.updateApplied(current, FIRST))
        assertNull(h.reporter.next(h.id(), 2))
    }

    @Test fun loadOwnerRefreshRequiresTheExactCapturedHandleAndCurrentSession() = runTest {
        val h = Harness()
        val ready = async(start = CoroutineStart.UNDISPATCHED) { h.owner.begin("lovelace", "main", FIRST) }
        h.answerContext()
        val old = requireNotNull(ready.await()).handle
        assertFalse(h.owner.updateApplied(old, SECOND))
        assertTrue(h.owner.capture(old, SOURCE))
        assertTrue(h.owner.updateApplied(old, SECOND))
        h.ack(h.report())
        val next = async(start = CoroutineStart.UNDISPATCHED) { h.owner.begin("lovelace", "next", FIRST) }
        h.answerContext()
        val current = requireNotNull(next.await()).handle
        assertFalse(h.owner.updateApplied(old, SECOND))
        assertTrue(h.owner.capture(current, SOURCE))
        assertTrue(h.owner.updateApplied(current, SECOND))
        assertApplied(SECOND, h.report())
        h.owner.close()
        h.owner.open(TOKEN)
        assertFalse(h.owner.updateApplied(current, FIRST))
        h.close()
    }

    @Test fun portRefreshResamplesItsCapturedSupplierWithoutStartingANewLoad() = runTest {
        var current = FIRST
        var samples = 0
        val h = Harness { samples++; current }
        val handle = h.bind()
        assertEquals(1, samples)
        assertTrue(h.port.record(handle, mapOf("sensor.original" to 2L)).getBoolean("accepted"))
        h.ack(h.report())
        current = SECOND
        assertTrue(h.port.refreshApplied())
        assertEquals(2, samples)
        assertTrue(h.owner.snapshot().bound)
        assertFalse(h.owner.snapshot().waiting)
        val status = h.report(1)
        assertApplied(SECOND, status)
        assertEquals(emptyList<String>(), status.getJSONArray("read").strings())
        h.ack(status)
        assertTrue(h.port.record(handle, mapOf("sensor.original" to 3L)).getBoolean("accepted"))
        val evidence = h.report(10_000)
        assertEquals(emptyList<String>(), evidence.getJSONArray("read").strings())
        assertEquals(5L, h.reporter.snapshot().currentActivity)
        h.ack(evidence)
        assertTrue(h.port.refreshApplied())
        assertNull(h.reporter.next(h.id(), 20_000))
        h.close()
    }

    @Test fun absentThrowingAndUnboundSupplierResultsCreateNoStatusOrLoad() = runTest {
        var current: PanelAssistantFilterReporter.Applied? = FIRST
        var fail = false
        val h = Harness {
            if (fail) throw IllegalStateException("renderer unavailable")
            current
        }
        assertFalse(h.port.refreshApplied())
        val handle = h.ready()
        current = SECOND
        assertFalse(h.port.refreshApplied())
        assertNull(h.reporter.next(h.id(), 0))
        assertTrue(h.port.capture(handle, SOURCE).getBoolean("accepted"))
        h.ack(h.report())
        current = null
        assertFalse(h.port.refreshApplied())
        fail = true
        assertFalse(h.port.refreshApplied())
        assertNull(h.reporter.next(h.id(), 1))
        fail = false
        current = SECOND
        assertTrue(h.port.refreshApplied())
        assertApplied(SECOND, h.report(1))
        h.close()
    }

    @Test fun aClosedOrSessionReplacedPortCannotSampleOrRefreshItsOldDocument() = runTest {
        var samples = 0
        val h = Harness { samples++; FIRST }
        h.bind()
        h.ack(h.report())
        h.owner.close()
        h.reporter.close()
        h.owner.open(TOKEN)
        h.reporter.open(TOKEN)
        assertFalse(h.port.refreshApplied())
        assertEquals(1, samples)
        h.port.close()
        assertFalse(h.port.refreshApplied())
        assertEquals(1, samples)
        assertNull(h.reporter.next(h.id(), 1))
        h.close()
    }

    @Test fun supplierReentryCannotStampTheReplacementAttempt() = runTest {
        var reenter: (() -> Unit)? = null
        val h = Harness {
            reenter?.also { reenter = null }?.invoke()
            SECOND
        }
        val old = h.bind("old")
        h.ack(h.report())
        var replacement: Deferred<JSONObject?>? = null
        reenter = {
            replacement = async(start = CoroutineStart.UNDISPATCHED) {
                h.port.begin("replacement", "lovelace", "replacement")
            }
        }
        assertFalse(h.port.refreshApplied())
        assertFalse(h.port.record(old, mapOf("sensor.old" to 1L)).getBoolean("accepted"))
        assertNull(h.reporter.next(h.id(), 1))
        h.answerContext()
        val current = requireNotNull(replacement).await()!!.getString("handle")
        assertTrue(h.port.capture(current, SOURCE).getBoolean("accepted"))
        assertTrue(h.port.refreshApplied())
        val report = h.report(1)
        assertEquals("replacement", report.getString("view"))
        assertApplied(SECOND, report)
        h.close()
    }

    @Test fun supplierClosingThePortCannotPublishItsReturnedStatus() = runTest {
        var close = false
        lateinit var h: Harness
        h = Harness {
            if (close) h.port.close()
            SECOND
        }
        h.bind()
        h.ack(h.report())
        close = true
        assertFalse(h.port.refreshApplied())
        assertFalse(h.owner.snapshot().bound)
        assertNull(h.reporter.next(h.id(), 1))
        h.close()
    }

    @Test fun supersededRefreshCannotOverwriteANewerStatusOnTheSameEntry() = runTest {
        var current = FIRST
        var reenter = false
        var nestedAccepted = false
        lateinit var h: Harness
        h = Harness {
            val sampled = current
            if (reenter) {
                reenter = false
                current = SECOND
                nestedAccepted = h.port.refreshApplied()
            }
            sampled
        }
        val handle = h.bind()
        h.ack(h.report())
        reenter = true
        assertFalse(h.port.refreshApplied())
        assertTrue(nestedAccepted)
        assertTrue(h.port.record(handle, mapOf("sensor.same_document" to 1L)).getBoolean("accepted"))
        assertApplied(SECOND, h.report(1))
        h.close()
    }

    private class Harness(applied: () -> PanelAssistantFilterReporter.Applied? = { FIRST }) {
        val reporter = PanelAssistantFilterReporter()
        val owner = PanelAssistantFilterLoadOwner(reporter, monotonicMillis = { 0 }, nonce = { "native-nonce" })
        val port = PanelAssistantFilterObserverPort(owner, applied)
        private var sequence = 0L

        init {
            reporter.open(TOKEN)
            owner.open(TOKEN)
        }

        fun id(): Long = ++sequence

        suspend fun ready(view: String = "main"): String = coroutineScope {
            val beginning = async(start = CoroutineStart.UNDISPATCHED) { port.begin("request", "lovelace", view) }
            answerContext()
            requireNotNull(beginning.await()).getString("handle")
        }

        suspend fun bind(view: String = "main"): String {
            val handle = ready(view)
            assertTrue(port.capture(handle, SOURCE).getBoolean("accepted"))
            return handle
        }

        fun answerContext() {
            val request = JSONObject(requireNotNull(owner.next(id(), 0)))
            val result = JSONObject().put("context", "lease").put("incarnation", "incarnation")
                .put("dashboard", request.getString("dashboard")).put("view", request.getString("view"))
                .put("generation", 1).put("audit_eligible", false)
                .put("source", JSONObject().put("version", SOURCE.version).put("hash", SOURCE.hash).put("revision", 1))
            assertEquals(PanelAssistantFilterLoadOwner.Result.ANSWERED, owner.onResult(
                JSONObject().put("id", request.getLong("id")).put("type", "result").put("success", true).put("result", result), 0,
            ))
        }

        fun report(now: Long = 0): JSONObject {
            val frame = reporter.next(id(), now)
            assertNotNull("expected a report at $now", frame)
            return JSONObject(frame!!)
        }

        fun ack(frame: JSONObject) {
            val result = JSONObject().put("accepted", 0)
                .put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only"))
            assertEquals(PanelAssistantFilterReporter.Result.ACKNOWLEDGED, reporter.onResult(
                JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", true).put("result", result),
            ))
        }

        fun close() {
            port.close()
            owner.close()
            reporter.close()
        }
    }

    private fun assertApplied(expected: PanelAssistantFilterReporter.Applied, report: JSONObject) {
        val actual = report.getJSONObject("applied")
        assertEquals(expected.hash, actual.getString("hash"))
        assertEquals(expected.count, actual.getInt("count"))
        assertEquals(expected.authority, actual.getString("authority"))
        assertEquals(expected.stream, actual.getString("stream"))
        assertEquals(expected.pending, actual.opt("pending").takeUnless { it === JSONObject.NULL })
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map(::getString)

    companion object {
        private const val TOKEN = "native-session"
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity(PanelAssistantFilterLoadOwner.SOURCE_VERSION, "a".repeat(64))
        private val FIRST = PanelAssistantFilterReporter.Applied(hash = "a".repeat(16), count = 2, stream = "filtered")
        private val SECOND = PanelAssistantFilterReporter.Applied(
            hash = "b".repeat(16), count = 3, authority = "server", stream = "filtered", pending = "c".repeat(16),
        )
    }
}
