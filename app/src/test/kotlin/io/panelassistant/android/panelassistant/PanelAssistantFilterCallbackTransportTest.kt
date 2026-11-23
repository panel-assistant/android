package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantFilterCallbackTransportTest {
    @Test fun `default transport has no observer factory or entity filter offer`() = runTest {
        val socket = Socket("default", capabilities = emptyList())
        var appliedReads = 0
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ -> socket },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true },
        )
        try {
            assertNull(owner.createFilterObserver { appliedReads++; APPLIED })
            owner.replaceDemand(DEMAND)
            runCurrent()
            val hello = socket.sent.single { it.getString("type") == "panel_assistant/hello" }
            assertFalse(hello.getJSONArray("capabilities").strings().contains("entity_filter"))
            assertNull(owner.createFilterObserver { appliedReads++; APPLIED })
            assertEquals(0, appliedReads)
            assertTrue(socket.contexts().isEmpty())
            assertTrue(socket.reports().isEmpty())
        } finally { owner.close(); runCurrent() }
    }

    @Test fun `factory prepares the same native observer before connect and closed owner cannot revive it`() = runTest {
        val socket = Socket("factory")
        var appliedReads = 0
        val rig = rig(socket, connect = false, applied = { appliedReads++; APPLIED })
        try {
            assertEquals(0, appliedReads)
            assertTrue(socket.sent.isEmpty())
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals("construction and connection do not sample applied state", 0, appliedReads)
            val handle = bound(rig)
            assertEquals(1, appliedReads)
            assertTrue(rig.port.callback(handle, wrapper(mapOf("light.factory_bound" to 1L))).getBoolean("accepted"))
            runCurrent()
            assertEquals(listOf("light.factory_bound"), socket.reports().single().getJSONArray("read").strings())
            assertFalse(rig.reporter.snapshot().outstanding)
            assertEquals((1L..socket.sent.size.toLong()).toList(), socket.sent.map { it.getLong("id") })
            rig.owner.close()
            runCurrent()
            val sentAtClose = socket.sent.size
            assertNull(rig.owner.createFilterObserver { error("closed factory must not sample applied state") })
            assertFalse(rig.port.callback(handle, wrapper(mapOf("light.after_close" to 1L))).getBoolean("accepted"))
            assertNull(rig.port.begin("after-close", "lovelace", "main"))
            runCurrent()
            assertEquals(sentAtClose, socket.sent.size)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `closing the old document observer cannot retire a newer observer on the same native connection`() = runTest {
        val socket = Socket("two-documents")
        val rig = rig(socket)
        val successor = rig.owner.createFilterObserver { APPLIED }!!
        try {
            val oldHandle = bound(rig, request = "document-C", view = "old-document")
            val beginning = async { successor.begin("document-D", "lovelace", "current-document") }
            runCurrent()
            val currentHandle = beginning.await()!!.getString("handle")
            assertNotEquals(oldHandle, currentHandle)
            assertTrue(successor.capture(currentHandle, SOURCE).getBoolean("accepted"))
            // C's source-status report can settle while D awaits its independent begin result.
            // That earlier empty report/ACK must never count as D's callback consumption.
            val earlierReports = socket.reports().toList()
            assertEquals(1, earlierReports.size)
            assertEquals("old-document", earlierReports.single().getString("view"))
            assertEquals(0, earlierReports.single().getJSONArray("read").length())
            assertEquals(0, earlierReports.single().getJSONArray("missing").length())

            rig.port.close()
            assertFalse(rig.port.callback(oldHandle, wrapper(mapOf("light.old_document" to 1L))).getBoolean("accepted"))
            assertNull(rig.port.begin("closed-document", "lovelace", "old-document"))
            assertTrue(rig.loads.snapshot().ready)
            assertTrue(rig.loads.snapshot().active)
            assertEquals(2, socket.contexts().size)
            assertTrue(successor.callback(currentHandle, wrapper(mapOf("light.current_document" to 1L))).getBoolean("accepted"))
            runCurrent()

            val report = socket.reports().drop(earlierReports.size).single()
            assertEquals("two-documents", report.getString("session"))
            assertEquals("current-document", report.getString("view"))
            assertEquals(listOf("light.current_document"), report.getJSONArray("read").strings())
            assertFalse(rig.reporter.snapshot().outstanding)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
            assertEquals(1, socket.sent.count { it.getString("type") == "panel_assistant/hello" })
            assertEquals((1L..socket.sent.size.toLong()).toList(), socket.sent.map { it.getLong("id") })
        } finally { successor.close(); rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `captured native callback accepts reordered whitespace and escaped IDs without changing report scope`() = runTest {
        val socket = Socket("callback-session")
        val rig = rig(socket)
        try {
            val handle = bound(rig, view = "saved-view")
            val raw = " \n{\"payload\":{\"missing\":[\"sensor.\\u0061bsent\"],\"accessed\":{\"light.\\u006bitchen\":3}},\"type\":\"entityLearningAccesses\"}\t"
            val result = rig.port.callback(handle, raw)
            assertTrue(result.getBoolean("accepted"))
            assertEquals(handle, result.getString("handle"))
            assertEquals(4L, rig.reporter.snapshot().currentActivity)
            runCurrent()
            val report = socket.reports().single()
            assertEquals("callback-session", report.getString("session"))
            assertEquals("lovelace", report.getString("dashboard"))
            assertEquals("saved-view", report.getString("view"))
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

    @Test fun `callback counts preserve repeated activity without resending ACKed memberships or accelerating cadence`() = runTest {
        val socket = Socket("repeated")
        val rig = rig(socket)
        try {
            val handle = bound(rig)
            assertTrue(rig.port.callback(handle, wrapper(mapOf("light.kitchen" to 2L))).getBoolean("accepted"))
            runCurrent()
            assertEquals(1, socket.reports().size)
            assertFalse(rig.reporter.snapshot().outstanding)
            assertTrue(rig.port.callback(handle, wrapper(mapOf("light.kitchen" to 3L))).getBoolean("accepted"))
            assertEquals(5L, rig.reporter.snapshot().currentActivity)
            assertEquals(1, rig.reporter.snapshot().trackedIds)
            runCurrent()
            advanceTimeBy(9_999)
            runCurrent()
            assertEquals(1, socket.reports().size)
            advanceTimeBy(1)
            runCurrent()
            val activity = socket.reports().last()
            assertEquals(2, socket.reports().size)
            assertEquals(0, activity.getJSONArray("read").length())
            assertEquals(0, activity.getJSONArray("missing").length())
            assertEquals(0L, activity.getLong("dropped"))
            assertFalse(activity.has("lifecycle"))
            assertFalse(rig.reporter.snapshot().outstanding)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `whole callback character ceiling accepts exact boundary and refuses oversized batch with no prefix`() = runTest {
        val socket = Socket("whole-cap")
        val rig = rig(socket)
        try {
            val handle = bound(rig)
            val exactBody = wrapper(mapOf("light.allowed" to 1L))
            val exact = exactBody + " ".repeat(66_560 - exactBody.length)
            assertEquals(66_560, exact.length)
            assertTrue(rig.port.callback(handle, exact).getBoolean("accepted"))
            val oversizedBody = wrapper(mapOf("light.must_not_enter" to 1L))
            val oversized = oversizedBody + " ".repeat(66_561 - oversizedBody.length)
            assertEquals(66_561, oversized.length)
            assertFalse(rig.port.callback(handle, oversized).getBoolean("accepted"))
            assertEquals("oversized callback adds no accepted prefix", 1, rig.reporter.snapshot().trackedIds)
            assertFalse(rig.loads.snapshot().ready)
            assertTrue(rig.loads.snapshot().active)
            runCurrent()
            val report = socket.reports().single()
            assertEquals(listOf("light.allowed"), report.getJSONArray("read").strings())
            assertEquals(0, report.getJSONArray("missing").length())
            assertFalse(rig.port.callback(handle, wrapper(mapOf("light.late" to 1L))).getBoolean("accepted"))
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `malformed late member rejects entire callback and preserves already captured pending evidence`() = runTest {
        val prefix = "\"light.prefix\":1"
        fun accessed(value: String) = "{\"type\":\"entityLearningAccesses\",\"payload\":{\"accessed\":{$value},\"missing\":[]}}"
        val manyPresent = (0..1024).associate { "sensor.present_$it" to 1L }
        val manyMissing = (0..1024).map { "sensor.missing_$it" }
        val malformed = linkedMapOf(
            "invalid late ID" to accessed("$prefix,\"sensor.bad-id\":1"),
            "zero count" to accessed("$prefix,\"sensor.bad\":0"),
            "negative count" to accessed("$prefix,\"sensor.bad\":-1"),
            "leading zero count" to accessed("$prefix,\"sensor.bad\":01"),
            "fraction count" to accessed("$prefix,\"sensor.bad\":1.0"),
            "exponent count" to accessed("$prefix,\"sensor.bad\":1e0"),
            "string count" to accessed("$prefix,\"sensor.bad\":\"1\""),
            "boolean count" to accessed("$prefix,\"sensor.bad\":true"),
            "count over limit" to accessed("$prefix,\"sensor.bad\":50000001"),
            "duplicate accessed key" to accessed("$prefix,\"light.prefix\":2"),
            "duplicate escaped accessed key" to accessed("$prefix,\"light.\\u0070refix\":2"),
            "duplicate outer field" to "{\"type\":\"entityLearningAccesses\",\"payload\":{\"accessed\":{$prefix},\"missing\":[]},\"type\":\"entityLearningAccesses\"}",
            "trailing JSON" to accessed(prefix) + "{}",
            "trailing comma" to accessed("$prefix,"),
            "legacy array" to "{\"type\":\"entityLearningAccesses\",\"payload\":{\"accessed\":[\"light.prefix\"],\"missing\":[]}}",
            "client context" to "{\"type\":\"entityLearningAccesses\",\"payload\":{\"accessed\":{$prefix},\"missing\":[]},\"context\":\"client-lease\"}",
            "client drop" to "{\"type\":\"entityLearningAccesses\",\"payload\":{\"accessed\":{$prefix},\"missing\":[],\"dropped\":0}}",
            "duplicate missing ID" to wrapper(mapOf("light.prefix" to 1L), listOf("sensor.same", "sensor.same")),
            "too many present IDs" to wrapper(manyPresent),
            "too many missing IDs" to wrapper(mapOf("light.prefix" to 1L), manyMissing),
            "overlong late ID" to accessed("$prefix,\"sensor.${"x".repeat(249)}\":1"),
            "nested count" to accessed("$prefix,\"sensor.bad\":${"[".repeat(1000)}0${"]".repeat(1000)}"),
        )
        for ((name, raw) in malformed) {
            val socket = Socket("atomic")
            val rig = rig(socket)
            try {
                val handle = bound(rig)
                assertTrue(name, rig.port.callback(handle, wrapper(mapOf("light.prior" to 1L))).getBoolean("accepted"))
                assertFalse(name, rig.port.callback(handle, raw).getBoolean("accepted"))
                assertEquals(name, 1, rig.reporter.snapshot().trackedIds)
                assertFalse(name, rig.loads.snapshot().ready)
                assertTrue(name, rig.loads.snapshot().active)
                assertFalse(name, rig.port.callback(handle, wrapper(mapOf("light.late" to 1L))).getBoolean("accepted"))
                runCurrent()
                assertEquals(name, listOf("light.prior"), socket.reports().single().getJSONArray("read").strings())
                assertEquals(name, 0, socket.reports().single().getJSONArray("missing").length())
                assertEquals(name, PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
            } finally { rig.port.close(); rig.owner.close(); runCurrent() }
        }
    }

    @Test fun `same ID can be present and missing without conflating either callback membership`() = runTest {
        val socket = Socket("overlap")
        val rig = rig(socket)
        try {
            val handle = bound(rig)
            val raw = wrapper(mapOf("light.same" to 5L), listOf("light.same", "sensor.absent"))
            assertTrue(rig.port.callback(handle, raw).getBoolean("accepted"))
            assertEquals(7L, rig.reporter.snapshot().currentActivity)
            assertEquals(3, rig.reporter.snapshot().trackedIds)
            runCurrent()
            val report = socket.reports().single()
            assertEquals(listOf("light.same"), report.getJSONArray("read").strings())
            assertEquals(listOf("light.same", "sensor.absent"), report.getJSONArray("missing").strings())
            assertFalse(rig.reporter.snapshot().outstanding)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `stale and unknown callback handles cannot invalidate a bound successor`() = runTest {
        val socket = Socket("stale")
        val rig = rig(socket)
        try {
            val old = bound(rig, request = "C", view = "old")
            val current = bound(rig, request = "D", view = "current")
            assertFalse(rig.port.callback(old, wrapper(mapOf("light.stale" to 1L))).getBoolean("accepted"))
            assertFalse(rig.port.callback(old, "not JSON").getBoolean("accepted"))
            assertFalse(rig.port.callback("unknown-$current", "not JSON").getBoolean("accepted"))
            assertTrue(rig.loads.snapshot().ready)
            assertTrue(rig.port.callback(current, wrapper(mapOf("light.current" to 1L))).getBoolean("accepted"))
            runCurrent()
            val report = socket.reports().last()
            assertEquals("current", report.getString("view"))
            assertEquals(listOf("light.current"), report.getJSONArray("read").strings())
            assertTrue(rig.loads.snapshot().ready)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `callback admits full array limits without a prefix or array truncation`() = runTest {
        val socket = Socket("array-boundary")
        val rig = rig(socket)
        try {
            val handle = bound(rig)
            val present = (0 until 1024).associate { "sensor.present_$it" to 1L }
            val missing = (0 until 1024).map { "sensor.missing_$it" }
            val raw = wrapper(present, missing)
            assertTrue(raw.length <= 66_560)
            assertTrue(rig.port.callback(handle, raw).getBoolean("accepted"))
            assertEquals(2048, rig.reporter.snapshot().trackedIds)
            assertEquals(2048L, rig.reporter.snapshot().currentActivity)
            runCurrent()
            val report = socket.reports().single()
            assertEquals(1024, report.getJSONArray("read").length())
            assertEquals(present.keys, report.getJSONArray("read").strings().toSet())
            assertEquals(missing, report.getJSONArray("missing").strings())
            assertTrue(report.toString().toByteArray(Charsets.UTF_8).size <= 66_560)
            assertFalse(rig.reporter.snapshot().outstanding)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun `callback before independent source capture cannot create or later rehabilitate a native scope`() = runTest {
        val socket = Socket("before-capture")
        val rig = rig(socket)
        try {
            val handle = begin(rig, "unbound", "main")
            assertFalse(rig.port.callback(handle, wrapper(mapOf("light.premature" to 1L))).getBoolean("accepted"))
            assertFalse(rig.port.capture(handle, SOURCE).getBoolean("accepted"))
            assertFalse(rig.loads.snapshot().ready)
            assertTrue(rig.loads.snapshot().active)
            assertEquals(0, rig.reporter.snapshot().trackedIds)
            runCurrent()
            assertTrue(socket.reports().isEmpty())
            val successor = bound(rig, request = "fresh-after-refusal")
            assertNotEquals(handle, successor)
            assertTrue(rig.port.callback(successor, wrapper(mapOf("light.recovered" to 1L))).getBoolean("accepted"))
            runCurrent()
            assertEquals(listOf("light.recovered"), socket.reports().single().getJSONArray("read").strings())
            assertFalse(rig.reporter.snapshot().outstanding)
        } finally { rig.port.close(); rig.owner.close(); runCurrent() }
    }

    private data class Rig(
        val owner: PanelAssistantTransportOwner,
        val reporter: PanelAssistantFilterReporter,
        val loads: PanelAssistantFilterLoadOwner,
        val port: PanelAssistantFilterObserverPort,
    )

    private fun TestScope.rig(
        socket: Socket,
        connect: Boolean = true,
        applied: () -> PanelAssistantFilterReporter.Applied? = { APPLIED },
    ): Rig {
        val reporter = PanelAssistantFilterReporter()
        var nonce = 0L
        val loads = PanelAssistantFilterLoadOwner(reporter,
            monotonicMillis = { testScheduler.currentTime }, nonce = { "nonce-${++nonce}" })
        var connected = false
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ ->
                if (connected) throw IOException("offline")
                connected = true
                socket
            },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true }, filterReporter = reporter, filterLoads = loads,
        )
        val port = owner.createFilterObserver(applied)!!
        if (connect) {
            owner.replaceDemand(DEMAND)
            runCurrent()
        }
        return Rig(owner, reporter, loads, port)
    }

    private suspend fun TestScope.begin(rig: Rig, request: String, view: String): String {
        val beginning = async { rig.port.begin(request, "lovelace", view) }
        runCurrent()
        return beginning.await()!!.getString("handle")
    }

    private suspend fun TestScope.bound(rig: Rig, request: String = "callback-request", view: String = "main"): String {
        val handle = begin(rig, request, view)
        assertTrue(rig.port.capture(handle, SOURCE).getBoolean("accepted"))
        return handle
    }

    private class Socket(val token: String, val capabilities: List<String> = listOf("entity_filter")) : PanelAssistantTransportConnection {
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
                    .put("session", token).put("capabilities", JSONArray(capabilities))
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))))
                "panel_assistant/filter_context" -> inbound.trySend(contextResult(frame))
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

    companion object {
        private val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "client", "")
        private val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        private val APPLIED = PanelAssistantFilterReporter.Applied()
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
        private fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun wrapper(accessed: Map<String, Long>, missing: Collection<String> = emptyList()) =
            JSONObject().put("type", "entityLearningAccesses").put("payload", JSONObject()
                .put("accessed", JSONObject(accessed)).put("missing", JSONArray(missing))).toString()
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
