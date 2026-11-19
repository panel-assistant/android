package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.ManageReply
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.setHaConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The REST API off by default: once Panel Assistant grants `rest_api_optional` and the owner's `rest_api` is off,
 * a LAN peer reaches only the stub, while the panel itself and the session's own address keep the whole API. Only
 * the owner changes the switch. Everything runs through the production root, its guards and its writers.
 */
class RestApiOffTest {
    private val lan = "192.168.50.20"
    private val session = "192.168.50.9"

    private fun grant(config: Config, peer: String? = session) =
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), peer?.let(InetAddress::getByName),
        ))

    /** The full production mount with the request's peer set as the listener would see it. */
    private fun served(block: suspend ApplicationTestBuilder.(config: Config, fixture: PaneldServerHttpFixture, peer: (String) -> Unit) -> Unit) =
        withFullReadServer { config, fixture ->
            var current = lan
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = current }
                    fixture.mount(this)
                }
                block(config, fixture) { current = it }
            }
        }

    private suspend fun ApplicationTestBuilder.read(path: String): HttpResponse =
        client.get(path) { header(HttpHeaders.Cookie, "wiz_escape=1") }

    private suspend fun assertOff(response: HttpResponse, what: String) {
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.Forbidden, response.status, "$what: $text")
        assertEquals("rest_api_off", JSONObject(text).getString("error"), what)
    }

    /** The API read itself answers: the gate let it through. */
    private suspend fun assertApi(response: HttpResponse, what: String) =
        assertEquals(HttpStatusCode.OK, response.status, "$what: ${response.bodyAsText()}")

    /** A path this fixture cannot render (it may answer 500), but the gate did not refuse it. */
    private suspend fun assertServed(response: HttpResponse, what: String) {
        val text = response.bodyAsText()
        assertNotEquals(HttpStatusCode.Forbidden, response.status, "$what: $text")
        assertFalse(text.contains("rest_api_off"), "$what: $text")
    }

    @Test fun `granted and off a LAN peer reaches only the stub while the panel and the session address keep the API`() =
        served { config, _, peer ->
            assertApi(read("/api/v1/config"), "not granted: served as today")
            assertServed(read("/api/v1/setup"), "not granted: setup served")
            grant(config)

            peer(lan)
            assertOff(read("/api/v1/config"), "LAN config read")
            assertOff(read("/api/v1/setup"), "setup is not a stub path")
            assertOff(read("/api//config"), "another spelling of a non-stub path")
            assertServed(read("/health"), "health")
            assertServed(read("/api/v1/health"), "health under /api/v1")
            assertServed(read("/configure"), "the Configure page")
            assertServed(read("/"), "the info page")

            peer("127.0.0.1")
            assertServed(read("/api/v1/setup"), "loopback setup read (MainActivity)")
            assertApi(read("/api/v1/config"), "loopback config read")

            peer(session)
            assertApi(read("/api/v1/config"), "the session's own address")
            peer("::ffff:$session")
            assertApi(read("/api/v1/config"), "the session's address in IPv4-mapped form")
            peer("192.168.50.10")
            assertOff(read("/api/v1/config"), "a neighbour of the session address")

            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            peer(lan)
            assertApi(read("/api/v1/config"), "the owner turned the REST API on")
        }

    @Test fun `a dual-stack Home Assistant is served from either family and nothing else`() = served { config, _, peer ->
        val v4 = "192.168.50.8"
        // A ULA: the listener's LAN guard refuses a global IPv6 source before this gate is reached.
        val v6 = "fd12:3456:789a::8"
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), listOf(InetAddress.getByName(v6), InetAddress.getByName(v4)),
        ))
        peer(v4)
        assertApi(read("/api/v1/config"), "Home Assistant's IPv4 address")
        peer(v6)
        assertApi(read("/api/v1/config"), "Home Assistant's IPv6 address (the session's)")
        peer("fd12:3456:789a::9")
        assertOff(read("/api/v1/config"), "a third address")
        // A later hello with no reported address keeps the whole set.
        assertTrue(config.recordRestApiSession(listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), null))
        peer(v4)
        assertApi(read("/api/v1/config"), "the set survives a hello with no address")
    }

    @Test fun `a hello with no reported address keeps the last session address`() = served { config, _, peer ->
        grant(config)
        grant(config, peer = null)
        assertEquals(session, config.haSessionPeer)
        peer(session)
        assertApi(read("/api/v1/config"), "the last session address")
        peer(lan)
        assertOff(read("/api/v1/config"), "a LAN peer")
    }

    @Test fun `a panel Panel Assistant removed serves another Home Assistant's Add panel`() = served { config, _, peer ->
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        grant(config)
        peer(lan)
        assertOff(read("/api/v1/setup"), "granted and off")
        // The current route's Panel Assistant refused the hello entry_removed.
        assertTrue(io.panelassistant.android.releaseRemovedEntry(config, io.panelassistant.android.HaConnectionRoutes.current(config)))
        assertFalse(config.restApiOptionalGranted)
        assertServed(read("/api/v1/setup"), "the next Home Assistant's setup read")
        val handover = post(mapOf("friendly_name" to "Added again"))
        assertEquals(HttpStatusCode.OK, handover.status, handover.bodyAsText())
        assertEquals("Added again", config.friendlyName)
    }

    @Test fun `a hello without the grant reopens the API and forgetting the binding clears it`() = served { config, _, peer ->
        peer(lan)
        grant(config)
        assertOff(read("/api/v1/config"), "granted")
        assertTrue(config.recordRestApiSession(listOf(PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT), InetAddress.getByName(session)))
        assertApi(read("/api/v1/config"), "a later hello that does not grant it")

        grant(config)
        assertOff(read("/api/v1/config"), "granted again")
        // Moving to another Home Assistant forgets the binding: setup calls are served until a new grant.
        assertTrue(config.setHaConnection("http://other-ha.test:8123", "other-access"))
        assertFalse(config.restApiOptionalGranted)
        assertEquals("", config.haSessionPeer)
        assertApi(read("/api/v1/config"), "binding forgotten")
    }

    // ---- Writers of rest_api ------------------------------------------------------------------------------

    private fun manage(fixture: PaneldServerHttpFixture, args: JSONObject, origin: CommandOrigin): ManageReply {
        val answer = LinkedBlockingQueue<ManageReply>()
        fixture.door.manage(UUID.randomUUID().toString(), "settings", args, origin) { answer.put(it) }
        return requireNotNull(answer.poll(20, TimeUnit.SECONDS)) { "no answer" }
    }

    private suspend fun ApplicationTestBuilder.post(values: Map<String, Any>) = client.post("/api/v1/config") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        setBody(JSONObject(values).toString())
    }

    private fun turnOff(config: Config) = assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "false"))

    @Test fun `only the owner's settings page changes rest_api`() = served { config, fixture, peer ->
        data class Row(val writer: String, val allowed: Boolean, val write: suspend () -> Boolean)
        val on = mapOf("rest_api" to true)
        val rows = listOf(
            Row("HTTP from a LAN peer", false) { peer(lan); post(on).status.value in 200..299 },
            Row("HTTP from the session's address (Home Assistant's rest_command)", false) {
                grant(config); peer(session)
                (post(on).status.value in 200..299).also { assertTrue(config.recordRestApiSession(emptyList(), null)) }
            },
            Row("Panel Assistant's settings op", false) {
                manage(fixture, JSONObject().put("rest_api", "true"), CommandOrigin.panelAssistant()).outcome == "applied"
            },
            Row("Panel Assistant's managed settings", false) {
                fixture.server.applyManagedSettings(mapOf("rest_api" to "true")) { true } == null
            },
            Row("HTTP from the panel itself (loopback)", true) { peer("127.0.0.1"); post(on).status.value in 200..299 },
            Row("a LAN page over the /ui socket", true) {
                manage(fixture, JSONObject().put("rest_api", "true"), CommandOrigin.peer(lan).withConnection("ui-1")).outcome == "applied"
            },
            Row("the sidebar relay", true) {
                manage(
                    fixture, JSONObject().put("rest_api", "true"),
                    CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
                ).outcome == "applied"
            },
        )
        for (row in rows) {
            turnOff(config)
            val answered = row.write()
            assertEquals(row.allowed, answered, row.writer)
            assertEquals(row.allowed, config.restApi, row.writer)
        }
    }

    @Test fun `a LAN form post that leaves rest_api unchanged still saves`() = served { config, _, peer ->
        peer(lan)
        val saved = post(mapOf("rest_api" to false, "friendly_name" to "Hall"))
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertEquals("Hall", config.friendlyName)
        val refused = post(mapOf("rest_api" to true, "friendly_name" to "Kitchen"))
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertEquals("owner-only-setting", JSONObject(refused.bodyAsText()).getString("error"))
        assertEquals("Hall", config.friendlyName, "the refused save changed nothing")
        assertFalse(config.restApi)
    }

    @Test fun `an import or a revision rollback leaves rest_api as it is`() = served { config, fixture, peer ->
        peer("127.0.0.1")
        // The import reads a fresh capability snapshot; this fixture never probes, so the current one is renewed.
        val observations = fixture.server.javaClass.getDeclaredField("managementObservations")
            .apply { isAccessible = true }.get(fixture.server) as ManagementObservations
        fun renew() = observations.snapCache.set(requireNotNull(observations.snapCache.peek()))
        suspend fun import(values: Map<String, String>): JSONObject {
            renew()
            val response = client.post("/api/v1/config/import") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(ConfigBundle.fromValues(values).serialize())
            }
            val text = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, text)
            return JSONObject(text)
        }
        val turnedOn = import(mapOf("rest_api" to "true", "friendly_name" to "Imported"))
        assertEquals("Imported", config.friendlyName)
        assertFalse(config.restApi, "an import never turns it on")
        val skipped = turnedOn.optJSONArray("skipped") ?: JSONArray()
        assertTrue((0 until skipped.length()).any { skipped.getString(it) == "rest_api" }, turnedOn.toString())

        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
        import(mapOf("rest_api" to "false", "friendly_name" to "Again"))
        assertTrue(config.restApi, "nor off")
        import(mapOf("friendly_name" to "Absent"))
        assertTrue(config.restApi, "absent leaves it")

        turnOff(config)
        val revisions = JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
        assertTrue(revisions.length() > 0)
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
        for (i in 0 until revisions.length()) {
            renew()
            val restored = client.post("/api/v1/config/revisions/${revisions.getJSONObject(i).getLong("id")}/restore")
            assertEquals(HttpStatusCode.OK, restored.status, restored.bodyAsText())
            assertTrue(config.restApi, "a rollback leaves it")
        }
    }

    @Test fun `a backup restore and a profile never set rest_api`() {
        val decided = planRestoreSettings(mapOf("rest_api" to "true", "friendly_name" to "Restored"), null)
        assertEquals(emptyList(), decided.errors, "ignored, never an error that sinks the archive")
        assertEquals(mapOf("friendly_name" to "Restored"), decided.accepted)
        assertTrue(ProfileValidator.settingDefault("rest_api", true) is Validation.Bad)
        assertTrue(ProfileValidator.settingDefault("rest_api", false) is Validation.Bad)
    }

    @Test fun `the session address matches in every spelling and nothing is resolved`() {
        assertEquals(RestApiGate.literal("192.168.50.9"), RestApiGate.literal("::ffff:192.168.50.9"))
        assertEquals(RestApiGate.literal("192.168.50.9"), RestApiGate.literal("/192.168.50.9"))
        assertEquals(RestApiGate.literal("fe80::1"), RestApiGate.literal("fe80::1%wlan0"))
        assertEquals(null, RestApiGate.literal("localhost"))
        assertEquals(null, RestApiGate.literal("ha.example"))
        assertEquals(null, RestApiGate.literal(""))
    }
}
