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
import org.junit.Assert.assertNull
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

    @Test fun oldPaSchemaRetriesReliableHelloOnceAndDeliversThroughLegacyQueue() = runTest {
        val connection = Connection(JSONObject().put("app", 5), helloRefusals = listOf("invalid_format"))
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences(mapOf(
            "log_ship_enabled" to true, "log_ship_host" to "collector.lan", "log_ship_port" to 1514,
        )).instance)
        val fixture = Fixture(this, connection, config = config)
        try {
            fixture.start()
            assertEquals(2, connection.hellos.size)
            val first = connection.hellos.first()
            val second = connection.hellos.last()
            assertEquals(1, first.getJSONObject("logs").getInt("reliable"))
            assertTrue(first.getJSONObject("logs").getString("stream").matches(Regex("[0-9a-f]{32}")))
            assertEquals(setOf("saved_sink"), second.getJSONObject("logs").keys().asSequence().toSet())
            assertEquals(first.getJSONObject("logs").getJSONObject("saved_sink").toString(),
                second.getJSONObject("logs").getJSONObject("saved_sink").toString())
            assertEquals(listOf(1L, 2L), connection.hellos.map { it.getLong("id") })
            fixture.emit(line("W", "legacy delivery after schema retry"))
            assertEquals(1, connection.reports.size)
            val report = connection.reports.single()
            assertEquals(3L, report.getLong("id"))
            assertFalse(report.has("stream"))
            assertFalse(report.has("sequence"))
            assertEquals(listOf("legacy delivery after schema retry"), report.messages())
            connection.ack(report); runCurrent()
            fixture.emit(line("W", "legacy queue still advances"))
            assertEquals(2, connection.reports.size)
            assertEquals(listOf("legacy queue still advances"), connection.reports.last().messages())
            assertTrue(connection.reports.last().getLong("id") > report.getLong("id"))
            connection.inbound.trySend(JSONObject().put("id", 2).put("type", "event")
                .put("event", JSONObject().put("kind", "session_closed").put("reason", "entry_removed")).toString())
            runCurrent()
            assertEquals("fallback subscription uses the accepted hello id", "session_closed", fixture.status.refusal)
        } finally { fixture.close() }
    }

    @Test fun malformedLegacyHelloRefusalStopsAfterOneFallback() = runTest {
        val connection = Connection(JSONObject().put("app", 5), helloRefusals = listOf("invalid_format", ""))
        val fixture = Fixture(this, connection)
        try {
            fixture.start(expectAccepted = false)
            assertEquals("exactly one compatibility retry", 2, connection.hellos.size)
            assertEquals("invalid_format", fixture.status.refusal)
            assertTrue(fixture.status.slowRetry)
            assertFalse(connection.hellos.last().getJSONObject("logs").has("reliable"))
            assertTrue(connection.reports.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun otherReliableHelloRefusalsAndMalformedFirstRefusalsDoNotFallback() = runTest {
        for (refusal in listOf("unknown_panel", "unknown_command", "")) {
            val connection = Connection(JSONObject().put("app", 5), helloRefusals = listOf(refusal))
            val fixture = Fixture(this, connection)
            try {
                fixture.start(expectAccepted = false)
                assertEquals(refusal, 1, connection.hellos.size)
                assertEquals(refusal.ifEmpty { "invalid_format" }, fixture.status.refusal)
            } finally { fixture.close() }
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

    @Test fun aTagWithAControlCharacterIsSentInAFormEveryPanelAssistantAccepts() = runTest {
        val connection = Connection(sources = JSONObject().put("system", 4))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emitSystem(systemLine("W", "Vendor\tHAL\u0001x", "kept"), "")
            val record = connection.reports.single().getJSONArray("records").getJSONObject(0)
            assertEquals("Vendor HAL x", record.getString("tag"))
            assertEquals("kept", record.getString("message"))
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

    @Test fun aLateAnswerKeepsTheSessionAndEachRecordIsDeliveredOnce() = runTest {
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, connection)
        val receiver = Receiver(connection)
        try {
            fixture.start()
            advanceTimeBy(20_000)
            fixture.emit(line("W", "before the freeze"))
            advanceTimeBy(20_000); runCurrent()
            receiver.deliver(connection.reports.single())
            runCurrent()
            fixture.emit(line("W", "after the freeze"))
            assertEquals("the late answer was not taken", 2, connection.reports.size)
            receiver.deliver(connection.reports.last())
            advanceTimeBy(60_000); runCurrent()
            assertEquals(listOf("before the freeze", "after the freeze"), receiver.stored)
            assertEquals(2, connection.reports.size)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, fixture.status.phase)
        } finally { fixture.close() }
    }

    @Test fun aBatchThatIsNeverAnsweredIsSentAgainAndLoggingGoesOn() = runTest {
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, connection)
        val receiver = Receiver(connection)
        try {
            fixture.start()
            fixture.emit(line("W", "stored without an answer"))
            receiver.deliver(connection.reports.single(), answer = false)
            advanceTimeBy(59_999); runCurrent()
            assertEquals("not before the wait is over", 1, connection.reports.size)
            advanceTimeBy(1); runCurrent()
            val (first, again) = connection.reports
            assertEquals(first.getLong("sequence"), again.getLong("sequence"))
            assertEquals(first.getJSONArray("records").toString(), again.getJSONArray("records").toString())
            receiver.deliver(again)
            runCurrent()
            fixture.emit(line("W", "later"))
            assertEquals(3, connection.reports.size)
            // A stale answer to the first request settles nothing: the newer batch still waits for its own.
            connection.ack(first)
            runCurrent()
            fixture.emit(line("W", "last"))
            assertEquals(3, connection.reports.size)
            receiver.deliver(connection.reports.last())
            runCurrent()
            assertEquals(4, connection.reports.size)
            receiver.deliver(connection.reports.last())
            runCurrent()
            assertEquals(listOf("stored without an answer", "later", "last"), receiver.stored)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, fixture.status.phase)
        } finally { fixture.close() }
    }

    @Test fun aSocketThatAnswersNothingStillEndsByThePing() = runTest {
        val first = Connection(JSONObject().put("app", 5), reliable = true, answerPings = false)
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, second)
        try {
            fixture.start()
            advanceTimeBy(1_000)
            fixture.emit(line("W", "never answered"))
            advanceTimeBy(43_999); runCurrent()
            assertTrue("ended before the ping's limit", second.hellos.isEmpty())
            advanceTimeBy(1_001); runCurrent() // the ping at 30 s has 15 s, then the reconnect delay
            assertEquals(1, second.hellos.size)
            assertEquals(listOf("never answered"), second.reports.single().messages())
        } finally { fixture.close() }
    }

    /** Panel Assistant discards a reliable batch without an answer when logs were turned off before it was delivered. */
    @Test(timeout = 20_000) fun logsTurnedOffAndOnDeliverTheUnansweredBatchOnce() = runTest {
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        val receiver = Receiver(connection)
        try {
            fixture.start()
            fixture.emit(line("W", "in flight"))
            connection.apply("s1", applyArgs("rev-a", 2, JSONObject()))
            // Also fails when a resend that cannot go out keeps the transport loop spinning.
            advanceTimeBy(120_000); runCurrent()
            assertEquals(1, connection.reports.size)
            connection.apply("s2", applyArgs("rev-b", 3, JSONObject().put("app", 5)))
            runCurrent()
            assertEquals(listOf("applied", "applied"), connection.answers.map { it.getString("outcome") })
            assertEquals(2, connection.reports.size)
            receiver.deliver(connection.reports.last())
            runCurrent()
            fixture.emit(line("W", "later"))
            receiver.deliver(connection.reports.last())
            advanceTimeBy(120_000); runCurrent()
            assertEquals(listOf("in flight", "later"), receiver.stored)
            assertEquals(3, connection.reports.size)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, fixture.status.phase)
        } finally { fixture.close() }
    }

    /** Panel Assistant 1.0 cannot tell a repeated batch from a new one, so it is never sent twice. */
    @Test fun aLateAnswerFromAPanelAssistantWithoutReliableBatchesIsWaitedFor() = runTest {
        val connection = Connection(JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            advanceTimeBy(20_000)
            fixture.emit(line("W", "before the freeze"))
            fixture.emit(line("W", "queued"))
            advanceTimeBy(20_000); runCurrent()
            assertEquals(1, connection.reports.size)
            connection.ack(connection.reports.single())
            runCurrent()
            assertEquals(listOf(listOf("before the freeze"), listOf("queued")), connection.reports.map { it.messages() })
            assertEquals(0, connection.reports.sumOf { it.getInt("dropped") })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, fixture.status.phase)
        } finally { fixture.close() }
    }

    @Test fun aBatchWithoutReliableDeliveryThatIsNeverAnsweredIsCountedAsDropped() = runTest {
        val connection = Connection(JSONObject().put("app", 5))
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("W", "never answered"))
            fixture.emit(line("W", "queued"))
            advanceTimeBy(59_999); runCurrent()
            assertEquals(1, connection.reports.size)
            advanceTimeBy(1); runCurrent()
            assertEquals(listOf(listOf("never answered"), listOf("queued")), connection.reports.map { it.messages() })
            assertEquals(1, connection.reports.last().getInt("dropped"))
            // An answer to the batch given up does not end the wait for the current one.
            connection.ack(connection.reports.first())
            runCurrent()
            fixture.emit(line("W", "later"))
            assertEquals(2, connection.reports.size)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, fixture.status.phase)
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

    @Test fun sharedSettingsNarrowAReliableSpoolInTheSessionOnTheSameStream() = runTest {
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            fixture.emit(line("W", "before the change"))
            val first = connection.reports.single()
            connection.ack(first)
            runCurrent()

            connection.apply("s1", applyArgs("rev-a", 2, JSONObject().put("app", 6)))
            runCurrent()
            assertEquals("applied", connection.answers.single().getString("outcome"))
            fixture.emit(line("W", "below the new floor"), line("E", "after the change"))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(listOf("before the change"), listOf("after the change")), connection.reports.map { it.messages() })
            assertEquals(first.getString("stream"), connection.reports.last().getString("stream"))
            assertEquals("panel_assistant/hello", connection.hello.getString("type"))
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsNarrowingAReliableBatchInFlightKeepsItsAcknowledgement() = runTest {
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config)
        try {
            fixture.start()
            fixture.emit(line("W", "removed warning"), line("E", "retained error"), line("W", "queued warning"))
            val first = connection.reports.single()
            connection.apply("s1", applyArgs("rev-new", 2, JSONObject().put("app", 6)))
            runCurrent()
            assertEquals("applied", connection.answers.single().getString("outcome"))
            // The batch sent before the change is acknowledged as sent; nothing in it is selected again.
            connection.ack(first)
            runCurrent()
            advanceTimeBy(1_001)
            runCurrent()
            val again = connection.reports.drop(1).flatMap { it.messages() }
            assertTrue("acknowledged records sent again: $again", first.messages().none { it in again })
            assertTrue("a queued record below the new floor was sent: $again", "queued warning" !in again)
        } finally { fixture.close() }
    }

    @Test fun sharedSettingsAnswerFailedWhenTheSpoolCannotRecordTheNewFloors() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("shared-settings-spool").toFile()
        val preserved = java.io.File(directory.parentFile, directory.name + "-preserved")
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val fixture = Fixture(this, connection, sharedSettings = config, spoolDirectory = directory)
        try {
            fixture.start()
            assertTrue(directory.renameTo(preserved))
            directory.writeText("storage unavailable")
            connection.apply("s1", applyArgs("rev-new", 2, JSONObject().put("app", 6)))
            runCurrent()
            // A repeat of the same revision is tried again, not answered from a record of a change that never took.
            connection.apply("s2", applyArgs("rev-new", 2, JSONObject().put("app", 6)))
            runCurrent()
            assertEquals(listOf("failed", "failed"), connection.answers.map { it.getString("outcome") })
            assertEquals(null, PanelAssistantSharedSettingsStore.of(config).applied())
            assertTrue(directory.delete() && preserved.renameTo(directory))
            connection.apply("s3", applyArgs("rev-new", 2, JSONObject().put("app", 6)))
            runCurrent()
            assertEquals("applied", connection.answers.last().getString("outcome"))
            fixture.emit(line("W", "below the new floor"), line("E", "allowed"))
            assertEquals(listOf("allowed"), connection.reports.single().messages())
            assertEquals(mapOf("app" to 6), afterPowerCut(directory).grant)
        } finally { fixture.close(); directory.deleteRecursively(); preserved.deleteRecursively() }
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

    @Test fun reliableLostAcknowledgementReplaysIdenticalBatchAfterReconnect() = runTest {
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, second)
        try {
            fixture.start()
            assertEquals(1, first.hello.getJSONObject("logs").optInt("reliable"))
            fixture.emit(line("W", "ambiguous reliable batch"))
            val original = first.reports.single()
            first.inbound.close(IOException("lost acknowledgement"))
            runCurrent()
            fixture.emit(line("W", "captured offline"))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("ambiguous batch must be resent", 1, second.reports.size)
            assertEquals(original.getJSONArray("records").toString(), second.reports.single().getJSONArray("records").toString())
            assertEquals(original.getLong("sequence"), second.reports.single().getLong("sequence"))
            assertEquals(original.getString("stream"), second.reports.single().getString("stream"))
            second.ack(second.reports.single())
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf("captured offline"), second.reports.last().messages())
        } finally { fixture.close() }
    }

    /** 1.1.0-rc1 kept a tag as captured, so its unsent batch would be refused by the same Panel Assistant for ever. */
    @Test fun aQueueSavedByAnOlderAppIsDeliveredAfterTheUpdateWithItsTagsCleaned() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-old").toFile()
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory)
        try {
            fixture.start()
            fixture.emit(line("W", "selected"))
            first.inbound.close(IOException("refused"))
            runCurrent()
            fixture.emit(line("E", "queued"))
        } finally { fixture.close() }
        // The older app saved the stream, the sequences used on it and the batch in flight.
        val journal = java.io.File(directory, "journal")
        val saved = JSONObject(journal.readLines().last())
        val used = "0".repeat(32)
        saved.getJSONObject("meta").put("stream", used).put("sequence", 8)
            .put("pending", JSONObject().put("ids", JSONArray(listOf(1))).put("sequence", 7).put("dropped", 0).put("overflow", 0))
        journal.writeText(saved.toString().replace("\"tag\":\"Example\"", "\"tag\":\"Vendor\\tHAL\\u0001x\"") + "\n")
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val updated = Fixture(this, second, spoolDirectory = directory)
        try {
            updated.start()
            val report = second.reports.single()
            assertEquals(listOf("selected", "queued"), report.messages())
            assertFalse("sequences used on the old stream would be taken for repeats", report.getString("stream") == used)
            assertEquals(setOf("Vendor HAL x"), report.getJSONArray("records").let { records ->
                (0 until records.length()).map { records.getJSONObject(it).getString("tag") }.toSet()
            })
        } finally { updated.close(); directory.deleteRecursively() }
    }

    @Test fun undeliveredRecordsSurviveACleanRestartAndAreSentOnce() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs").toFile()
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory)
        var original: JSONObject? = null
        try {
            fixture.start()
            fixture.emit(line("W", "password=never-persist-this"))
            original = first.reports.single()
            first.inbound.close(IOException("Core stopped"))
            runCurrent()
            fixture.emit(line("E", "offline process marker"))
        } finally { fixture.close() }
        assertFalse(directory.walkTopDown().filter { it.isFile }.any { it.readText().contains("never-persist-this") })
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val restarted = Fixture(this, second, spoolDirectory = directory)
        try {
            restarted.start()
            val replay = second.reports.single()
            assertEquals(original!!.messages() + "offline process marker", replay.messages())
            assertFalse("a restart cannot know which sequences were used", original!!.getString("stream") == replay.getString("stream"))
            second.ack(replay)
            runCurrent()
        } finally { restarted.close() }
        val third = Connection(JSONObject().put("app", 5), reliable = true)
        val again = Fixture(this, third, spoolDirectory = directory)
        try {
            again.start()
            assertTrue("acknowledged batches stay removed after restart", third.reports.isEmpty())
            again.emit(line("W", "new event"))
            assertEquals(listOf("new event"), third.reports.single().messages())
        } finally { again.close(); directory.deleteRecursively() }
    }

    /** Each forced write wears the panel's flash, so a panel whose records are being delivered makes none. */
    @Test fun aConnectedPanelWritesNothingWhileItsRecordsAreDelivered() = runTest {
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-connected").toFile()
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, connection, spoolDirectory = directory, spoolSync = { syncs.incrementAndGet() })
        try {
            fixture.start()
            val before = syncs.get()
            advanceTimeBy(10_000) // so a record is on its way each time the regular save looks
            repeat(120) { index ->
                fixture.emit(line("W", "event $index"))
                advanceTimeBy(10_000)
                connection.ack(connection.reports.last())
                advanceTimeBy(5_000)
                runCurrent()
            }
            assertEquals((0 until 120).map { "event $it" }, connection.reports.flatMap { it.messages() })
            assertEquals("30 minutes of delivered records", before, syncs.get())
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    @Test fun anOutageIsSavedEveryFiveMinutesAndClearedOnceDelivered() = runTest {
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-outage").toFile()
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory, spoolSync = { syncs.incrementAndGet() })
        try {
            fixture.start()
            first.inbound.close(IOException("Core stopped")); runCurrent()
            val before = syncs.get()
            for (minute in 1..12) {
                fixture.emit(line("W", "minute $minute"))
                advanceTimeBy(60_000); runCurrent()
            }
            assertTrue("one write in five minutes: ${syncs.get() - before}", syncs.get() - before in 1..3)
            val kept = afterPowerCut(directory).drain()
            assertTrue("a power cut loses at most five minutes: $kept", kept.size >= 7)
            assertEquals((1..kept.size).map { "minute $it" }, kept)

            val saved = syncs.get()
            fixture.enqueueConnection(second); fixture.nudge(); runCurrent()
            repeat(5) {
                while (second.reports.size > second.acked) { second.ack(second.reports[second.acked]); runCurrent() }
                advanceTimeBy(1_000); runCurrent()
            }
            assertEquals((1..12).map { "minute $it" }, second.reports.flatMap { it.messages() })
            repeat(2) { advanceTimeBy(PanelAssistantLogs.SAVE_MS); runCurrent() }
            assertEquals("the delivered records are cleared with one write", saved + 1, syncs.get())
            assertEquals(emptyList<String>(), afterPowerCut(directory).drain())
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    @Test fun recordsPanelAssistantCannotDeliverAreSavedWhileConnected() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-refused").toFile()
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, connection, spoolDirectory = directory)
        try {
            fixture.start()
            fixture.emit(line("W", "the collector is down"))
            repeat(610) {
                if (connection.reports.size > connection.acked) { connection.acked = connection.reports.size; connection.reject(connection.reports.last()) }
                runCurrent(); advanceTimeBy(1_000); runCurrent()
            }
            assertEquals(1, connection.hellos.size)
            assertEquals(listOf("the collector is down"), afterPowerCut(directory).drain())
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    @Test fun reliableWrongEchoAndErrorsRetainTheExactSelectedBatch() = runTest {
        val connection = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, connection)
        try {
            fixture.start()
            fixture.emit(line("W", "one selected batch"))
            val first = connection.reports.single()
            connection.ack(JSONObject(first.toString()).put("sequence", first.getLong("sequence") + 1))
            runCurrent()
            advanceTimeBy(1_000); runCurrent()
            assertEquals(2, connection.reports.size)
            assertEquals(first.getLong("sequence"), connection.reports.last().getLong("sequence"))
            connection.reject(connection.reports.last())
            runCurrent()
            advanceTimeBy(1_000); runCurrent()
            assertEquals(3, connection.reports.size)
            assertEquals(first.getJSONArray("records").toString(), connection.reports.last().getJSONArray("records").toString())
        } finally { fixture.close() }
    }

    @Test fun liveEventsPrecedePacedBackfillAfterPendingReplay() = runTest {
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, second)
        try {
            fixture.start()
            fixture.emit(line("W", "pending"))
            fixture.emit(*(1..450).map { line("W", "backfill $it") }.toTypedArray())
            first.inbound.close(IOException("restart")); runCurrent()
            advanceTimeBy(1_000); runCurrent()
            fixture.emit(line("W", "live priority"))
            second.ack(second.reports.single()); runCurrent()
            assertEquals(listOf("live priority"), second.reports.last().messages())
            second.ack(second.reports.last()); runCurrent()
            assertEquals((1..200).map { "backfill $it" }, second.reports.last().messages())
            second.ack(second.reports.last()); runCurrent()
            assertEquals("backfill waits a second", 3, second.reports.size)
            advanceTimeBy(999); runCurrent()
            assertEquals(3, second.reports.size)
            advanceTimeBy(1); runCurrent()
            assertEquals((201..400).map { "backfill $it" }, second.reports.last().messages())
        } finally { fixture.close() }
    }

    @Test fun authorityAndTightenedGrantPurgeBeforeAnyReplay() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-policy").toFile()
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory)
        try { fixture.start(); fixture.emit(line("W", "old warning"), line("E", "allowed error")) }
        finally { fixture.close() }
        val second = Connection(JSONObject().put("app", 6), reliable = true)
        val narrowed = Fixture(this, second, spoolDirectory = directory)
        try {
            narrowed.start()
            assertEquals(listOf("allowed error"), second.reports.single().messages())
            assertEquals(listOf("allowed error"), afterPowerCut(directory).drain())
            narrowed.sender.authority(CREDENTIAL.copy(refreshToken = "different-owner"))
            assertFalse("old policy must not survive an authority change", narrowed.sender.hello().getString("stream") == first.hello.getJSONObject("logs").getString("stream"))
            assertEquals(null, narrowed.sender.next(50, 1_000, "new session"))
            assertEquals("nor its records on disk", emptyList<String>(), afterPowerCut(directory).drain())
        } finally { narrowed.close(); directory.deleteRecursively() }
    }

    /** Production's spool writer thread, a sync that can be held, and a session that acknowledges on request. */
    private class Stall(scope: TestScope, sources: JSONObject) {
        val directory: java.io.File = java.nio.file.Files.createTempDirectory("panel-logs-stall").toFile()
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writerSyncs = java.util.concurrent.atomic.AtomicInteger()
        /** A sync on a thread with this name stalls once, as the writer's does when [armed]. */
        val controlArmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val connection = Connection(sources, reliable = true)
        val fixture = Fixture(scope, connection, spoolDirectory = directory, spoolWriter = null, spoolSync = { out ->
            if (Thread.currentThread().name == "panel-log-spool") {
                writerSyncs.incrementAndGet()
                if (armed.compareAndSet(true, false)) { stalled.countDown(); release.await(10, TimeUnit.SECONDS) }
            }
            if (Thread.currentThread().name == "control" && controlArmed.compareAndSet(true, false)) {
                stalled.countDown(); release.await(10, TimeUnit.SECONDS)
            }
            out.fd.sync()
        })
        private val testScope = scope
        /** Hold the writer in a save, which writes what was already waiting at the one before. */
        fun holdWriter(waiting: String) {
            armed.set(true)
            fixture.emit(line("W", waiting), settle = false)
            repeat(2) { fixture.sender.save() }
            assertTrue("the writer must reach the stalled sync", stalled.await(5, TimeUnit.SECONDS))
        }
        fun delivered() = connection.reports.flatMap { it.messages() }
        fun overflow() = connection.reports.sumOf { it.optJSONObject("drops")?.optLong("spool_overflow") ?: 0L }
        /** Run the transport loop, acknowledging each report once, until [done] or 10 s. */
        fun settle(done: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!done() && System.nanoTime() < deadline) {
                testScope.runCurrent()
                if (connection.reports.size == connection.acked + 1) connection.ack(connection.reports.last())
                Thread.sleep(5)
            }
        }
        fun close() { release.countDown(); fixture.close(); directory.deleteRecursively() }
    }

    /**
     * A spool write that stalls on disk holds up neither capture thread, its own or the other, nor the
     * transport loop; an acknowledgement taken meanwhile is applied before the next selection, and what was
     * captured meanwhile is queued in order once the stall ends.
     */
    @Test fun aStalledSpoolWriteBlocksNeitherCaptureNorTheSender() = runTest {
        val rig = Stall(this, JSONObject().put("app", 5).put("system", 5))
        val fixture = rig.fixture
        val connection = rig.connection
        try {
            fixture.start()
            fixture.emit(line("W", "in flight across the stall"))
            val deadline = System.nanoTime() + 5_000_000_000L
            while (connection.reports.isEmpty() && System.nanoTime() < deadline) { runCurrent(); Thread.sleep(5) }
            val first = connection.reports.single()
            // Unsettled: the transport loop stays idle, so the stall is the writer's own.
            rig.holdWriter("written during the stall")
            val before = rig.writerSyncs.get()
            // The batch in flight is acknowledged while the writer holds the spool.
            connection.ack(first)
            runCurrent()
            // Each emit returns only once its capture thread has handed every line on.
            fixture.emit(*(1..50).map { line("W", "app $it") }.toTypedArray(), timeoutSeconds = 2, settle = false)
            val system = (1..50).map { "[ 1794011128.${100 + it} 456: 456 E/SystemTag ]\nsystem $it\n" }
            fixture.emitSystem(*system.flatMap { it.split("\n") }.toTypedArray(), timeoutSeconds = 2, settle = false)
            val sender = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val next = sender.submit<JSONObject?> { fixture.sender.next(90, 0, "probe") }
                val answer = runCatching { next.get(2, TimeUnit.SECONDS) }
                assertTrue("the sender must not wait for the stalled write", answer.isSuccess)
                assertEquals("nothing is selectable while the writer holds the spool", null, answer.getOrNull())
            } finally { sender.shutdownNow() }
            rig.release.countDown()
            rig.settle { rig.delivered().size >= 102 }
            assertEquals(
                listOf("in flight across the stall", "written during the stall") + (1..50).map { "app $it" } + (1..50).map { "system $it" },
                rig.delivered(),
            )
            assertEquals("the acknowledged batch is not sent again", first.getLong("sequence") + 1, connection.reports[1].getLong("sequence"))
            assertTrue("nothing more than clearing what was saved: ${rig.writerSyncs.get() - before}", rig.writerSyncs.get() - before <= 1)
        } finally { rig.close() }
    }

    /** A control call waiting for the writer's group holds no lock the sender needs (shared settings regrant, 20261202T200020Z). */
    @Test fun aRegrantWaitingForTheWriterDoesNotHoldTheSender() = runTest {
        val rig = Stall(this, JSONObject().put("app", 5))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            rig.fixture.start()
            val lease = rig.fixture.sender.lease()
            rig.holdWriter("written during the stall")
            val regrant = pool.submit<Boolean> { rig.fixture.sender.regrant(lease, mapOf("app" to 6)) }
            Thread.sleep(100)
            val sender = pool.submit<Boolean> {
                rig.fixture.sender.deadline()
                rig.fixture.sender.next(91, 0, "probe") == null
            }
            val answer = runCatching { sender.get(2, TimeUnit.SECONDS) }
            assertTrue("the sender waited behind the regrant", answer.isSuccess && answer.getOrThrow())
            assertFalse("the regrant is still waiting for the writer", regrant.isDone)
            rig.release.countDown()
            assertTrue(regrant.get(5, TimeUnit.SECONDS))
        } finally { pool.shutdownNow(); rig.close() }
    }

    /** A regrant waiting for a busy capture's lock to resubscribe holds no lock the sender needs (20261202T202850Z). */
    @Test fun aRegrantWaitingOnACaptureDoesNotHoldTheSender() = runTest {
        val rig = Stall(this, JSONObject().put("app", 5))
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val capture = Thread { synchronized(rig.fixture.appCapture) { held.countDown(); release.await(10, TimeUnit.SECONDS) } }
        val control = java.util.concurrent.Executors.newSingleThreadExecutor()
        val sender = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            rig.fixture.start()
            val lease = rig.fixture.sender.lease()
            capture.start()
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val regrant = control.submit<Boolean> { rig.fixture.sender.regrant(lease, mapOf("app" to 6)) }
            Thread.sleep(200)
            assertFalse("the regrant is waiting on the capture", regrant.isDone)
            val probe = sender.submit<Boolean> {
                rig.fixture.sender.deadline()
                rig.fixture.sender.lease()
                rig.fixture.sender.next(91, 0, "probe") == null
            }
            val answer = runCatching { probe.get(2, TimeUnit.SECONDS) }
            assertTrue("the sender waited behind the regrant's subscription", answer.isSuccess && answer.getOrThrow())
            release.countDown()
            assertTrue(regrant.get(5, TimeUnit.SECONDS))
        } finally { release.countDown(); capture.join(5_000); control.shutdownNow(); sender.shutdownNow(); rig.close() }
    }

    /** A regrant's own spool commit holds no lock the sender needs (shared settings regrant, 20261202T200832Z). */
    @Test fun aRegrantsOwnSpoolWriteDoesNotHoldTheSender() = runTest {
        val rig = Stall(this, JSONObject().put("app", 5))
        val control = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "control") }
        val sender = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            rig.fixture.start()
            val lease = rig.fixture.sender.lease()
            rig.controlArmed.set(true)
            val regrant = control.submit<Boolean> { rig.fixture.sender.regrant(lease, mapOf("app" to 6)) }
            assertTrue("the regrant must reach its own stalled sync", rig.stalled.await(5, TimeUnit.SECONDS))
            val probe = sender.submit<Boolean> {
                rig.fixture.sender.deadline()
                rig.fixture.sender.lease()
                rig.fixture.sender.next(91, 0, "probe") == null
            }
            val answer = runCatching { probe.get(2, TimeUnit.SECONDS) }
            assertTrue("the sender waited behind the regrant's write", answer.isSuccess && answer.getOrThrow())
            rig.release.countDown()
            assertTrue(regrant.get(5, TimeUnit.SECONDS))
        } finally { control.shutdownNow(); sender.shutdownNow(); rig.close() }
    }

    /** A control call waits for the writer's current group only, not for a capture that keeps it busy. */
    @Test fun aControlCallIsNotHeldByACaptureThatKeepsTheWriterBusy() = runTest {
        val rig = Stall(this, JSONObject().put("app", 5))
        val producing = java.util.concurrent.atomic.AtomicBoolean(true)
        val producer = Thread {
            var n = 0
            while (producing.get()) rig.fixture.emit(*(1..50).map { line("W", "burst ${n++}") }.toTypedArray(), settle = false)
        }
        try {
            rig.fixture.start()
            producer.start()
            Thread.sleep(300)
            val control = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                // It queues what was staged when it was called; held behind the writer, it would wait as long as
                // the capture runs.
                val disconnected = control.submit { rig.fixture.sender.disconnect() }
                val answer = runCatching { disconnected.get(5, TimeUnit.SECONDS) }
                assertTrue("disconnect waited for the capture to stop", answer.isSuccess && producing.get())
            } finally { control.shutdownNow() }
        } finally { producing.set(false); producer.join(5_000); rig.close() }
    }

    /** Records pushed out while the writer is stalled, at the staging bound and then the spool's, are all counted. */
    @Test fun recordsLostWhileTheWriterIsStalledAreCountedAsOverflow() = runTest {
        val rig = Stall(this, JSONObject().put("app", 5))
        try {
            rig.fixture.start()
            rig.holdWriter("first")
            // About 2.1 MB staged: more than the 2 MiB staging bound.
            rig.fixture.emit(*(1..300).map { line("W", "$it:" + "x".repeat(7_000)) }.toTypedArray(), timeoutSeconds = 10, settle = false)
            rig.release.countDown()
            rig.settle { rig.delivered().size + rig.overflow() >= 301 }
            assertTrue("some records were lost: ${rig.overflow()}", rig.overflow() > 0)
            assertEquals("every record is delivered or counted", 301L, rig.delivered().size + rig.overflow())
            assertEquals("the newest record survives", "300", rig.delivered().last().substringBefore(':'))
        } finally { rig.close() }
    }

    @Test fun aDamagedFileCostsOnlyWhatFollowsTheDamageAndIsReplacedByTheNextSave() {
        /** A whole line, with a record of its own, after [change]. */
        fun line(change: (meta: JSONObject, record: JSONObject) -> Unit): String {
            val meta = JSONObject().put("authority", "owner").put("grant", JSONObject().put("app", 5))
            val record = record("malformed").record
            change(meta, record)
            return "${JSONObject().put("meta", meta).put("remove", JSONArray()).put("add", JSONArray().put(JSONObject().put("id", 99).put("record", record)))}\n"
        }
        val damages = listOf("{\"meta\":", "{\"meta\":{}}\n", "\u0000\u0000\u0000\n", "\u0000\u0000\n{\"meta\":{}}\n",
            line { meta, _ -> meta.remove("authority") }, line { meta, _ -> meta.getJSONObject("grant").put("app", "?") }) +
            listOf("timestamp", "source", "priority", "tag", "pid", "message").map { field -> line { _, record -> record.remove(field) } }
        val outcomes = damages.map { damage ->
            val directory = java.nio.file.Files.createTempDirectory("panel-logs-torn").toFile()
            try {
                PanelLogSpool(directory).apply {
                    authority("owner"); policy(mapOf("app" to 5)); append(listOf(record("before"))); save(connected = false)
                }
                java.io.File(directory, "journal").appendText(damage)
                runCatching {
                    val grant = PanelLogSpool(directory).run { append(listOf(record("after"))); save(connected = false); grant }
                    "$grant " + PanelLogSpool(directory).run { authority("owner"); drain() }
                }.getOrElse { it.toString() }
            } finally { directory.deleteRecursively() }
        }
        assertEquals(damages.map { "{app=5} [before, after]" }, outcomes)
    }

    @Test fun aReconnectPartWayThroughSavedRecordsWritesNothing() = runTest {
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-flapping").toFile()
        val (first, second, third) = List(3) { Connection(JSONObject().put("app", 5), reliable = true) }
        val fixture = Fixture(this, first, spoolDirectory = directory, spoolSync = { syncs.incrementAndGet() })
        try {
            fixture.start()
            first.inbound.close(IOException("Core stopped")); runCurrent()
            val lines = (1..PanelAssistantLogs.BATCH_RECORDS + 1).map { "event $it" }
            fixture.emit(*lines.map { line("W", it) }.toTypedArray())
            advanceTimeBy(300_000); runCurrent()
            assertEquals(lines, afterPowerCut(directory).drain())

            val saved = syncs.get()
            fixture.enqueueConnection(second); fixture.nudge(); runCurrent()
            second.ack(second.reports.single()); runCurrent()
            second.inbound.close(IOException("link lost")); runCurrent()
            fixture.enqueueConnection(third); fixture.nudge(); runCurrent()
            assertEquals("one record is still to be delivered", saved, syncs.get())
            advanceTimeBy(1_000); runCurrent()
            third.ack(third.reports.single()); runCurrent()
            assertEquals(lines, (second.reports + third.reports).flatMap { it.messages() })
            repeat(2) { advanceTimeBy(PanelAssistantLogs.SAVE_MS); runCurrent() }
            assertEquals("the delivered records are cleared with one write", saved + 1, syncs.get())
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    @Test fun deliveredRecordsLeaveTheFileAtTheNextRegularSave() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-progress").toFile()
        try {
            PanelLogSpool(directory).apply {
                authority("owner"); append((0..PanelAssistantLogs.BATCH_RECORDS).map { record("event $it") }); save(connected = false)
                select(0)!!.let { acknowledge(it.getString("stream"), it.getLong("sequence")) }
                save(connected = true)
            }
            assertEquals(listOf("event ${PanelAssistantLogs.BATCH_RECORDS}"), afterPowerCut(directory).drain())
        } finally { directory.deleteRecursively() }
    }

    @Test fun aLossReportedAfterSavedRecordsIsClearedWithThemInOneWrite() = runTest {
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-loss").toFile()
        val (first, second, third) = List(3) { Connection(JSONObject().put("app", 5), reliable = true) }
        val fixture = Fixture(this, first, spoolDirectory = directory, spoolSync = { syncs.incrementAndGet() })
        try {
            fixture.start()
            first.inbound.close(IOException("Core stopped")); runCurrent()
            fixture.emit(line("W", "saved"))
            advanceTimeBy(300_000); runCurrent()
            fixture.enqueueConnection(second); fixture.nudge(); runCurrent()
            val saved = syncs.get()
            fixture.emit(line("W", "é".repeat(4_097)))
            second.ack(second.reports.single()); runCurrent()
            fixture.emit(line("W", "carries the loss"))
            assertEquals(listOf(0, 1), second.reports.map { it.getInt("dropped") })
            second.ack(second.reports.last()); runCurrent()
            repeat(2) { advanceTimeBy(PanelAssistantLogs.SAVE_MS); runCurrent() }
            assertEquals(saved + 1, syncs.get())
        } finally { fixture.close() }
        val restarted = Fixture(this, third, spoolDirectory = directory)
        try {
            restarted.start()
            assertEquals(emptyList<Int>(), third.reports.map { it.getInt("dropped") })
        } finally { restarted.close(); directory.deleteRecursively() }
    }

    /** A live record goes ahead of a saved one and takes the loss count with it. */
    @Test fun aLossReportedWhileASavedRecordStillWaitsIsNotReportedAgain() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-loss-first").toFile()
        try {
            PanelLogSpool(directory).apply {
                authority("owner"); append(listOf(record("saved")), invalid = 1); save(connected = false)
                append(listOf(PanelLogSpool.Admission(record("live").record, live = true)))
                val sent = select(0)!!
                assertEquals(listOf("live") to 1, sent.messages() to sent.getInt("dropped"))
                assertTrue(acknowledge(sent.getString("stream"), sent.getLong("sequence")))
                save(connected = true)
            }
            val again = afterPowerCut(directory).select(0)!!
            assertEquals(listOf("saved") to 0, again.messages() to again.getInt("dropped"))
        } finally { directory.deleteRecursively() }
    }

    /** A new loss of the other kind, or more of the same, must not hide that the saved one was reported. */
    @Test fun aReportedLossIsNotReportedAgainWhenANewOneOfTheOtherKindFollows() {
        for (evictedFirst in listOf(true, false)) {
            val directory = java.nio.file.Files.createTempDirectory("panel-logs-loss-kinds").toFile()
            try {
                PanelLogSpool(directory).apply {
                    fun lose(evicted: Boolean, records: List<PanelLogSpool.Admission> = emptyList()) =
                        append(records, invalid = if (evicted) 0 else 1, lost = if (evicted) 1 else 0)
                    authority("owner"); lose(evictedFirst, listOf(record("saved"))); save(connected = false)
                    append(listOf(PanelLogSpool.Admission(record("live").record, live = true)))
                    val sent = select(0)!!
                    assertEquals(listOf("live") to 1, sent.messages() to sent.getInt("dropped"))
                    assertTrue(acknowledge(sent.getString("stream"), sent.getLong("sequence")))
                    lose(!evictedFirst); save(connected = true)
                }
                val again = afterPowerCut(directory).select(0)!!
                assertEquals("evicted first: $evictedFirst", if (evictedFirst) 0 else 1, again.getJSONObject("drops").getInt("spool_overflow"))
                assertEquals(1, again.getInt("dropped"))
            } finally { directory.deleteRecursively() }
        }
    }

    /** The app before this one saved every loss as it happened, with or without a record. */
    @Test fun aLossSavedWithoutARecordIsReportedOnce() = runTest {
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-loss-only").toFile()
        val (first, second, third) = List(3) { Connection(JSONObject().put("app", 5), reliable = true) }
        Fixture(this, first, spoolDirectory = directory).run { try { start() } finally { close() } }
        val journal = java.io.File(directory, "journal")
        val saved = JSONObject(journal.readLines().last())
        saved.getJSONObject("meta").put("overflow", 2)
        journal.writeText("$saved\n")
        val updated = Fixture(this, second, spoolDirectory = directory, spoolSync = { syncs.incrementAndGet() })
        try {
            updated.start()
            assertEquals(2, second.reports.single().getInt("dropped"))
            second.ack(second.reports.last()); runCurrent()
            updated.emit(line("W", "later"))
            second.ack(second.reports.last()); runCurrent()
            repeat(2) { advanceTimeBy(PanelAssistantLogs.SAVE_MS); runCurrent() }
            assertEquals("cleared once, then nothing to write", 1, syncs.get())
        } finally { updated.close() }
        val restarted = Fixture(this, third, spoolDirectory = directory)
        try {
            restarted.start()
            assertEquals(emptyList<Int>(), third.reports.map { it.getInt("dropped") })
        } finally { restarted.close(); directory.deleteRecursively() }
    }

    @Test fun floorsTheStorageRefusedAreSavedAtTheNextRegularSave() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-refused-floors").toFile()
        var fail = false
        try {
            PanelLogSpool(directory) { if (fail) throw IOException("storage full") }.apply {
                authority("owner"); policy(mapOf("app" to 5))
                fail = true; assertFalse(narrow(mapOf("app" to 6)))
                assertEquals(mapOf("app" to 5), afterPowerCut(directory).grant)
                fail = false; save(connected = true)
            }
            assertEquals(mapOf("app" to 6), afterPowerCut(directory).grant)
        } finally { directory.deleteRecursively() }
    }

    /** Panel Assistant refuses a batch whose count passes a 32-bit integer, and the same batch would be sent for ever. */
    @Test fun lossesNeverPassWhatPanelAssistantAccepts() {
        PanelLogSpool().apply {
            repeat(2) { append(emptyList(), invalid = Int.MAX_VALUE, lost = Int.MAX_VALUE.toLong()) }
            val batch = select(0)!!
            assertTrue("$batch", batch.getLong("dropped") in 1..Int.MAX_VALUE.toLong())
            assertTrue(acknowledge(batch.getString("stream"), batch.getLong("sequence")))
            assertNull("what was reported is not reported again", select(1_000))
        }
    }

    /** The app before this one kept counting past the limit and saved the total. */
    @Test fun aSavedLossCountPastTheLimitIsReportedAndCleared() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-old-count").toFile()
        try {
            PanelLogSpool(directory).apply { authority("owner"); policy(mapOf("app" to 5)) }
            val journal = java.io.File(directory, "journal")
            val saved = JSONObject(journal.readLines().last())
            saved.getJSONObject("meta").put("overflow", 2_147_483_648L).put("dropped", 2_147_483_648L)
            journal.writeText("$saved\n")
            PanelLogSpool(directory).apply {
                val batch = select(0)!!
                assertTrue("$batch", batch.getLong("dropped") in 1..Int.MAX_VALUE.toLong())
                assertTrue(acknowledge(batch.getString("stream"), batch.getLong("sequence")))
                assertNull("reported once", select(1_000))
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun aNewLossAloneIsNotWorthAWrite() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-new-loss").toFile()
        var syncs = 0
        try {
            PanelLogSpool(directory) { syncs++ }.apply {
                authority("owner"); policy(mapOf("app" to 5))
                val before = syncs
                append(emptyList(), invalid = 1); save(connected = true); save(connected = true)
                assertEquals(before, syncs)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun floorsThatMayHaveReachedTheFileAreWrittenOverWhenTheyAreTakenBack() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-floors").toFile()
        var fail = false
        try {
            PanelLogSpool(directory) { if (fail) throw IOException("not confirmed") }.apply {
                authority("owner"); policy(mapOf("app" to 6)); append(listOf(record("error", priority = 6))); save(connected = false)
                fail = true; assertFalse(narrow(mapOf("app" to 5)))
                fail = false; assertTrue(narrow(mapOf("app" to 6)))
            }
            assertEquals(mapOf("app" to 6), afterPowerCut(directory).grant)
        } finally { directory.deleteRecursively() }
    }

    @Test fun aSaveThatFailsHalfWayLeavesNothingTwice() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-half").toFile()
        var fail = false
        try {
            PanelLogSpool(directory) { if (fail) throw IOException("no space") }.apply {
                authority("owner"); append(listOf(record("first"))); save(connected = false)
                append(listOf(record("second")))
                fail = true; save(connected = false)
                fail = false; save(connected = false)
            }
            PanelLogSpool(directory).apply { authority("owner"); assertEquals(listOf("first", "second"), drain()) }
        } finally { directory.deleteRecursively() }
    }

    @Test(timeout = 20_000) fun theServiceStartNeverWaitsForTheSpoolToLoad() {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-slow").toFile()
        val disk = CountDownLatch(1)
        val slow = object : java.io.File(directory.path) {
            override fun isDirectory(): Boolean { disk.await(); return super.isDirectory() }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val capture = LogCapture(scope, emptyList(), { emptyList() }, lineStream = {})
        val config = io.panelassistant.android.Config(io.panelassistant.android.fakePreferences().instance)
        val logs = PanelAssistantLogs(config, capture, capture, slow) // returns with the disk still busy
        disk.countDown()
        try {
            assertEquals("loaded at first use", 1, logs.hello().getInt("reliable"))
        } finally { logs.close(); capture.close(); scope.cancel(); directory.deleteRecursively() }
    }

    @Test fun boundedSpoolPreservesPendingAndPersistsOverflowThroughCompactionAndTornTail() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-overflow").toFile()
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory)
        var original: JSONObject? = null
        try {
            fixture.start(); fixture.emit(line("W", "protected pending"))
            original = first.reports.single()
            // 300 records of about 8 KB exceed the 2 MiB payload; journal plus compaction copy stay within twice its 4 MiB budget.
            fixture.emit(*(1..300).map { line("W", "$it:" + "x".repeat(8_000)) }.toTypedArray(), timeoutSeconds = 30)
            assertTrue("disk including compaction copy is bounded", directory.walkTopDown().filter { it.isFile }.sumOf { it.length() } <= 8_388_608)
        } finally { fixture.close() }
        java.io.File(directory, "journal").appendText("{\"meta\":")
        val second = Connection(JSONObject().put("app", 5), reliable = true)
        val restored = Fixture(this, second, spoolDirectory = directory)
        try {
            restored.start()
            while (second.reports.size > second.acked) {
                second.ack(second.reports[second.acked]); runCurrent()
                advanceTimeBy(1_000); runCurrent()
            }
            val delivered = second.reports.flatMap { it.messages() }
            assertEquals("the protected batch comes first", original!!.messages(), delivered.take(1))
            assertTrue("the oldest records made room", delivered[1].substringBefore(':').toInt() > 1)
            val overflow = second.reports.sumOf { it.getJSONObject("drops").getLong("spool_overflow") }
            assertTrue("evicted events are observable", overflow > 0)
            assertEquals("every record is delivered or counted", 301L, delivered.size + overflow)
        } finally { restored.close(); directory.deleteRecursively() }
    }

    @Test fun storageThatRefusesWritesCostsNoRecordAndTheNextSaveCatchesUp() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-io").toFile()
        val preserved = java.io.File(directory.parentFile, directory.name + "-preserved")
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory)
        assertTrue(directory.renameTo(preserved))
        directory.writeText("storage unavailable")
        try {
            // The grant itself cannot be saved, and capture starts all the same.
            fixture.start()
            fixture.emit(line("W", "sent"))
            first.ack(first.reports.single()); runCurrent()
            assertEquals(1, fixture.sender.hello().optInt("reliable"))
            first.inbound.close(IOException("Core stopped")); runCurrent()
            fixture.emit(line("W", "waiting"))
            advanceTimeBy(PanelAssistantLogs.SAVE_MS); runCurrent()
            assertTrue(directory.delete() && preserved.renameTo(directory))
            advanceTimeBy(PanelAssistantLogs.SAVE_MS); runCurrent()
            afterPowerCut(directory).let {
                assertEquals(mapOf("app" to 5), it.grant)
                assertEquals(listOf("waiting"), it.drain())
            }
        } finally { fixture.close(); directory.deleteRecursively(); preserved.deleteRecursively() }
    }

    @Test fun aPanelAssistantWithoutReliableBatchesGetsOnlyWhatItsOwnSessionCaptures() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-legacy").toFile()
        val first = Connection(JSONObject().put("app", 5), reliable = true)
        val second = Connection(JSONObject().put("app", 5))
        val third = Connection(JSONObject().put("app", 5))
        val fixture = Fixture(this, first, second, third, spoolDirectory = directory)
        try {
            fixture.start()
            fixture.emit(line("W", "queued for a reliable session"))
            first.inbound.close(IOException("downgraded"))
            runCurrent(); advanceTimeBy(1_000); runCurrent()
            assertTrue(second.reports.isEmpty())
            fixture.emit(line("W", "é".repeat(4_097)), line("W", "live legacy event"))
            assertEquals(listOf("live legacy event"), second.reports.flatMap { it.messages() })
            assertEquals("invalid legacy capture remains observable", 1, second.reports.single().getInt("dropped"))
            second.ack(second.reports.single()); runCurrent()
            second.inbound.close(IOException("legacy disconnect")); runCurrent()
            fixture.emit(line("W", "legacy capture must stop while disconnected"))
            advanceTimeBy(1_000); runCurrent()
            fixture.emit(line("W", "third session live event"))
            assertEquals(listOf("third session live event"), third.reports.flatMap { it.messages() })
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    /**
     * Holding the session down for 90 minutes at a measured busy-panel verbose rate (7,650 steady-state records,
     * ~1.75 MiB) stays within the 8,192-record / 2 MiB spool bound with zero overflow once repeated identical
     * reconnect logs are suppressed.
     */
    @Test fun ninetyMinuteDisconnectAtBusyVerboseRateStaysWithinSpoolBoundWithZeroOverflow() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-90m-fit").toFile()
        val first = Connection(JSONObject().put("app", 2).put("system", 2), reliable = true)
        val second = Connection(JSONObject().put("app", 2).put("system", 2), reliable = true)
        val transportLogs = mutableListOf<String>()
        var captureLogs = false
        lateinit var fixture: Fixture
        fixture = Fixture(
            this,
            first,
            spoolDirectory = directory,
            groupWrites = true,
            jitter = { bound -> bound / 2 },
            log = { msg ->
                if (!captureLogs) return@Fixture
                transportLogs += msg
                // Real Android logcat emits own-process INFO lines on both app and system captures.
                fixture.emit(line("I", msg), settle = false)
                fixture.emitSystem(systemLine("I", "PanelAssistantTransport", msg), "", settle = false)
            },
        )
        try {
            fixture.start()
            captureLogs = true
            fixture.emit(line("I", "before outage"))
            while (first.reports.size > first.acked) {
                first.ack(first.reports[first.acked])
                runCurrent()
            }
            val emittedBeforeOutage = first.reports.flatMap { it.messages() }.size
            assertTrue("baseline record must arrive before outage", emittedBeforeOutage >= 1)
            // Drop the session and hold it down for 90 simulated minutes (~180 backoff attempts).
            first.inbound.close(IOException("gateway removed"))
            runCurrent()
            val pad = "p".repeat(120)
            var steadyEmitted = 0
            for (minute in 1..90) {
                // 85 records/min (~7,650 records, ~1.72 MiB over 90 min — a busy panel under VERBOSE/VERBOSE).
                val batch = (1..85).map { idx -> line("D", "m$minute-$idx $pad") }
                fixture.emit(*batch.toTypedArray(), timeoutSeconds = 10, settle = false)
                steadyEmitted += batch.size
                advanceTimeBy(60_000L)
                runCurrent()
            }
            val journal = java.io.File(directory, "journal")
            assertTrue("journal must stay within 4 MiB FILE_LIMIT: ${journal.length()}", journal.length() <= 4_194_304L)
            assertTrue("the outage is saved as it goes", afterPowerCut(directory).drain().size >= 85 * 85)
            // Restore connectivity and nudge immediately so ACK_TIMEOUT_MS does not elapse before draining.
            captureLogs = false
            fixture.enqueueConnection(second)
            fixture.nudge()
            runCurrent()
            var steps = 0
            while (steps < 200) {
                while (second.reports.size > second.acked) {
                    second.ack(second.reports[second.acked])
                    runCurrent()
                }
                advanceTimeBy(1_000L)
                runCurrent()
                if (second.reports.size == second.acked && second.reports.flatMap { it.messages() }.size >= steadyEmitted) break
                steps++
            }
            val overflow = second.reports.sumOf { it.optJSONObject("drops")?.optLong("spool_overflow") ?: 0L }
            val delivered = second.reports.flatMap { it.messages() }
            assertEquals("90-minute busy steady-state disconnect must not overflow the spool", 0L, overflow)
            assertTrue(
                "repeated outage transport logs must stay bounded across 90 minutes: ${transportLogs.size}",
                transportLogs.size <= 10,
            )
            assertTrue("every steady-state record must be delivered (got ${delivered.size}, expected >= $steadyEmitted)", delivered.size >= steadyEmitted)
            assertEquals(1, fixture.sender.hello().optInt("reliable"))
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    /**
     * Holding the session down for 90 minutes under a verbose storm exceeding capacity (160 records/min ->
     * 14,400 records / ~3.3 MiB) enforces the 2 MiB / 8,192-record / 4 MiB journal bounds, protects the
     * in-flight pending batch, counts every eviction honestly in spool_overflow, and drains cleanly after reconnect.
     */
    @Test fun ninetyMinuteDisconnectUnderVerboseStormEnforcesDiskPayloadAndOverflowBounds() = runTest {
        val directory = java.nio.file.Files.createTempDirectory("panel-logs-90m-storm").toFile()
        val first = Connection(JSONObject().put("app", 2).put("system", 2), reliable = true)
        val second = Connection(JSONObject().put("app", 2).put("system", 2), reliable = true)
        val fixture = Fixture(this, first, spoolDirectory = directory, groupWrites = true, jitter = { bound -> bound / 2 })
        try {
            fixture.start()
            fixture.emit(line("W", "protected pending before outage"))
            val pendingBeforeOutage = first.reports.single()
            // Leave pendingBeforeOutage unacknowledged when the session drops for 90 minutes.
            first.inbound.close(IOException("gateway removed"))
            runCurrent()
            val pad = "s".repeat(120)
            var offlineEmitted = 0
            for (minute in 1..90) {
                val batch = (1..160).map { idx -> line("D", "storm-${offlineEmitted + idx} $pad") }
                fixture.emit(*batch.toTypedArray(), timeoutSeconds = 10, settle = false)
                offlineEmitted += batch.size
                advanceTimeBy(60_000L)
                runCurrent()
                val dirBytes = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                assertTrue("spool directory must stay within 8 MiB peak at minute $minute: $dirBytes", dirBytes <= 8_388_608L)
            }
            val journal = java.io.File(directory, "journal")
            assertTrue("journal must stay within 4 MiB FILE_LIMIT after 90-min storm: ${journal.length()}", journal.length() <= 4_194_304L)
            // Reconnect immediately via network nudge and drain pending + retained backfill.
            fixture.enqueueConnection(second)
            fixture.nudge()
            runCurrent()
            assertTrue("protected pending batch must replay first", second.reports.isNotEmpty())
            val replayed = second.reports.first()
            assertEquals(pendingBeforeOutage.getString("stream"), replayed.getString("stream"))
            assertEquals(pendingBeforeOutage.getLong("sequence"), replayed.getLong("sequence"))
            assertEquals(pendingBeforeOutage.getJSONArray("records").toString(), replayed.getJSONArray("records").toString())
            var steps = 0
            while (steps < 200) {
                while (second.reports.size > second.acked) {
                    second.ack(second.reports[second.acked])
                    runCurrent()
                }
                advanceTimeBy(1_000L)
                runCurrent()
                if (second.reports.size == second.acked) {
                    val countAfterPending = second.reports.drop(1).sumOf { it.getJSONArray("records").length() }
                    val overflowNow = second.reports.sumOf { it.optJSONObject("drops")?.optLong("spool_overflow") ?: 0L }
                    if (countAfterPending + overflowNow >= offlineEmitted) break
                }
                steps++
            }
            val retainedReports = second.reports.drop(1)
            val retainedRecords = retainedReports.flatMap { report ->
                report.getJSONArray("records").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
            }
            val retainedBytes = retainedRecords.sumOf { it.toString().toByteArray(Charsets.UTF_8).size }
            val overflow = second.reports.sumOf { it.optJSONObject("drops")?.optLong("spool_overflow") ?: 0L }
            assertTrue("storm exceeding 2 MiB / 8,192 must report positive spool_overflow", overflow > 0L)
            assertTrue("retained records must stay within COUNT_LIMIT: ${retainedRecords.size}", retainedRecords.size <= PanelLogSpool.COUNT_LIMIT)
            assertTrue("retained payload must stay within PAYLOAD_BYTES: $retainedBytes", retainedBytes <= PanelLogSpool.PAYLOAD_BYTES)
            assertEquals(
                "every offline record must be either delivered or counted as spool_overflow",
                offlineEmitted.toLong(),
                retainedRecords.size.toLong() + overflow,
            )
            assertTrue(
                "newest storm record must survive",
                retainedRecords.last().getString("message").startsWith("storm-$offlineEmitted "),
            )
            assertEquals("spool must remain healthy after storm drain", 1, fixture.sender.hello().optInt("reliable"))
        } finally { fixture.close(); directory.deleteRecursively() }
    }

    private fun record(message: String, priority: Int = 5) = PanelLogSpool.Admission(JSONObject().put("source", "app").put("priority", priority)
        .put("timestamp", "2026-12-24T00:00:00.000Z").put("tag", "Example").put("pid", 1).put("message", message), live = false)

    /** The queue of a process started now without the last one having closed. */
    private fun afterPowerCut(directory: java.io.File): PanelLogSpool {
        val copy = java.nio.file.Files.createTempDirectory("panel-logs-power-cut").toFile()
        try {
            directory.copyRecursively(copy, overwrite = true)
            return PanelLogSpool(copy)
        } finally { copy.deleteRecursively() }
    }

    private fun PanelLogSpool.drain(): List<String> = generateSequence {
        select(Long.MAX_VALUE)?.also { acknowledge(it.getString("stream"), it.getLong("sequence")) }
    }.flatMap { it.messages() }.toList()

    private class Fixture(
        private val scope: TestScope,
        vararg connections: Connection,
        capacity: Int = 3,
        config: io.panelassistant.android.Config? = null,
        /** Serve `shared_settings.apply` from this Config, as production does, and offer management for it. */
        sharedSettings: io.panelassistant.android.Config? = null,
        spoolDirectory: java.io.File? = null,
        spoolSync: (java.io.FileOutputStream) -> Unit = { it.fd.sync() },
        /** Direct by default: the capture thread writes, so a test sees a record in the spool once emit returns. Null: production's writer thread. */
        spoolWriter: java.util.concurrent.Executor? = java.util.concurrent.Executor { it.run() },
        /** Queue what one emit captured in groups, as production's writer does with a burst; the direct writer queues each record alone. */
        groupWrites: Boolean = false,
        jitter: (Long) -> Long = { 0 },
        log: (String) -> Unit = {},
    ) : AutoCloseable {
        private val grouped = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        private val testThread = Thread.currentThread()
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
        /** The app capture, whose own lock a capture thread holds while it hands a line on. */
        val appCapture: LogCapture get() = capture
        private val systemCapture = capture(systemInput, longRecords = true)
        private val viewer = capture.subscribe(raw::add)
        val sender = if (config != null) PanelAssistantLogs(config, capture, systemCapture)
            else if (spoolWriter == null) PanelAssistantLogs(mapOf("app" to capture, "system" to systemCapture), { null }, capacity, spoolDirectory, spoolSync)
            else PanelAssistantLogs(mapOf("app" to capture, "system" to systemCapture), { null }, capacity, spoolDirectory, spoolSync,
                if (groupWrites) java.util.concurrent.Executor { if (Thread.currentThread() === testThread) it.run() else grouped.add(it) } else spoolWriter)
        private val pending = ArrayDeque(connections.toList())
        private var accepted = false
        private val owner = PanelAssistantTransportOwner(
            scope = scope.backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "access", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ -> pending.removeFirstOrNull() ?: throw IOException("offline") },
            workerDispatcher = StandardTestDispatcher(scope.testScheduler),
            monotonicMillis = { scope.testScheduler.currentTime },
            jitter = jitter,
            observeForHello = { true },
            log = log,
            onConnection = { _, _, _ -> accepted = true; true },
            logs = sender,
            management = sharedSettings?.let {
                PanelAssistantManagement.of({ PanelAssistantManagementSnapshot("", "") }, { _, _ -> null })
            },
            sharedSettings = sharedSettings?.let(PanelAssistantSharedSettingsStore::of),
        )

        val status get() = owner.status

        fun enqueueConnection(connection: Connection) { pending.addLast(connection) }
        fun nudge() { owner.nudge() }

        fun start(expectAccepted: Boolean = true) {
            owner.replaceDemand(PanelAssistantTransportDemand(CREDENTIAL, IDENTITY))
            scope.runCurrent()
            assertEquals("real owner must resolve the authenticated hello before log assertions", expectAccepted, accepted)
        }

        fun emit(vararg lines: String, timeoutSeconds: Long = 3, settle: Boolean = true) = emit(input, lines, timeoutSeconds, settle)
        fun emitSystem(vararg lines: String, timeoutSeconds: Long = 3, settle: Boolean = true) = emit(systemInput, lines, timeoutSeconds, settle)

        /** [settle] runs the transport loop afterwards; without it only the capture and spool threads act. */
        private fun emit(input: Channel<Pair<List<String>, CompletableDeferred<Unit>>>, lines: Array<out String>, timeoutSeconds: Long = 3, settle: Boolean = true) {
            val done = CompletableDeferred<Unit>()
            val captured = CountDownLatch(1)
            done.invokeOnCompletion { captured.countDown() }
            check(input.trySend(lines.toList() to done).isSuccess)
            // Keep virtual acknowledgement deadlines still while the real capture IO thread emits.
            assertTrue("capture IO did not emit input", captured.await(timeoutSeconds, TimeUnit.SECONDS))
            while (true) (grouped.poll() ?: break).run()
            if (settle) scope.runCurrent()
        }

        override fun close() {
            owner.close()
            viewer.close()
            capture.close()
            systemCapture.close()
            captureScope.cancel()
        }
    }

    private class Connection(private val sources: JSONObject?, private val reliable: Boolean = false, private val helloRefusals: List<String> = emptyList(), private val answerPings: Boolean = true) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        private val sent = mutableListOf<JSONObject>()
        val hellos: List<JSONObject> get() = sent.filter { it.optString("type") == "panel_assistant/hello" }
        val hello: JSONObject get() = hellos.single()
        val reports: List<JSONObject> get() = sent.filter { it.optString("type") == "panel_assistant/report_log" }

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            when (frame.getString("type")) {
                "panel_assistant/hello" -> {
                    if (hellos.size <= helloRefusals.size) {
                        val refusal = helloRefusals[hellos.size - 1]
                        inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                            .put("success", false).put("error", JSONObject().apply {
                                if (refusal.isNotEmpty()) put("code", refusal)
                            }).toString())
                        return
                    }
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
                        .apply { if (grantLogs) put("logs", JSONObject().put("sources", sources).apply {
                            if (reliable) { put("reliable", 1); put("stream", frame.getJSONObject("logs").optString("stream")) }
                        }) }).toString())
                }
                "ping" -> if (answerPings) inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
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

        var acked = 0
        fun ack(frame: JSONObject) {
            acked++
            inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                .put("success", true).put("result", JSONObject().put("accepted", frame.getJSONArray("records").length())
                    .put("dropped", 0).apply {
                        if (frame.has("stream")) { put("stream", frame.getString("stream")); put("sequence", frame.getLong("sequence")) }
                    }).toString())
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

    /** Panel Assistant's reliable log rule: a delivered sequence is stored only once. */
    private class Receiver(private val connection: Connection) {
        val stored = mutableListOf<String>()
        private var receipt = 0L

        fun deliver(frame: JSONObject, answer: Boolean = true) {
            if (frame.getLong("sequence") > receipt) {
                stored += frame.messages()
                receipt = frame.getLong("sequence")
            }
            if (answer) connection.ack(frame)
        }
    }

    private companion object {
        val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "", "")
        val IDENTITY = PanelAssistantHelloIdentity("0".repeat(64), "1.0.0-rc1", 1234)
        val EVENT: Instant = Instant.now().minusSeconds(600).let { Instant.ofEpochMilli(it.toEpochMilli()) }
        val THREADTIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        fun line(priority: String, message: String) = "${THREADTIME.format(EVENT)}  123  456 $priority Example: $message"
        fun systemLine(priority: String, tag: String, message: String) =
            "[ ${EVENT.epochSecond}.${EVENT.nano.toString().padStart(9, '0')}  123: 456 $priority/$tag ]\n$message"
        fun JSONObject.messages(): List<String> = getJSONArray("records").let { records ->
            (0 until records.length()).map { records.getJSONObject(it).getString("message") }
        }
    }
}
