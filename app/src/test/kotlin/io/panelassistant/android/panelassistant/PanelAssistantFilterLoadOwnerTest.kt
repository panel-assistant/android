package io.panelassistant.android.panelassistant

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantFilterLoadOwnerTest {
    @Test fun completedContextCannotReleaseTheGateAfterItsSessionWasRetiredBeforeResume() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        assertEquals(PanelAssistantFilterLoadOwner.Result.ANSWERED, h.owner.onResult(h.result(request), 0))
        h.owner.close()
        runCurrent()
        assertNull(gate.await())
        assertNull(h.reporter.next(2, 0))
    }

    @Test fun completedContextCannotReleaseTheGateAfterANewerAttemptSupersededIt() = runTest {
        val h = Harness { testScheduler.currentTime }
        val old = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        h.owner.onResult(h.result(request), 0)
        val fresh = async(start = CoroutineStart.UNDISPATCHED) { h.begin("new-board") }
        val replacement = h.next(2)
        h.owner.onResult(h.result(replacement), 0)
        runCurrent()
        assertNull(old.await())
        assertEquals("new-board", fresh.await()!!.context.dashboard)
    }

    @Test fun cancellingBeforeEmissionFreesOnlyTheUnemittedSlot() = runTest {
        val h = Harness { testScheduler.currentTime }
        val old = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        old.cancel()
        runCurrent()
        assertNull(h.owner.next(1, 0))
        val fresh = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        h.owner.onResult(h.result(request), 0)
        runCurrent()
        assertNotNull(fresh.await())
    }

    @Test fun independentWaiterTimesOutWithoutTheTransportLoopAndALateAnswerCannotReviveIt() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        advanceTimeBy(PanelAssistantFilterLoadOwner.BEGIN_TIMEOUT_MS)
        runCurrent()
        assertNull(gate.await())
        assertTrue("emitted id remains in the typed slot", h.owner.snapshot().waiting)
        assertEquals(PanelAssistantFilterLoadOwner.Result.EXPIRED, h.owner.onResult(h.result(request), testScheduler.currentTime))
        assertFalse(h.owner.snapshot().bound)
        assertFalse(h.owner.snapshot().waiting)
    }

    @Test fun deadlineEqualReplyIsNotOwnershipEvenBeforeWaiterTimeoutRuns() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        assertEquals(PanelAssistantFilterLoadOwner.Result.EXPIRED, h.owner.onResult(h.result(request), PanelAssistantFilterLoadOwner.BEGIN_TIMEOUT_MS))
        runCurrent()
        assertNull(gate.await())
    }

    @Test fun immutableReceiptDoesNotRetainTheMutableResponseObjects() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        val response = h.result(request)
        h.owner.onResult(response, 0)
        response.getJSONObject("result").put("context", "changed").put("generation", 50)
            .getJSONObject("source").put("hash", "d".repeat(64)).put("revision", 99)
        runCurrent()
        val receipt = gate.await()!!
        assertEquals("lease", receipt.context.token)
        assertEquals(1L, receipt.context.revision)
        assertEquals(2L, receipt.context.generation)
        assertEquals(SOURCE, receipt.context.source)
        assertTrue(h.owner.capture(receipt.handle, SOURCE))
    }

    @Test fun sourceCanBeSealedOnlyOnceAndCannotBeRehabilitatedAfterASecondCapture() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        h.owner.onResult(h.result(request), 0)
        runCurrent()
        val receipt = gate.await()!!
        assertTrue(h.owner.capture(receipt.handle, SOURCE))
        assertTrue(h.owner.record(receipt.handle, listOf("sensor.before")))
        assertFalse(h.owner.capture(receipt.handle, SOURCE))
        assertFalse(h.owner.capture(receipt.handle, SOURCE))
        assertFalse(h.owner.record(receipt.handle, listOf("sensor.after")))
        assertEquals(listOf("sensor.before"), JSONObject(h.reporter.next(2, 0)!!).getJSONArray("read").let { array ->
            (0 until array.length()).map(array::getString)
        })
    }

    @Test fun readsBeforeCaptureStayExplicitlyUnattributedRatherThanBecomingCurrentRouteReads() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        h.owner.onResult(h.result(request), 0)
        runCurrent()
        val receipt = gate.await()!!
        assertFalse(h.owner.record(receipt.handle, listOf("sensor.early", "sensor.early"), listOf("sensor.missing"), 4))
        assertEquals(7L, h.owner.snapshot().lost)
        assertTrue(h.owner.capture(receipt.handle, SOURCE))
        assertTrue(h.owner.record(receipt.handle, listOf("sensor.real")))
        val report = JSONObject(h.reporter.next(2, 0)!!)
        assertEquals(1, report.getJSONArray("read").length())
        assertEquals("sensor.real", report.getJSONArray("read").getString(0))
        assertEquals(0, report.getJSONArray("missing").length())
        assertFalse(report.getBoolean("complete"))
        listOf("context", "loaded_source", "lifecycle").forEach { assertFalse(report.has(it)) }
    }

    @Test fun eachContextFieldIsValidatedBeforeTheGateCanOpen() = runTest {
        val changes: List<(JSONObject) -> Unit> = listOf(
            { it.put("context", "") }, { it.put("context", "x".repeat(129)) }, { it.put("context", "é") },
            { it.put("incarnation", "") }, { it.put("dashboard", "other") }, { it.put("view", "other") },
            { it.put("generation", -1) }, { it.put("generation", 9_007_199_254_740_992L) }, { it.put("generation", true) },
            { it.put("audit_eligible", "false") },
            { it.getJSONObject("source").put("version", "other") },
            { it.getJSONObject("source").put("hash", "C".repeat(64)) },
            { it.getJSONObject("source").put("revision", -1) },
            { it.getJSONObject("source").put("revision", 1.0) },
        )
        for (change in changes) {
            val h = Harness { testScheduler.currentTime }
            val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
            val request = h.next()
            val response = h.result(request)
            change(response.getJSONObject("result"))
            assertEquals(PanelAssistantFilterLoadOwner.Result.MALFORMED, h.owner.onResult(response, testScheduler.currentTime))
            runCurrent()
            assertNull(gate.await())
            assertFalse(h.owner.snapshot().bound)
            assertNull(h.reporter.next(2, 0))
        }
    }

    @Test fun sessionUnknownHasItsOwnTypedRecoveryOutcome() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        val result = JSONObject().put("id", request.getLong("id")).put("type", "result").put("success", false)
            .put("error", JSONObject().put("code", "session_unknown"))
        assertEquals(PanelAssistantFilterLoadOwner.Result.SESSION_REFUSED, h.owner.onResult(result, 0))
        runCurrent()
        assertNull(gate.await())
    }

    @Test fun invalidNewRouteStillRetiresThePreviouslyBoundReadOwner() = runTest {
        val h = Harness { testScheduler.currentTime }
        val gate = async(start = CoroutineStart.UNDISPATCHED) { h.begin() }
        val request = h.next()
        h.owner.onResult(h.result(request), 0)
        runCurrent()
        val receipt = gate.await()!!
        assertTrue(h.owner.capture(receipt.handle, SOURCE))
        assertNull(h.begin("invalid/route"))
        assertFalse(h.owner.record(receipt.handle, listOf("sensor.stale")))
        assertNull(h.owner.next(2, 0))
    }

    private class Harness(val clock: () -> Long) {
        val reporter = PanelAssistantFilterReporter()
        private var nonce = 0
        val owner = PanelAssistantFilterLoadOwner(reporter, clock) { "nonce-${++nonce}" }
        init { reporter.open("native-session"); owner.open("native-session") }
        suspend fun begin(dashboard: String = "lovelace") = owner.begin(dashboard, "main", PanelAssistantFilterReporter.Applied())
        fun next(id: Long = 1) = JSONObject(owner.next(id, clock())!!)
        fun result(request: JSONObject): JSONObject = JSONObject().put("id", request.getLong("id")).put("type", "result").put("success", true)
            .put("result", JSONObject().put("context", "lease").put("dashboard", request.getString("dashboard"))
                .put("view", request.getString("view")).put("incarnation", "incarnation")
                .put("source", JSONObject().put("version", SOURCE.version).put("hash", SOURCE.hash).put("revision", 1))
                .put("generation", 2).put("audit_eligible", false))
    }

    companion object {
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
    }
}
