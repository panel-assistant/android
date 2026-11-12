package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantLogsTest {
    @Test fun grantedSessionReportsTheRealCapturesRedactedEvent() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("W", "password=hunter2secret"))
            assertEquals("granted log must reach the authenticated native session", 1, connection.reports.size)
            assertTrue(connection.hello.getJSONArray("capabilities").let { offered ->
                (0 until offered.length()).any { offered.getString(it) == "logs" }
            })
            val report = connection.reports.single()
            assertEquals("session", report.getString("session"))
            val record = report.getJSONArray("records").getJSONObject(0)
            assertEquals("app", record.getString("source"))
            assertEquals(5, record.getInt("priority"))
            assertEquals("Example", record.getString("tag"))
            assertEquals(123, record.getInt("pid"))
            assertEquals("password=***", record.getString("message"))
            assertEquals(EVENT.toString(), record.getString("timestamp"))
            assertFalse(report.toString().contains("hunter2secret"))
            assertEquals(listOf("password=***"), fixture.raw.map { it.substringAfter("Example: ") })
        } finally { fixture.close() }
    }

    @Test fun helloAdvertisesOnlyAnEnabledStoredLegacySink() = runTest {
        val stored = mapOf<String, Any?>(
            "log_ship_enabled" to true, "log_ship_system_enabled" to true, "log_ship_host" to "collector.lan",
            "log_ship_port" to 1514, "log_ship_protocol" to "syslog-udp",
        )
        fun hello(prefs: Map<String, Any?>): JSONObject {
            val connection = Connection(sources = null)
            val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences(prefs).instance)
            val fixture = Fixture(this, connection, config = config)
            try {
                fixture.start()
                return connection.hello.getJSONObject("logs")
            } finally { fixture.close() }
        }
        assertEquals(
            JSONObject().put("enabled", true).put("system_enabled", true).put("host", "collector.lan")
                .put("port", 1514).put("protocol", "udp").toString(),
            hello(stored).getJSONObject("saved_sink").toString(),
        )
        assertEquals("tcp", hello(stored - "log_ship_protocol").getJSONObject("saved_sink").getString("protocol"))
        for (absent in listOf(emptyMap(), stored + ("log_ship_enabled" to false), stored + ("log_ship_host" to " "))) {
            assertFalse(absent.toString(), hello(absent).has("saved_sink"))
        }
    }

    @Test fun missingGrantSendsNothingFromThePanel() = runTest {
        val connection = Connection(sources = null)
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("E", "ordinary error"))
            assertTrue(connection.reports.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun emptySourceGrantSendsNothingFromThePanel() = runTest {
        val connection = Connection(sources = JSONObject())
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("F", "no destination configured"))
            assertTrue(connection.reports.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun systemOnlyGrantRoutesCompleteSystemEventsAndLeavesAppEventsOff() = runTest {
        val connection = Connection(sources = JSONObject().put("system", 6))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("F", "app source omitted"))
            assertTrue(connection.reports.isEmpty())
            fixture.emitSystem(
                "[ ${EVENT.epochSecond}.${EVENT.nano.toString().padStart(9, '0')}  123: 456 E/AndroidRuntime ]",
                "failure password=hidden\\n    at Example.first(Example.kt:12)", "",
            )
            val record = connection.reports.single().getJSONArray("records").getJSONObject(0)
            assertEquals("system", record.getString("source"))
            assertEquals(EVENT.toString(), record.getString("timestamp"))
            assertEquals("failure password=***\n    at Example.first(Example.kt:12)", record.getString("message"))
        } finally { fixture.close() }
    }

    @Test fun oversizedUtf8EventDropsWholeRecordAndReportsTheDrop() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("W", "é".repeat(4_097)), line("W", "fits"))
            assertEquals(listOf("fits"), connection.reports.single().messages())
            assertEquals(1, connection.reports.single().getInt("dropped"))
        } finally { fixture.close() }
    }

    @Test fun utf8BatchBudgetSplitsRetainedEventsWithoutTruncation() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, connection, capacity = 100)
        try {
            fixture.start()
            val messages = (1..40).map { "$it:" + "é".repeat(4_000) }
            fixture.emit(*messages.map { line("W", it) }.toTypedArray())
            val first = connection.reports.single()
            assertTrue(first.getJSONArray("records").length() in 1..39)
            assertTrue(first.getJSONArray("records").toString().toByteArray(Charsets.UTF_8).size <= 262_144)
            connection.ack(first)
            runCurrent()
            assertEquals(2, connection.reports.size)
            assertEquals(messages, connection.reports.flatMap { it.messages() })
            assertEquals(0, connection.reports.sumOf { it.getInt("dropped") })
        } finally { fixture.close() }
    }

    @Test fun failedDeliveryIsNotReplayedWhenTheNextEventArrives() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("W", "failed once"))
            connection.reject(connection.reports.single())
            runCurrent()
            assertEquals(2, connection.reports.size)
            assertTrue(connection.reports.last().messages().isEmpty())
            assertEquals("discarded failed batch must be observable", 1, connection.reports.last().getInt("dropped"))
            connection.ack(connection.reports.last())
            runCurrent()
            fixture.emit(line("W", "later event"))
            assertEquals(listOf(listOf("failed once"), emptyList(), listOf("later event")), connection.reports.map { it.messages() })
        } finally { fixture.close() }
    }

    @Test fun acknowledgementTimeoutEndsTheGrantAndTheNextHelloCannotReuseIt() = runTest {
        val first = Connection(sources = JSONObject().put("app", 5))
        val second = Connection(sources = null)
        val fixture = Fixture(this, first, second)
        try {
            fixture.start()
            fixture.emit(line("W", "unacknowledged"))
            assertEquals(1, first.reports.size)
            advanceTimeBy(15_000)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("panel_assistant/hello", second.hello.getString("type"))
            fixture.emit(line("E", "new session has no log grant"))
            assertTrue(second.reports.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun grantedPriorityFloorSuppressesLowerPriorityCaptureEvents() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("D", "debug hidden"), line("I", "info hidden"), line("W", "warning retained"))
            assertEquals("warning must be reported even when lower priorities precede it", 1, connection.reports.size)
            assertEquals(listOf("warning retained"), connection.reports.single().messages())
            assertEquals(3, fixture.raw.size)
        } finally { fixture.close() }
    }

    @Test fun boundedQueueDropsOldestAndWaitsForTheOutstandingRequest() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("W", "outstanding"))
            assertEquals("first batch must be sent", 1, connection.reports.size)
            fixture.emit(*(1..5).map { line("W", "queued $it") }.toTypedArray())
            assertEquals("one outstanding native log request", 1, connection.reports.size)
            connection.ack(connection.reports.single())
            runCurrent()
            assertEquals(2, connection.reports.size)
            assertEquals(listOf("queued 3", "queued 4", "queued 5"), connection.reports.last().messages())
            assertEquals(2, connection.reports.last().getInt("dropped"))
        } finally { fixture.close() }
    }

    @Test fun unsentEventKeepsItsTimeAcrossReconnectWithoutReplayingTheAmbiguousBatch() = runTest {
        val first = Connection(sources = JSONObject().put("app", 5))
        val second = Connection(sources = JSONObject().put("app", 5))
        val fixture = Fixture(this, first, second)
        try {
            fixture.start()
            fixture.emit(line("W", "ambiguous sent batch"))
            assertEquals("first batch must be sent before disconnect", 1, first.reports.size)
            fixture.emit(line("E", "queued before outage"))
            first.inbound.close(IOException("socket lost before acknowledgement"))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("unsent event must survive reconnection", 1, second.reports.size)
            assertEquals(listOf("queued before outage"), second.reports.single().messages())
            val event = second.reports.single().getJSONArray("records").getJSONObject(0)
            assertEquals(EVENT.toString(), event.getString("timestamp"))
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsWithNarrowerSourcesKeepTheBatchInFlightWithoutReconnecting() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            fixture.emit(line("W", "in flight"))
            fixture.emit(line("W", "queued warning"), line("E", "queued error"))
            assertEquals(1, connection.reports.size)

            connection.apply("s1", applyArgs("rev-a", 2, JSONObject().put("app", 6)))
            runCurrent()
            val answer = connection.answers.single()
            assertEquals(listOf("s1", "applied"), listOf("command_id", "outcome").map(answer::getString))
            assertEquals("""{"id":"rev-a","revision":2}""", answer.getJSONObject("result").toString())
            // The grant changes in place: hello is still the session's only one (single() refuses a second).
            assertEquals("panel_assistant/hello", connection.hello.getString("type"))
            assertEquals(1, connection.reports.size)

            // The batch sent under the earlier grant is still this session's: its answer is accepted, nothing is dropped.
            connection.ack(connection.reports.single())
            runCurrent()
            assertEquals(listOf("queued error"), connection.reports.last().messages())
            assertEquals(0, connection.reports.last().getInt("dropped"))
            connection.ack(connection.reports.last())
            runCurrent()
            fixture.emit(line("W", "later warning"), line("E", "later error"))
            assertEquals(listOf("later error"), connection.reports.last().messages())
            assertEquals(0, connection.reports.last().getInt("dropped"))
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsThatTurnLogsOnStartCaptureWithoutReconnecting() = runTest {
        // The default policy sends nothing, so the first policy an owner saves goes from an empty grant to a floor.
        val connection = Connection(sources = JSONObject())
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            fixture.emit(line("E", "before the policy"))
            assertEquals(0, connection.reports.size)

            connection.apply("s1", applyArgs("rev-a", 2, JSONObject().put("app", 5)))
            runCurrent()
            assertEquals("applied", connection.answers.single().getString("outcome"))
            fixture.emit(line("I", "below the floor"), line("W", "first warning"))
            assertEquals("panel_assistant/hello", connection.hello.getString("type"))
            assertEquals(listOf(listOf("first warning")), connection.reports.map { it.messages() })
            assertEquals(0, connection.reports.single().getInt("dropped"))
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsThatTurnLogsOffStopCaptureAndKeepTheBatchInFlight() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            fixture.emit(line("W", "in flight"))
            fixture.emit(line("E", "queued"))
            assertEquals(1, connection.reports.size)

            connection.apply("s1", applyArgs("rev-a", 2, JSONObject()))
            runCurrent()
            assertEquals("applied", connection.answers.single().getString("outcome"))
            // The answer to the batch already sent is still accepted, and nothing more is sent.
            connection.ack(connection.reports.single())
            runCurrent()
            fixture.emit(line("E", "after logs were turned off"))
            runCurrent()
            assertEquals(listOf(listOf("in flight")), connection.reports.map { it.messages() })
            assertEquals("panel_assistant/hello", connection.hello.getString("type"))
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsWithTheLiveSourcesRestartNothingAndDropNothing() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            fixture.emit(line("W", "in flight"))
            connection.apply("s1", applyArgs("rev-a", 1, JSONObject().put("app", 5)))
            runCurrent()
            assertEquals("applied", connection.answers.single().getString("outcome"))
            connection.ack(connection.reports.single())
            runCurrent()
            fixture.emit(line("W", "after"))
            assertEquals(listOf(listOf("in flight"), listOf("after")), connection.reports.map { it.messages() })
            assertEquals(listOf(0, 0), connection.reports.map { it.getInt("dropped") })
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsRepeatAppliesOnceAndAnInvalidValueChangesNothing() = runTest {
        val connection = Connection(sources = JSONObject().put("app", 5))
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            connection.apply("s1", applyArgs("rev-a", 2, JSONObject().put("app", 6)))
            runCurrent()
            // The same id and revision again is acknowledged and changes nothing, even with other values.
            connection.apply("s2", applyArgs("rev-a", 2, JSONObject().put("app", 5)))
            runCurrent()
            assertEquals(listOf("applied", "applied"), connection.answers.map { it.getString("outcome") })
            fixture.emit(line("W", "still below the floor"), line("E", "error"))
            assertEquals(listOf(listOf("error")), connection.reports.map { it.messages() })
            connection.ack(connection.reports.single())
            runCurrent()

            val invalid = listOf(
                applyArgs("rev-b", 3, JSONObject().put("app", 9)),
                applyArgs("rev-b", 3, JSONObject().put("kernel", 5)),
                applyArgs("rev-b!", 3, JSONObject().put("app", 5)),
                applyArgs("rev-b", 0, JSONObject().put("app", 5)),
                applyArgs("rev-b", 1L shl 53, JSONObject().put("app", 5)),
                applyArgs("rev-b", 3, JSONObject().put("app", 5)).put("revision", "3"),
                applyArgs("rev-b", 3, JSONObject().put("app", 5)).put("revision", 3.5),
                applyArgs("rev-b", 3, JSONObject().put("app", 5)).put("settings", "logs"),
            )
            invalid.forEachIndexed { index, args -> connection.apply("bad$index", args) }
            runCurrent()
            assertEquals(List(invalid.size) { "refused/invalid_value" }, connection.answers.drop(2).map { it.getString("outcome") + "/" + it.optString("code") })
            assertEquals(io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsRevision("rev-a", 2), PanelAssistantSharedSettingsStore.of(config).applied())
            fixture.emit(line("W", "still below the floor"), line("E", "second error"))
            assertEquals(listOf(listOf("error"), listOf("second error")), connection.reports.map { it.messages() })

            // A key this build does not know is ignored, so a later revision can add settings.
            connection.apply("s3", applyArgs("rev-c", 3, JSONObject().put("app", 6)).also { it.getJSONObject("settings").put("theme", "dark") })
            runCurrent()
            assertEquals("applied", connection.answers.last().getString("outcome"))
        } finally { fixture.close() }
    }

    @Test fun helloOffersTheAppliedRevisionUntilThePanelSignsInToAnotherHomeAssistant() = runTest {
        val first = Connection(sources = JSONObject().put("app", 5))
        val second = Connection(sources = JSONObject().put("app", 5))
        val third = Connection(sources = JSONObject().put("app", 5))
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences(mapOf("ha_url" to "https://ha.example")).instance)
        val fixture = Fixture(this, first, second, third, sharedSettings = config)
        try {
            fixture.start()
            assertEquals("{}", first.hello.getJSONObject("shared_settings").toString())
            first.apply("s1", applyArgs("rev-a", 4, JSONObject().put("app", 6)))
            runCurrent()
            assertEquals("applied", first.answers.single().getString("outcome"))

            first.inbound.close(IOException("socket lost"))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("""{"id":"rev-a","revision":4}""", second.hello.getJSONObject("shared_settings").toString())

            assertTrue(config.setHaConnection("https://another.example", "token"))
            second.inbound.close(IOException("socket lost"))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("{}", third.hello.getJSONObject("shared_settings").toString())
        } finally { fixture.close() }
    }

    private fun applyArgs(id: String, revision: Long, sources: JSONObject): JSONObject = JSONObject()
        .put("id", id).put("revision", revision).put("settings", JSONObject().put("logs", JSONObject().put("sources", sources)))

    private class Fixture(
        private val scope: TestScope,
        vararg connections: Connection,
        capacity: Int = 3,
        config: io.panelassistant.android.Config? = null,
        /** Serve `shared_settings.apply` from this Config, as production does, and offer management for it. */
        sharedSettings: io.panelassistant.android.Config? = null,
    ) : AutoCloseable {
        private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val input = Channel<Pair<List<String>, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        private val systemInput = Channel<Pair<List<String>, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val raw = java.util.concurrent.CopyOnWriteArrayList<String>()
        private fun capture(input: Channel<Pair<List<String>, CompletableDeferred<Unit>>>, longRecords: Boolean = false) =
            LogCapture(captureScope, emptyList(), { emptyList() }, longLogcatRecords = longRecords, lineStream = { emit ->
            for ((lines, done) in input) {
                lines.forEach(emit)
                done.complete(Unit)
            }
        })
        private val capture = capture(input)
        private val systemCapture = capture(systemInput, longRecords = true)
        private val viewer = capture.subscribe(raw::add)
        private val sender = if (config != null) PanelAssistantLogs(config, capture, systemCapture)
            else PanelAssistantLogs(mapOf("app" to capture, "system" to systemCapture), { null }, capacity)
        private val pending = ArrayDeque(connections.toList())
        private var accepted = false
        private val owner = PanelAssistantTransportOwner(
            scope = scope.backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "access", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ -> pending.removeFirstOrNull() ?: throw IOException("offline") },
            workerDispatcher = StandardTestDispatcher(scope.testScheduler),
            monotonicMillis = { scope.testScheduler.currentTime },
            jitter = { 0 },
            observeForHello = { true },
            log = {},
            onConnection = { _, _ -> accepted = true; true },
            logs = sender,
            management = sharedSettings?.let {
                PanelAssistantManagement.of({ PanelAssistantManagementSnapshot("", "") }, { _, _ -> null })
            },
            sharedSettings = sharedSettings?.let(PanelAssistantSharedSettingsStore::of),
        )

        fun start() {
            owner.replaceDemand(PanelAssistantTransportDemand(CREDENTIAL, IDENTITY))
            scope.runCurrent()
            assertTrue("real owner must accept the authenticated hello before log assertions", accepted)
        }

        fun emit(vararg lines: String) = emit(input, lines)
        fun emitSystem(vararg lines: String) = emit(systemInput, lines)

        private fun emit(input: Channel<Pair<List<String>, CompletableDeferred<Unit>>>, lines: Array<out String>) {
            val done = CompletableDeferred<Unit>()
            val captured = CountDownLatch(1)
            done.invokeOnCompletion { captured.countDown() }
            check(input.trySend(lines.toList() to done).isSuccess)
            // Keep virtual acknowledgement deadlines still while the real capture IO thread emits.
            assertTrue("capture IO did not emit input", captured.await(3, TimeUnit.SECONDS))
            scope.runCurrent()
        }

        override fun close() {
            owner.close()
            viewer.close()
            capture.close()
            systemCapture.close()
            captureScope.cancel()
        }
    }

    private class Connection(private val sources: JSONObject?) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        private val sent = mutableListOf<JSONObject>()
        val hello: JSONObject get() = sent.single { it.optString("type") == "panel_assistant/hello" }
        val reports: List<JSONObject> get() = sent.filter { it.optString("type") == "panel_assistant/report_log" }

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            when (frame.getString("type")) {
                "panel_assistant/hello" -> {
                    // Like PA, grant only capabilities this panel offered; older panels still authenticate.
                    val offered = frame.getJSONArray("capabilities")
                    val grantLogs = sources != null && (0 until offered.length()).any { offered.getString(it) == "logs" }
                    val grantManagement = (0 until offered.length()).any { offered.getString(it) == "management" }
                    inbound.trySend(JSONObject().put("id", frame.getLong("id"))
                    .put("type", "result").put("success", true).put("result", JSONObject()
                        .put("protocol", 5).put("session", "session")
                        .put("integration", JSONObject().put("version", "0.3.0"))
                        .put("capabilities", JSONArray(listOfNotNull("logs".takeIf { grantLogs }, "management".takeIf { grantManagement })))
                        .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))
                        .apply { if (grantLogs) put("logs", JSONObject().put("sources", sources)) }).toString())
                }
                "ping" -> inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
                "panel_assistant/command_result" -> inbound.trySend(JSONObject().put("id", frame.getLong("id"))
                    .put("type", "result").put("success", true).put("result", JSONObject()).toString())
            }
        }

        val answers: List<JSONObject> get() = sent.filter { it.optString("type") == "panel_assistant/command_result" }

        /** Panel Assistant's `shared_settings.apply` (protocol section 25.3) on this session. */
        fun apply(commandId: String, args: JSONObject) {
            inbound.trySend(JSONObject().put("id", 1).put("type", "event").put("event", JSONObject()
                .put("kind", "manage").put("command_id", commandId).put("session", "session")
                .put("op", "shared_settings.apply").put("args", args).put("deadline_ms", 10_000)).toString())
        }

        fun ack(frame: JSONObject) {
            inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                .put("success", true).put("result", JSONObject().put("accepted", frame.getJSONArray("records").length())
                    .put("dropped", 0)).toString())
        }

        fun reject(frame: JSONObject) {
            inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                .put("success", false).put("error", JSONObject().put("code", "log_delivery_failed").put("message", "failed")).toString())
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() { inbound.close() }
    }

    private companion object {
        val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "", "")
        val IDENTITY = PanelAssistantHelloIdentity("0".repeat(64), "1.0.0-rc1", 1234)
        val EVENT: Instant = Instant.now().minusSeconds(600).let { Instant.ofEpochMilli(it.toEpochMilli()) }
        val THREADTIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        fun line(priority: String, message: String) = "${THREADTIME.format(EVENT)}  123  456 $priority Example: $message"
        fun JSONObject.messages(): List<String> = getJSONArray("records").let { records ->
            (0 until records.length()).map { records.getJSONObject(it).getString("message") }
        }
    }
}
