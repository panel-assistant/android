package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.forgetHaRoutes
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setPresenceHaSources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Presence sources and light history from Panel Assistant (protocol section 28), through the hello, the store
 * and the session the transport owner holds.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantPresenceTest {
    // -- the store ---------------------------------------------------------------------------------------------

    @Test fun `a hello's result is kept for its request and named as held in the next offer`() {
        val config = presenceConfig()
        val offer = checkNotNull(PanelAssistantPresenceStore.offer(config))
        assertEquals(1, offer.getInt("version"))
        assertTrue("the panel's Area is its device's, so the request names none", offer.isNull("area"))
        assertEquals(0, offer.getJSONArray("sources").length())
        assertTrue(offer.isNull("held"))

        PanelAssistantPresenceStore.hello(config, "s1", offer, RESULT, replied = true)

        val held = PanelAssistantPresenceStore.stated(config) as PanelAssistantPresenceStated.Held
        assertEquals(DIGEST, held.result.digest)
        assertEquals("room", held.result.areaId)
        assertEquals(listOf(MOTION), held.result.sources.map { it.entityId })
        assertEquals(23 * MINUTE, held.result.sources.single().suggestedLeaseMs)
        assertEquals("pulse", held.result.sources.single().behaviour)
        assertTrue(held.result.sources.single().available)
        assertEquals(DIGEST, PanelAssistantPresenceStore.offer(config)!!.getString("held"))
    }

    @Test fun `a result kept from before a restart serves Auto sleep before any hello`() {
        val prefs = fakePreferences(mapOf("auto_sleep" to true, PresenceMode.KEY to "home_assistant", "ha_area" to "Hall"))
        val config = bind(Config(prefs.instance))
        prefs.values[PanelAssistantPresenceStore.PREF] = JSONObject()
            .put("owner", HaConnectionRoutes.ownerKey(config))
            .put("request", JSONObject().put("area", JSONObject.NULL).put("sources", JSONArray()))
            .put("result", RESULT).put("unsupported", false).toString()

        assertEquals(DIGEST, (PanelAssistantPresenceStore.stated(config) as PanelAssistantPresenceStated.Held).result.digest)
    }

    @Test fun `a reply naming the held digest, or still working it out, keeps the result for the same request`() {
        val config = presenceConfig()
        val offer = PanelAssistantPresenceStore.offer(config)
        PanelAssistantPresenceStore.hello(config, "s1", offer, RESULT, replied = true)

        PanelAssistantPresenceStore.hello(config, "s2", offer, JSONObject().put("version", 1).put("digest", DIGEST), replied = true)
        assertTrue(PanelAssistantPresenceStore.stated(config) is PanelAssistantPresenceStated.Held)
        PanelAssistantPresenceStore.hello(config, "s3", offer, JSONObject().put("version", 1), replied = true)
        assertTrue(PanelAssistantPresenceStore.stated(config) is PanelAssistantPresenceStated.Held)

        // Another request holds nothing yet, and its offer names nothing as held.
        assertTrue(config.setPresenceHaSources(listOf(MOTION)))
        assertEquals(PanelAssistantPresenceStated.Pending, PanelAssistantPresenceStore.stated(config))
        assertTrue(PanelAssistantPresenceStore.offer(config)!!.isNull("held"))
    }

    @Test fun `a Panel Assistant that answers an offer without presence serves none`() {
        val config = presenceConfig()
        PanelAssistantPresenceStore.hello(config, "s1", PanelAssistantPresenceStore.offer(config), null, replied = false)

        assertEquals(PanelAssistantPresenceStated.Unsupported, PanelAssistantPresenceStore.stated(config))
    }

    @Test fun `a push lands only on the hello's session, while admitted, for the request it answers`() {
        val config = presenceConfig()
        val offer = PanelAssistantPresenceStore.offer(config)
        PanelAssistantPresenceStore.hello(config, "s1", offer, JSONObject().put("version", 1), replied = true)
        assertEquals(PanelAssistantPresenceStated.Pending, PanelAssistantPresenceStore.stated(config))
        var heard = 0
        val listener: () -> Unit = { heard++ }
        PanelAssistantPresenceStore.addListener(listener)
        try {
            val push = JSONObject().put("presence", RESULT)
            assertFalse(push(config, push, "s0") { true })
            assertFalse(push(config, push, "s1") { false })
            // A chosen-mode result does not answer an Area request.
            assertFalse(push(config, JSONObject().put("presence", CHOSEN), "s1") { true })
            assertEquals(PanelAssistantPresenceStated.Pending, PanelAssistantPresenceStore.stated(config))
            assertEquals(0, heard)

            assertTrue(push(config, push, "s1") { true })
            assertTrue(PanelAssistantPresenceStore.stated(config) is PanelAssistantPresenceStated.Held)
            assertEquals(1, heard)
        } finally {
            PanelAssistantPresenceStore.removeListener(listener)
        }
    }

    @Test fun `a restated request is answered by pushes for it only once Panel Assistant acknowledged it`() {
        val config = presenceConfig()
        PanelAssistantPresenceStore.hello(config, "s1", PanelAssistantPresenceStore.offer(config), RESULT, replied = true)
        assertTrue(config.setPresenceHaSources(listOf(MOTION)))
        val restated = PanelAssistantPresenceStore.offer(config)
        val push = JSONObject().put("presence", CHOSEN)

        assertFalse("the session still asks for its Area", push(config, push, "s1") { true })
        PanelAssistantPresenceStore.restated(config, "s1", restated, null)
        assertTrue(push(config, push, "s1") { true })
        assertTrue((PanelAssistantPresenceStore.stated(config) as PanelAssistantPresenceStated.Held).result.chosen)

        // A Panel Assistant that does not know the command serves no presence for that request.
        assertTrue(config.setPresenceHaSources(listOf("binary_sensor.desk")))
        PanelAssistantPresenceStore.restated(config, "s1", PanelAssistantPresenceStore.offer(config), "unknown_command")
        assertEquals(PanelAssistantPresenceStated.Unsupported, PanelAssistantPresenceStore.stated(config))
    }

    @Test fun `the result belongs to its account and leaves with the connection record`() {
        val prefs = fakePreferences(mapOf("auto_sleep" to true, PresenceMode.KEY to "home_assistant", "ha_area" to "Hall"))
        val config = bind(Config(prefs.instance))
        PanelAssistantPresenceStore.hello(config, "s1", PanelAssistantPresenceStore.offer(config), RESULT, replied = true)
        assertTrue(prefs.values.containsKey(PanelAssistantPresenceStore.PREF))

        prefs.values[PanelAssistantPresenceStore.PREF] = JSONObject(prefs.values[PanelAssistantPresenceStore.PREF] as String)
            .put("owner", "f".repeat(64)).toString()
        assertEquals(PanelAssistantPresenceStated.Pending, PanelAssistantPresenceStore.stated(config))

        val editor = prefs.instance.edit()
        config.forgetHaRoutes(editor)
        editor.commit()
        assertFalse(prefs.values.containsKey(PanelAssistantPresenceStore.PREF))
    }

    @Test fun `only Auto sleep on Home Assistant presence makes an offer`() {
        assertNull(PanelAssistantPresenceStore.offer(bind(Config(fakePreferences(mapOf(PresenceMode.KEY to "home_assistant")).instance))))
        assertNull(PanelAssistantPresenceStore.offer(bind(Config(fakePreferences(mapOf("auto_sleep" to true, PresenceMode.KEY to "off")).instance))))
        val config = presenceConfig()
        assertTrue(config.setPresenceHaSources(listOf(MOTION, "binary_sensor.desk")))
        assertEquals(listOf(MOTION, "binary_sensor.desk"),
            PanelAssistantPresenceStore.offer(config)!!.getJSONArray("sources").let { a -> (0 until a.length()).map(a::getString) })
    }

    @Test fun `a malformed result is no result`() {
        assertNull(PanelAssistantPresenceResult.parse(JSONObject(RESULT.toString()).put("digest", "short")))
        assertNull(PanelAssistantPresenceResult.parse(JSONObject(RESULT.toString()).put("mode", "elsewhere")))
        assertNull(PanelAssistantPresenceResult.parse(JSONObject(RESULT.toString()).apply { remove("sources") }))
        val rows = PanelAssistantPresenceResult.parse(JSONObject(RESULT.toString()).put("sources", JSONArray()
            .put(JSONObject().put("entity_id", "light.lamp"))
            .put(JSONObject().put("entity_id", "binary_sensor.bare"))))!!
        assertEquals("a source without evidence cannot be selected", listOf("insufficient"), rows.sources.map { it.behaviour })
    }

    // -- the session -------------------------------------------------------------------------------------------

    @Test fun `the hello carries the offer, the reply reaches the binding, and a read waits for the session`() = runTest {
        val offer = JSONObject().put("area", JSONObject.NULL).put("sources", JSONArray()).put("version", 1).put("held", JSONObject.NULL)
        val requests = PanelAssistantSessionRequests(offer = { offer })
        val connection = FakeConnection(answers = mapOf(
            PanelAssistantHaReads.LUX_SOURCES to JSONObject().put("sources", JSONArray().put(JSONObject().put("entity_id", "sensor.lux"))),
        ))
        var bound: PanelAssistantSession? = null
        val owner = owner(connection, requests) { _, session -> bound = session; true }

        // Asked before any session exists, as the light seed is at service start: it is sent once the hello is accepted.
        val read = async { requests.read(PanelAssistantHaReads.LUX_SOURCES, JSONObject(), 60_000L, waitForSession = true) }
        runCurrent()
        owner.replaceDemand(DEMAND)
        runCurrent()

        val hello = JSONObject(connection.sent.first())
        assertEquals(offer.toString(), hello.getJSONObject("presence").toString())
        assertEquals(RESULT.toString(), bound!!.presence.toString())
        assertTrue(bound!!.presenceReplied)
        assertEquals(offer.toString(), bound!!.presenceOffer.toString())
        val sent = connection.sent.map(::JSONObject).single { it.getString("type") == "panel_assistant/ha_read" }
        assertEquals("lux_sources", sent.getString("kind"))
        assertEquals("opaque-session", sent.getString("session"))
        assertEquals("sensor.lux", read.await().getJSONArray("sources").getJSONObject(0).getString("entity_id"))
        assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        owner.close()
    }

    @Test fun `the hello states what the screen view can do, and a failing probe states nothing`() = runTest {
        val access = JSONObject().put("view", true).put("control", false)
        val connection = FakeConnection()
        val owner = owner(connection, PanelAssistantSessionRequests(offer = { null }), screenAccess = { access })
        owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(access.toString(), JSONObject(connection.sent.first()).getJSONObject("screen_access").toString())
        owner.close()

        val failing = FakeConnection()
        val other = owner(failing, PanelAssistantSessionRequests(offer = { null }), screenAccess = { error("server not ready") })
        other.replaceDemand(DEMAND)
        runCurrent()
        val hello = JSONObject(failing.sent.first())
        assertFalse("a probe that throws states nothing", hello.has("screen_access"))
        assertEquals(PanelAssistantTransportPhase.CONNECTED, other.status.phase)
        other.close()
    }

    @Test fun `a refused read carries Panel Assistant's code, and one with no session times out`() = runTest {
        val requests = PanelAssistantSessionRequests(offer = { null })
        assertEquals("an interactive read does not wait for a session", PanelAssistantHaReads.CODE_NO_SESSION,
            (runCatching { requests.read(PanelAssistantHaReads.LUX_SOURCES, JSONObject(), 1_000L) }.exceptionOrNull()
                as PanelAssistantReadException).code)
        val lone = async {
            runCatching { requests.read(PanelAssistantHaReads.LUX_HISTORY, JSONObject(), 1_000L, waitForSession = true) }.exceptionOrNull()
        }
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(PanelAssistantHaReads.CODE_TIMEOUT, (lone.await() as PanelAssistantReadException).code)

        val connection = FakeConnection(refuse = "history_limit")
        val owner = owner(connection, requests)
        owner.replaceDemand(DEMAND)
        runCurrent()
        val hello = JSONObject(connection.sent.first())
        assertFalse("no offer, no presence field", hello.has("presence"))
        val refused = async {
            runCatching { requests.read(PanelAssistantHaReads.LUX_HISTORY, JSONObject().put("entity_id", "sensor.lux"), 60_000L) }
                .exceptionOrNull()
        }
        runCurrent()
        assertEquals("history_limit", (refused.await() as PanelAssistantReadException).code)
        assertEquals("a refused read keeps the session", PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        owner.close()
    }

    @Test fun `a changed request is restated once on the open session and its answer is reported`() = runTest {
        var offer: JSONObject? = JSONObject().put("area", "Hall").put("sources", JSONArray()).put("version", 1).put("held", JSONObject.NULL)
        val answers = mutableListOf<Triple<String, String?, String?>>()
        val requests = PanelAssistantSessionRequests(offer = { offer }) { token, offered, code ->
            answers += Triple(token, offered?.getJSONArray("sources")?.getString(0), code)
        }
        val connection = FakeConnection()
        val owner = owner(connection, requests)
        owner.replaceDemand(DEMAND)
        runCurrent()

        requests.restate()
        runCurrent()
        assertTrue("an unchanged request is not restated", connection.sent.none { JSONObject(it).getString("type") == "panel_assistant/presence" })

        offer = JSONObject(offer.toString()).put("sources", JSONArray(listOf(MOTION))).put("held", "a".repeat(32))
        requests.restate()
        requests.restate()
        runCurrent()
        val restated = connection.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/presence" }
        assertEquals(1, restated.size)
        assertEquals(MOTION, restated.single().getJSONObject("presence").getJSONArray("sources").getString(0))
        assertEquals("opaque-session", restated.single().getString("session"))
        assertEquals(listOf(Triple("opaque-session", MOTION, null as String?)), answers)

        offer = null
        requests.restate()
        runCurrent()
        assertTrue(connection.sent.map(::JSONObject).last { it.getString("type") == "panel_assistant/presence" }.isNull("presence"))
        owner.close()
    }

    @Test fun `lights are restated on their own command, never inside presence, and answered on their own channel`() = runTest {
        val presence = JSONObject().put("area", "Hall").put("sources", JSONArray()).put("version", 1).put("held", JSONObject.NULL)
        var lights: JSONObject? = JSONObject().put("area", "Hall").put("sources", JSONArray()).put("version", 1).put("held", JSONObject.NULL)
        val presenceAnswers = mutableListOf<String?>()
        val lightsAnswers = mutableListOf<String?>()
        val requests = PanelAssistantSessionRequests(
            offer = { presence },
            lightsOffer = { lights },
            onLightsRestated = { _, offered, code -> lightsAnswers += offered?.getJSONArray("sources")?.optString(0) ?: code },
        ) { _, offered, _ -> presenceAnswers += offered?.optString("area") }
        val connection = FakeConnection()
        val owner = owner(connection, requests)
        owner.replaceDemand(DEMAND)
        runCurrent()
        val hello = connection.sent.map(::JSONObject).first { it.getString("type") == "panel_assistant/hello" }
        assertEquals("Hall", hello.getJSONObject("lights").getString("area"))

        lights = JSONObject(lights.toString()).put("sources", JSONArray().put("light.desk"))
        requests.restate()
        runCurrent()
        val sent = connection.sent.map(::JSONObject)
        assertTrue("presence is unchanged", sent.none { it.getString("type") == "panel_assistant/presence" })
        val restated = sent.single { it.getString("type") == "panel_assistant/lights" }
        assertEquals("light.desk", restated.getJSONObject("lights").getJSONArray("sources").getString(0))
        assertFalse(restated.has("presence"))
        assertEquals(listOf<String?>("light.desk"), lightsAnswers)
        assertTrue(presenceAnswers.isEmpty())
        owner.close()
    }

    @Test fun `switching lights off and on again before the stop is answered leaves the request stated, queued or in flight`() = runTest {
        for (inFlight in listOf(false, true)) {
            val offer = JSONObject().put("area", "Hall").put("sources", JSONArray()).put("version", 1).put("held", JSONObject.NULL)
            var lights: JSONObject? = offer
            val requests = PanelAssistantSessionRequests(offer = { null }, lightsOffer = { lights })
            val connection = FakeConnection()
            val owner = owner(connection, requests)
            owner.replaceDemand(DEMAND)
            runCurrent()

            connection.holdLights = inFlight
            lights = null
            requests.restate()
            if (inFlight) runCurrent()
            lights = offer
            requests.restate()
            runCurrent()
            connection.answerLights()
            runCurrent()

            val last = connection.sent.map(::JSONObject).last { it.getString("type") == "panel_assistant/lights" }
            assertFalse("inFlight=$inFlight: the last word is the offer, not the stop", last.isNull("lights"))
            assertEquals("Hall", last.getJSONObject("lights").getString("area"))
            owner.close()
        }
    }

    // -- through the callers ------------------------------------------------------------------------------------

    @Test fun `a presence update push is applied through the management session and the service's dispatch`() {
        val config = presenceConfig()
        PanelAssistantPresenceStore.hello(config, "session-a", PanelAssistantPresenceStore.offer(config), JSONObject().put("version", 1), replied = true)
        val requests = PanelAssistantManagementRequests(
            CoroutineScope(Dispatchers.Unconfined),
            PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, haFacts = { op, args, session, admit ->
                io.panelassistant.android.storeStatedPush(config, op, args, session, admit)
            }),
            PanelAssistantSession(5, "session-a", listOf("management"), "1"), { 0L },
        )

        requests.onRequest(PanelAssistantSessionEvent.Manage(
            "push-1", "session-a", PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE, null, 10_000,
            JSONObject().put("presence", RESULT),
        ))

        assertEquals("applied", JSONObject(awaitAnswer(requests)).getString("outcome"))
        assertEquals(DIGEST, (PanelAssistantPresenceStore.stated(config) as PanelAssistantPresenceStated.Held).result.digest)
        requests.close()
    }

    @Test fun `an accepted hello binds its presence reply against the offer it carried`() {
        val config = presenceConfig()
        val route = HaConnectionRoutes.current(config)
        val offer = PanelAssistantPresenceStore.offer(config)

        assertTrue(io.panelassistant.android.bindAcceptedHello(config, route, PanelAssistantSession(
            5, "session-h", emptyList(), "1.1.0", presence = RESULT, presenceReplied = true, presenceOffer = offer,
        )))

        assertEquals(DIGEST, (PanelAssistantPresenceStore.stated(config) as PanelAssistantPresenceStated.Held).result.digest)
    }

    private fun awaitAnswer(requests: PanelAssistantManagementRequests): String {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            requests.next(1L)?.let { return it }
            check(System.nanoTime() < deadline) { "no answer" }
            Thread.sleep(5)
        }
    }

    @Test fun `a push sent for the request the panel has since restated is not stored for the new one`() {
        val config = presenceConfig()
        assertTrue(config.setPresenceHaSources(listOf(MOTION)))
        val offerFirst = PanelAssistantPresenceStore.offer(config)
        PanelAssistantPresenceStore.hello(config, "session-r", offerFirst, JSONObject().put("version", 1), replied = true)
        val held = HeldDispatcher()
        val requests = PanelAssistantManagementRequests(
            CoroutineScope(held),
            PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, haFacts = { op, args, session, admit ->
                io.panelassistant.android.storeStatedPush(config, op, args, session, admit)
            }),
            PanelAssistantSession(5, "session-r", listOf("management"), "1"), { 0L },
        )
        val sessionRequests = PanelAssistantSessionRequests(
            offer = { PanelAssistantPresenceStore.offer(config) },
            onRestated = { token, offered, code -> PanelAssistantPresenceStore.restated(config, token, offered, code) },
        )
        sessionRequests.open("session-r", offerFirst)

        // The first choice's result arrives on the session, then the owner chooses another sensor and that is acknowledged
        // before the push's store work runs. Both are chosen results, so the mode alone cannot tell them apart.
        requests.onRequest(PanelAssistantSessionEvent.Manage(
            "for-first", "session-r", PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE, null, 10_000,
            JSONObject().put("presence", CHOSEN),
        ))
        assertTrue(config.setPresenceHaSources(listOf("binary_sensor.desk")))
        sessionRequests.restate()
        val frame = JSONObject(checkNotNull(sessionRequests.next(7L, "session-r")))
        assertEquals("binary_sensor.desk", frame.getJSONObject("presence").getJSONArray("sources").getString(0))
        assertTrue(sessionRequests.result(7L, JSONObject().put("id", 7).put("type", "result").put("success", true).put("result", JSONObject())))
        held.runAll()

        assertEquals("failed", JSONObject(awaitAnswer(requests, held)).getString("outcome"))
        assertEquals("the first result is not the second choice's", PanelAssistantPresenceStated.Pending, PanelAssistantPresenceStore.stated(config))

        // The second choice's own result, arriving after the acknowledgement, lands.
        requests.onRequest(PanelAssistantSessionEvent.Manage(
            "for-second", "session-r", PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE, null, 10_000,
            JSONObject().put("presence", CHOSEN),
        ))
        held.runAll()
        assertEquals("applied", JSONObject(awaitAnswer(requests, held)).getString("outcome"))
        assertTrue(PanelAssistantPresenceStore.stated(config) is PanelAssistantPresenceStated.Held)
        requests.close()
    }

    @Test fun `a refused restatement is stated again on the next change`() = runTest {
        var offer: JSONObject? = JSONObject().put("area", "Hall").put("sources", JSONArray()).put("version", 1).put("held", JSONObject.NULL)
        val requests = PanelAssistantSessionRequests(offer = { offer })
        val connection = FakeConnection(refusePresence = "invalid_value")
        val owner = owner(connection, requests)
        owner.replaceDemand(DEMAND)
        runCurrent()

        offer = JSONObject(offer.toString()).put("sources", JSONArray(listOf(MOTION)))
        requests.restate()
        runCurrent()
        requests.restate()
        runCurrent()

        val restated = connection.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/presence" }
        assertEquals("Panel Assistant never held the new choice, so it is stated again", 2, restated.size)
        owner.close()
    }

    @Test fun `a read cancelled before its session is never sent`() = runTest {
        val requests = PanelAssistantSessionRequests(offer = { null })
        val superseded = async { requests.read(PanelAssistantHaReads.LUX_HISTORY, JSONObject(), 60_000L, waitForSession = true) }
        runCurrent()
        superseded.cancel()
        runCurrent()
        val connection = FakeConnection()
        val owner = owner(connection, requests)
        owner.replaceDemand(DEMAND)
        runCurrent()

        assertTrue(connection.sent.none { JSONObject(it).getString("type") == "panel_assistant/ha_read" })
        owner.close()
    }

    /** Holds every dispatched worker until the test lets it run. */
    private class HeldDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { synchronized(held) { held.addLast(block) } }
        fun runAll() { while (true) (synchronized(held) { held.removeFirstOrNull() } ?: return).run() }
    }

    private fun awaitAnswer(requests: PanelAssistantManagementRequests, held: HeldDispatcher): String {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            held.runAll()
            requests.next(1L)?.let { return it }
            check(System.nanoTime() < deadline) { "no answer" }
            Thread.sleep(5)
        }
    }

    /** A push as it reaches the store: stamped with the request current when it arrived. */
    private fun push(config: Config, args: JSONObject, token: String, admit: () -> Boolean): Boolean =
        PanelAssistantPresenceStore.push(
            config, JSONObject(args.toString()).put(PanelAssistantPresenceStore.STAMP, PanelAssistantPresenceStore.requestStamp()), token, admit,
        )

    // -- helpers -----------------------------------------------------------------------------------------------

    private fun bind(config: Config): Config {
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        assertTrue(HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry"))
        return config
    }

    private fun presenceConfig(): Config =
        bind(Config(fakePreferences(mapOf("auto_sleep" to true, PresenceMode.KEY to "home_assistant", "ha_area" to "Hall")).instance))

    private fun TestScope.owner(
        connection: FakeConnection,
        requests: PanelAssistantSessionRequests,
        screenAccess: (Boolean) -> JSONObject? = { null },
        onConnection: (HaApiSession, PanelAssistantSession) -> Boolean = { _, _ -> true },
    ) = PanelAssistantTransportOwner(
        scope = backgroundScope,
        auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
        connector = object : PanelAssistantTransportConnector {
            override suspend fun connect(baseUrl: String, accessToken: String): PanelAssistantTransportConnection = connection
        },
        workerDispatcher = StandardTestDispatcher(testScheduler),
        monotonicMillis = { testScheduler.currentTime },
        jitter = { it },
        observeForHello = { true },
        onConnection = { source, accepted, _ -> onConnection(source, accepted) },
        requests = requests,
        screenAccess = screenAccess,
    )

    /** Panel Assistant's side of the socket: accepts the hello with [RESULT] and answers the panel's requests. */
    private class FakeConnection(
        private val answers: Map<String, JSONObject> = emptyMap(),
        private val refuse: String? = null,
        private val refusePresence: String? = null,
    ) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        /** While set, lights restatements wait unanswered until [answerLights]. */
        var holdLights = false
        private val heldLights = mutableListOf<Long>()

        fun answerLights() {
            heldLights.forEach { id ->
                inbound.trySend(JSONObject().put("id", id).put("type", "result").put("success", true).put("result", JSONObject()).toString())
            }
            heldLights.clear()
        }

        override suspend fun send(text: String) {
            sent += text
            val frame = JSONObject(text)
            val id = frame.getLong("id")
            fun ok(result: JSONObject) = inbound.trySend(
                JSONObject().put("id", id).put("type", "result").put("success", true).put("result", result).toString(),
            )
            when (frame.getString("type")) {
                "panel_assistant/hello" -> ok(JSONObject().put("protocol", 5).put("session", "opaque-session")
                    .put("capabilities", JSONArray()).put("integration", JSONObject().put("version", "1.1.0"))
                    .apply { if (frame.has("presence")) put("presence", RESULT) })
                "panel_assistant/ha_read" -> if (refuse != null) inbound.trySend(
                    JSONObject().put("id", id).put("type", "result").put("success", false)
                        .put("error", JSONObject().put("code", refuse).put("message", "x")).toString(),
                ) else ok(answers[frame.getString("kind")] ?: JSONObject())
                "panel_assistant/presence" -> if (refusePresence != null) inbound.trySend(
                    JSONObject().put("id", id).put("type", "result").put("success", false)
                        .put("error", JSONObject().put("code", refusePresence).put("message", "x")).toString(),
                ) else ok(JSONObject())
                "panel_assistant/lights" -> if (holdLights) heldLights += id else ok(JSONObject())
                "ping" -> inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
            }
        }

        override suspend fun receive(timeoutMs: Long): String? = try {
            select {
                inbound.onReceive { it }
                onTimeout(timeoutMs) { null }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        }

        override suspend fun close() {
            inbound.close()
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val MOTION = "binary_sensor.hall_motion"
        const val DIGEST = "0123456789abcdef0123456789abcdef"
        val CREDENTIAL = HaAuthOwner(url = "https://ha.example", refreshToken = "refresh", clientId = "", staticAccessToken = "")
        val DEMAND = PanelAssistantTransportDemand(
            CREDENTIAL, PanelAssistantHelloIdentity(did = "0".repeat(64), appVersion = "1.1.0", appVersionCode = 2660),
        )

        /** A result in the shape Panel Assistant's own tests pin (custom_components/panel_assistant, section 28.2). */
        val RESULT: JSONObject = JSONObject()
            .put("version", 1)
            .put("digest", DIGEST)
            .put("area", JSONObject().put("id", "room").put("name", "Hall"))
            .put("mode", "area")
            .put("sources", JSONArray().put(JSONObject()
                .put("entity_id", MOTION).put("name", "Hall motion").put("area_name", "Hall")
                .put("device_class", "motion").put("platform", "zha").put("available", true)
                .put("behaviour", "pulse").put("suggested_lease_ms", 23 * MINUTE)))
            .put("missing", JSONArray())
            .put("failure", JSONObject.NULL)

        val CHOSEN: JSONObject = JSONObject(RESULT.toString()).put("mode", "chosen").put("area", JSONObject.NULL)
            .put("digest", "fedcba9876543210fedcba9876543210")
    }
}
