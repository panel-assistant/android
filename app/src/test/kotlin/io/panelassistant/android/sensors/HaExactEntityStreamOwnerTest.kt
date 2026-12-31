package io.panelassistant.android.sensors

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.panelassistant.PanelAssistantLight
import io.panelassistant.android.panelassistant.PanelAssistantLightsResult
import io.panelassistant.android.panelassistant.PanelAssistantStated
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HaExactEntityStreamOwnerTest {
    @Test fun `token resolution without a verdict reconnects without forcing or latching authentication`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (notAttempted in listOf(false, true)) {
            var available = false
            val forces = mutableListOf<Boolean>()
            val observer = RecordingObserver()
            val transport = FakeTransport(FakeConnection())
            val owner = owner(dispatcher, transport, observer, HaApiSessionProvider { force ->
                forces += force
                if (available) HaApiSession("https://ha.example", "token", owner = OWNER)
                else HaApiSession("https://ha.example", null,
                    transientDetail = if (notAttempted) null else "token refresh timed out", notAttempted = notAttempted)
            }, reconnectBaseMs = 10, reconnectMaxMs = 10)

            owner.replaceAmbientSource(ENTITY_A)
            runCurrent()
            repeat(3) { advanceTimeBy(10L); runCurrent() }
            assertEquals(HaExactEntityStreamPhase.RECONNECTING, observer.statuses.last().phase)
            assertFalse(observer.statuses.any { it.phase == HaExactEntityStreamPhase.AUTH_FAILED })
            assertEquals(listOf(false, false, false, false), forces)

            available = true
            advanceTimeBy(10L)
            runCurrent()
            assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
            assertEquals(1, transport.subscribeCount)
            owner.close()
        }
    }

    @Test fun `empty ambient request owns no socket job or timer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport()
        val observer = RecordingObserver()
        val owner = owner(dispatcher, transport, observer)

        owner.replaceAmbientSource(null)
        runCurrent()
        advanceTimeBy(24L * 60L * 60_000L)
        runCurrent()

        assertEquals(0, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.DISABLED, observer.statuses.last().phase)
        owner.close()
    }

    @Test fun `entity socket follows a changed Home Assistant link without an app restart`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection()
        val second = FakeConnection()
        val transport = FakeTransport(first, second)
        var link = OWNER
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession(link.url, "token", owner = link) },
            transport = transport,
            workerDispatcher = dispatcher,
        )

        owner.replaceHaLink(link)
        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        assertEquals(listOf(OWNER.url), transport.baseUrls)

        link = OWNER.copy(url = "https://new-ha.example")
        owner.replaceHaLink(link)
        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        assertEquals("the old entity socket must close", 1, first.closeCount)
        assertEquals(listOf(OWNER.url, link.url), transport.baseUrls)

        owner.replaceHaLink(link)
        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        assertEquals("an unchanged link must not reconnect", 2, transport.subscribeCount)
        owner.close()
    }

    @Test fun `a connection opened as its request is withdrawn is closed`() = runTest {
        val connection = FakeConnection()
        lateinit var owner: HaExactEntityStreamOwner
        owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = object : HaExactEntityStreamTransport {
                override suspend fun subscribe(baseUrl: String, accessToken: String, entityIds: Set<String>): HaExactEntityConnection {
                    owner.replaceAmbientSource(null)
                    return connection
                }
                override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? = null
            },
            // A dispatcher of its own, as in the app: the result is handed back, and a cancel can drop it there.
            workerDispatcher = StandardTestDispatcher(testScheduler),
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()

        assertEquals(1, connection.closeCount)
        owner.close()
    }

    @Test fun `presence snapshot retains an ON marker after final state returns OFF`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val transport = FakeTransport(connection).apply {
            states[PRESENCE] = CompletableDeferred(presenceState("off", 1_000L))
        }
        val snapshots = mutableListOf<HaPresenceFeedSnapshot>()
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
        )
        owner.bindPresence { snapshots += it }

        owner.replacePresenceSources(setOf(PRESENCE))
        runCurrent()
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("on", 2_000L)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("off", 3_000L)))
        runCurrent()

        val final = snapshots.last()
        assertEquals(HaPresenceValue.OFF, final.states[PRESENCE])
        assertEquals(PRESENCE, final.lastOnActivity?.entityId)
        assertTrue((final.lastOnActivity?.sequence ?: 0L) > 0L)
        owner.close()
    }

    @Test fun `stale activity from one source cannot erase valid buffered activity from another`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val hydrationA = CompletableDeferred<JSONObject?>()
        val hydrationB = CompletableDeferred<JSONObject?>()
        var monotonic = 0L
        val transport = FakeTransport(connection).apply {
            states[PRESENCE] = hydrationA
            states[PRESENCE_B] = hydrationB
        }
        val snapshots = mutableListOf<HaPresenceFeedSnapshot>()
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
            monotonicMillis = { ++monotonic },
        )
        owner.bindPresence { snapshots += it }

        owner.replacePresenceSources(setOf(PRESENCE, PRESENCE_B))
        repeat(2) { runCurrent() }
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("on", 2_000L)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("off", 3_000L)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE_B, presenceState("on", 500L, PRESENCE_B)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE_B, presenceState("off", 600L, PRESENCE_B)))
        runCurrent()
        hydrationA.complete(presenceState("off", 1_000L))
        hydrationB.complete(presenceState("off", 1_000L, PRESENCE_B))
        runCurrent()

        assertEquals(PRESENCE, snapshots.last().lastOnActivity?.entityId)
        assertEquals(1L, snapshots.last().lastOnActivity?.receivedAtMonotonicMs)
        assertTrue((snapshots.last().lastOnActivity?.sequence ?: 0L) > 0L)
        owner.close()
    }

    @Test fun `stale buffered final state cannot overwrite a newer state before hydration`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val hydration = CompletableDeferred<JSONObject?>()
        val transport = FakeTransport(connection).apply { states[PRESENCE] = hydration }
        val snapshots = mutableListOf<HaPresenceFeedSnapshot>()
        var monotonic = 0L
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
            monotonicMillis = { ++monotonic },
        )
        owner.bindPresence { snapshots += it }

        owner.replacePresenceSources(setOf(PRESENCE))
        repeat(2) { runCurrent() }
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("on", 3_000L)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("off", 2_000L)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("on", 4_000L)))
        connection.messages.send(HaExactSocketMessage.State(PRESENCE, presenceState("off", 5_000L)))
        runCurrent()
        hydration.complete(presenceState("off", 1_000L))
        runCurrent()

        assertEquals(HaPresenceValue.OFF, snapshots.last().states[PRESENCE])
        assertEquals(PRESENCE, snapshots.last().lastOnActivity?.entityId)
        assertEquals(1L, snapshots.last().lastOnActivity?.sequence)
        assertEquals(1L, snapshots.last().lastOnActivity?.receivedAtMonotonicMs)
        owner.close()
    }

    @Test fun `a room light counts an edge only for an off-to-on seen live, never hydration, buffering or unavailable`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val hydration = CompletableDeferred<JSONObject?>()
        val transport = FakeTransport(connection).apply { states[LIGHT] = hydration }
        val snapshots = mutableListOf<HaRoomLightSnapshot>()
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
        )
        owner.bindLights { snapshots += it }

        owner.replaceLightSources(setOf(LIGHT))
        repeat(2) { runCurrent() }
        // Frames buffered while hydrating are not seen live.
        connection.messages.send(HaExactSocketMessage.State(LIGHT, presenceState("off", 2_000L, LIGHT)))
        connection.messages.send(HaExactSocketMessage.State(LIGHT, presenceState("on", 3_000L, LIGHT)))
        runCurrent()
        hydration.complete(presenceState("on", 1_000L, LIGHT))
        runCurrent()
        assertTrue(snapshots.last().live)
        assertEquals(HaPresenceValue.ON, snapshots.last().states[LIGHT])
        assertEquals(0L, snapshots.last().onEdges)

        connection.messages.send(HaExactSocketMessage.State(LIGHT, presenceState("off", 4_000L, LIGHT)))
        connection.messages.send(HaExactSocketMessage.State(LIGHT, presenceState("on", 5_000L, LIGHT)))
        runCurrent()
        assertEquals(1L, snapshots.last().onEdges)

        connection.messages.send(HaExactSocketMessage.State(LIGHT, presenceState("unavailable", 6_000L, LIGHT)))
        connection.messages.send(HaExactSocketMessage.State(LIGHT, presenceState("on", 7_000L, LIGHT)))
        runCurrent()
        assertEquals(HaPresenceValue.ON, snapshots.last().states[LIGHT])
        assertEquals("unavailable to on is no edge", 1L, snapshots.last().onEdges)
        owner.close()
    }

    @Test fun `a room light re-hydrated on after a dropped socket is no edge`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection()
        val second = FakeConnection()
        val transport = FakeTransport(first, second).apply {
            states[LIGHT] = CompletableDeferred(presenceState("off", 1_000L, LIGHT))
        }
        val snapshots = mutableListOf<HaRoomLightSnapshot>()
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
            monotonicMillis = { testScheduler.currentTime },
            reconnectBaseMs = 10L,
            reconnectMaxMs = 10L,
        )
        owner.bindLights { snapshots += it }
        owner.replaceLightSources(setOf(LIGHT))
        repeat(2) { runCurrent() }
        assertTrue(snapshots.last().live)
        assertEquals(HaPresenceValue.OFF, snapshots.last().states[LIGHT])

        // The light came on while the socket was down: the next hydration reads it on.
        transport.states[LIGHT] = CompletableDeferred(presenceState("on", 5_000L, LIGHT))
        first.messages.close()
        runCurrent()
        advanceTimeBy(10L)
        repeat(3) { runCurrent() }

        assertEquals(2, transport.subscribeCount)
        assertTrue(snapshots.any { !it.live })
        assertTrue(snapshots.last().live)
        assertEquals(HaPresenceValue.ON, snapshots.last().states[LIGHT])
        assertEquals("a reconnect's hydration is not an edge", 0L, snapshots.last().onEdges)
        owner.close()
    }

    @Test fun `room-light selection says why nothing counts and puts exactly the counted lights on the stream`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection(), FakeConnection(), FakeConnection()).apply {
            states["light.ceiling"] = CompletableDeferred(presenceState("on", 1_000L, "light.ceiling"))
        }
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
        )
        var requested = false
        var stated: PanelAssistantStated<PanelAssistantLightsResult> = PanelAssistantStated.Pending
        var statedChanged: () -> Unit = {}
        var restated = 0
        val snapshots = mutableListOf<HaRoomLightSnapshot>()
        val sources = HaRoomLightSources(
            streamOwner = owner,
            requested = { requested },
            stated = { stated },
            statedChanges = { listener -> statedChanged = listener; {} },
            excluded = { area -> if (area == "kitchen") setOf("light.lamp") else emptySet() },
            onSnapshot = { snapshots += it },
            onRequestChanged = { restated++ },
        )
        fun light(id: String) = PanelAssistantLight(id, id, "Kitchen", true)
        fun result(mode: String, area: String?, vararg ids: String) =
            PanelAssistantStated.Held(PanelAssistantLightsResult("0".repeat(32), area, area, mode, ids.map(::light), emptyList(), null))

        assertEquals(HaRoomLightsPhase.OFF, sources.selection().phase)
        assertEquals(emptyMap<String, String>() to false, sources.liveReading())
        requested = true
        assertEquals(HaRoomLightsPhase.PENDING, sources.selection().phase)
        stated = PanelAssistantStated.Unsupported
        assertEquals(HaRoomLightsPhase.UNSUPPORTED, sources.selection().phase)
        stated = result("area", null)
        assertEquals(HaRoomLightsPhase.NO_AREA, sources.selection().phase)
        stated = result("area", "kitchen", "light.lamp")
        sources.selection().let {
            assertEquals(HaRoomLightsPhase.NO_LIGHTS, it.phase)
            assertEquals(listOf("light.lamp"), it.listed.map(PanelAssistantLight::entityId))
            assertEquals(setOf("light.lamp"), it.excluded)
        }
        stated = result("chosen", null, "light.lamp")
        assertEquals("chosen lights ignore Area exclusions", listOf("light.lamp"),
            sources.selection().counted.map(PanelAssistantLight::entityId))

        stated = result("area", "kitchen", "light.ceiling", "light.lamp")
        assertEquals(HaRoomLightsPhase.COUNTING, sources.selection().phase)
        statedChanged()
        repeat(3) { runCurrent() }
        assertEquals(setOf("light.ceiling"), transport.subscriptions.last())
        assertEquals(1, restated)
        assertEquals(mapOf("light.ceiling" to "on"), sources.liveStates())
        assertEquals(mapOf("light.ceiling" to "on") to true, sources.liveReading())

        // Excluding the last counted light empties the demand: Auto sleep hears no lights at once, before any socket.
        stated = result("area", "kitchen", "light.lamp")
        statedChanged()
        runCurrent()
        assertEquals(emptySet<String>(), snapshots.last().sourceIds)
        assertFalse(snapshots.last().live)

        sources.close()
        owner.close()
    }

    @Test fun `compressed union projection returns every entity changed in one event`() {
        val projection = HaCompressedEntityProjection(setOf(ENTITY_A, PRESENCE))
        val event = JSONObject().put("a", JSONObject()
            .put(ENTITY_A, JSONObject().put("s", "10"))
            .put(PRESENCE, JSONObject().put("s", "on")))

        val updates = projection.applyAll(event)

        assertEquals(setOf(ENTITY_A, PRESENCE), updates.filterIsInstance<HaExactSocketMessage.State>()
            .mapTo(linkedSetOf(), HaExactSocketMessage.State::entityId))
    }

    @Test fun `presence union admits more than sixteen sources`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        val owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
        )

        val sources = (1..32).mapTo(linkedSetOf()) { "binary_sensor.motion_$it" }
        owner.replacePresenceSources(sources)
        runCurrent()

        assertEquals(listOf(sources), transport.subscriptions)
        owner.close()
    }

    @Test fun `subscribe first buffers socket state until REST hydration`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val hydration = CompletableDeferred<JSONObject?>()
        val transport = FakeTransport(connection).apply { states[ENTITY_A] = hydration }
        val observer = RecordingObserver()
        val owner = owner(dispatcher, transport, observer)

        owner.replaceAmbientSource(ENTITY_A)
        repeat(2) { runCurrent() }
        connection.messages.send(HaExactSocketMessage.State(state(ENTITY_A, "50")))
        runCurrent()
        assertTrue(observer.updates.isEmpty())

        hydration.complete(state(ENTITY_A, "10"))
        runCurrent()

        assertEquals(listOf(true, false), observer.updates.map(HaExactEntityUpdate::initial))
        assertEquals(listOf("10", "50"), observer.updates.map { (it as HaExactEntityUpdate.State).json.getString("state") })
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
        assertEquals(1, observer.statuses.count { it.phase == HaExactEntityStreamPhase.LIVE })
        owner.close()
    }

    @Test fun `replacement generation rejects late hydration and closes the old socket`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection()
        val second = FakeConnection()
        val staleHydration = CompletableDeferred<JSONObject?>()
        val transport = FakeTransport(first, second).apply {
            states[ENTITY_A] = staleHydration
            states[ENTITY_B] = CompletableDeferred(state(ENTITY_B, "20"))
        }
        val observer = RecordingObserver()
        val owner = owner(dispatcher, transport, observer)

        owner.replaceAmbientSource(ENTITY_A)
        repeat(2) { runCurrent() }
        owner.replaceAmbientSource(ENTITY_B)
        repeat(2) { runCurrent() }
        staleHydration.complete(state(ENTITY_A, "99"))
        runCurrent()

        assertEquals(listOf(ENTITY_B), observer.updates.map(HaExactEntityUpdate::entityId).distinct())
        assertEquals(1, first.closeCount)
        assertEquals(ENTITY_B, observer.statuses.last().entityId)
        owner.close()
    }

    @Test fun `authentication refresh liveness reconnect and close stay with one owner`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection(autoPong = false)
        val second = FakeConnection(autoPong = true)
        val transport = FakeTransport(first, second).apply {
            rejectSubscriptions = 1
            states[ENTITY_A] = CompletableDeferred(state(ENTITY_A, "10"))
        }
        val forces = mutableListOf<Boolean>()
        val auth = HaApiSessionProvider { force ->
            forces += force
            HaApiSession("https://ha.example", "token-${forces.size}", owner = OWNER)
        }
        val observer = RecordingObserver()
        val owner = owner(
            dispatcher,
            transport,
            observer,
            auth,
            probeIntervalMs = 100,
            pongTimeoutMs = 50,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        assertEquals(listOf(false), forces)
        assertEquals(HaExactEntityStreamPhase.AUTH_FAILED, observer.statuses.last().phase)
        advanceTimeBy(10)
        runCurrent()
        assertEquals(listOf(false, true), forces)

        advanceTimeBy(151)
        runCurrent()
        assertEquals(HaExactEntityStreamPhase.RECONNECTING, observer.statuses.last().phase)
        advanceTimeBy(10)
        runCurrent()
        assertEquals(3, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)

        owner.close()
        runCurrent()
        val callbackCountAfterClose = observer.statuses.size + observer.updates.size
        advanceTimeBy(24L * 60L * 60_000L)
        runCurrent()
        assertEquals(HaExactEntityStreamPhase.STOPPED, observer.statuses.last().phase)
        assertEquals(1, second.closeCount)
        assertEquals(callbackCountAfterClose, observer.statuses.size + observer.updates.size)
    }

    @Test fun `subscribe timeout reconnects while parent cancellation remains available`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection()).apply { subscribeTimeouts = 1 }
        val observer = RecordingObserver()
        val owner = owner(
            dispatcher,
            transport,
            observer,
            subscribeTimeoutMs = 50,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(HaExactEntityStreamPhase.RECONNECTING, observer.statuses.last().phase)
        assertEquals(1, observer.statuses.last().reconnectAttempt)

        advanceTimeBy(10)
        runCurrent()
        assertEquals(2, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
        owner.close()
    }

    @Test fun `hydration timeout closes the socket and reconnects`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection()
        val second = FakeConnection()
        val transport = FakeTransport(first, second).apply { stateTimeouts = 1 }
        val observer = RecordingObserver()
        val owner = owner(
            dispatcher,
            transport,
            observer,
            hydrationTimeoutMs = 50,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(HaExactEntityStreamPhase.RECONNECTING, observer.statuses.last().phase)
        assertEquals(1, first.closeCount)

        advanceTimeBy(10)
        runCurrent()
        assertEquals(2, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
        owner.close()
    }

    @Test fun `close during hydration cancels work and rejects late state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeConnection()
        val hydration = CompletableDeferred<JSONObject?>()
        val transport = FakeTransport(connection).apply { states[ENTITY_A] = hydration }
        val observer = RecordingObserver()
        val owner = owner(dispatcher, transport, observer)

        owner.replaceAmbientSource(ENTITY_A)
        repeat(2) { runCurrent() }
        assertEquals(HaExactEntityStreamPhase.SYNCHRONIZING, observer.statuses.last().phase)

        owner.close()
        hydration.complete(state(ENTITY_A, "99"))
        runCurrent()

        assertEquals(HaExactEntityStreamPhase.STOPPED, observer.statuses.last().phase)
        assertTrue(observer.updates.isEmpty())
        assertEquals(1, connection.closeCount)
    }

    @Test fun `authentication exhausts one forced refresh and same source explicitly recovers`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        val observer = RecordingObserver()
        val forces = mutableListOf<Boolean>()
        var reject = true
        val auth = HaApiSessionProvider { force ->
            forces += force
            if (reject) HaApiSession("https://ha.example", null, rejected = true)
            else HaApiSession("https://ha.example", "token", owner = OWNER)
        }
        val owner = owner(
            dispatcher,
            transport,
            observer,
            auth,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        advanceTimeBy(10)
        runCurrent()
        assertEquals(listOf(false, true), forces)
        assertEquals(HaExactEntityStreamPhase.AUTH_FAILED, observer.statuses.last().phase)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, forces.size)

        reject = false
        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
        owner.close()
    }

    @Test fun `missing stable credential owner parks setup without retry`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        val observer = RecordingObserver()
        var resolves = 0
        val owner = owner(
            dispatcher,
            transport,
            observer,
            auth = HaApiSessionProvider {
                resolves++
                HaApiSession("https://ha.example", "token", owner = null)
            },
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        assertEquals(HaExactEntityStreamPhase.STOPPED, observer.statuses.last().phase)
        assertTrue(observer.statuses.last().detail.contains("credentials changed"))

        advanceTimeBy(24L * 60L * 60_000L)
        runCurrent()
        assertEquals(1, resolves)
        assertEquals(0, transport.subscribeCount)
        owner.close()
    }

    @Test fun `credential owner change during forced refresh parks the generation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection()).apply { rejectSubscriptions = 1 }
        val observer = RecordingObserver()
        val forces = mutableListOf<Boolean>()
        val changedOwner = OWNER.copy(clientId = "replacement-client")
        val owner = owner(
            dispatcher,
            transport,
            observer,
            auth = HaApiSessionProvider { force ->
                forces += force
                HaApiSession("https://ha.example", "token", owner = if (force) changedOwner else OWNER)
            },
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        advanceTimeBy(10)
        runCurrent()

        assertEquals(listOf(false, true), forces)
        assertEquals(HaExactEntityStreamPhase.STOPPED, observer.statuses.last().phase)
        assertTrue(observer.statuses.last().detail.contains("credentials changed"))
        assertEquals(1, transport.subscribeCount)
        owner.close()
    }

    @Test fun `deterministic protocol failure parks after three attempts`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport().apply { protocolSubscriptionFailures = Int.MAX_VALUE }
        val observer = RecordingObserver()
        val owner = owner(
            dispatcher,
            transport,
            observer,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        repeat(2) {
            advanceTimeBy(10)
            runCurrent()
        }
        assertEquals(3, transport.subscribeCount)
        // Parked: no reconnect follows, so the status must not say one is coming.
        assertEquals(HaExactEntityStreamPhase.STOPPED, observer.statuses.last().phase)

        advanceTimeBy(24L * 60L * 60_000L)
        runCurrent()
        assertEquals(3, transport.subscribeCount)
        owner.close()
    }

    @Test fun `a non-transient failure parks the stream and says it stopped`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport().apply { nonTransientFailures = 1 }
        val observer = RecordingObserver()
        val owner = owner(dispatcher, transport, observer, reconnectBaseMs = 10, reconnectMaxMs = 10)

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        advanceTimeBy(24L * 60L * 60_000L)
        runCurrent()
        assertEquals(1, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.STOPPED, observer.statuses.last().phase)
        assertTrue(observer.statuses.last().detail.contains("unexpected reply"))
        owner.close()
    }

    @Test fun `normal remote close reconnects and healthy live resets retry counters`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection()
        val second = FakeConnection()
        val third = FakeConnection()
        val transport = FakeTransport(first, second, third)
        val observer = RecordingObserver()
        val owner = owner(
            dispatcher,
            transport,
            observer,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        first.messages.close()
        runCurrent()
        advanceTimeBy(10)
        runCurrent()
        second.messages.close()
        runCurrent()

        assertEquals(listOf(1, 1), observer.statuses
            .filter { it.phase == HaExactEntityStreamPhase.RECONNECTING }
            .map(HaExactEntityStreamStatus::reconnectAttempt))
        advanceTimeBy(10)
        runCurrent()
        assertEquals(3, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
        owner.close()
    }

    @Test fun `stalled connection close is bounded before reconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = FakeConnection(closeNeverReturns = true)
        val second = FakeConnection()
        val transport = FakeTransport(first, second)
        val observer = RecordingObserver()
        val owner = owner(
            dispatcher,
            transport,
            observer,
            reconnectBaseMs = 10,
            reconnectMaxMs = 10,
            closeTimeoutMs = 50,
        )

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()
        first.messages.close()
        runCurrent()
        advanceTimeBy(50)
        runCurrent()
        advanceTimeBy(10)
        runCurrent()

        assertEquals(2, transport.subscribeCount)
        assertEquals(HaExactEntityStreamPhase.LIVE, observer.statuses.last().phase)
        owner.close()
    }

    @Test fun `observer may replace its source reentrantly without stale delivery`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeTransport(FakeConnection())
        lateinit var owner: HaExactEntityStreamOwner
        val observer = object : HaExactEntityStreamObserver {
            val statuses = mutableListOf<HaExactEntityStreamStatus>()
            val updates = mutableListOf<HaExactEntityUpdate>()
            override fun onStatus(status: HaExactEntityStreamStatus) {
                statuses += status
                if (status.phase == HaExactEntityStreamPhase.SYNCHRONIZING) owner.replaceAmbientSource(null)
            }
            override fun onUpdate(update: HaExactEntityUpdate) {
                updates += update
            }
        }
        owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) },
            transport = transport,
            workerDispatcher = dispatcher,
        )
        owner.bindAmbient(observer)

        owner.replaceAmbientSource(ENTITY_A)
        runCurrent()

        assertEquals(HaExactEntityStreamPhase.DISABLED, observer.statuses.last().phase)
        assertTrue(observer.updates.isEmpty())
        owner.close()
    }

    private fun kotlinx.coroutines.test.TestScope.owner(
        dispatcher: CoroutineDispatcher,
        transport: FakeTransport,
        observer: RecordingObserver,
        auth: HaApiSessionProvider = HaApiSessionProvider {
            HaApiSession("https://ha.example", "token", owner = OWNER)
        },
        probeIntervalMs: Long = 45_000L,
        pongTimeoutMs: Long = 15_000L,
        reconnectBaseMs: Long = 1_000L,
        reconnectMaxMs: Long = 60_000L,
        subscribeTimeoutMs: Long = 35_000L,
        hydrationTimeoutMs: Long = 20_000L,
        closeTimeoutMs: Long = 5_000L,
    ) = HaExactEntityStreamOwner(
        scope = this,
        auth = auth,
        transport = transport,
        workerDispatcher = dispatcher,
        probeIntervalMs = probeIntervalMs,
        pongTimeoutMs = pongTimeoutMs,
        // The probe deadline is computed on this clock while the waits run on the scheduler's; the
        // two must agree or a slow host makes the deadline fall due early and probes over-fire.
        monotonicMillis = { testScheduler.currentTime },
        reconnectBaseMs = reconnectBaseMs,
        reconnectMaxMs = reconnectMaxMs,
        subscribeTimeoutMs = subscribeTimeoutMs,
        hydrationTimeoutMs = hydrationTimeoutMs,
        closeTimeoutMs = closeTimeoutMs,
    ).also { it.bindAmbient(observer) }

    private class RecordingObserver : HaExactEntityStreamObserver {
        val statuses = mutableListOf<HaExactEntityStreamStatus>()
        val updates = mutableListOf<HaExactEntityUpdate>()
        override fun onStatus(status: HaExactEntityStreamStatus) {
            statuses += status
        }
        override fun onUpdate(update: HaExactEntityUpdate) {
            updates += update
        }
    }

    private class FakeConnection(
        private val autoPong: Boolean = true,
        private val closeNeverReturns: Boolean = false,
    ) : HaExactEntityConnection {
        val messages = Channel<HaExactSocketMessage>(Channel.UNLIMITED)
        var closeCount = 0
        override suspend fun receive(): HaExactSocketMessage = messages.receive()
        override suspend fun ping(id: Int) {
            if (autoPong) messages.send(HaExactSocketMessage.Pong(id))
        }
        override suspend fun close() {
            closeCount++
            if (closeNeverReturns) awaitCancellation()
            messages.close()
        }
    }

    private class FakeTransport(vararg connections: FakeConnection) : HaExactEntityStreamTransport {
        private val connections = ArrayDeque(connections.toList())
        val states = linkedMapOf<String, CompletableDeferred<JSONObject?>>()
        var rejectSubscriptions = 0
        var subscribeTimeouts = 0
        var protocolSubscriptionFailures = 0
        var nonTransientFailures = 0
        var stateTimeouts = 0
        var subscribeCount = 0
        val subscriptions = mutableListOf<Set<String>>()
        val baseUrls = mutableListOf<String>()

        override suspend fun subscribe(
            baseUrl: String,
            accessToken: String,
            entityIds: Set<String>,
        ): HaExactEntityConnection {
            subscribeCount++
            baseUrls += baseUrl
            subscriptions += entityIds
            if (rejectSubscriptions-- > 0) throw HaAuthenticationException("rejected")
            if (subscribeTimeouts-- > 0) awaitCancellation()
            if (protocolSubscriptionFailures-- > 0) throw HaProtocolException("invalid handshake")
            if (nonTransientFailures-- > 0) throw IllegalStateException("unexpected reply")
            return connections.removeFirst()
        }

        override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? {
            if (stateTimeouts-- > 0) awaitCancellation()
            return states.getOrPut(entityId) { CompletableDeferred(state(entityId, "1")) }.await()
        }
    }

    private companion object {
        const val ENTITY_A = "sensor.room_illuminance"
        const val ENTITY_B = "sensor.hall_illuminance"
        const val PRESENCE = "binary_sensor.room_motion"
        const val PRESENCE_B = "binary_sensor.hall_motion"
        const val LIGHT = "light.kitchen_ceiling"
        val OWNER = HaAuthOwner("https://ha.example", "refresh", "client", "")
        fun state(entityId: String, value: String) = JSONObject()
            .put("entity_id", entityId)
            .put("state", value)
            .put("last_updated", "2026-07-17T10:00:00Z")
            .put("attributes", JSONObject().put("device_class", "illuminance").put("unit_of_measurement", "lx"))

        fun presenceState(value: String, observedAt: Long, entityId: String = PRESENCE) = JSONObject()
            .put("entity_id", entityId)
            .put("state", value)
            .put("last_updated", java.time.Instant.ofEpochMilli(observedAt).toString())
            .put("attributes", JSONObject().put("device_class", "motion"))
    }
}
