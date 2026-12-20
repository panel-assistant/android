package io.panelassistant.android.panelassistant

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.http.discoveryRoutes
import io.panelassistant.android.http.paneldRoot
import io.panelassistant.android.peersJson
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.switcherPeers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The header switcher's roster is the one Panel Assistant states in the hello and pushes on a join, leave, move or
 * rename, served at `/api/v1/peers` under this panel's own identity, and still served from the last roster while
 * Panel Assistant is unreachable.
 */
class PanelSwitcherRosterTest {
    private val did = "a".repeat(64)
    private val otherDid = "b".repeat(64)

    private fun bound(prefs: io.panelassistant.android.FakePreferences = fakePreferences(
        mapOf("panel_id" to "lounge_ha_paneld", "friendly_name" to "Lounge", "http_port" to 8888),
    )): Pair<Config, HaConnectionRoute> {
        val config = Config(prefs.instance)
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry")
        return config to route
    }

    private fun self(vararg addresses: String) = JSONObject().put("id", did).put("self", true).put("port", 8888)
        .put("addresses", JSONArray(addresses.toList()))

    private fun other(name: String, vararg addresses: String, port: Int = 8888) = JSONObject().put("id", otherDid)
        .put("name", name).put("self", false).put("port", port).put("addresses", JSONArray(addresses.toList()))

    private fun panels(vararg rows: JSONObject) = JSONObject().put("panels", JSONArray(rows.toList()))

    /** What the switcher reads, through the same route and serializer the panel's server mounts. */
    private fun served(config: Config): JSONArray {
        var body = ""
        testApplication {
            application {
                paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                    route("/api/v1") { discoveryRoutes({ peersJson(switcherPeers(config)) }, { "{}" }) }
                }
            }
            body = client.get("/api/v1/peers").bodyAsText()
        }
        return JSONArray(body)
    }

    private fun push(config: Config, session: String, ha: JSONObject): String {
        val requests = PanelAssistantManagementRequests(
            CoroutineScope(Dispatchers.IO),
            PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, haFacts = { op, args, s, admit ->
                PanelAssistantHaFactsStore.mergePush(config, op, args, s, admit)
            }),
            PanelAssistantSession(5, session, listOf("management"), "1"), { 0L },
        )
        try {
            requests.onRequest(
                PanelAssistantSessionEvent.Manage(
                    "c1", session, PanelAssistantTransportProtocol.MANAGE_HA_FACTS_UPDATE, null, 10_000,
                    JSONObject().put("ha", ha),
                ),
            )
            val deadline = System.nanoTime() + 10_000_000_000L
            while (true) {
                requests.next(1L)?.let { return JSONObject(it).getString("outcome") }
                check(System.nanoTime() < deadline) { "no answer" }
                Thread.sleep(5)
            }
        } finally {
            requests.close()
        }
    }

    private fun JSONArray.rows() = (0 until length()).map { getJSONObject(it) }

    @Test fun `the hello's roster is served under this panel's identity and a push replaces it`() {
        val (config, route) = bound()
        // Before Panel Assistant states anything there is no roster: the switcher keeps the plain title.
        assertEquals(0, served(config).length())

        PanelAssistantHaFactsStore.replace(config, route, panels(self("192.168.1.30", "fd00::30")), "s1")
        val alone = served(config).rows().single()
        assertEquals("lounge_ha_paneld", alone.getString("panel_id"))
        assertEquals("Lounge", alone.getString("name"))
        assertEquals(true, alone.getBoolean("self"))

        // A join: the other panel's IPv4 address is linked, not its IPv6 one, and the menu is in name order.
        assertEquals("applied", push(config, "s1", panels(self("192.168.1.30"), other("Attic", "fd00::31", "192.168.1.31"))))
        val joined = served(config).rows()
        assertEquals(listOf("Attic", "Lounge"), joined.map { it.getString("name") })
        assertEquals("http://192.168.1.31:8888/", joined[0].getString("url"))
        assertEquals(false, joined[0].getBoolean("self"))

        // A move and a rename arrive as one push.
        push(config, "s1", panels(self("192.168.1.30"), other("Den", "192.168.1.41", port = 8890)))
        assertEquals("http://192.168.1.41:8890/", served(config).rows().first { !it.getBoolean("self") }.getString("url"))

        // A leave: only this panel remains, so the switcher goes back to the plain title.
        push(config, "s1", panels(self("192.168.1.30")))
        assertEquals(listOf(true), served(config).rows().map { it.getBoolean("self") })
    }

    @Test fun `the last roster is served after a restart while Panel Assistant is unreachable`() {
        val prefs = fakePreferences(mapOf("panel_id" to "lounge_ha_paneld", "friendly_name" to "Lounge"))
        val (config, route) = bound(prefs)
        PanelAssistantHaFactsStore.replace(config, route, panels(self(), other("Attic", "192.168.1.31")), "s1")

        // A new process over the same storage, with no session at all.
        val restarted = Config(prefs.instance)
        assertEquals(listOf("Attic", "Lounge"), served(restarted).rows().map { it.getString("name") })
    }

    @Test fun `a push from a session that did not state the roster changes nothing`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, panels(self()), "s2")
        assertEquals("failed", push(config, "old", panels(self(), other("Attic", "192.168.1.31"))))
        assertEquals(1, served(config).length())
    }

    @Test fun `a row that cannot be linked is left out`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, panels(
            self(),
            other("Only IPv6", "fd00::31"),
            other("Host name", "panel.local"),
            JSONObject().put("id", otherDid).put("self", false).put("port", 8888).put("addresses", JSONArray(listOf("192.168.1.9"))),
        ), "s3")
        assertEquals(listOf("Lounge"), served(config).rows().map { it.getString("name") })
    }
}
