package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.CoroutineContext

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantFilterObserverPortTest {
    @Test fun `observer begin returns opaque ownership and captured source sends a diagnostic report`() = runTest {
        val socket = Socket("native-session")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val beginning = async { rig.port.begin("browser-request", "lovelace", "main") }
            runCurrent()
            val ready = beginning.await()!!
            assertEquals("browser-request", ready.getString("request"))
            assertTrue(ready.getString("handle").isNotEmpty())
            assertTrue(ready.getString("life").isNotEmpty())
            assertEquals(socket.contexts().single().getString("render_nonce"), ready.getString("nonce"))
            assertEquals("lease-${socket.contexts().single().getLong("id")}", ready.getString("context"))
            assertFalse(ready.has("session"))
            assertFalse(ready.has("id"))
            assertFalse(ready.toString().contains("native-session"))
            val handle = ready.getString("handle")
            val capture = rig.port.capture(handle, SOURCE)
            assertTrue(capture.getBoolean("accepted"))
            assertEquals(handle, capture.getString("handle"))
            val admission = rig.port.record(handle, mapOf("light.kitchen" to 3L), listOf("sensor.absent"))
            assertTrue(admission.getBoolean("accepted"))
            assertEquals(handle, admission.getString("handle"))
            runCurrent()
            val report = socket.reports().single()
            assertEquals("native-session", report.getString("session"))
            assertEquals("lovelace", report.getString("dashboard"))
            assertEquals("main", report.getString("view"))
            assertEquals(listOf("light.kitchen"), report.getJSONArray("read").strings())
            assertEquals(listOf("sensor.absent"), report.getJSONArray("missing").strings())
            assertFalse(report.getBoolean("complete"))
            assertFalse(report.has("context"))
            assertFalse(report.has("loaded_source"))
            assertFalse(report.has("lifecycle"))
            assertFalse(rig.reporter.snapshot().outstanding)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `stale or unknown browser token never acquires a successor native load`() = runTest {
        val socket = Socket("token-map")
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val first = async { rig.port.begin("C", "lovelace", "old") }
            runCurrent()
            val old = first.await()!!.getString("handle")
            assertTrue(rig.port.capture(old, SOURCE).getBoolean("accepted"))
            val second = async { rig.port.begin("D", "lovelace", "current") }
            runCurrent()
            val current = second.await()!!.getString("handle")
            assertNotEquals(old, current)
            assertTrue(rig.port.capture(current, SOURCE).getBoolean("accepted"))
            assertFalse(rig.port.record("$current-tampered", mapOf("light.tampered" to 1L)).getBoolean("accepted"))
            assertFalse(rig.port.record(old, mapOf("light.stale" to 1L)).getBoolean("accepted"))
            assertFalse(rig.port.capture(old, SOURCE).getBoolean("accepted"))
            assertFalse(rig.port.sourceError(old).getBoolean("accepted"))
            assertTrue(rig.port.record(current, mapOf("light.current" to 1L)).getBoolean("accepted"))
            runCurrent()
            val report = socket.reports().last()
            assertEquals("current", report.getString("view"))
            assertEquals(listOf("light.current"), report.getJSONArray("read").strings())
            assertTrue(rig.port.sourceError(current).getBoolean("accepted"))
            assertFalse(rig.port.record(current, mapOf("light.after_error" to 1L)).getBoolean("accepted"))
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `reopened native session text and request ids do not reuse browser life or handle`() = runTest {
        val oldSocket = Socket("same-session-text")
        val currentSocket = Socket("same-session-text")
        val rig = rig(oldSocket, currentSocket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val first = async { rig.port.begin("C", "lovelace", "main") }
            runCurrent()
            val old = first.await()!!
            assertTrue(rig.port.capture(old.getString("handle"), SOURCE).getBoolean("accepted"))
            rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            assertFalse(rig.port.record(old.getString("handle"), mapOf("light.stale" to 1L)).getBoolean("accepted"))
            runCurrent()
            val second = async { rig.port.begin("D", "lovelace", "main") }
            runCurrent()
            val current = second.await()!!
            assertEquals(oldSocket.contexts().single().getLong("id"), currentSocket.contexts().single().getLong("id"))
            assertNotEquals(old.getString("life"), current.getString("life"))
            assertNotEquals(old.getString("handle"), current.getString("handle"))
            assertFalse(rig.port.sourceError(old.getString("handle")).getBoolean("accepted"))
            assertTrue(rig.port.capture(current.getString("handle"), SOURCE).getBoolean("accepted"))
            assertTrue(rig.port.record(current.getString("handle"), mapOf("light.current" to 1L)).getBoolean("accepted"))
            runCurrent()
            assertEquals(listOf("light.current"), currentSocket.reports().single().getJSONArray("read").strings())
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `cancelled observer begin cannot publish a token from its late native result`() = runTest {
        val socket = Socket("cancelled", answerContexts = false)
        val rig = rig(socket)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val cancelled = async { rig.port.begin("cancelled-request", "lovelace", "old") }
            runCurrent()
            val oldRequest = socket.contexts().single()
            cancelled.cancelAndJoin()
            socket.inbound.send(contextResult(oldRequest))
            runCurrent()
            assertTrue(socket.reports().isEmpty())
            assertEquals(0, rig.reporter.snapshot().trackedIds)
            val next = async { rig.port.begin("new-request", "lovelace", "current") }
            runCurrent()
            val request = socket.contexts().last()
            assertEquals(2, socket.contexts().size)
            socket.inbound.send(contextResult(request))
            runCurrent()
            val current = next.await()!!
            assertEquals("new-request", current.getString("request"))
            assertNotEquals(oldRequest.getString("render_nonce"), current.getString("nonce"))
            assertTrue(rig.port.capture(current.getString("handle"), SOURCE).getBoolean("accepted"))
            assertTrue(rig.port.record(current.getString("handle"), mapOf("light.current" to 1L)).getBoolean("accepted"))
            runCurrent()
            assertEquals("current", socket.reports().single().getString("view"))
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `cancellation after native child completes retires its unpublished exact receipt`() = runTest {
        val socket = Socket("completed-child")
        val rig = rig(socket)
        val dispatcher = QueuedDispatcher(StandardTestDispatcher(testScheduler))
        val beginning = async(dispatcher) { rig.port.begin("held-parent", "lovelace", "main") }
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            dispatcher.runNext() // Reserve begin and suspend both the native child and its parent.
            assertFalse(rig.loads.snapshot().ready)
            runCurrent() // The actual native owner consumes the matching context response.
            assertEquals(1, dispatcher.pending)
            dispatcher.runNext() // Complete the native child, holding the port parent's queued resume.
            assertTrue("the unpublished receipt now owns the native ready attempt", rig.loads.snapshot().ready)
            assertFalse(beginning.isCompleted)
            assertEquals(1, dispatcher.pending)
            beginning.cancel()
            dispatcher.drain()
            runCurrent()
            assertTrue(beginning.isCancelled)
            assertTrue(beginning.isCompleted)
            assertFalse("parent cancellation retires the already completed child's receipt", rig.loads.snapshot().ready)
            assertTrue("retirement does not close the accepted native connection", rig.loads.snapshot().active)
            assertTrue(rig.reporter.snapshot().active)
            assertTrue(socket.reports().isEmpty())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally {
            beginning.cancel()
            dispatcher.drain()
            rig.port.close(); rig.owner.close(); runCurrent()
        }
    }

    @Test fun `large counted access stays one membership with exact activity and explicit capacity loss`() = runTest {
        val socket = Socket("counted")
        val reporter = PanelAssistantFilterReporter(PanelAssistantFilterReporter.Limits(maxTrackedIds = 1))
        val rig = rig(socket, reporter = reporter)
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val beginning = async { rig.port.begin("counted-request", "lovelace", "main") }
            runCurrent()
            val handle = beginning.await()!!.getString("handle")
            assertTrue(rig.port.capture(handle, SOURCE).getBoolean("accepted"))
            assertTrue(rig.port.record(handle, mapOf("light.kitchen" to 50_000_000L)).getBoolean("accepted"))
            assertEquals(50_000_000L, reporter.snapshot().currentActivity)
            assertEquals(1, reporter.snapshot().trackedIds)
            runCurrent()
            val first = socket.reports().single()
            assertEquals(listOf("light.kitchen"), first.getJSONArray("read").strings())
            assertTrue(first.toString().toByteArray(Charsets.UTF_8).size <= PanelAssistantFilterReporter.MAX_FRAME_BYTES)
            assertFalse(reporter.snapshot().outstanding)
            assertTrue(rig.port.record(handle, mapOf("light.kitchen" to 3L)).getBoolean("accepted"))
            assertTrue(rig.port.record(handle, mapOf("sensor.capacity_shed" to 5L), dropped = 7).getBoolean("accepted"))
            assertEquals(50_000_008L, reporter.snapshot().currentActivity)
            assertEquals(1, reporter.snapshot().trackedIds)
            assertEquals(12L, reporter.snapshot().lost)
            runCurrent()
            assertEquals(1, socket.reports().size)
            advanceTimeBy(10_000)
            runCurrent()
            val activity = socket.reports().last()
            assertEquals(2, socket.reports().size)
            assertEquals(0, activity.getJSONArray("read").length())
            assertEquals(0, activity.getJSONArray("missing").length())
            assertEquals(12L, activity.getLong("dropped"))
            assertFalse(activity.has("lifecycle"))
            assertFalse(reporter.snapshot().outstanding)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `applied status is captured before native begin waits for its context`() = runTest {
        val socket = Socket("applied", answerContexts = false)
        val first = PanelAssistantFilterReporter.Applied(hash = "a".repeat(16), count = 1, stream = "filtered")
        var current = first
        var reads = 0
        val rig = rig(socket, applied = { reads++; current })
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val beginning = async { rig.port.begin("request", "lovelace", "main") }
            runCurrent()
            assertEquals(1, reads)
            current = PanelAssistantFilterReporter.Applied(hash = "b".repeat(16), count = 2, stream = "filtered")
            socket.inbound.send(contextResult(socket.contexts().single()))
            runCurrent()
            val handle = beginning.await()!!.getString("handle")
            assertTrue(rig.port.capture(handle, SOURCE).getBoolean("accepted"))
            assertTrue(rig.port.record(handle, mapOf("light.kitchen" to 1L)).getBoolean("accepted"))
            runCurrent()
            val applied = socket.reports().single().getJSONObject("applied")
            assertEquals(first.hash, applied.getString("hash"))
            assertEquals(first.count, applied.getInt("count"))
            assertEquals(1, reads)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `unavailable or throwing applied provider refuses and retires previous observer ownership`() = runTest {
        val socket = Socket("applied-refusal")
        var mode = 0
        val rig = rig(socket, applied = {
            when (mode) { 1 -> null; 2 -> error("unavailable applied owner"); else -> APPLIED }
        })
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val first = async { rig.port.begin("C", "lovelace", "main") }
            runCurrent()
            val old = first.await()!!.getString("handle")
            assertTrue(rig.port.capture(old, SOURCE).getBoolean("accepted"))
            mode = 1
            assertNull(rig.port.begin("refused", "lovelace", "main"))
            assertFalse(rig.port.record(old, mapOf("light.stale" to 1L)).getBoolean("accepted"))
            assertEquals(1, socket.contexts().size)
            mode = 0
            val second = async { rig.port.begin("D", "lovelace", "main") }
            runCurrent()
            val current = second.await()!!.getString("handle")
            assertTrue(rig.port.capture(current, SOURCE).getBoolean("accepted"))
            mode = 2
            assertNull(rig.port.begin("throws", "lovelace", "main"))
            assertFalse(rig.port.record(current, mapOf("light.stale" to 1L)).getBoolean("accepted"))
            assertEquals(2, socket.contexts().size)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `applied provider closing its port cannot begin or later retire another native load`() = runTest {
        val socket = Socket("reentrant-close")
        lateinit var closePort: () -> Unit
        val rig = rig(socket, applied = { closePort(); APPLIED })
        closePort = { rig.port.close() }
        try {
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            assertNull(rig.port.begin("closing-request", "lovelace", "main"))
            runCurrent()
            assertTrue(socket.contexts().isEmpty())
            val native = async { rig.loads.begin("lovelace", "other-native-owner", APPLIED) }
            runCurrent()
            val receipt = native.await()!!
            assertTrue(rig.loads.capture(receipt.handle, SOURCE))
            assertNull(rig.port.begin("already-closed", "lovelace", "main"))
            assertTrue(rig.loads.record(receipt.handle, listOf("light.other_native_owner")))
            runCurrent()
            val report = socket.reports().single()
            assertEquals("other-native-owner", report.getString("view"))
            assertEquals(listOf("light.other_native_owner"), report.getJSONArray("read").strings())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    private data class Rig(
        val owner: PanelAssistantTransportOwner,
        val reporter: PanelAssistantFilterReporter,
        val port: PanelAssistantFilterObserverPort,
        val loads: PanelAssistantFilterLoadOwner,
    )

    private fun TestScope.rig(
        vararg sockets: Socket,
        reporter: PanelAssistantFilterReporter = PanelAssistantFilterReporter(),
        applied: () -> PanelAssistantFilterReporter.Applied? = { APPLIED },
    ): Rig {
        val remaining = sockets.toMutableList()
        var nonce = 0L
        val loads = PanelAssistantFilterLoadOwner(reporter,
            monotonicMillis = { testScheduler.currentTime }, nonce = { "nonce-${++nonce}" })
        val port = PanelAssistantFilterObserverPort(loads, applied)
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ -> remaining.removeFirstOrNull() ?: throw IOException("offline") },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true }, filterReporter = reporter, filterLoads = loads,
        )
        return Rig(owner, reporter, port, loads)
    }

    private class Socket(val token: String, val answerContexts: Boolean = true) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        fun contexts() = sent.filter { it.getString("type") == "panel_assistant/filter_context" }
        fun reports() = sent.filter { it.getString("type") == "panel_assistant/filter_report" }
        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            val id = frame.getLong("id")
            when (frame.getString("type")) {
                "panel_assistant/hello" -> inbound.trySend(result(id, JSONObject().put("protocol", 5)
                    .put("session", token).put("capabilities", JSONArray(listOf("entity_filter")))
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))))
                "panel_assistant/filter_context" -> if (answerContexts) inbound.trySend(contextResult(frame))
                "panel_assistant/filter_report" -> inbound.trySend(result(id, JSONObject().put("accepted", 0)
                    .put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only"))))
                "ping" -> inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
            }
        }
        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }
        override suspend fun close() { inbound.close() }
    }

    /** Hold only coroutine continuations; timeout scheduling remains on the test's virtual clock. */
    @OptIn(InternalCoroutinesApi::class)
    private class QueuedDispatcher(private val clock: TestDispatcher) : CoroutineDispatcher(), Delay {
        private val continuations = ArrayDeque<Runnable>()
        val pending: Int get() = continuations.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { continuations.addLast(block) }
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            clock.scheduleResumeAfterDelay(timeMillis, continuation)
        }
        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
            clock.invokeOnTimeout(timeMillis, block, context)
        fun runNext() {
            check(continuations.isNotEmpty()) { "No held continuation" }
            continuations.removeFirst().run()
        }
        fun drain() { while (continuations.isNotEmpty()) runNext() }
    }

    companion object {
        private val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "client", "")
        private val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        private val APPLIED = PanelAssistantFilterReporter.Applied()
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
        private fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun result(id: Long, value: JSONObject) = JSONObject().put("id", id).put("type", "result")
            .put("success", true).put("result", value).toString()
        private fun contextResult(request: JSONObject) = result(request.getLong("id"),
            JSONObject().put("context", "lease-${request.getLong("id")}")
                .put("dashboard", request.getString("dashboard")).put("view", request.getString("view"))
                .put("incarnation", "incarnation-a").put("source", JSONObject().put("version", SOURCE.version)
                    .put("hash", SOURCE.hash).put("revision", 1))
                .put("generation", 1).put("audit_eligible", false))
    }
}
