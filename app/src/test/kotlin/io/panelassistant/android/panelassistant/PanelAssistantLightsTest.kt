package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.forgetHaRoutes
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setPresenceLightSources
import io.panelassistant.android.storeStatedPush
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** The lights channel beside presence: the pinned result, the offer's gating, the store and the hello binding. */
class PanelAssistantLightsTest {
    // -- the pinned wire fixture --------------------------------------------------------------------------------

    @Test fun `the pinned lights result parses as Panel Assistant states it`() {
        val json = JSONObject(fixtureText())
        val result = checkNotNull(PanelAssistantLightsResult.parse(json))

        assertEquals("5f87bb68c6ca72f73d29dcd1163f0489", result.digest)
        assertEquals("kitchen", result.areaId)
        assertEquals("Kitchen", result.areaName)
        assertFalse(result.chosen)
        assertEquals(listOf("light.kitchen_ceiling", "light.kitchen_lamp"), result.lights.map { it.entityId })
        assertEquals(listOf(true, false), result.lights.map { it.available })
        assertEquals(listOf("light.kitchen_pendant"), result.missing)
        assertNull(result.failure)
    }

    @Test fun `the pinned digest is the first 32 hex of SHA-256 over the canonical body without digest and version`() {
        val body = JSONObject(fixtureText()).apply { remove("digest"); remove("version") }
        val hex = MessageDigest.getInstance("SHA-256").digest(canonical(body).toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(JSONObject(fixtureText()).getString("digest"), hex.take(32))
    }

    @Test fun `a malformed lights result is no result, and a malformed row is left out`() {
        val base = JSONObject(fixtureText())
        assertNull(PanelAssistantLightsResult.parse(JSONObject(base.toString()).put("digest", "short")))
        assertNull(PanelAssistantLightsResult.parse(JSONObject(base.toString()).put("mode", "room")))
        assertNull(PanelAssistantLightsResult.parse(JSONObject(base.toString()).apply { remove("lights") }))
        val rows = checkNotNull(PanelAssistantLightsResult.parse(JSONObject(base.toString()).put("lights", JSONArray()
            .put(JSONObject().put("entity_id", "binary_sensor.motion"))
            .put(JSONObject().put("entity_id", "light.desk").put("available", true)))))
        assertEquals(listOf("light.desk"), rows.lights.map { it.entityId })
    }

    @Test fun `a result past the 1,024-row cap is no result, so its digest is never held`() {
        fun rows(count: Int) = JSONArray().apply {
            repeat(count) { put(JSONObject().put("entity_id", "light.l$it").put("name", "L$it").put("area_name", "Kitchen").put("available", true)) }
        }
        val base = JSONObject(fixtureText())
        assertEquals(1_024, PanelAssistantLightsResult.parse(JSONObject(base.toString()).put("lights", rows(1_024)))!!.lights.size)
        assertNull(PanelAssistantLightsResult.parse(JSONObject(base.toString()).put("lights", rows(1_025))))

        val config = config(PresenceMode.OFF, area = "Cellar")
        val offer = PanelAssistantLightsStore.offer(config)
        PanelAssistantLightsStore.hello(config, "s1", offer, JSONObject(base.toString()).put("lights", rows(1_025)), replied = true)
        assertTrue(PanelAssistantLightsStore.stated(config) !is PanelAssistantStated.Held)
        assertTrue(PanelAssistantLightsStore.offer(config)!!.isNull("held"))
    }

    // -- the offer ----------------------------------------------------------------------------------------------

    @Test fun `the lights offer goes out in every Presence mode while Auto sleep and the switch are both on`() {
        PresenceMode.entries.forEach { mode ->
            val on = config(mode, autoSleep = true, lights = true)
            val offer = PanelAssistantLightsStore.offer(on)
            assertNotNull("offer in ${mode.wire}", offer)
            assertEquals(1, offer!!.getInt("version"))
            assertEquals("Kitchen", offer.getString("area"))
            assertEquals(0, offer.getJSONArray("sources").length())
            assertTrue(offer.isNull("held"))
            // The presence offer keeps its own gating: only Home Assistant presence starts its evidence reads.
            assertEquals("presence offer in ${mode.wire}", mode == PresenceMode.HOME_ASSISTANT, PanelAssistantPresenceStore.offer(on) != null)

            assertNull("switch off in ${mode.wire}", PanelAssistantLightsStore.offer(config(mode, autoSleep = true, lights = false)))
            assertNull("Auto sleep off in ${mode.wire}", PanelAssistantLightsStore.offer(config(mode, autoSleep = false, lights = true)))
        }
    }

    @Test fun `chosen lights travel in the offer as chosen, as presence sources do, and a non-light id is refused`() {
        val config = config(PresenceMode.OFF)
        assertTrue(config.setPresenceLightSources(listOf("light.b", "light.a")))
        assertFalse(config.setPresenceLightSources(listOf("binary_sensor.motion")))
        val sources = PanelAssistantLightsStore.offer(config)!!.getJSONArray("sources")
        assertEquals(listOf("light.b", "light.a"), (0 until sources.length()).map(sources::getString))
    }

    // -- the store ----------------------------------------------------------------------------------------------

    @Test fun `a hello's lights result is held for its request, named in the next offer, and leaves with the connection`() {
        val prefs = fakePreferences(mapOf("auto_sleep" to true, "room_lights_presence" to true, "ha_area" to "Kitchen"))
        val config = bind(Config(prefs.instance))
        val offer = PanelAssistantLightsStore.offer(config)
        PanelAssistantLightsStore.hello(config, "s1", offer, JSONObject(fixtureText()), replied = true)

        val held = PanelAssistantLightsStore.stated(config) as PanelAssistantStated.Held
        assertEquals(DIGEST, held.result.digest)
        assertEquals(DIGEST, PanelAssistantLightsStore.offer(config)!!.getString("held"))
        // The presence store is untouched by a lights result.
        assertEquals(PanelAssistantPresenceStated.Pending, PanelAssistantPresenceStore.stated(config))

        val editor = prefs.instance.edit()
        config.forgetHaRoutes(editor)
        editor.commit()
        assertFalse(prefs.values.containsKey(PanelAssistantLightsStore.PREF))
    }

    @Test fun `an older Panel Assistant that drops the lights field, or refuses the restatement, serves no lights`() {
        val config = config(PresenceMode.AUTOMATIC)
        PanelAssistantLightsStore.hello(config, "s1", PanelAssistantLightsStore.offer(config), null, replied = false)
        assertEquals(PanelAssistantStated.Unsupported, PanelAssistantLightsStore.stated(config))

        val other = config(PresenceMode.OFF, area = "Landing")
        PanelAssistantLightsStore.hello(other, "s2", PanelAssistantLightsStore.offer(other), JSONObject().put("version", 1), replied = true)
        assertEquals(PanelAssistantStated.Pending, PanelAssistantLightsStore.stated(other))
        PanelAssistantLightsStore.restated(other, "s2", PanelAssistantLightsStore.offer(other), "unknown_command")
        assertEquals(PanelAssistantStated.Unsupported, PanelAssistantLightsStore.stated(other))
    }

    @Test fun `a lights update push lands through the service's dispatch only on the hello's session for its request`() {
        val config = config(PresenceMode.MANUAL, area = "Pantry")
        PanelAssistantLightsStore.hello(config, "s1", PanelAssistantLightsStore.offer(config), JSONObject().put("version", 1), replied = true)
        val args = JSONObject().put("lights", JSONObject(fixtureText()))
            .put(PanelAssistantStatedStore.STAMP, PanelAssistantLightsStore.requestStamp())

        assertEquals(emptySet<String>(), storeStatedPush(config, PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE, args, "s0") { true })
        assertEquals(emptySet<String>(), storeStatedPush(config, PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE, args, "s1") { false })
        assertEquals(PanelAssistantStated.Pending, PanelAssistantLightsStore.stated(config))

        assertEquals(setOf(PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE),
            storeStatedPush(config, PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE, args, "s1") { true })
        assertEquals(DIGEST, (PanelAssistantLightsStore.stated(config) as PanelAssistantStated.Held).result.digest)
    }

    // -- the hello ----------------------------------------------------------------------------------------------

    @Test fun `the hello carries the lights offer beside presence, and an accepted hello binds its lights reply`() {
        val config = config(PresenceMode.HYBRID, area = "Study")
        val offer = PanelAssistantLightsStore.offer(config)
        val hello = JSONObject(PanelAssistantTransportProtocol.hello(1, IDENTITY, lights = offer))
        assertEquals(offer.toString(), hello.getJSONObject("lights").toString())
        assertFalse(hello.has("presence"))
        assertFalse(JSONObject(PanelAssistantTransportProtocol.hello(1, IDENTITY)).has("lights"))

        assertTrue(io.panelassistant.android.bindAcceptedHello(config, HaConnectionRoutes.current(config), PanelAssistantSession(
            5, "session-l", emptyList(), "1.1.0", lights = JSONObject(fixtureText()), lightsReplied = true, lightsOffer = offer,
        )))
        assertEquals(DIGEST, (PanelAssistantLightsStore.stated(config) as PanelAssistantStated.Held).result.digest)
    }

    // -- helpers ------------------------------------------------------------------------------------------------

    private fun config(mode: PresenceMode, autoSleep: Boolean = true, lights: Boolean = true, area: String = "Kitchen"): Config =
        bind(Config(fakePreferences(mapOf(
            "auto_sleep" to autoSleep, "room_lights_presence" to lights, PresenceMode.KEY to mode.wire, "ha_area" to area,
        )).instance))

    private fun bind(config: Config): Config {
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        assertTrue(HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry"))
        return config
    }

    private fun fixtureText(): String =
        requireNotNull(javaClass.getResourceAsStream("/panel-assistant-contract/lights_result_v1.json")).use { it.readBytes().decodeToString() }

    /** Python's `json.dumps(sort_keys=True, separators=(",", ":"))` for the JSON types the result carries. */
    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { "${JSONObject.quote(it)}:${canonical(value.get(it))}" }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value).replace("\\/", "/")
        else -> value.toString()
    }

    private companion object {
        const val DIGEST = "5f87bb68c6ca72f73d29dcd1163f0489"
        val IDENTITY = PanelAssistantHelloIdentity(did = "0".repeat(64), appVersion = "1.1.0", appVersionCode = 2660)
    }
}
