package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/** Home Assistant facts belong to the session that states them: a push from an older session never lands. */
class PanelAssistantHaFactsSessionTest {
    /** Holds every dispatched worker until the test lets it run. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { synchronized(held) { held.addLast(block) } }
        fun runAll() { while (true) (synchronized(held) { held.removeFirstOrNull() } ?: return).run() }
    }

    private fun area(id: String) = JSONObject().put("id", id).put("name", JSONObject.NULL).put("admin", false)
        .put("areas", JSONArray().put(JSONObject().put("area_id", id).put("name", id)))

    private fun refresh(commandId: String, session: String, areaId: String) = PanelAssistantSessionEvent.Manage(
        commandId, session, PanelAssistantTransportProtocol.MANAGE_HA_AREA_REFRESH, null, 10_000,
        JSONObject().put("ha", JSONObject().put("area", area(areaId))),
    )

    private fun requests(config: Config, dispatcher: CoroutineDispatcher, token: String) = PanelAssistantManagementRequests(
        CoroutineScope(dispatcher),
        PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, haFacts = { op, args, session, admit ->
            PanelAssistantHaFactsStore.mergePush(config, op, args, session, admit)
        }),
        PanelAssistantSession(5, token, listOf("management"), "1"), { 0L },
    )

    /** The answer, running the held workers as the request moves between threads. */
    private fun answer(requests: PanelAssistantManagementRequests, held: HeldDispatcher): JSONObject {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            synchronized(held) { held.runAll() }
            requests.next(1L)?.let { return JSONObject(it) }
            check(System.nanoTime() < deadline) { "no answer" }
            Thread.sleep(5)
        }
    }

    @Test fun `a push waiting while a newer session's hello stores the facts changes nothing`() {
        val config = Config(fakePreferences().instance)
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        assertTrue(HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry"))
        assertTrue(PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("area", area("kitchen")), "session-a"))
        val held = HeldDispatcher()
        val old = requests(config, held, "session-a")

        old.onRequest(refresh("late", "session-a", "hall"))
        // The panel reconnects before the old session's push runs; the new hello states the current Area.
        assertTrue(PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("area", area("study")), "session-b"))
        held.runAll()

        assertEquals("failed", answer(old, held).getString("outcome"))
        assertEquals("study", PanelAssistantHaFactsStore.read(config)!!.area!!.id)
        old.close()

        // A push on the current session lands.
        val current = requests(config, held, "session-b")
        current.onRequest(refresh("now", "session-b", "hall"))
        held.runAll()
        assertEquals("applied", answer(current, held).getString("outcome"))
        assertEquals("hall", PanelAssistantHaFactsStore.read(config)!!.area!!.id)
        current.close()
    }

    @Test fun `a push whose session ended while it waited changes nothing`() {
        val config = Config(fakePreferences().instance)
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        assertTrue(HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry"))
        assertTrue(PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("area", area("kitchen")), "session-c"))

        assertEquals(emptySet<String>(), PanelAssistantHaFactsStore.mergePush(
            config, PanelAssistantTransportProtocol.MANAGE_HA_AREA_REFRESH,
            JSONObject().put("ha", JSONObject().put("area", area("hall"))), "session-c",
        ) { false })
        assertEquals("kitchen", PanelAssistantHaFactsStore.read(config)!!.area!!.id)
    }
}
