package io.panelassistant.android.sensors

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.autoSleep
import io.panelassistant.android.bindAcceptedHello
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.haUrl
import io.panelassistant.android.http.HaAreaRuntime
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.storeStatedPush
import io.panelassistant.android.http.HaAreaProtocol
import io.panelassistant.android.panelassistant.PanelAssistantHaArea
import io.panelassistant.android.panelassistant.PanelAssistantHaReads
import io.panelassistant.android.panelassistant.PanelAssistantPresenceResult
import io.panelassistant.android.panelassistant.PanelAssistantPresenceStated
import io.panelassistant.android.panelassistant.PanelAssistantReadException
import io.panelassistant.android.panelassistant.PanelAssistantPresenceStore
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionRequests
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.stableOwner
import io.panelassistant.android.control.AutoSleepController
import io.panelassistant.android.control.AutoSleepLearnedLease
import io.panelassistant.android.control.AutoSleepLearning
import io.panelassistant.android.control.AutoSleepLocalEvidence
import io.panelassistant.android.control.AutoSleepManagerHandle
import io.panelassistant.android.control.AutoSleepRuntimeConfig
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.PRESENCE_GAP_GRACE_MS
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.util.MonotonicDeadline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.channels.Channel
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
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The panel's half of presence selection (protocol section 28): Panel Assistant's stated result, read through the
 * real wire parser, becomes the selection, lease, keys and phases the controller and pages saw from discovery.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HaPresenceSourceManagerTest {
    @Test fun `Auto sleep follows a Home Assistant Area rename within the same session`() = runTest {
        followAreaRefresh("room", "Living room", ENTITY)
    }

    @Test fun `Auto sleep follows a Home Assistant device move within the same session`() = runTest {
        followAreaRefresh("hall", "Hall", SECOND)
    }

    private suspend fun TestScope.followAreaRefresh(areaId: String, areaName: String, entityId: String) {
        val config = Config(fakePreferences(mapOf(
            "auto_sleep" to true,
            PresenceMode.KEY to "home_assistant",
            "ha_area" to "Room",
            "panel_id" to "panel-device",
        )).instance)
        config.setHaConnection("https://ha.example", "token")
        val requests = PanelAssistantSessionRequests(
            offer = { PanelAssistantPresenceStore.offer(config) },
            onRestated = { token, offer, code -> PanelAssistantPresenceStore.restated(config, token, offer, code) },
        )
        val session = "area-refresh"
        val helloOffer = requests.helloOffer()
        fun area(id: String, name: String) = JSONObject().put("id", id).put("name", name)
            .put("admin", false).put("areas", JSONArray())
        fun result(id: String, name: String, selected: String, digest: String) = JSONObject()
            .put("area", area(id, name)).put("mode", "area").put("digest", digest.repeat(32))
            .put("sources", JSONArray().put(source(selected, areaName = name)))
        assertTrue(bindAcceptedHello(config, HaConnectionRoutes.current(config), PanelAssistantSession(
            5, session, listOf("management"), "1",
            connection = HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()),
            entryId = "entry",
            haFacts = JSONObject().put("device_id", "panel-device").put("area", area("room", "Room")),
            presence = result("room", "Room", ENTITY, "1"),
            presenceReplied = true,
            presenceOffer = helloOffer,
        )))
        requests.open(session, helloOffer)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection(), FakeExactConnection())
        val owner = HaExactEntityStreamOwner(
            scope = backgroundScope, auth = auth(), transport = exact, workerDispatcher = dispatcher,
        )
        lateinit var manager: HaPresenceSourceManager
        val controller = AutoSleepController(
            scope = backgroundScope,
            screen = ScreenController(
                FakeBacklight(), FakeScreenPower(), FakeRootShell(), FakeDaemon(), FakeWakeTap(),
                ScreenOff.DAEMON_BLPOWER,
            ),
            configuration = { AutoSleepRuntimeConfig(config.autoSleep, config.haUrl, config.haArea) },
            learning = object : AutoSleepLearning {
                override fun learnedLease(partition: String, baseLeaseMs: Long) =
                    AutoSleepLearnedLease(baseLeaseMs, 0, 0, MIN_AUTO_SLEEP_LEASE_MS)
                override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) = Unit
                override fun recordCorrection(partition: String, floorMs: Long) = Unit
                override fun flush() = Unit
            },
            elapsedRealtime = { testScheduler.currentTime },
            epochMillis = { 1_000L },
            workerDispatcher = dispatcher,
            sourceManagerFactory = { offer ->
                manager = HaPresenceSourceManager(config, owner, offer, requests, requests::restate)
                AutoSleepManagerHandle(manager::configure, manager::close, manager::refresh)
            },
        )
        val areaScope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext.job) + dispatcher)
        val areaRuntime = HaAreaRuntime(config, areaScope, Any(), onAreaAdopted = { controller.refresh() }) { false }
        fun status() = JSONObject(controller.statusJson())
        fun pushPresence(body: JSONObject): Set<String> = storeStatedPush(
            config, PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE,
            JSONObject().put("presence", body).put(PanelAssistantPresenceStore.STAMP, PanelAssistantPresenceStore.requestStamp()),
            session,
        ) { true }
        try {
            areaRuntime.startHaAreaConvergence()
            assertTrue(controller.start())
            runCurrent()
            assertEquals("live", status().getString("phase"))
            assertEquals("Room", status().getString("area_name"))

            val refresh = JSONObject().put("ha", JSONObject().put("area", area(areaId, areaName)))
            assertEquals(setOf("area"), storeStatedPush(
                config, PanelAssistantTransportProtocol.MANAGE_HA_AREA_REFRESH, refresh, session,
            ) { true })
            runCurrent()
            areaScope.coroutineContext.job.children.toList().joinAll()
            assertEquals(areaName, config.haArea)
            assertFalse(config.haAreaUserOverride)

            // Panel Assistant may push again for the old request before it receives the restatement.
            val oldResult = if (areaId == "room") result(areaId, areaName, entityId, "2") else result("room", "Room", ENTITY, "2")
            assertEquals(setOf("presence.update"), pushPresence(oldResult))
            runCurrent()
            assertEquals("discovering", status().getString("phase"))
            val restatement = requests.next(7L, session)
            assertTrue("the open session restates presence after Area adoption", restatement != null)
            val command = JSONObject(checkNotNull(restatement))
            assertEquals("panel_assistant/presence", command.getString("type"))
            assertEquals(session, command.getString("session"))
            assertEquals(areaName, command.getJSONObject("presence").getString("area"))
            assertTrue(requests.result(7L, JSONObject().put("type", "result").put("success", true)))

            assertEquals(setOf("presence.update"), pushPresence(result(areaId, areaName, entityId, "3")))
            runCurrent()
            assertEquals("live", status().getString("phase"))
            assertEquals(areaName, status().getString("area_name"))
            assertEquals(setOf(entityId), exact.subscriptions.last())
        } finally {
            areaRuntime.stop()
            manager.close()
            owner.close()
            requests.close()
        }
    }

    @Test fun `an Area result selects available sources with evidence, minus exclusions, at the largest suggested lease`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection())
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val exclusions = FakeExclusions(mutableSetOf(SECOND))
        val reads = FakeReads()
        val stated = FakeStated(areaResult(
            source(ENTITY, lease = 23 * MINUTE),
            source(SECOND, behaviour = "sustained", lease = 40 * MINUTE),
            source(THIRD, behaviour = "mixed", lease = 15 * MINUTE),
            source("binary_sensor.quiet", behaviour = "insufficient", lease = 59 * MINUTE),
            source("binary_sensor.offline", available = false, lease = 59 * MINUTE),
        ))
        val (manager, owner) = manager(dispatcher, exact, aggregates, stated, exclusions = exclusions, reads = reads)

        manager.configure(request())
        runCurrent()

        val live = aggregates.last { it.phase == HaPresencePhase.LIVE }
        assertEquals(setOf(ENTITY, THIRD), exact.subscriptions.single())
        assertEquals(setOf(ENTITY, THIRD), live.selectedEntityIds)
        assertEquals(setOf(ENTITY, SECOND, THIRD), live.discoveredEntityIds)
        // The excluded source's 40 minutes no longer count.
        assertEquals(23 * MINUTE, live.learnedLeaseMs)
        assertEquals("Room", live.areaName)
        assertEquals(presenceOpaqueKey("ha-instance", "area", "room"), live.areaKey)
        assertFalse(live.chosenSources)
        assertEquals("the stored result serves without any read", 0, reads.kinds.size)
        manager.close()
        owner.close()
    }

    @Test fun `the learned lease stays within ten and sixty minutes`() {
        fun lease(minutes: Long) = (resolvePresence(
            areaResult(source(ENTITY, lease = minutes * MINUTE)), emptyList(), FakeExclusions(), 1L,
        ) as HaPresenceOutcome.Selected).resolution.learnedLeaseMs
        assertEquals(10 * MINUTE, lease(4))
        assertEquals(17 * MINUTE, lease(17))
        assertEquals(60 * MINUTE, lease(90))
    }

    @Test fun `each Area outcome keeps the phase and detail the pages explain`() {
        fun outcome(stated: PanelAssistantPresenceStated, excluded: Set<String> = emptySet()) =
            resolvePresence(stated, emptyList(), FakeExclusions(excluded.toMutableSet()), 1L)

        assertEquals(HaPresenceOutcome.Absent(HaPresencePhase.NO_AREA, "no_area"), outcome(areaResult(area = null)))
        assertEquals(
            HaPresenceOutcome.Absent(HaPresencePhase.NO_CREDIBLE_SOURCES, "no_device_source", "Room"),
            outcome(areaResult()),
        )
        assertEquals(
            HaPresenceOutcome.Absent(HaPresencePhase.NO_CREDIBLE_SOURCES, "insufficient_history", "Room"),
            outcome(areaResult(source(ENTITY, behaviour = "insufficient"), source(SECOND, available = false))),
        )
        // A failed read arrives as Panel Assistant sends it: the Area, no sources, and the failure.
        assertEquals(
            HaPresenceOutcome.Absent(HaPresencePhase.DISCOVERY_FAILED, "history_transport", "Room"),
            outcome(areaResult(failure = "history_transport")),
        )
        assertEquals(
            HaPresenceOutcome.Absent(HaPresencePhase.DISCOVERY_FAILED, "history_limit", "Room"),
            outcome(areaResult(failure = "history_limit")),
        )
        val allExcluded = outcome(areaResult(source(ENTITY)), excluded = setOf(ENTITY)) as HaPresenceOutcome.Selected
        assertTrue(allExcluded.resolution.selectedEntityIds.isEmpty())
        assertEquals(setOf(ENTITY), allExcluded.resolution.discoveredEntityIds)
        assertEquals(HaPresenceOutcome.Waiting, outcome(PanelAssistantPresenceStated.Pending))
        assertEquals(
            HaPresenceOutcome.Absent(HaPresencePhase.UNAVAILABLE, PRESENCE_UNSUPPORTED),
            outcome(PanelAssistantPresenceStated.Unsupported),
        )
    }

    @Test fun `a failed read of chosen sources is a discovery failure, not missing sensors`() {
        // Panel Assistant's failure payload for a chosen key: no sources, no missing ids, the failure code.
        val outcome = resolvePresence(chosenResult(failure = "history_transport"), listOf(ENTITY), FakeExclusions(), 1L, "Room")
        assertEquals(HaPresenceOutcome.Absent(HaPresencePhase.DISCOVERY_FAILED, "history_transport", "Room"), outcome)
    }

    @Test fun `phases reach the controller as aggregates, and nothing streams without a selection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection())
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val stated = FakeStated(PanelAssistantPresenceStated.Pending)
        val (manager, owner) = manager(dispatcher, exact, aggregates, stated, exclusions = FakeExclusions(mutableSetOf(ENTITY)))

        manager.configure(request())
        runCurrent()
        assertEquals(HaPresencePhase.DISCOVERING, aggregates.last().phase)

        stated.state(areaResult(area = null))
        runCurrent()
        assertEquals(HaPresencePhase.NO_AREA, aggregates.last().phase)
        assertEquals("no_area", aggregates.last().detail)

        stated.state(areaResult(source(ENTITY)))
        runCurrent()
        assertEquals(HaPresencePhase.NO_INCLUDED_SOURCES, aggregates.last().phase)
        assertEquals("Room", aggregates.last().areaName)
        assertEquals(setOf(ENTITY), aggregates.last().discoveredEntityIds)

        stated.state(PanelAssistantPresenceStated.Unsupported)
        runCurrent()
        assertEquals(HaPresencePhase.UNAVAILABLE, aggregates.last().phase)
        assertEquals(PRESENCE_UNSUPPORTED, aggregates.last().detail)
        assertTrue(exact.subscriptions.isEmpty())
        manager.close()
        owner.close()
    }

    @Test fun `chosen sources replace the Area guess, any Area or platform, and report the missing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection())
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val chosen = FakeChosen(HELPER, ENTITY, GONE)
        // Panel Assistant sends no Area for a chosen result; that is not "no Area".
        val stated = FakeStated(chosenResult(
            source(ENTITY, behaviour = "insufficient", lease = 12 * MINUTE),
            source(HELPER, platform = "group", areaName = "Kitchen", available = false, lease = 31 * MINUTE),
            missing = listOf(GONE),
        ))
        val (manager, owner) = manager(
            dispatcher, exact, aggregates, stated, chosen = chosen,
            areaFacts = { PanelAssistantHaArea("room", "Room", false, emptyList()) },
        )

        manager.configure(request())
        runCurrent()

        val live = aggregates.last { it.phase == HaPresencePhase.LIVE }
        assertEquals(setOf(HELPER, ENTITY), exact.subscriptions.single())
        assertEquals(setOf(HELPER, ENTITY), live.selectedEntityIds)
        assertTrue(live.chosenSources)
        assertEquals(setOf(GONE), live.missingEntityIds)
        assertEquals("the lease comes from every present choice", 31 * MINUTE, live.learnedLeaseMs)
        assertEquals("Room", live.areaName)
        assertEquals(presenceOpaqueKey("ha-instance", "chosen", ""), live.areaKey)
        assertEquals("exclusions do not apply to chosen sources",
            HaPresenceSourceUpdate.UNAVAILABLE, manager.setSourceIncluded(live.areaKey, "0".repeat(64), false))

        stated.state(chosenResult(missing = listOf(HELPER, ENTITY, GONE)))
        runCurrent()
        val missing = aggregates.last()
        assertEquals(HaPresencePhase.NO_CREDIBLE_SOURCES, missing.phase)
        assertEquals("chosen_sources_missing", missing.detail)
        assertTrue(missing.chosenSources)
        assertEquals(setOf(HELPER, ENTITY, GONE), missing.missingEntityIds)
        manager.close()
        owner.close()
    }

    @Test fun `a restated result that changes nothing keeps the generation and the live feed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection(), FakeExactConnection())
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val stated = FakeStated(areaResult(source(ENTITY, lease = 20 * MINUTE)))
        val (manager, owner) = manager(dispatcher, exact, aggregates, stated)
        manager.configure(request())
        runCurrent()
        val live = manager.latestAggregate()
        val before = aggregates.size

        // A new digest with the same selection: only the stored lease changes, carried by the next feed snapshot.
        stated.state(areaResult(source(ENTITY, lease = 30 * MINUTE, name = "Renamed")))
        runCurrent()

        assertEquals(before, aggregates.size)
        assertEquals(1, exact.subscriptions.size)
        assertEquals(live.managerGeneration, manager.latestAggregate().managerGeneration)
        manager.acceptFeed(feed(live, revision = live.feedRevision + 1L, value = HaPresenceValue.ON))
        assertEquals(30 * MINUTE, manager.latestAggregate().learnedLeaseMs)

        stated.state(areaResult(source(ENTITY, lease = 30 * MINUTE), source(SECOND)))
        runCurrent()
        assertEquals(setOf(ENTITY, SECOND), exact.subscriptions.last())
        assertTrue(manager.latestAggregate().managerGeneration > live.managerGeneration)
        manager.close()
        owner.close()
    }

    @Test fun `an excluded source stays in the chart but leaves the live stream, and comes back`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection(), FakeExactConnection())
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val exclusions = FakeExclusions(mutableSetOf(SECOND))
        val reads = FakeReads()
        val stated = FakeStated(areaResult(source(ENTITY, name = "Hall"), source(SECOND, name = "Desk")))
        val (manager, owner) = manager(dispatcher, exact, aggregates, stated, exclusions = exclusions, reads = reads)
        manager.configure(request())
        runCurrent()
        reads.transitions = JSONObject()
            .put(ENTITY, JSONArray().put(JSONArray(listOf(5 * MINUTE, "off"))).put(JSONArray(listOf(12 * MINUTE, "on")))
                .put(JSONArray(listOf(12 * MINUTE, "off"))).put(JSONArray(listOf(13 * MINUTE, "off"))))

        val history = manager.selectedHistory(10 * MINUTE, 20 * MINUTE)

        assertEquals(listOf(PanelAssistantHaReads.PRESENCE_HISTORY), reads.kinds)
        val args = reads.args.single()
        assertEquals(listOf(SECOND, ENTITY), args.getJSONArray("entity_ids").let { a -> (0 until a.length()).map(a::getString) })
        assertEquals(10 * MINUTE, args.getLong("start"))
        assertEquals(20 * MINUTE, args.getLong("end"))
        assertEquals(setOf(ENTITY), history.sourceIds)
        assertEquals(setOf(ENTITY, SECOND), history.discoveredSourceIds)
        assertEquals(setOf(SECOND), history.excludedSourceIds)
        // Clamped to the start, same instant last wins, a repeat of the held value dropped, as the panel's parser
        // did; an id Panel Assistant left out has none.
        assertEquals(
            listOf(
                HaPresenceTransition(ENTITY, 10 * MINUTE, HaPresenceValue.OFF),
                HaPresenceTransition(ENTITY, 12 * MINUTE, HaPresenceValue.OFF),
            ),
            history.transitions.getValue(ENTITY),
        )
        assertEquals(emptyList<HaPresenceTransition>(), history.transitions.getValue(SECOND))
        assertEquals(mapOf(ENTITY to "Hall", SECOND to "Desk"), history.sourceLabels)
        assertEquals("Room", history.areaName)
        assertEquals(presenceOpaqueKey("ha-instance", "source", "room", SECOND), history.sourceKeys.getValue(SECOND))

        val sourceKey = history.sourceKeys.getValue(SECOND)
        assertEquals(HaPresenceSourceUpdate.REFUSED, manager.setSourceIncluded(history.areaKey, sourceKey, true) { false })
        assertEquals(setOf(SECOND), exclusions.excluded("room"))
        assertEquals(HaPresenceSourceUpdate.UPDATED, manager.setSourceIncluded(history.areaKey, sourceKey, true))
        runCurrent()
        assertEquals(setOf(ENTITY, SECOND), exact.subscriptions.last())
        assertTrue(exclusions.excluded("room").isEmpty())
        assertEquals(HaPresenceSourceUpdate.STALE, manager.setSourceIncluded("f".repeat(64), history.sourceKeys.getValue(SECOND), false))
        manager.close()
        owner.close()
    }

    @Test fun `the chart's history failures keep their codes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val reads = FakeReads()
        val (manager, owner) = manager(
            dispatcher, FakeExactTransport(FakeExactConnection()), mutableListOf(),
            FakeStated(areaResult(source(ENTITY))), reads = reads,
        )
        manager.configure(request())
        runCurrent()

        reads.failure = PanelAssistantHaReads.CODE_HISTORY_LIMIT
        assertTrue(runCatching { manager.selectedHistory(0L, MINUTE) }.exceptionOrNull() is HaPresenceHistoryLimitException)
        reads.failure = PanelAssistantHaReads.CODE_HISTORY_TRANSPORT
        assertEquals("history_transport", runCatching { manager.selectedHistory(0L, MINUTE) }.exceptionOrNull()?.message)
        reads.failure = PanelAssistantHaReads.CODE_NO_SESSION
        assertEquals("history_unavailable", runCatching { manager.selectedHistory(0L, MINUTE) }.exceptionOrNull()?.message)
        manager.close()
        owner.close()
    }

    @Test fun `the picker lists Panel Assistant's sensors with the owner's choice and the missing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val reads = FakeReads().apply {
            sources = JSONArray()
                .put(JSONObject().put("entity_id", HELPER).put("name", "Kitchen zone").put("area_name", "Kitchen")
                    .put("device_class", "occupancy").put("platform", "group"))
                .put(JSONObject().put("entity_id", ENTITY).put("name", "Room motion").put("area_name", "")
                    .put("device_class", "motion").put("platform", "zha"))
                .put(JSONObject().put("entity_id", "light.not_a_sensor"))
        }
        val (manager, owner) = manager(
            dispatcher, FakeExactTransport(), mutableListOf(), FakeStated(PanelAssistantPresenceStated.Pending),
            reads = reads, chosen = FakeChosen(HELPER, GONE),
        )

        val catalog = manager.sourceCatalog()

        assertEquals(listOf(PanelAssistantHaReads.PRESENCE_SOURCES), reads.kinds)
        assertEquals(listOf(HELPER, GONE), catalog.chosen)
        assertEquals(listOf(GONE), catalog.missing)
        assertEquals(
            listOf(
                HaPresencePickerRow(HELPER, "Kitchen zone", "Kitchen", "occupancy", "group"),
                HaPresencePickerRow(ENTITY, "Room motion", "", "motion", "zha"),
            ),
            catalog.candidates,
        )
        manager.close()
        owner.close()
    }

    @Test fun `the Area prerequisite comes from the facts Panel Assistant states`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val areas = listOf(HaAreaProtocol.HaArea("room", "Room"), HaAreaProtocol.HaArea("kitchen", "Kitchen"))
        var facts: PanelAssistantHaArea? = PanelAssistantHaArea("room", "Room", false, areas)
        var session = HaApiSession("https://ha.example", "token", owner = OWNER)
        val chosen = FakeChosen()
        val (manager, owner) = manager(
            dispatcher, FakeExactTransport(), mutableListOf(), FakeStated(PanelAssistantPresenceStated.Pending),
            chosen = chosen, areaFacts = { facts }, auth = HaApiSessionProvider { session },
        )

        val assigned = manager.prerequisite()
        assertEquals(HaPanelAreaPrerequisitePhase.ASSIGNED, assigned.phase)
        assertEquals("Room", assigned.areaName)
        assertEquals(OWNER, assigned.authOwner)
        assertEquals("Kitchen", manager.prerequisite("kitchen").areaName)
        assertEquals("an unknown override falls back to the device's Area", "Room", manager.prerequisite("Attic").areaName)

        facts = PanelAssistantHaArea(null, null, false, areas)
        assertEquals(HaPanelAreaPrerequisitePhase.UNASSIGNED, manager.prerequisite().phase)
        assertEquals(HaPanelAreaPrerequisitePhase.ASSIGNED, manager.prerequisite("Kitchen").phase)
        chosen.ids += ENTITY
        assertEquals("chosen sensors need no Area", HaPanelAreaPrerequisitePhase.ASSIGNED, manager.prerequisite().phase)

        facts = null
        assertEquals(HaPanelAreaPrerequisitePhase.UNAVAILABLE, manager.prerequisite().phase)
        session = HaApiSession("https://ha.example", null, rejected = true)
        assertEquals(HaPanelAreaPrerequisitePhase.AUTH_FAILED, manager.prerequisite().phase)
        manager.close()
        owner.close()
    }

    @Test fun `a changed choice or request is restated to Panel Assistant`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var restated = 0
        val chosen = FakeChosen()
        val (manager, owner) = manager(
            dispatcher, FakeExactTransport(FakeExactConnection()), mutableListOf(), FakeStated(areaResult(source(ENTITY))),
            chosen = chosen, onRequestChanged = { restated++ },
        )
        manager.configure(request())
        runCurrent()
        assertEquals(1, restated)
        manager.configure(request())
        assertEquals("an unchanged request is not restated", 1, restated)

        assertEquals(HaPresenceSourceUpdate.REFUSED, manager.setChosenSources(listOf(HELPER)) { false })
        assertEquals(emptyList<String>(), chosen.ids)
        assertEquals(1, restated)

        assertEquals(HaPresenceSourceUpdate.UPDATED, manager.setChosenSources(listOf(HELPER)))
        assertEquals(listOf(HELPER), chosen.ids)
        assertEquals(2, restated)
        manager.configure(request(enabled = false))
        assertEquals(3, restated)
        manager.close()
        owner.close()
    }

    @Test fun `aggregate admission rejects stale epoch generation and revision`() {
        val current = HaPresenceAggregate(
            controllerEpoch = 7L,
            managerGeneration = 11L,
            feedGeneration = 13L,
            feedRevision = 17L,
            selectedEntityIds = setOf(ENTITY),
            hydrated = true,
        )
        fun feed(generation: Long, revision: Long) = HaPresenceFeedSnapshot(
            generation = generation,
            revision = revision,
            sourceIds = setOf(ENTITY),
        )

        assertFalse(current.admits(feed(13L, 18L), epoch = 6L, generation = 11L))
        assertFalse(current.admits(feed(13L, 18L), epoch = 7L, generation = 10L))
        assertFalse(current.admits(feed(12L, 99L), epoch = 7L, generation = 11L))
        assertFalse(current.admits(feed(13L, 17L), epoch = 7L, generation = 11L))
        assertFalse(current.admits(feed(13L, 16L), epoch = 7L, generation = 11L))
        assertTrue(current.admits(feed(13L, 18L), epoch = 7L, generation = 11L))
        assertTrue(current.admits(feed(14L, 0L), epoch = 7L, generation = 11L))
    }

    @Test fun `aggregate collections reject mutation and isolate constructor inputs`() {
        val states = linkedMapOf(ENTITY to HaPresenceValue.OFF)
        val ids = linkedSetOf(ENTITY)
        val aggregate = HaPresenceAggregate(finalStates = states, selectedEntityIds = ids)

        states[ENTITY] = HaPresenceValue.ON
        ids += "binary_sensor.late"
        assertEquals(mapOf(ENTITY to HaPresenceValue.OFF), aggregate.finalStates)
        assertEquals(setOf(ENTITY), aggregate.selectedEntityIds)
        assertTrue(runCatching {
            @Suppress("UNCHECKED_CAST")
            (aggregate.finalStates as MutableMap<String, HaPresenceValue>)[ENTITY] = HaPresenceValue.ON
        }.exceptionOrNull() is UnsupportedOperationException)
        assertTrue(runCatching {
            @Suppress("UNCHECKED_CAST")
            (aggregate.selectedEntityIds as MutableSet<String>) += "binary_sensor.late"
        }.exceptionOrNull() is UnsupportedOperationException)
    }

    @Test fun `aggregate preserves final OFF with an advanced activity marker`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = FakeExactConnection()
        val hydration = CompletableDeferred<JSONObject?>()
        val exact = FakeExactTransport(connection).apply { deferredStates[ENTITY] = hydration }
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val (manager, owner) = manager(dispatcher, exact, aggregates)

        manager.configure(request(controllerEpoch = 23L))
        repeat(2) { runCurrent() }
        connection.messages.send(HaExactSocketMessage.State(ENTITY, state(ENTITY, "on", 2_000L)))
        connection.messages.send(HaExactSocketMessage.State(ENTITY, state(ENTITY, "off", 3_000L)))
        runCurrent()
        hydration.complete(state(ENTITY, "off", 1_000L))
        runCurrent()

        val live = aggregates.last { it.phase == HaPresencePhase.LIVE }
        assertEquals(23L, live.controllerEpoch)
        assertTrue(live.hydrated)
        assertEquals(HaPresenceValue.OFF, live.finalStates.getValue(ENTITY))
        assertEquals(ENTITY, live.activityMarker?.entityId)
        assertTrue(checkNotNull(live.activityMarker).sequence > 0L)
        manager.close()
        owner.close()
    }

    @Test fun `unchanged feed snapshot does not republish an aggregate`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection()).apply { states[ENTITY] = state(ENTITY, "off") }
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val (manager, owner) = manager(dispatcher, exact, aggregates)

        manager.configure(request())
        runCurrent()
        val exposed = aggregates.last { it.hydrated }
        val mutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (exposed.finalStates as MutableMap<String, HaPresenceValue>)[ENTITY] = HaPresenceValue.ON
        }.exceptionOrNull()
        assertTrue(mutation is UnsupportedOperationException)
        assertEquals(HaPresenceValue.OFF, manager.latestAggregate().finalStates.getValue(ENTITY))
        val before = aggregates.size
        owner.replacePresenceSources(setOf(ENTITY))
        runCurrent()

        assertEquals(before, aggregates.size)
        manager.close()
        owner.close()
    }

    @Test fun `refresh and newer controller epoch reject stale feed versions`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection()).apply { states[ENTITY] = state(ENTITY, "off") }
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val (manager, owner) = manager(dispatcher, exact, aggregates)

        manager.configure(request(controllerEpoch = 41L))
        runCurrent()
        val first = manager.latestAggregate()
        manager.refresh()
        runCurrent()
        val refreshed = manager.latestAggregate()
        assertEquals(41L, refreshed.controllerEpoch)
        assertEquals(first.managerGeneration, refreshed.managerGeneration)
        assertEquals(first.feedGeneration, refreshed.feedGeneration)
        assertEquals(first.feedRevision, refreshed.feedRevision)

        val afterRefresh = aggregates.size
        manager.acceptFeed(feed(refreshed, revision = refreshed.feedRevision - 1L))
        manager.acceptFeed(feed(refreshed, revision = refreshed.feedRevision))
        assertEquals(afterRefresh, aggregates.size)

        manager.configure(request(controllerEpoch = 42L))
        runCurrent()
        val newerEpoch = manager.latestAggregate()
        assertEquals(42L, newerEpoch.controllerEpoch)
        val afterEpoch = aggregates.size
        manager.acceptFeed(feed(newerEpoch, revision = newerEpoch.feedRevision - 1L))
        assertEquals(afterEpoch, aggregates.size)

        manager.acceptFeed(feed(newerEpoch, generation = newerEpoch.feedGeneration + 1L, revision = 0L))
        assertEquals(newerEpoch.feedGeneration + 1L, manager.latestAggregate().feedGeneration)
        assertEquals(0L, manager.latestAggregate().feedRevision)
        manager.close()
        owner.close()
    }

    @Test fun `a waiting presence refresh cannot restore the previous Area configuration epoch`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection(), FakeExactConnection())
        val stated = FakeStated(areaResult(source(ENTITY)))
        val (manager, owner) = manager(dispatcher, exact, mutableListOf(), stated)
        try {
            manager.configure(request(controllerEpoch = 41L).copy(preferredAreaName = "Room"))
            runCurrent()
            assertEquals(HaPresencePhase.LIVE, manager.latestAggregate().phase)

            // The monitor only controls scheduling. Exercise the same refresh the stated-result listener calls.
            val refresh = FutureTask { manager.refresh() }
            synchronized(managerMonitor(manager)) {
                val worker = thread(isDaemon = true) { refresh.run() }
                val deadline = MonotonicDeadline(5_000)
                while (worker.state != Thread.State.BLOCKED && deadline.remainingMs() > 0L) Thread.yield()
                assertEquals("refresh reached the manager monitor", Thread.State.BLOCKED, worker.state)
                manager.configure(request(controllerEpoch = 42L).copy(preferredAreaName = "Hall"))
            }
            refresh.get(5, TimeUnit.SECONDS)

            stated.state(areaResult(
                source(SECOND, areaName = "Hall"), area = JSONObject().put("id", "hall").put("name", "Hall"),
            ))
            runCurrent()
            val live = manager.latestAggregate()
            assertEquals(HaPresencePhase.LIVE, live.phase)
            assertEquals("Hall", live.areaName)
            assertEquals(setOf(SECOND), live.selectedEntityIds)
            assertEquals(42L, live.controllerEpoch)
        } finally {
            manager.close()
            owner.close()
        }
    }

    @Test fun `presence request change callbacks run outside the manager monitor`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val callbackLocks = mutableListOf<Boolean>()
        lateinit var monitor: Any
        val (manager, owner) = manager(
            dispatcher, FakeExactTransport(), mutableListOf(),
            onRequestChanged = { callbackLocks += Thread.holdsLock(monitor) },
        )
        monitor = managerMonitor(manager)
        try {
            manager.refresh()
            manager.configure(request())
            assertEquals(listOf(false, false), callbackLocks)
        } finally {
            manager.close()
            owner.close()
        }
    }

    private fun managerMonitor(manager: HaPresenceSourceManager): Any =
        HaPresenceSourceManager::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(manager)

    @Test fun `activity during a refresh reaches consumers and the unchanged result keeps it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection()).apply { states[ENTITY] = state(ENTITY, "off") }
        val aggregates = mutableListOf<HaPresenceAggregate>()
        val (manager, owner) = manager(dispatcher, exact, aggregates)
        manager.configure(request())
        runCurrent()
        val live = manager.latestAggregate()
        assertEquals(HaPresencePhase.LIVE, live.phase)

        val before = aggregates.size
        manager.refresh()
        manager.acceptFeed(feed(live, revision = live.feedRevision + 1L, value = HaPresenceValue.ON))
        assertEquals(HaPresenceValue.ON, manager.latestAggregate().finalStates.getValue(ENTITY))
        runCurrent()

        val after = manager.latestAggregate()
        assertEquals(HaPresencePhase.LIVE, after.phase)
        assertEquals(HaPresenceValue.ON, after.finalStates.getValue(ENTITY))
        assertEquals(listOf(HaPresencePhase.LIVE), aggregates.drop(before).map { it.phase }.distinct())
        manager.close()
        owner.close()
    }

    @Test fun `close racing feed delivery publishes exactly one empty STOPPED terminal`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection()).apply { states[ENTITY] = state(ENTITY, "off") }
        val aggregates = Collections.synchronizedList(mutableListOf<HaPresenceAggregate>())
        val (manager, owner) = manager(dispatcher, exact, aggregates)
        manager.configure(request())
        runCurrent()
        val current = manager.latestAggregate()
        val next = feed(current, revision = current.feedRevision + 1L, value = HaPresenceValue.ON)
        val start = CountDownLatch(1)
        val feeder = thread(start = true) { start.await(); manager.acceptFeed(next) }
        val closer = thread(start = true) { start.await(); manager.close() }

        start.countDown()
        feeder.join()
        closer.join()
        manager.acceptFeed(feed(current, generation = current.feedGeneration + 1L, revision = 0L))

        val stopped = synchronized(aggregates) { aggregates.filter { it.phase == HaPresencePhase.STOPPED } }
        assertEquals(1, stopped.size)
        assertTrue(stopped.single().selectedEntityIds.isEmpty())
        assertTrue(stopped.single().finalStates.isEmpty())
        assertFalse(stopped.single().hydrated)
        assertEquals(HaPresencePhase.STOPPED, manager.latestAggregate().phase)
        owner.close()
    }

    @Test fun `nonblocking aggregate offer may reenter without stale delivery`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val exact = FakeExactTransport(FakeExactConnection()).apply { states[ENTITY] = state(ENTITY, "off") }
        val owner = exactOwner(dispatcher, exact)
        val aggregates = mutableListOf<HaPresenceAggregate>()
        lateinit var manager: HaPresenceSourceManager
        manager = HaPresenceSourceManager(
            owner,
            offerAggregate = { next ->
                aggregates += next
                if (next.phase == HaPresencePhase.LIVE) manager.configure(request(enabled = false))
                true
            },
            stated = { areaResult(source(ENTITY)) },
            workerDispatcher = dispatcher,
        )

        manager.configure(request())
        runCurrent()

        assertEquals(HaPresencePhase.DISABLED, manager.latestAggregate().phase)
        assertEquals(HaPresencePhase.DISABLED, aggregates.last().phase)
        manager.close()
        owner.close()
    }

    @Test fun `a Panel Assistant that serves no presence leaves the touch delay and the generic unavailable page text`() = runTest {
        val panel = sleepingPanel()

        panel.stated.state(PanelAssistantPresenceStated.Unsupported)
        runCurrent()

        val status = panel.status()
        // configure-auto-sleep.js shows "Auto-sleep activity history is unavailable." for a phase it does not name.
        assertEquals("unavailable", status.getString("phase"))
        assertEquals("no_presence_device", status.getString("reason"))
    }

    @Test fun `a result that changes the selection wakes the slept screen`() = runTest {
        val panel = sleepingPanel()

        panel.stated.state(areaResult(source(ENTITY), source(SECOND)))
        runCurrent()

        assertFalse(panel.screen.isIntendedOff())
        assertEquals(listOf(false, true), panel.screenChanges)
        assertEquals(2, panel.status().getInt("source_count"))
    }

    @Test fun `a history transport failure is held for the gap grace, then wakes and names that wake`() = runTest {
        val panel = sleepingPanel()

        panel.stated.state(areaResult(failure = "history_transport"))
        runCurrent()
        // Home Assistant unreachable is a gap in the same Area's feed: held, then released past the grace.
        assertTrue(panel.screen.isIntendedOff())
        advanceTimeBy(PRESENCE_GAP_GRACE_MS)
        runCurrent()
        assertFalse(panel.screen.isIntendedOff())
        assertEquals("discovery_failed", panel.status().getString("phase"))

        panel.stated.state(areaResult(source(ENTITY)))
        runCurrent()
        assertEquals("live", panel.status().getString("phase"))
        assertEquals("source_loss_wake", panel.status().getString("reason"))
    }

    @Test fun `the same selection learns in the same partition whatever the result's order or digest`() = runTest {
        val panel = sleepingPanel()
        val first = panel.partitions.toSet()
        assertEquals(setOf("https://ha.example|$ENTITY|v1"), first)

        panel.stated.state(areaResult(source(ENTITY, name = "B"), source(SECOND, name = "A")))
        runCurrent()
        panel.stated.state(areaResult(source(SECOND, name = "A", lease = 30 * MINUTE), source(ENTITY, name = "B")))
        runCurrent()

        // Sorted ids, so a result that lists them in another order learns where the first one did.
        assertEquals(setOf("https://ha.example|$ENTITY|v1", "https://ha.example|$SECOND,$ENTITY|v1"), panel.partitions.toSet())
    }

    private inner class SleepingPanel(
        val stated: FakeStated,
        val reads: FakeReads,
        val screen: ScreenController,
        val screenChanges: List<Boolean>,
        val partitions: List<String>,
        private val controller: AutoSleepController,
    ) {
        fun status() = JSONObject(controller.statusJson())
    }

    /** The production wiring of manager, stream owner, controller and screen, slept by an expired lease. */
    private fun kotlinx.coroutines.test.TestScope.sleepingPanel(): SleepingPanel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connections = List(4) { FakeExactConnection() }
        val exact = FakeExactTransport(*connections.toTypedArray())
        val stated = FakeStated(areaResult(source(ENTITY)))
        val reads = FakeReads()
        val owner = HaExactEntityStreamOwner(
            scope = backgroundScope, auth = auth(), transport = exact, workerDispatcher = dispatcher,
        )
        val now = java.util.concurrent.atomic.AtomicLong()
        val screenChanges = Collections.synchronizedList(mutableListOf<Boolean>())
        val partitions = Collections.synchronizedList(mutableListOf<String>())
        val screen = ScreenController(
            FakeBacklight(), FakeScreenPower(), FakeRootShell(),
            FakeDaemon(mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK", "BLPOWER" to "0")),
            FakeWakeTap(), ScreenOff.DAEMON_BLPOWER,
        )
        val controller = AutoSleepController(
            scope = backgroundScope,
            screen = screen,
            configuration = { AutoSleepRuntimeConfig(true, "https://ha.example") },
            learning = object : AutoSleepLearning {
                override fun learnedLease(partition: String, baseLeaseMs: Long): AutoSleepLearnedLease {
                    partitions += partition
                    return AutoSleepLearnedLease(baseLeaseMs, 0, 0, MIN_AUTO_SLEEP_LEASE_MS)
                }
                override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) = Unit
                override fun recordCorrection(partition: String, floorMs: Long) = Unit
                override fun flush() = Unit
            },
            onScreenChanged = { screenChanges += it },
            elapsedRealtime = now::get,
            epochMillis = { 7L * 24L * 60L * MINUTE },
            workerDispatcher = dispatcher,
            sourceManagerFactory = { offer ->
                val manager = HaPresenceSourceManager(
                    owner, offer, stated::current, stated::listen, reads = reads,
                    workerDispatcher = dispatcher, exclusions = FakeExclusions(),
                )
                AutoSleepManagerHandle(manager::configure, manager::close, manager::refresh)
            },
        )
        screen.onWakeCompleted = controller::noteScreenWoken
        assertTrue(controller.start())
        runCurrent()
        assertEquals("live", JSONObject(controller.statusJson()).getString("phase"))
        now.set(MAX_AUTO_SLEEP_LEASE_MS + 60_000L)
        controller.advanceToForTest(now.get())
        runCurrent()
        assertTrue(screen.isIntendedOff())
        return SleepingPanel(stated, reads, screen, screenChanges, partitions, controller)
    }

    private fun kotlinx.coroutines.test.TestScope.manager(
        dispatcher: CoroutineDispatcher,
        exactTransport: FakeExactTransport,
        aggregates: MutableList<HaPresenceAggregate>,
        stated: FakeStated = FakeStated(areaResult(source(ENTITY))),
        exclusions: HaPresenceExclusions = FakeExclusions(),
        chosen: HaPresenceChosenSources = HaPresenceChosenSources.NONE,
        reads: PanelAssistantHaReads = FakeReads(),
        areaFacts: () -> PanelAssistantHaArea? = { null },
        auth: HaApiSessionProvider = auth(),
        onRequestChanged: () -> Unit = {},
    ): Pair<HaPresenceSourceManager, HaExactEntityStreamOwner> {
        val owner = exactOwner(dispatcher, exactTransport)
        return HaPresenceSourceManager(
            owner, aggregates::add, stated::current, stated::listen, reads, auth, areaFacts, onRequestChanged,
            dispatcher, exclusions, chosen,
        ) to owner
    }

    /** What the presence store holds for the current request, and its change listeners. */
    private class FakeStated(private var value: PanelAssistantPresenceStated) {
        private val listeners = mutableListOf<() -> Unit>()
        fun current(): PanelAssistantPresenceStated = value
        fun listen(listener: () -> Unit): () -> Unit {
            listeners += listener
            return { listeners -= listener }
        }
        fun state(next: PanelAssistantPresenceStated) {
            value = next
            listeners.toList().forEach { it() }
        }
    }

    /** `panel_assistant/ha_read` as Panel Assistant answers it (protocol section 28.5). */
    private class FakeReads : PanelAssistantHaReads {
        val kinds = mutableListOf<String>()
        val args = mutableListOf<JSONObject>()
        var failure: String? = null
        var transitions = JSONObject()
        var sources = JSONArray()

        override suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean): JSONObject {
            kinds += kind
            this.args += args
            failure?.let { throw PanelAssistantReadException(it) }
            return when (kind) {
                PanelAssistantHaReads.PRESENCE_HISTORY -> JSONObject().put("start", args.getLong("start"))
                    .put("end", args.getLong("end")).put("transitions", transitions)
                PanelAssistantHaReads.PRESENCE_SOURCES -> JSONObject().put("sources", sources)
                else -> throw PanelAssistantReadException("invalid_value")
            }
        }
    }

    private class FakeChosen(vararg ids: String) : HaPresenceChosenSources {
        val ids = ids.toMutableList()
        override fun chosen(): List<String> = ids.toList()
        override fun setChosen(entityIds: List<String>): Boolean {
            ids.clear(); ids.addAll(entityIds); return true
        }
    }

    private class FakeExclusions(
        private val ids: MutableSet<String> = linkedSetOf(),
    ) : HaPresenceExclusions {
        override val scope = "ha-instance"
        override fun excluded(areaId: String): Set<String> = ids.toSet()
        override fun setIncluded(expectedScope: String, areaId: String, entityId: String, included: Boolean): Boolean {
            if (included) ids.remove(entityId) else ids.add(entityId)
            return true
        }
    }

    private fun kotlinx.coroutines.test.TestScope.exactOwner(
        dispatcher: CoroutineDispatcher,
        transport: FakeExactTransport,
    ) = HaExactEntityStreamOwner(
        scope = this,
        auth = auth(),
        transport = transport,
        workerDispatcher = dispatcher,
    )

    private fun auth() = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = OWNER) }

    private fun request(
        enabled: Boolean = true,
        controllerEpoch: Long = 1L,
    ) = HaPresenceRequest(
        enabled = enabled,
        controllerEpoch = controllerEpoch,
    )

    private fun feed(
        current: HaPresenceAggregate,
        generation: Long = current.feedGeneration,
        revision: Long,
        value: HaPresenceValue = HaPresenceValue.OFF,
    ) = HaPresenceFeedSnapshot(
        generation = generation,
        revision = revision,
        sourceIds = current.selectedEntityIds,
        states = current.selectedEntityIds.associateWith { value },
        hydrated = true,
        phase = HaExactEntityStreamPhase.LIVE,
    )

    private class FakeExactConnection : HaExactEntityConnection {
        val messages = Channel<HaExactSocketMessage>(Channel.UNLIMITED)
        override suspend fun receive(): HaExactSocketMessage = messages.receive()
        override suspend fun ping(id: Int) { messages.send(HaExactSocketMessage.Pong(id)) }
        override suspend fun close() { messages.close() }
    }

    private class FakeExactTransport(vararg connections: FakeExactConnection) : HaExactEntityStreamTransport {
        private val connections = ArrayDeque(connections.toList())
        val states = linkedMapOf<String, JSONObject?>()
        val deferredStates = linkedMapOf<String, CompletableDeferred<JSONObject?>>()
        val subscriptions = mutableListOf<Set<String>>()

        override suspend fun subscribe(
            baseUrl: String,
            accessToken: String,
            entityIds: Set<String>,
        ): HaExactEntityConnection {
            subscriptions += entityIds.toSet()
            return connections.removeFirst()
        }

        override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? =
            deferredStates[entityId]?.await() ?: states[entityId] ?: state(entityId, "off")
    }

    private companion object {
        const val ENTITY = "binary_sensor.room_motion"
        const val SECOND = "binary_sensor.room_desk"
        const val THIRD = "binary_sensor.room_door"
        const val HELPER = "binary_sensor.kitchen_zone"
        const val GONE = "binary_sensor.gone"
        const val MINUTE = 60_000L
        val OWNER = HaAuthSnapshot("https://ha.example", "access", "refresh", 1L, "client").stableOwner()

        fun state(entityId: String, value: String, observedAt: Long = 1_000L) = JSONObject()
            .put("entity_id", entityId)
            .put("state", value)
            .put("last_updated", java.time.Instant.ofEpochMilli(observedAt).toString())
            .put("attributes", JSONObject())

        /** One source row as Panel Assistant sends it (the shape its tests pin). */
        fun source(
            entityId: String,
            behaviour: String = "pulse",
            lease: Long = 10 * MINUTE,
            available: Boolean = true,
            name: String = entityId.substringAfter('.'),
            platform: String = "zha",
            areaName: String = "Room",
        ): JSONObject = JSONObject().put("entity_id", entityId).put("name", name).put("area_name", areaName)
            .put("device_class", "motion").put("platform", platform).put("available", available)
            .put("behaviour", behaviour).put("suggested_lease_ms", lease)

        private fun stated(body: JSONObject): PanelAssistantPresenceStated {
            val digest = MessageDigest.getInstance("SHA-256").digest(body.toString().toByteArray())
                .joinToString("") { "%02x".format(it) }.take(32)
            return PanelAssistantPresenceStated.Held(checkNotNull(PanelAssistantPresenceResult.parse(body.put("digest", digest))))
        }

        fun areaResult(
            vararg sources: JSONObject,
            area: JSONObject? = JSONObject().put("id", "room").put("name", "Room"),
            failure: String? = null,
        ) = stated(JSONObject().put("area", area ?: JSONObject.NULL).put("mode", "area")
            .put("sources", JSONArray(sources.toList())).put("missing", JSONArray()).put("failure", failure ?: JSONObject.NULL))

        fun chosenResult(vararg sources: JSONObject, missing: List<String> = emptyList(), failure: String? = null) =
            stated(JSONObject().put("area", JSONObject.NULL).put("mode", "chosen")
                .put("sources", JSONArray(sources.toList())).put("missing", JSONArray(missing)).put("failure", failure ?: JSONObject.NULL))
    }
}
