package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantFilterLoadOwnerTransportTest {
    @Test fun `accepted native begin precedes captured source and reports on the sole id sequence`() = runTest {
        val socket = Socket("accepted", answerContexts = true)
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val waiting = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val receipt = waiting.await()!!
            val begin = socket.contexts().single()
            assertEquals("accepted", begin.getString("session"))
            assertEquals("lovelace", begin.getString("dashboard"))
            assertEquals("main", begin.getString("view"))
            assertEquals(receipt.nonce, begin.getString("render_nonce"))
            assertTrue(receipt.nonce.matches(Regex("[A-Za-z0-9_-]{1,128}")))
            assertTrue("begin alone supplies no read scope", socket.reports().isEmpty())
            assertFalse(rig.loads.record(receipt.handle, listOf("light.before_capture")))
            assertTrue(rig.loads.capture(receipt.handle, SOURCE))
            assertTrue(rig.loads.record(receipt.handle, listOf("light.kitchen", "light.kitchen"), listOf("sensor.absent")))
            runCurrent()
            val report = socket.reports().single()
            assertEquals("accepted", report.getString("session"))
            assertEquals("lovelace", report.getString("dashboard"))
            assertEquals("main", report.getString("view"))
            assertEquals(listOf("light.kitchen"), report.getJSONArray("read").strings())
            assertEquals(listOf("sensor.absent"), report.getJSONArray("missing").strings())
            assertFalse(report.getBoolean("complete"))
            assertFalse(report.has("context"))
            assertFalse(report.has("loaded_source"))
            assertFalse(report.has("lifecycle"))
            assertEquals((1L..socket.sent.size.toLong()).toList(), socket.sent.map { it.getLong("id") })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { rig.owner.close() }
    }

    @Test fun `native context refusal consumes its slot without inventing a loaded scope`() = runTest {
        val socket = Socket("refusal")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val refused = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            socket.inbound.send(result(socket.contexts().single().getLong("id"), false,
                JSONObject().put("code", "analysis_unavailable")))
            runCurrent()
            assertNull(refused.await())
            assertFalse(socket.closed)
            assertTrue(socket.reports().isEmpty())
            val retry = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val request = socket.contexts().last()
            socket.inbound.send(contextResult(request))
            runCurrent()
            assertNotNull(retry.await())
            assertNotEquals(socket.contexts().first().getString("render_nonce"), request.getString("render_nonce"))
        } finally { rig.owner.close() }
    }

    @Test fun `unrelated result cannot release original Core request waiting for begin`() = runTest {
        val socket = Socket("matching")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val waiting = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val request = socket.contexts().single()
            socket.inbound.send(JSONObject(contextResult(request)).put("id", request.getLong("id") + 100).toString())
            runCurrent()
            assertFalse(waiting.isCompleted)
            socket.inbound.send(contextResult(request))
            runCurrent()
            assertNotNull(waiting.await())
        } finally { rig.owner.close() }
    }

    @Test fun `source mismatch stays invalid through C D C and stale error cannot retire new handle`() = runTest {
        val socket = Socket("source", answerContexts = true)
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val first = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val old = first.await()!!
            assertFalse(rig.loads.capture(old.handle, SOURCE.copy(hash = "d".repeat(64))))
            assertFalse(rig.loads.capture(old.handle, SOURCE))
            assertFalse(rig.loads.record(old.handle, listOf("light.old")))
            val second = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val current = second.await()!!
            assertTrue(rig.loads.capture(current.handle, SOURCE))
            assertFalse(rig.loads.sourceError(old.handle))
            assertTrue(rig.loads.record(current.handle, listOf("light.current")))
            runCurrent()
            assertEquals(listOf("light.current"), socket.reports().single().getJSONArray("read").strings())
        } finally { rig.owner.close() }
    }

    @Test fun `cancelling an emitted begin does not free its typed result slot`() = runTest {
        val socket = Socket("cancelled")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val cancelled = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val original = socket.contexts().single()
            cancelled.cancelAndJoin()
            assertNull(rig.loads.begin("lovelace", "other", APPLIED))
            assertEquals(1, socket.contexts().size)
            socket.inbound.send(contextResult(original))
            runCurrent()
            assertTrue(socket.reports().isEmpty())
            val fresh = async { rig.loads.begin("lovelace", "other", APPLIED) }
            runCurrent()
            val next = socket.contexts().last()
            assertEquals(2, socket.contexts().size)
            socket.inbound.send(contextResult(next))
            runCurrent()
            val receipt = fresh.await()!!
            assertTrue(rig.loads.capture(receipt.handle, SOURCE))
            assertTrue(rig.loads.record(receipt.handle, listOf("light.new")))
            runCurrent()
            assertEquals("other", socket.reports().single().getString("view"))
        } finally { rig.owner.close() }
    }

    @Test fun `overlap invalidates previous begin rather than releasing it after late success`() = runTest {
        val socket = Socket("overlap")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val first = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val request = socket.contexts().single()
            assertNull(rig.loads.begin("lovelace", "next", APPLIED))
            socket.inbound.send(contextResult(request))
            runCurrent()
            assertNull(first.await())
            assertTrue(socket.reports().isEmpty())
            assertFalse(socket.closed)
        } finally { rig.owner.close() }
    }

    @Test fun `native begin deadline ends waiting without a source receipt or read scope`() = runTest {
        val socket = Socket("deadline")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val waiting = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            assertEquals(1, socket.contexts().size)
            advanceTimeBy(15_000)
            runCurrent()
            assertNull(waiting.await())
            assertTrue(socket.closed)
            assertTrue(socket.reports().isEmpty())
        } finally { rig.owner.close() }
    }

    @Test fun `old socket handle and reused context id cannot authorize replacement reads`() = runTest {
        val oldSocket = Socket("old", answerContexts = true)
        val nextSocket = Socket("new")
        val rig = rig(oldSocket, nextSocket)
        val releaseReader = CompletableDeferred<Unit>()
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val first = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val old = first.await()!!
            assertTrue(rig.loads.capture(old.handle, SOURCE))
            runCurrent()
            val oldRequest = oldSocket.contexts().single()
            oldSocket.holdReadAfterCancel = releaseReader
            rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            assertFalse(rig.loads.record(old.handle, listOf("light.stale")))
            runCurrent()
            oldSocket.inbound.send(contextResult(oldRequest))
            assertTrue(nextSocket.sent.isEmpty())
            releaseReader.complete(Unit)
            runCurrent()
            val second = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val nextRequest = nextSocket.contexts().single()
            assertEquals(oldRequest.getLong("id"), nextRequest.getLong("id"))
            assertFalse(second.isCompleted)
            assertFalse(rig.loads.capture(old.handle, SOURCE))
            nextSocket.inbound.send(contextResult(nextRequest))
            runCurrent()
            val current = second.await()!!
            assertNotSame(old.handle, current.handle)
            assertNotEquals(old.nonce, current.nonce)
            assertTrue(rig.loads.capture(current.handle, SOURCE))
            assertTrue(rig.loads.record(current.handle, listOf("light.current")))
            runCurrent()
            assertEquals("new", nextSocket.reports().single().getString("session"))
            assertEquals(listOf("light.current"), nextSocket.reports().single().getJSONArray("read").strings())
        } finally { releaseReader.complete(Unit); rig.owner.close(); runCurrent() }
    }

    @Test fun `matching malformed context success is not claimed by generic state result handling`() = runTest {
        for (corrupt in listOf<(JSONObject) -> Unit>(
            { it.put("dashboard", "different") },
            { it.getJSONObject("source").put("hash", "C".repeat(64)) },
            { it.put("generation", 0.5) },
            { it.put("audit_eligible", "false") },
        )) {
            val socket = Socket("strict")
            val rig = rig(socket)
            try {
                rig.owner.replaceDemand(DEMAND)
                runCurrent()
                val waiting = async { rig.loads.begin("lovelace", "main", APPLIED) }
                runCurrent()
                val result = JSONObject(contextResult(socket.contexts().single()))
                corrupt(result.getJSONObject("result"))
                socket.inbound.send(result.toString())
                runCurrent()
                assertNull(waiting.await())
                assertTrue(socket.closed)
                assertTrue(socket.reports().isEmpty())
            } finally { rig.owner.close(); runCurrent() }
        }
    }

    @Test fun `ungranted and retired accepted sessions cannot begin another source load`() = runTest {
        val absent = Socket("no-grant", capabilities = emptyList())
        val accepted = Socket("accepted")
        val rig = rig(absent, accepted)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            assertNull(rig.loads.begin("lovelace", "main", APPLIED))
            assertTrue(absent.contexts().isEmpty())
            rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            val pending = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            assertEquals(1, accepted.contexts().size)
            rig.owner.replaceDemand(null)
            runCurrent()
            assertNull(pending.await())
            assertNull(rig.loads.begin("lovelace", "main", APPLIED))
        } finally { rig.owner.close() }
    }

    @Test fun `a session reset resumes its grant life on the successor session`() = runTest {
        val dropped = Socket("dropped", answerContexts = true)
        val successor = Socket("successor", answerContexts = true)
        val rig = rig(dropped, successor)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val life = rig.loads.grantLife()!!
            val before = rig.loads.begin("lovelace", "main", APPLIED, life)!!
            dropped.inbound.close()
            runCurrent()
            assertNull("no session holds the grant", rig.loads.grantLife())
            assertNull(rig.loads.begin("lovelace", "main", APPLIED, life))
            advanceTimeBy(RECONNECT_MS)
            runCurrent()
            assertEquals(life, rig.loads.grantLife())
            assertFalse("a receipt never outlives its session", rig.loads.capture(before.handle, SOURCE))
            val after = rig.loads.begin("lovelace", "main", APPLIED, life)!!
            assertEquals("successor", successor.contexts().single().getString("session"))
            assertTrue(rig.loads.capture(after.handle, SOURCE))
        } finally { rig.owner.close() }
    }

    @Test fun `a grant that does not return unchanged starts a new life`() = runTest {
        // Each case: what replaces the first granted session, then a granted session again.
        val cases = mapOf<String, (Rig) -> Unit>(
            "another route" to { it.owner.replaceDemand(DEMAND.copy(routeEpoch = 1)) },
            "a stop" to { it.owner.replaceDemand(null); it.owner.replaceDemand(DEMAND) },
        )
        for ((name, replace) in cases) {
            val rig = rig(Socket("first"), Socket("second"))
            try {
                rig.owner.replaceDemand(DEMAND)
                runCurrent()
                val life = rig.loads.grantLife()!!
                replace(rig)
                advanceTimeBy(RECONNECT_MS)
                runCurrent()
                assertNotEquals(name, life, rig.loads.grantLife()!!)
            } finally { rig.owner.close(); runCurrent() }
        }
        val first = Socket("first")
        val ungranted = Socket("ungranted", capabilities = emptyList())
        val rig = rig(first, ungranted, Socket("third"))
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val life = rig.loads.grantLife()!!
            first.inbound.close()
            advanceTimeBy(RECONNECT_MS)
            runCurrent()
            assertNull(rig.loads.grantLife())
            ungranted.inbound.close()
            advanceTimeBy(RECONNECT_MS)
            runCurrent()
            assertNotEquals("a session without the capability", life, rig.loads.grantLife()!!)
        } finally { rig.owner.close() }
    }

    private data class Rig(val owner: PanelAssistantTransportOwner, val loads: PanelAssistantFilterLoadOwner)

    private fun TestScope.rig(vararg sockets: Socket): Rig {
        val remaining = sockets.toMutableList()
        val reporter = PanelAssistantFilterReporter()
        var nonce = 0L
        val loads = PanelAssistantFilterLoadOwner(reporter,
            monotonicMillis = { testScheduler.currentTime }, nonce = { "nonce-${++nonce}" })
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ -> remaining.removeFirstOrNull() ?: throw IOException("offline") },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true }, filterReporter = reporter, filterLoads = loads,
        )
        return Rig(owner, loads)
    }

    private class Socket(
        val token: String,
        val capabilities: List<String> = listOf("entity_filter"),
        val answerContexts: Boolean = false,
    ) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        var closed = false
        var holdReadAfterCancel: CompletableDeferred<Unit>? = null
        fun contexts() = sent.filter { it.getString("type") == "panel_assistant/filter_context" }
        fun reports() = sent.filter { it.getString("type") == "panel_assistant/filter_report" }

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            val id = frame.getLong("id")
            when (frame.getString("type")) {
                "panel_assistant/hello" -> inbound.trySend(result(id, true,
                    JSONObject().put("protocol", 5).put("session", token).put("capabilities", JSONArray(capabilities))
                        .put("integration", JSONObject().put("version", "1.1.0"))
                        .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))))
                "panel_assistant/filter_context" -> if (answerContexts) inbound.trySend(contextResult(frame))
                "panel_assistant/filter_report" -> inbound.trySend(result(id, true,
                    JSONObject().put("accepted", 0).put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only"))))
                "ping" -> inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
            }
        }

        override suspend fun receive(timeoutMs: Long): String? = try {
            select {
                inbound.onReceive { it }
                onTimeout(timeoutMs) { null }
            }
        } catch (cancelled: CancellationException) {
            holdReadAfterCancel?.let { withContext(NonCancellable) { it.await() } }
            throw cancelled
        }

        override suspend fun close() { closed = true; inbound.close() }
    }

    companion object {
        private val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "client", "")
        private val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        private val APPLIED = PanelAssistantFilterReporter.Applied()
        /** Past the first reconnect delay; the dashboard reload tests wait the same. */
        private const val RECONNECT_MS = 1_100L
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
        private fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun result(id: Long, success: Boolean, body: JSONObject) = JSONObject().put("id", id).put("type", "result")
            .put("success", success).put(if (success) "result" else "error", body).toString()
        private fun contextResult(request: JSONObject) = result(request.getLong("id"), true,
            JSONObject().put("context", "lease-${request.getLong("id")}")
                .put("dashboard", request.getString("dashboard")).put("view", request.getString("view"))
                .put("incarnation", "incarnation-a").put("source", JSONObject().put("version", SOURCE.version)
                    .put("hash", SOURCE.hash).put("revision", 1))
                .put("generation", 1).put("audit_eligible", false))
    }
}
