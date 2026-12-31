package io.panelassistant.android.panelassistant

import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.state.StateConverger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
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
class PanelAssistantFilterTransportOwnerTest {
    @Test fun `default owner keeps the original state offer and emits no filter traffic`() = runTest {
        val state = PanelAssistantStateReporter(log = {})
        state.bind { emptyList() }
        val socket = Socket("default", listOf("state"))
        val owner = owner(socket, state = state)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(listOf("state", "media", "unknown_state"), socket.sent.first().getJSONArray("capabilities").strings())
            assertTrue(socket.filters().isEmpty())
        } finally { owner.close() }
    }

    @Test fun `injected reporter requires a grant and closes immediately on retirement`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        assertNull(reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied()))
        val ungranted = Socket("no-grant", emptyList())
        val accepted = Socket("accepted", listOf("entity_filter"))
        val owner = owner(ungranted, accepted, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(listOf("entity_filter"), ungranted.sent.first().getJSONArray("capabilities").strings())
            assertFalse(reporter.snapshot().active)
            assertNull(reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied()))
            owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            assertNotNull(reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied()))
            accepted.holdClose = CompletableDeferred()
            owner.replaceDemand(null)
            assertFalse("retirement revokes reporter before socket cleanup", reporter.snapshot().active)
            runCurrent()
            assertFalse(accepted.closed)
        } finally { accepted.holdClose?.complete(Unit); owner.close(); runCurrent() }
    }

    @Test fun `filter reports share increasing ids with state and ping and carry the current session`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        val state = PanelAssistantStateReporter(log = {})
        val sink = state.bind { listOf("relay1") }
        sink("relay1", StateConverger.Observation.Known("ON"))
        val socket = Socket("current-session", listOf("state", "entity_filter"), acknowledgeFilters = true)
        val owner = owner(socket, state = state, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            val load = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(load, listOf("light.kitchen"), listOf("sensor.absent"))
            runCurrent()
            val report = socket.filters().single()
            assertEquals("current-session", report.getString("session"))
            assertEquals(listOf("light.kitchen"), report.getJSONArray("read").strings())
            assertEquals(listOf("sensor.absent"), report.getJSONArray("missing").strings())
            assertFalse(report.getBoolean("complete"))
            assertFalse(reporter.snapshot().outstanding)
            sink("relay1", StateConverger.Observation.Known("OFF"))
            runCurrent()
            advanceTimeBy(30_000)
            runCurrent()
            assertTrue(socket.sent.any { it.optString("sync") == "delta" })
            assertTrue(socket.sent.any { it.getString("type") == "ping" })
            assertEquals((1L..socket.sent.size.toLong()).toList(), socket.sent.map { it.getLong("id") })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        } finally { owner.close() }
    }

    @Test fun `filter session preserves presence restatement and claims its own read results`() = runTest {
        var offer = JSONObject().put("area", JSONObject.NULL).put("sources", JSONArray())
            .put("version", 1).put("held", JSONObject.NULL)
        val restated = mutableListOf<Triple<String, String?, String?>>()
        val requests = PanelAssistantSessionRequests(offer = { offer }) { token, offered, code ->
            restated += Triple(token, offered?.getJSONArray("sources")?.getString(0), code)
        }
        val reporter = PanelAssistantFilterReporter()
        val state = PanelAssistantStateReporter(log = {}).also { it.bind { emptyList() } }
        val socket = Socket("filter-presence", listOf("state", "entity_filter"))
        val owner = owner(socket, state = state, filter = reporter, requests = requests)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(offer.toString(), socket.sent.first().getJSONObject("presence").toString())
            val load = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(load, listOf("light.kitchen"))
            runCurrent()
            val filterId = socket.filters().single().getLong("id")
            val read = async { requests.read(PanelAssistantHaReads.LUX_SOURCES, JSONObject(), 60_000L) }
            offer = JSONObject(offer.toString()).put("sources", JSONArray(listOf("binary_sensor.desk")))
            requests.restate()
            runCurrent()
            assertEquals("sensor.lux", read.await().getString("entity_id"))
            assertEquals(listOf(Triple("filter-presence", "binary_sensor.desk", null as String?)), restated)
            val requested = socket.sent.filter {
                it.getString("type") in setOf("panel_assistant/ha_read", "panel_assistant/presence")
            }
            assertEquals(2, requested.size)
            assertTrue(requested.all { it.getString("session") == "filter-presence" })
            assertTrue("read and presence replies cannot acknowledge a filter batch", reporter.snapshot().outstanding)
            socket.inbound.send(ack(filterId))
            runCurrent()
            assertFalse(reporter.snapshot().outstanding)
            assertEquals((1L..socket.sent.size.toLong()).toList(), socket.sent.map { it.getLong("id") })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun `UTC day advance resends current reads without replaying old membership or bypassing ordinary cadence`() = runTest {
        var day = 100L
        val reporter = PanelAssistantFilterReporter(utcDay = { day })
        val socket = Socket("daily", listOf("entity_filter"))
        val owner = owner(socket, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            val load = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(load, listOf("light.repeat", "light.not_read_again"), listOf("sensor.repeat"))
            runCurrent()
            assertEquals(listOf("light.repeat", "light.not_read_again"), socket.filters().single().getJSONArray("read").strings())
            socket.inbound.send(ack(socket.filters().single().getLong("id")))
            runCurrent()

            day = 101L
            reporter.record(load, listOf("light.repeat"), listOf("sensor.repeat"))
            runCurrent()
            assertEquals("the first new-day missing read is urgent", 2, socket.filters().size)
            assertEquals(emptyList<String>(), socket.filters().last().getJSONArray("read").strings())
            assertEquals(listOf("sensor.repeat"), socket.filters().last().getJSONArray("missing").strings())
            socket.inbound.send(ack(socket.filters().last().getLong("id")))
            runCurrent()
            advanceTimeBy(9_999)
            runCurrent()
            assertEquals("day rollover preserves the ordinary present-read cadence", 2, socket.filters().size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, socket.filters().size)
            assertEquals(listOf("light.repeat"), socket.filters().last().getJSONArray("read").strings())
            assertEquals(emptyList<String>(), socket.filters().last().getJSONArray("missing").strings())
            socket.inbound.send(ack(socket.filters().last().getLong("id")))
            runCurrent()

            for (sameOrOlderDay in listOf(101L, 100L)) {
                day = sameOrOlderDay
                val before = socket.filters().size
                reporter.record(load, listOf("light.repeat"), listOf("sensor.repeat"))
                runCurrent()
                assertEquals("same-day and rollback reads retain suppression", before, socket.filters().size)
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals(before + 1, socket.filters().size)
                assertEquals(emptyList<String>(), socket.filters().last().getJSONArray("read").strings())
                assertEquals(emptyList<String>(), socket.filters().last().getJSONArray("missing").strings())
                socket.inbound.send(ack(socket.filters().last().getLong("id")))
                runCurrent()
            }
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun `pre-boundary ACK cannot suppress new-day repeats and only one filter report stays outstanding`() = runTest {
        var day = 100L
        val reporter = PanelAssistantFilterReporter(utcDay = { day })
        val socket = Socket("daily-outstanding", listOf("entity_filter"))
        val owner = owner(socket, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            val load = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(load, listOf("light.repeat"), listOf("sensor.repeat"))
            runCurrent()
            val oldId = socket.filters().single().getLong("id")
            day = 101L
            reporter.record(load, listOf("light.repeat"), listOf("sensor.repeat"))
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals("rollover cannot overlap the actual pending report", 1, socket.filters().size)
            socket.inbound.send(ack(oldId))
            runCurrent()
            assertEquals(1, socket.filters().size)
            advanceTimeBy(4_999)
            runCurrent()
            assertEquals(1, socket.filters().size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, socket.filters().size)
            val repeated = socket.filters().last()
            assertTrue(repeated.getLong("id") > oldId)
            assertEquals("daily-outstanding", repeated.getString("session"))
            assertEquals(listOf("light.repeat"), repeated.getJSONArray("read").strings())
            assertEquals(listOf("sensor.repeat"), repeated.getJSONArray("missing").strings())
            socket.inbound.send(ack(repeated.getLong("id")))
            runCurrent()
            reporter.record(load, listOf("light.repeat"), listOf("sensor.repeat"))
            runCurrent()
            assertEquals(2, socket.filters().size)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(3, socket.filters().size)
            assertEquals(emptyList<String>(), socket.filters().last().getJSONArray("read").strings())
            assertEquals(emptyList<String>(), socket.filters().last().getJSONArray("missing").strings())
            socket.inbound.send(ack(socket.filters().last().getLong("id")))
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun `filter ACK queued before the loop resumes past its deadline keeps the session alive`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        val socket = Socket("queued", listOf("entity_filter"))
        var now = 0L
        socket.onFilter = { frame ->
            socket.inbound.trySend(ack(frame.getLong("id")))
            // Run after the reader queues the reply and before the yielding writer resumes.
            launch { now = PanelAssistantFilterReporter.RESULT_TIMEOUT_MS + 1 }
        }
        val owner = owner(socket, filter = reporter, clock = { now })
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            runCurrent()
            assertTrue(now > PanelAssistantFilterReporter.RESULT_TIMEOUT_MS)
            assertFalse(socket.closed)
            assertTrue(reporter.snapshot().active)
            assertFalse(reporter.snapshot().outstanding)
        } finally { owner.close() }
    }

    @Test fun `wrong id cannot acknowledge filter evidence and its deadline retires the socket`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        val socket = Socket("timeout", listOf("entity_filter"))
        val owner = owner(socket, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            val load = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(load, listOf("light.kitchen"))
            runCurrent()
            socket.inbound.send(ack(socket.filters().single().getLong("id") + 100))
            runCurrent()
            assertTrue(reporter.snapshot().outstanding)
            advanceTimeBy(PanelAssistantFilterReporter.RESULT_TIMEOUT_MS)
            runCurrent()
            assertTrue(socket.closed)
            assertFalse(reporter.snapshot().active)
            assertTrue("unacknowledged membership is counted lost", reporter.snapshot().lost > 0)
        } finally { owner.close() }
    }

    @Test fun `matching generic success malformed strict success and refusal all retire filter lifetime`() = runTest {
        for (reply in listOf<(Long) -> String>(
            { id -> JSONObject().put("id", id).put("type", "result").put("success", true)
                .put("result", JSONObject().put("rejected", JSONArray())).toString() },
            { id -> JSONObject(ack(id)).put("success", "true").toString() },
            { id -> JSONObject().put("id", id).put("type", "result").put("success", false)
                .put("error", JSONObject().put("code", "session_unknown")).toString() },
        )) {
            val reporter = PanelAssistantFilterReporter()
            val socket = Socket("strict", listOf("entity_filter"))
            val owner = owner(socket, filter = reporter)
            try {
                owner.replaceDemand(DEMAND)
                runCurrent()
                val load = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
                reporter.record(load, listOf("light.kitchen"))
                runCurrent()
                socket.inbound.send(reply(socket.filters().single().getLong("id")))
                runCurrent()
                assertTrue(socket.closed)
                assertFalse(reporter.snapshot().active)
                assertTrue(reporter.snapshot().lost > 0)
            } finally { owner.close(); runCurrent() }
        }
    }

    @Test fun `queued filter refusal is read before newly dirty state can send`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        val state = PanelAssistantStateReporter(log = {})
        val sink = state.bind { listOf("relay1") }
        val socket = Socket("fair", listOf("state", "entity_filter"))
        socket.onFilter = { frame ->
            sink("relay1", StateConverger.Observation.Known("ON"))
            socket.inbound.trySend(JSONObject(ack(frame.getLong("id"))).put("success", false).toString())
        }
        val owner = owner(socket, state = state, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            runCurrent()
            assertTrue(socket.closed)
            assertEquals("panel_assistant/filter_report", socket.sent.last().getString("type"))
        } finally { owner.close() }
    }

    @Test fun `late old socket ACK cannot acknowledge the reused successor id`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        val first = Socket("old", listOf("entity_filter"))
        val second = Socket("new", listOf("entity_filter"))
        val releaseReader = CompletableDeferred<Unit>()
        val owner = owner(first, second, filter = reporter)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            val old = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(old, listOf("light.old"))
            runCurrent()
            val oldId = first.filters().single().getLong("id")
            first.holdReadAfterCancel = releaseReader
            owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            assertFalse(reporter.record(old, listOf("light.late")))
            runCurrent()
            first.inbound.send(ack(oldId))
            assertTrue("successor waits for the actual old reader teardown", second.sent.isEmpty())
            assertFalse(reporter.snapshot().active)
            releaseReader.complete(Unit)
            runCurrent()
            assertFalse(reporter.record(old, listOf("light.late")))
            val fresh = reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied())!!
            reporter.record(fresh, listOf("light.new"))
            runCurrent()
            assertEquals("new", second.filters().single().getString("session"))
            assertEquals(listOf("light.new"), second.filters().single().getJSONArray("read").strings())
            assertEquals(oldId, second.filters().single().getLong("id"))
            assertTrue("old socket ACK cannot cross into the successor socket", reporter.snapshot().outstanding)
            second.inbound.send(ack(oldId))
            runCurrent()
            assertFalse(reporter.snapshot().outstanding)
        } finally { releaseReader.complete(Unit); owner.close(); runCurrent() }
    }

    @Test fun `older schema retries full prototype offer without filter and reconnect restores it`() = runTest {
        val reporter = PanelAssistantFilterReporter()
        val loads = PanelAssistantFilterLoadOwner(reporter, monotonicMillis = { testScheduler.currentTime })
        val legacyCapabilities = listOf("management", PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL)
        val first = Socket("legacy", legacyCapabilities)
        first.helloReply = { frame ->
            val id = frame.getLong("id")
            val logs = frame.optJSONObject("logs")
            val unsupported = frame.getJSONArray("capabilities").length() > 16 ||
                frame.has("rest_api_fallback") || logs?.has("reliable") == true || logs?.has("stream") == true
            if (unsupported) refusal(id, "invalid_format")
            else accepted(id, "legacy", legacyCapabilities)
        }
        val second = Socket("fresh", listOf("management", "entity_filter"))
        val logs = PanelAssistantLogs(emptyMap(), { JSONObject().put("host", "collector.lan") })
        val presence = JSONObject().put("area", JSONObject.NULL).put("sources", JSONArray())
            .put("version", 1).put("held", JSONObject.NULL)
        val requests = PanelAssistantSessionRequests(offer = { presence })
        val owner = owner(first, second, filter = reporter, loads = loads, fullOffer = true, logs = logs, requests = requests)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            val hellos = first.sent.filter { it.getString("type") == "panel_assistant/hello" }
            assertEquals("one compatibility retry on the same socket", 2, hellos.size)
            val original = hellos[0]
            val fallback = hellos[1]
            assertEquals(presence.toString(), original.getJSONObject("presence").toString())
            assertEquals(1, original.getInt("rest_api_fallback"))
            assertEquals(17, original.getJSONArray("capabilities").length())
            assertEquals(original.getJSONArray("capabilities").strings().filterNot { it == "entity_filter" },
                fallback.getJSONArray("capabilities").strings())
            assertEquals(16, fallback.getJSONArray("capabilities").length())
            assertEquals(listOf(1L, 2L), hellos.map { it.getLong("id") })
            val expected = JSONObject(original.toString()).put("id", 2)
                .put("capabilities", JSONArray(original.getJSONArray("capabilities").strings().filterNot { it == "entity_filter" }))
            expected.remove("rest_api_fallback")
            expected.getJSONObject("logs").remove("reliable")
            expected.getJSONObject("logs").remove("stream")
            assertEquals(expected.toString(), fallback.toString())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
            assertEquals(legacyCapabilities, owner.status.session!!.capabilities)
            assertNull(owner.status.session!!.restApiFallbackKey)
            assertFalse(reporter.snapshot().active)
            assertFalse(loads.snapshot().active)
            assertNull(owner.createFilterObserver { PanelAssistantFilterReporter.Applied() }!!.begin("request", "lovelace", "main"))
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals(3L, first.sent.single { it.getString("type") == "ping" }.getLong("id"))
            assertTrue(first.filters().isEmpty())
            owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            val fresh = second.sent.first()
            assertEquals(1L, fresh.getLong("id"))
            assertEquals(original.getJSONArray("capabilities").strings(), fresh.getJSONArray("capabilities").strings())
            assertEquals(1, fresh.getInt("rest_api_fallback"))
            assertEquals(1, fresh.getJSONObject("logs").getInt("reliable"))
            assertTrue(reporter.snapshot().active)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun `filter only schema retry needs no log offer and is bounded to once`() = runTest {
        for (secondReply in listOf("accepted", "invalid_format", "malformed", "overgrant")) {
            val reporter = PanelAssistantFilterReporter()
            val socket = Socket("bounded", emptyList())
            socket.helloReply = { frame ->
                when {
                    frame.getLong("id") == 1L -> refusal(1, "invalid_format")
                    secondReply == "accepted" -> accepted(2, "bounded", emptyList())
                    secondReply == "invalid_format" -> refusal(2, "invalid_format")
                    secondReply == "malformed" -> JSONObject(accepted(2, "bounded", emptyList())).apply {
                        getJSONObject("result").put("session", 7)
                    }.toString()
                    else -> accepted(2, "bounded", listOf("entity_filter"))
                }
            }
            val owner = owner(socket, filter = reporter)
            try {
                owner.replaceDemand(DEMAND)
                runCurrent()
                val hellos = socket.sent.filter { it.getString("type") == "panel_assistant/hello" }
                assertEquals(secondReply, 2, hellos.size)
                assertEquals(listOf("entity_filter"), hellos[0].getJSONArray("capabilities").strings())
                assertEquals(emptyList<String>(), hellos[1].getJSONArray("capabilities").strings())
                assertFalse(hellos[1].has("logs"))
                assertEquals(secondReply, secondReply == "accepted", owner.status.phase == PanelAssistantTransportPhase.CONNECTED)
                assertFalse(reporter.snapshot().active)
                if (secondReply != "accepted") assertTrue(socket.closed)
            } finally { owner.close(); runCurrent() }
        }
    }

    @Test fun `compatibility retry consumes the original absolute hello deadline`() = runTest {
        val socket = Socket("deadline", emptyList())
        socket.helloReply = { null }
        val owner = owner(socket, filter = PanelAssistantFilterReporter())
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            advanceTimeBy(9_000)
            socket.inbound.send(refusal(1, "invalid_format"))
            runCurrent()
            assertEquals(listOf(1L, 2L), socket.sent.map { it.getLong("id") })
            assertEquals(listOf(15_000L, 6_000L), socket.receiveTimeouts)
            advanceTimeBy(5_999)
            runCurrent()
            assertFalse(socket.closed)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(socket.closed)
            assertEquals(2, socket.sent.size)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun `other first hello refusals do not strip optional filter or retry`() = runTest {
        for (code in listOf("unknown_panel", "unknown_command")) {
            val socket = Socket("refused", emptyList())
            socket.helloReply = { frame -> refusal(frame.getLong("id"), code) }
            val owner = owner(socket, filter = PanelAssistantFilterReporter())
            try {
                owner.replaceDemand(DEMAND)
                runCurrent()
                assertEquals(1, socket.sent.size)
                assertEquals(code, owner.status.refusal)
                assertTrue(socket.closed)
            } finally { owner.close(); runCurrent() }
        }
    }

    private fun TestScope.owner(vararg sockets: Socket, state: PanelAssistantStateReporter? = null,
        filter: PanelAssistantFilterReporter? = null, loads: PanelAssistantFilterLoadOwner? = null,
        fullOffer: Boolean = false, logs: PanelAssistantLogs? = null,
        requests: PanelAssistantSessionRequests? = null, clock: () -> Long = { testScheduler.currentTime }): PanelAssistantTransportOwner {
        val remaining = sockets.toMutableList()
        return PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ -> remaining.removeFirstOrNull() ?: throw IOException("offline") },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = clock, jitter = { it }, log = {},
            reporter = state ?: if (fullOffer) PanelAssistantStateReporter(log = {}).also { it.bind { emptyList() } } else null,
            observeForHello = { true }, filterReporter = filter, filterLoads = loads, logs = logs,
            requests = requests,
            commands = if (fullOffer) object : PanelAssistantCommandSink {
                override fun submit(command: PanelAssistantCommand, done: (PanelAssistantCommandResult) -> Unit) = Unit
                override fun approvalState(approvalId: String) = ApprovalBroker.State.ABSENT
                override fun withdrawApproval(approvalId: String) = Unit
            } else null,
            management = if (fullOffer) PanelAssistantManagement.of(
                { PanelAssistantManagementSnapshot("{}", "{}") }, { _, _ -> null },
                localAdb = object : PanelAssistantLocalAdb {
                    override fun session(token: String, granted: Boolean) = Unit
                    override suspend fun request(op: String, args: JSONObject, admit: () -> Boolean) =
                        PanelAssistantManageReply("refused", "not_commandable", null)
                },
            ) else null,
            voice = if (fullOffer) PanelAssistantVoice(backgroundScope,
                { PanelAssistantVoiceConfiguration(false, emptyList(), emptyList(), emptyMap()) }, {}, log = {}) else null,
            voiceStream = if (fullOffer) PanelAssistantVoiceStream(object : PanelAssistantVoiceStreamPeer {
                override fun clientId() = "C".repeat(43)
                override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) = Unit
                override fun receive(frame: ByteArray, text: Boolean) = Unit
                override fun mute() = Unit
                override fun unmute() = Unit
                override fun close() = Unit
            }) else null,
            notifications = if (fullOffer) PanelNotificationSink { _, _, _ -> null } else null,
        )
    }

    private class Socket(val token: String, val capabilities: List<String>, val acknowledgeFilters: Boolean = false) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        var closed = false
        var holdClose: CompletableDeferred<Unit>? = null
        var holdReadAfterCancel: CompletableDeferred<Unit>? = null
        var onFilter: ((JSONObject) -> Unit)? = null
        var helloReply: ((JSONObject) -> String?)? = null
        val receiveTimeouts = mutableListOf<Long>()
        fun filters() = sent.filter { it.getString("type") == "panel_assistant/filter_report" }
        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            val id = frame.getLong("id")
            when (frame.getString("type")) {
                "panel_assistant/hello" -> if (helloReply != null) { helloReply?.invoke(frame)?.let { inbound.trySend(it) }; Unit } else { inbound.trySend(JSONObject().put("id", id).put("type", "result").put("success", true)
                    .put("result", JSONObject().put("protocol", 5).put("session", token).put("capabilities", JSONArray(capabilities))
                        .put("integration", JSONObject().put("version", "1.1.0"))
                        .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))).toString()); Unit }
                "panel_assistant/report_state" -> inbound.trySend(JSONObject().put("id", id).put("type", "result").put("success", true)
                    .put("result", JSONObject().put("rejected", JSONArray())).toString())
                "panel_assistant/filter_report" -> { onFilter?.invoke(frame); if (acknowledgeFilters) inbound.trySend(ack(id)) }
                "panel_assistant/ha_read", "panel_assistant/presence" -> inbound.trySend(
                    JSONObject().put("id", id).put("type", "result").put("success", true)
                        .put("result", JSONObject().put("entity_id", "sensor.lux")).toString())
                "ping" -> inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
            }
        }
        override suspend fun receive(timeoutMs: Long): String? = try {
            receiveTimeouts += timeoutMs
            select {
                inbound.onReceive { it }
                onTimeout(timeoutMs) { null }
            }
        } catch (cancelled: CancellationException) {
            holdReadAfterCancel?.let { withContext(NonCancellable) { it.await() } }
            throw cancelled
        }
        override suspend fun close() { holdClose?.await(); closed = true; inbound.close() }
    }

    companion object {
        private val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "client", "")
        private val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        private fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun refusal(id: Long, code: String) = JSONObject().put("id", id).put("type", "result").put("success", false)
            .put("error", JSONObject().put("code", code)).toString()
        private fun accepted(id: Long, token: String, capabilities: List<String>) = JSONObject().put("id", id).put("type", "result").put("success", true)
            .put("result", JSONObject().put("protocol", 5).put("session", token).put("capabilities", JSONArray(capabilities))
                .put("integration", JSONObject().put("version", "1.0.0"))
                .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))).toString()
        private fun ack(id: Long) = JSONObject().put("id", id).put("type", "result").put("success", true)
            .put("result", JSONObject().put("accepted", 0).put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only"))).toString()
    }
}
