package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
class PanelAssistantFilterWriteDeadlineTransportTest {
    @Test fun `suspended context send expires and old cleanup fences replacement ownership`() = runTest {
        val old = Socket("old", stallType = CONTEXT)
        val replacement = Socket("replacement", answerContexts = false)
        val releaseOldReader = CompletableDeferred<Unit>()
        old.holdReadAfterCancel = releaseOldReader
        val rig = rig(old, replacement)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val waiting = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val request = old.sendStarted.await()
            assertEquals(CONTEXT, request.getString("type"))
            advanceTimeBy(14_999)
            runCurrent()
            assertFalse(waiting.isCompleted)
            assertFalse(old.sendCancelled.isCompleted)
            // Even a reply already received cannot release a stalled native write after its deadline.
            old.inbound.send(contextResult(request))
            runCurrent()
            assertFalse(waiting.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertNull(waiting.await())
            assertTrue(old.sendCancelled.isCompleted)
            assertFalse(rig.loads.snapshot().active)
            assertFalse(rig.reporter.snapshot().active)
            assertFalse("reader cleanup is still held", old.closed)
            rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            assertTrue("accepted successor waits for old connection cleanup", replacement.sent.isEmpty())
            releaseOldReader.complete(Unit)
            runCurrent()
            assertTrue(old.closed)
            val next = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val nextRequest = replacement.frames(CONTEXT).single()
            assertEquals(request.getLong("id"), nextRequest.getLong("id"))
            assertFalse("old received result cannot satisfy reused successor id", next.isCompleted)
            replacement.inbound.send(contextResult(nextRequest))
            runCurrent()
            assertNotNull(next.await())
        } finally { releaseOldReader.complete(Unit); rig.owner.close(); runCurrent() }
    }

    @Test fun `suspended report send loses no deadline to a queued ACK and rejects its old handle`() = runTest {
        val socket = Socket("report", stallType = REPORT)
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val beginning = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val receipt = beginning.await()!!
            assertTrue(rig.loads.capture(receipt.handle, SOURCE))
            assertTrue(rig.loads.record(receipt.handle, listOf("light.kitchen")))
            runCurrent()
            val report = socket.sendStarted.await()
            assertEquals(REPORT, report.getString("type"))
            socket.inbound.send(reportResult(report.getLong("id")))
            runCurrent()
            assertTrue(rig.reporter.snapshot().outstanding)
            advanceTimeBy(14_999)
            runCurrent()
            assertFalse(socket.sendCancelled.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(socket.sendCancelled.isCompleted)
            assertTrue(socket.closed)
            assertFalse(rig.loads.record(receipt.handle, listOf("light.late")))
            assertFalse(rig.reporter.snapshot().active)
            assertFalse(rig.reporter.snapshot().outstanding)
            assertTrue("uncertain write is not an acknowledged membership", rig.reporter.snapshot().lost > 0)
        } finally { rig.owner.close(); runCurrent() }
    }

    @Test fun `unrelated write already suspended before begin is bounded from its own start`() = runTest {
        val socket = Socket("earlier-ping", stallType = "ping")
        val rig = rig(socket, pingIntervalMs = 1_000)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("ping", socket.sendStarted.await().getString("type"))
            advanceTimeBy(500)
            runCurrent()
            val beginning = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            assertTrue(socket.frames(CONTEXT).isEmpty())
            advanceTimeBy(14_499)
            runCurrent()
            assertFalse(beginning.isCompleted)
            assertFalse(socket.sendCancelled.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(socket.sendCancelled.isCompleted)
            assertNull("connection deadline wins before this later begin's own 15 seconds", beginning.await())
            assertTrue(socket.closed)
            assertTrue(socket.frames(CONTEXT).isEmpty())
        } finally { rig.owner.close(); runCurrent() }
    }

    @Test fun `unrelated write during outstanding report gets only the remaining result deadline`() = runTest {
        val socket = Socket("later-ping", stallType = "ping")
        val rig = rig(socket, pingIntervalMs = 10_000)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val beginning = async { rig.loads.begin("lovelace", "main", APPLIED) }
            runCurrent()
            val receipt = beginning.await()!!
            assertTrue(rig.loads.capture(receipt.handle, SOURCE))
            assertTrue(rig.loads.record(receipt.handle, listOf("light.kitchen")))
            runCurrent()
            assertEquals(1, socket.frames(REPORT).size)
            assertTrue(rig.reporter.snapshot().outstanding)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals("ping", socket.sendStarted.await().getString("type"))
            advanceTimeBy(4_999)
            runCurrent()
            assertFalse(socket.sendCancelled.isCompleted)
            assertTrue(rig.reporter.snapshot().active)
            advanceTimeBy(1)
            runCurrent()
            assertTrue("ping gets five remaining seconds, not a fresh fifteen", socket.sendCancelled.isCompleted)
            assertTrue(socket.closed)
            assertFalse(rig.loads.record(receipt.handle, listOf("light.late")))
            assertTrue(rig.reporter.snapshot().lost > 0)
        } finally { rig.owner.close(); runCurrent() }
    }

    @Test fun `default null filter port does not impose a new write timeout`() = runTest {
        val socket = Socket("default", stallType = "ping", capabilities = emptyList())
        val rig = rig(socket, pingIntervalMs = 1_000, filtering = false)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("ping", socket.sendStarted.await().getString("type"))
            advanceTimeBy(15_000)
            runCurrent()
            assertFalse(socket.sendCancelled.isCompleted)
            assertFalse(socket.closed)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
            assertTrue(socket.frames(CONTEXT).isEmpty())
            assertTrue(socket.frames(REPORT).isEmpty())
            rig.owner.close()
            runCurrent()
            assertTrue(socket.sendCancelled.isCompleted)
            assertTrue(socket.closed)
        } finally { rig.owner.close(); runCurrent() }
    }

    private data class Rig(
        val owner: PanelAssistantTransportOwner,
        val reporter: PanelAssistantFilterReporter,
        val loads: PanelAssistantFilterLoadOwner,
    )

    private fun TestScope.rig(vararg sockets: Socket, pingIntervalMs: Long = 30_000, filtering: Boolean = true): Rig {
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
            observeForHello = { true }, pingIntervalMs = pingIntervalMs,
            filterReporter = reporter.takeIf { filtering }, filterLoads = loads.takeIf { filtering },
        )
        return Rig(owner, reporter, loads)
    }

    private class Socket(
        val token: String,
        val stallType: String? = null,
        val answerContexts: Boolean = true,
        val capabilities: List<String> = listOf("entity_filter"),
    ) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        val sendStarted = CompletableDeferred<JSONObject>()
        val sendCancelled = CompletableDeferred<Unit>()
        var holdReadAfterCancel: CompletableDeferred<Unit>? = null
        var closed = false
        fun frames(type: String) = sent.filter { it.getString("type") == type }

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            val type = frame.getString("type")
            if (type == stallType) {
                sendStarted.complete(frame)
                try { awaitCancellation() }
                catch (cancelled: CancellationException) { sendCancelled.complete(Unit); throw cancelled }
            }
            val id = frame.getLong("id")
            when (type) {
                "panel_assistant/hello" -> inbound.trySend(result(id,
                    JSONObject().put("protocol", 5).put("session", token).put("capabilities", JSONArray(capabilities))
                        .put("integration", JSONObject().put("version", "1.1.0"))
                        .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))))
                CONTEXT -> if (answerContexts) inbound.trySend(contextResult(frame))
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
        private const val CONTEXT = "panel_assistant/filter_context"
        private const val REPORT = "panel_assistant/filter_report"
        private val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "client", "")
        private val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        private val APPLIED = PanelAssistantFilterReporter.Applied()
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
        private fun result(id: Long, value: JSONObject) = JSONObject().put("id", id).put("type", "result")
            .put("success", true).put("result", value).toString()
        private fun reportResult(id: Long) = result(id, JSONObject().put("accepted", 0)
            .put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only")))
        private fun contextResult(request: JSONObject) = result(request.getLong("id"),
            JSONObject().put("context", "lease-${request.getLong("id")}")
                .put("dashboard", request.getString("dashboard")).put("view", request.getString("view"))
                .put("incarnation", "incarnation-a").put("source", JSONObject().put("version", SOURCE.version)
                    .put("hash", SOURCE.hash).put("revision", 1))
                .put("generation", 1).put("audit_eligible", false))
    }
}
