package io.panelassistant.android.sensors

import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.panelassistant.PanelAssistantHaReads
import io.panelassistant.android.panelassistant.PanelAssistantReadException
import io.panelassistant.android.panelassistant.PanelAssistantSessionRequests
import io.panelassistant.android.stableOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HaAmbientLuxSubscriberTest {
    @Test fun `source validation reads only the exact state without disturbing the live source`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val transport = FakeTransport(connection)
        val samples = mutableListOf<HaAmbientLuxSample>()
        val subscriber = subscriber(dispatcher, transport, samples, mutableListOf())

        val result = subscriber.validateSource(ENTITY)

        assertTrue(result is HaAmbientSourceValidation.Ready)
        assertEquals(1, transport.stateCount)
        assertEquals(0, transport.reads.count)
        assertEquals(0, transport.subscribeCount)
        assertTrue(samples.isEmpty())
        assertEquals(HaAmbientSourcePhase.DISABLED, subscriber.latestStatus().phase)
        subscriber.close()
    }

    @Test fun `source validation distinguishes missing and nonnumeric state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection()).apply {
            stateResult = CompletableDeferred<JSONObject?>().also { it.complete(null) }
        }
        val subscriber = subscriber(dispatcher, transport, mutableListOf(), mutableListOf())

        val missing = subscriber.validateSource(ENTITY) as HaAmbientSourceValidation.Rejected
        assertEquals("ha-source-missing", missing.error)

        transport.stateResult = CompletableDeferred<JSONObject?>().also {
            it.complete(state("unavailable", "2026-07-17T10:00:00Z"))
        }
        val unavailable = subscriber.validateSource(ENTITY) as HaAmbientSourceValidation.Rejected
        assertEquals("ha-source-unavailable", unavailable.error)
        subscriber.close()
    }

    @Test fun `source validation retries one authentication rejection with a forced session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection()).apply { rejectStates = 1 }
        val forces = mutableListOf<Boolean>()
        val auth = HaApiSessionProvider { force ->
            forces += force
            HaApiSession("https://ha.example", "token-${forces.size}", owner = OWNER)
        }
        val subscriber = HaAmbientLuxSubscriber(
            scope = this,
            auth = auth,
            transport = transport,
            streamOwner = owner(dispatcher, auth, transport),
            onSample = {},
            onStatus = {},
            onCandidates = {},
            workerDispatcher = dispatcher,
        )

        assertTrue(subscriber.validateSource(ENTITY) is HaAmbientSourceValidation.Ready)
        assertEquals(listOf(false, true), forces)
        assertEquals(2, transport.stateCount)
        subscriber.close()
    }

    @Test fun `the seed is one Panel Assistant read of the sensor, kept for the signed-in account`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        val minute = 29_700_000L
        transport.reads.luxHistory = { entityId ->
            JSONObject().put("entity_id", entityId).put("start", (minute - 10) * 60_000L).put("end", (minute + 10) * 60_000L)
                .put("minutes", JSONArray()
                    .put(JSONArray(listOf(minute, 600_000.0, 60_000, 5.0, 15.0, 12.0, 3, 120_000.0)))
                    .put(JSONArray(listOf(minute + 2, 45_000.0, 30_000, 1.5, 1.5, 1.5, 1, 27_000.0))))
        }
        val subscriber = subscriber(dispatcher, transport, mutableListOf(), mutableListOf())

        val seed = subscriber.loadHistory(ENTITY)

        assertEquals(listOf(PanelAssistantHaReads.LUX_HISTORY), transport.reads.kinds)
        assertEquals(ENTITY, transport.reads.args.single().getString("entity_id"))
        assertEquals(OWNER, seed.authOwner)
        assertEquals("https://ha.example", seed.baseUrl)
        assertEquals(ENTITY, seed.entityId)
        assertEquals(
            listOf(
                HaAmbientHistoryMinute(minute, 600_000.0, 60_000L, 5.0, 15.0, 12.0, 3L, 120_000.0, 60_000L),
                // A minute with no reading in Panel Assistant's rows stays absent, as an unavailable gap did.
                HaAmbientHistoryMinute(minute + 2, 45_000.0, 30_000L, 1.5, 1.5, 1.5, 1L, 27_000.0, 30_000L),
            ),
            seed.minutes,
        )
        subscriber.close()
    }

    @Test fun `seed rows that are malformed or outside the answer's window are left out`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        val minute = 29_700_000L
        transport.reads.luxHistory = { entityId ->
            JSONObject().put("entity_id", entityId).put("start", minute * 60_000L).put("end", (minute + 5) * 60_000L)
                .put("minutes", JSONArray()
                    .put(JSONArray(listOf(minute - 1, 1.0, 1_000, 1.0, 1.0, 1.0, 1, 1.0)))
                    .put(JSONArray(listOf(minute, 1.0, 1_000, 1.0, 1.0, 1.0, 1, 1.0)))
                    .put(JSONArray(listOf(minute + 1, "x", 1_000, 1.0, 1.0, 1.0, 1, 1.0)))
                    .put(JSONArray(listOf(minute + 2, -1.0, 1_000, 1.0, 1.0, 1.0, 1, 1.0)))
                    .put(JSONArray(listOf(minute + 3, 1.0, 0, 1.0, 1.0, 1.0, 1, 1.0)))
                    .put(JSONArray(listOf(minute + 5, 1.0, 1_000, 1.0, 1.0, 1.0, 1, 1.0))))
        }
        val subscriber = subscriber(dispatcher, transport, mutableListOf(), mutableListOf())

        assertEquals(listOf(minute), subscriber.loadHistory(ENTITY).minutes.map { it.minute })
        subscriber.close()
    }

    @Test fun `descriptors_changed interrupts the startup seed and the replacement hello resumes it once`() = runTest {
        val requests = PanelAssistantSessionRequests(offer = { null })
        val subscriber = subscriber(
            StandardTestDispatcher(testScheduler), FakeTransport(FakeConnection()), mutableListOf(), mutableListOf(), requests,
        )
        val seed = async { subscriber.loadHistory(ENTITY) }
        runCurrent()
        requests.open("initial", null)
        val first = JSONObject(checkNotNull(requests.next(1, "initial")))
        assertEquals(PanelAssistantHaReads.LUX_HISTORY, first.getString("kind"))
        assertEquals(ENTITY, first.getString("entity_id"))

        // The transport closes the session on descriptors_changed with the read in flight.
        requests.close()
        runCurrent()
        advanceTimeBy(5_000)
        assertTrue(seed.isActive)
        requests.open("replacement", null)
        val retry = JSONObject(checkNotNull(requests.next(2, "replacement")))
        assertEquals(PanelAssistantHaReads.LUX_HISTORY, retry.getString("kind"))
        assertEquals(ENTITY, retry.getString("entity_id"))
        val row = JSONArray(listOf(123, 600_000.0, 60_000, 5.0, 15.0, 12.0, 3, 120_000.0))
        val history = JSONObject().put("entity_id", ENTITY).put("minutes", JSONArray().put(row))
        assertTrue(requests.result(2, JSONObject().put("type", "result").put("success", true).put("result", history)))
        assertEquals(123L, seed.await().minutes.single().minute)
        subscriber.close()
    }

    @Test fun `a second session close ends the bootstrap`() = runTest {
        val transport = FakeTransport(FakeConnection())
        transport.reads.failure = PanelAssistantHaReads.CODE_SESSION_CLOSED
        val subscriber = subscriber(StandardTestDispatcher(testScheduler), transport, mutableListOf(), mutableListOf())

        val error = runCatching { subscriber.loadHistory(ENTITY) }.exceptionOrNull()

        assertEquals(PanelAssistantHaReads.CODE_SESSION_CLOSED, (error as PanelAssistantReadException).code)
        assertEquals(2, transport.reads.count)
        subscriber.close()
    }

    @Test fun `a refused seed read reaches the caller and no seed is made`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        transport.reads.failure = PanelAssistantHaReads.CODE_HISTORY_TRANSPORT
        val subscriber = subscriber(dispatcher, transport, mutableListOf(), mutableListOf())

        val error = runCatching { subscriber.loadHistory(ENTITY) }.exceptionOrNull()

        assertEquals(PanelAssistantHaReads.CODE_HISTORY_TRANSPORT, (error as PanelAssistantReadException).code)
        assertEquals(1, transport.reads.count)
        subscriber.close()
    }

    @Test fun `source validation rejects numeric sensors that are not illuminance`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection()).apply {
            stateResult = CompletableDeferred<JSONObject?>().also {
                it.complete(state("21.5", "2026-07-17T10:00:00Z", deviceClass = "temperature", unit = "°C"))
            }
        }
        val subscriber = subscriber(dispatcher, transport, mutableListOf(), mutableListOf())

        val rejected = subscriber.validateSource(ENTITY) as HaAmbientSourceValidation.Rejected
        assertEquals("ha-source-unavailable", rejected.error)
        subscriber.close()
    }

    @Test fun `credential owner ignores access refresh but detects credential replacement`() {
        val refreshedAccess = OWNER_SNAPSHOT.copy(accessToken = "access-2", tokenExpiry = 9999)
        assertEquals(OWNER, refreshedAccess.stableOwner())
        assertTrue(OWNER != OWNER_SNAPSHOT.copy(refreshToken = "refresh-2").stableOwner())
        assertTrue(OWNER != OWNER_SNAPSHOT.copy(clientId = "client-2").stableOwner())
        assertTrue(
            OWNER_SNAPSHOT.copy(refreshToken = "", accessToken = "static-1").stableOwner() !=
                OWNER_SNAPSHOT.copy(refreshToken = "", accessToken = "static-2").stableOwner(),
        )
    }

    @Test fun `candidate discovery is lazy single flight and collapses a burst within the fresh window`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        var now = 1_000_000L
        val subscriber = HaAmbientLuxSubscriber(
            reads = transport.reads,
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token") },
            transport = transport,
            streamOwner = owner(
                dispatcher,
                HaApiSessionProvider { HaApiSession("https://ha.example", "token") },
                transport,
            ),
            onSample = {},
            onStatus = {},
            onCandidates = {},
            workerDispatcher = dispatcher,
            epochMillis = { now },
        )

        assertEquals(0, transport.reads.count)
        repeat(20) { launch { subscriber.freshCandidates() } }
        runCurrent()
        assertEquals(listOf(PanelAssistantHaReads.LUX_SOURCES), transport.reads.kinds)
        now += 4_999L // just inside the 5 s fresh window
        subscriber.freshCandidates()
        assertEquals(1, transport.reads.count)
        now += 1
        subscriber.freshCandidates()
        assertEquals(2, transport.reads.count)
        subscriber.close()
    }

    @Test fun `the source list agrees with the save once a listed sensor stops reporting`() = runTest {
        assertListAgreesWithSave(before = state("12", "2026-07-17T09:00:00Z"), after = state("unavailable", "2026-07-17T09:01:00Z"))
    }

    @Test fun `the source list agrees with the save once an unlisted sensor starts reporting`() = runTest {
        assertListAgreesWithSave(before = state("unavailable", "2026-07-17T09:00:00Z"), after = state("5", "2026-07-17T09:01:00Z"))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.assertListAgreesWithSave(before: JSONObject, after: JSONObject) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection()).apply { liveState = before }
        var now = 1_000_000L
        val auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) }
        val subscriber = HaAmbientLuxSubscriber(
            scope = this,
            auth = auth,
            transport = transport,
            streamOwner = owner(dispatcher, auth, transport),
            onSample = {},
            workerDispatcher = dispatcher,
            epochMillis = { now },
            reads = transport.reads,
        )
        val api = io.panelassistant.android.http.ServiceAutoBrightnessHttpApi(
            config = { error("unused") },
            autoBright = { error("unused") },
            sensors = { error("unused") },
            haAmbientLux = { subscriber },
            refreshInputs = {},
        )
        suspend fun listed(): Boolean? {
            val items = JSONObject(api.haSourcesJson("", 100)).getJSONArray("items")
            return (0 until items.length()).map(items::getJSONObject)
                .firstOrNull { it.getString("entityId") == ENTITY }?.getBoolean("available")
        }
        suspend fun saves(): Boolean = api.validateHaSource(ENTITY).action.statusCode in 200..299

        api.haSourcesJson("", 100)
        runCurrent() // settle a first background read, so only the later change is under test
        assertEquals(saves(), listed())
        transport.liveState = after
        now += 60_000L
        val verdict = saves()
        assertEquals("the list offers what the save accepts", verdict, listed())
        assertEquals(after.getString("state") != "unavailable", verdict)
        subscriber.close()
    }

    @Test fun `socket events are buffered until REST initial state and then ordered by timestamp`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val transport = FakeTransport(connection).apply { stateResult = CompletableDeferred() }
        val samples = mutableListOf<HaAmbientLuxSample>()
        val statuses = mutableListOf<HaAmbientSourceStatus>()
        val subscriber = subscriber(dispatcher, transport, samples, statuses)

        subscriber.setSource(ENTITY)
        repeat(2) { runCurrent() }
        connection.messages.send(HaExactSocketMessage.State(state("50", "2026-07-17T10:00:02Z")))
        runCurrent()
        transport.stateResult.complete(state("10", "2026-07-17T10:00:00Z"))
        runCurrent()

        assertEquals(listOf(10.0, 50.0), samples.map(HaAmbientLuxSample::lux))
        assertEquals(HaAmbientSourcePhase.LIVE, subscriber.latestStatus().phase)
        assertEquals(ENTITY, subscriber.latestStatus().entityId)
        assertTrue(statuses.any { it.phase == HaAmbientSourcePhase.SYNCHRONIZING })
        subscriber.close()
    }

    @Test fun `every accepted sample is preceded by a live availability status`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val transport = FakeTransport(connection).apply { stateResult = CompletableDeferred() }
        val events = mutableListOf<String>()
        val auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) }
        val subscriber = HaAmbientLuxSubscriber(
            scope = this,
            auth = auth,
            transport = transport,
            streamOwner = owner(dispatcher, auth, transport),
            onSample = { events += "sample:${it.lux}" },
            onStatus = { events += "status:${it.phase}" },
            onCandidates = {},
            workerDispatcher = dispatcher,
        )

        subscriber.setSource(ENTITY)
        repeat(2) { runCurrent() }
        transport.stateResult.complete(state("10", "2026-07-17T10:00:00Z"))
        runCurrent()
        connection.messages.send(HaExactSocketMessage.State(state("50", "2026-07-17T10:00:02Z")))
        runCurrent()

        // The subscriber is the single availability authority: no sample is ever observed before a
        // LIVE status marks the source available.
        events.forEachIndexed { index, event ->
            if (event.startsWith("sample:")) {
                assertTrue(
                    "sample at index $index must directly follow a LIVE status but events were $events",
                    index > 0 && events[index - 1] == "status:${HaAmbientSourcePhase.LIVE}",
                )
            }
        }
        assertTrue(events.contains("sample:10.0"))
        assertTrue(events.contains("sample:50.0"))
        assertEquals(HaAmbientSourcePhase.LIVE, subscriber.latestStatus().phase)
        subscriber.close()
    }

    @Test fun `authentication rejection forces one refreshed DashboardAuth session before reconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val transport = FakeTransport(connection).apply { rejectSubscriptions = 1 }
        val forces = mutableListOf<Boolean>()
        val statuses = mutableListOf<HaAmbientSourceStatus>()
        val auth = HaApiSessionProvider { force ->
            forces += force
            HaApiSession("https://ha.example", "token-${forces.size}", owner = OWNER)
        }
        val subscriber = HaAmbientLuxSubscriber(
            scope = this,
            auth = auth,
            transport = transport,
            streamOwner = owner(
                dispatcher,
                auth,
                transport,
                reconnectBaseMs = 10,
                reconnectMaxMs = 10,
            ),
            onSample = {},
            onStatus = statuses::add,
            onCandidates = {},
            workerDispatcher = dispatcher,
        )

        subscriber.setSource(ENTITY)
        runCurrent()
        assertEquals(listOf(false), forces)
        assertEquals(HaAmbientSourcePhase.AUTH_FAILED, subscriber.latestStatus().phase)
        advanceTimeBy(10)
        runCurrent()

        assertEquals(listOf(false, true), forces)
        assertEquals(2, transport.subscribeCount)
        assertEquals(HaAmbientSourcePhase.LIVE, subscriber.latestStatus().phase)
        assertEquals(1, statuses.count { it.phase == HaAmbientSourcePhase.LIVE })
        subscriber.close()
    }

    @Test fun `missing REST state stays subscribed and becomes live on first trigger`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val transport = FakeTransport(connection).apply {
            stateResult = CompletableDeferred<JSONObject?>().also { it.complete(null) }
        }
        val samples = mutableListOf<HaAmbientLuxSample>()
        val subscriber = subscriber(dispatcher, transport, samples, mutableListOf())

        subscriber.setSource(ENTITY)
        repeat(2) { runCurrent() }
        assertEquals(HaAmbientSourcePhase.SOURCE_MISSING, subscriber.latestStatus().phase)
        connection.messages.send(HaExactSocketMessage.State(state("7", "2026-07-17T10:00:00Z")))
        runCurrent()

        assertEquals(listOf(7.0), samples.map(HaAmbientLuxSample::lux))
        assertEquals(HaAmbientSourcePhase.LIVE, subscriber.latestStatus().phase)
        subscriber.close()
    }

    @Test fun `silent socket fails liveness and reconnects`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection(autoPong = false)
        val second = FakeConnection(autoPong = true)
        val transport = FakeTransport(first, second)
        val auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) }
        val subscriber = HaAmbientLuxSubscriber(
            scope = this,
            auth = auth,
            transport = transport,
            streamOwner = owner(
                dispatcher,
                auth,
                transport,
                probeIntervalMs = 100,
                pongTimeoutMs = 50,
                reconnectBaseMs = 10,
                reconnectMaxMs = 10,
            ),
            onSample = {},
            onStatus = {},
            onCandidates = {},
            workerDispatcher = dispatcher,
        )

        subscriber.setSource(ENTITY)
        runCurrent()
        advanceTimeBy(151)
        runCurrent()
        assertEquals(HaAmbientSourcePhase.RECONNECTING, subscriber.latestStatus().phase)
        advanceTimeBy(10)
        runCurrent()

        assertEquals(2, transport.subscribeCount)
        assertEquals(HaAmbientSourcePhase.LIVE, subscriber.latestStatus().phase)
        subscriber.close()
    }

    private fun kotlinx.coroutines.test.TestScope.subscriber(
        dispatcher: CoroutineDispatcher,
        transport: FakeTransport,
        samples: MutableList<HaAmbientLuxSample>,
        statuses: MutableList<HaAmbientSourceStatus>,
        reads: PanelAssistantHaReads = transport.reads,
    ): HaAmbientLuxSubscriber {
        val auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) }
        return HaAmbientLuxSubscriber(
            scope = this,
            auth = auth,
            transport = transport,
            streamOwner = owner(dispatcher, auth, transport),
            onSample = samples::add,
            onStatus = statuses::add,
            onCandidates = {},
            workerDispatcher = dispatcher,
            reads = reads,
        )
    }

    private fun kotlinx.coroutines.test.TestScope.owner(
        dispatcher: CoroutineDispatcher,
        auth: HaApiSessionProvider,
        transport: FakeTransport,
        probeIntervalMs: Long = 45_000L,
        pongTimeoutMs: Long = 15_000L,
        reconnectBaseMs: Long = 1_000L,
        reconnectMaxMs: Long = 60_000L,
    ) = HaExactEntityStreamOwner(
        scope = this,
        auth = auth,
        transport = transport,
        workerDispatcher = dispatcher,
        probeIntervalMs = probeIntervalMs,
        pongTimeoutMs = pongTimeoutMs,
        reconnectBaseMs = reconnectBaseMs,
        reconnectMaxMs = reconnectMaxMs,
        monotonicMillis = { testScheduler.currentTime },
    )

    private class FakeConnection(private val autoPong: Boolean = true) : HaExactEntityConnection {
        val messages = Channel<HaExactSocketMessage>(Channel.UNLIMITED)
        override suspend fun receive(): HaExactSocketMessage = messages.receive()
        override suspend fun ping(id: Int) {
            if (autoPong) messages.send(HaExactSocketMessage.Pong(id))
        }
        override suspend fun close() {
            messages.close()
        }
    }

    private class FakeTransport(vararg connections: FakeConnection) :
        HaAmbientTransport,
        HaExactEntityStreamTransport {
        private val connections = ArrayDeque(connections.toList())
        var rejectSubscriptions = 0
        var subscribeCount = 0
        var stateCount = 0
        var rejectStates = 0
        /** Panel Assistant's reads; its light-sensor list follows [liveState] as Home Assistant's state machine would. */
        val reads = FakeReads { liveState }
        /** When set, both Panel Assistant's light-sensor list and the exact read answer with this one entity. */
        var liveState: JSONObject? = null
        var stateResult: CompletableDeferred<JSONObject?> =
            CompletableDeferred(state("1", "2026-07-17T09:00:00Z"))

        override suspend fun subscribe(baseUrl: String, accessToken: String, entityIds: Set<String>): HaExactEntityConnection {
            subscribeCount++
            if (rejectSubscriptions-- > 0) throw HaAuthenticationException("rejected")
            return connections.removeFirst()
        }

        override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? {
            stateCount++
            if (rejectStates-- > 0) throw HaAuthenticationException("rejected")
            liveState?.let { return it }
            return stateResult.await()
        }
        override suspend fun config(baseUrl: String, accessToken: String): JSONObject = JSONObject()
    }

    /** `panel_assistant/ha_read` as Panel Assistant answers it (protocol section 28.5). */
    private class FakeReads(private val live: () -> JSONObject?) : PanelAssistantHaReads {
        val kinds = mutableListOf<String>()
        val args = mutableListOf<JSONObject>()
        val count: Int get() = kinds.size
        var failure: String? = null
        var luxHistory: (String) -> JSONObject = { entityId ->
            JSONObject().put("entity_id", entityId).put("start", 0L).put("end", Long.MAX_VALUE).put("minutes", JSONArray())
        }

        override suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean): JSONObject {
            kinds += kind
            this.args += args
            failure?.let { throw PanelAssistantReadException(it) }
            return when (kind) {
                PanelAssistantHaReads.LUX_HISTORY -> luxHistory(args.getString("entity_id"))
                PanelAssistantHaReads.LUX_SOURCES -> JSONObject().put("sources", JSONArray().apply {
                    live()?.let { state ->
                        val lux = state.getString("state").toDoubleOrNull()
                        put(JSONObject().put("entity_id", state.getString("entity_id")).put("name", "Room")
                            .put("unit", "lx").put("lux", lux ?: JSONObject.NULL).put("available", lux != null)
                            .put("last_updated", 0L))
                    }
                })
                else -> throw PanelAssistantReadException("invalid_value")
            }
        }
    }

    private companion object {
        const val ENTITY = "sensor.room_illuminance"
        val OWNER_SNAPSHOT = HaAuthSnapshot("https://ha.example", "access-1", "refresh-1", 1234, "client-1")
        val OWNER = OWNER_SNAPSHOT.stableOwner()
        fun state(
            value: String,
            updated: String,
            deviceClass: String = "illuminance",
            unit: String = "lx",
        ) = JSONObject()
            .put("entity_id", ENTITY)
            .put("state", value)
            .put("last_updated", updated)
            .put("attributes", JSONObject().put("device_class", deviceClass).put("unit_of_measurement", unit))
    }
}
