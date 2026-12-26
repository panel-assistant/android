package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The facts Panel Assistant states outlive Panel Assistant being unreachable, and belong to one account. */
class PanelAssistantHaFactsStoreTest {
    private fun area(id: String) = JSONObject().put("id", id).put("name", JSONObject.NULL).put("admin", false)
        .put("areas", JSONArray().put(JSONObject().put("area_id", id).put("name", id.replaceFirstChar(Char::uppercase))))

    private val site = JSONObject().put("latitude", 51.507351).put("longitude", -0.127758).put("elevation", 35).put("time_zone", "Europe/London")
    private val pipelines = JSONObject().put("preferred_pipeline", "p1")
        .put("pipelines", JSONArray().put(JSONObject().put("id", "p1").put("name", "Home").put("tts_language", "en-GB")))

    private fun bound(): Pair<Config, HaConnectionRoute> {
        val config = Config(fakePreferences().instance)
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        assertTrue(HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry"))
        return config to route
    }

    @Test fun `a hello's facts are kept for its account and read back rounded`() {
        val (config, route) = bound()
        val heard = mutableListOf<Set<String>>()
        val listener: (Set<String>) -> Unit = { heard += it }
        PanelAssistantHaFactsStore.addListener(listener)
        try {
            assertTrue(PanelAssistantHaFactsStore.replace(config, route, JSONObject()
                .put("device_id", "dev1").put("area", area("kitchen")).put("site", site).put("pipelines", pipelines), "s1"))
        } finally {
            PanelAssistantHaFactsStore.removeListener(listener)
        }

        val facts = PanelAssistantHaFactsStore.read(config)!!
        assertEquals("dev1", facts.deviceId)
        assertEquals("Kitchen", facts.area!!.deviceArea(facts.deviceId).areaName)
        assertEquals(51.51, facts.site!!.latitude, 0.0)
        assertEquals(-0.13, facts.site!!.longitude, 0.0)
        assertEquals("p1", facts.pipelines!!.preferredId)
        assertEquals("en-GB", facts.pipelines!!.pipelines.single().ttsLanguage)
        assertEquals(listOf(setOf("device_id", "area", "site", "pipelines")), heard)
    }

    @Test fun `a push changes only the sections it states, and only after a hello`() {
        val (config, route) = bound()
        assertEquals("nothing to merge onto before a hello", emptySet<String>(),
            PanelAssistantHaFactsStore.merge(config, JSONObject().put("site", site), "s1") { true })
        assertNull(PanelAssistantHaFactsStore.read(config))

        PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("device_id", "dev1").put("area", area("kitchen")), "s1")
        assertEquals(setOf("site"), PanelAssistantHaFactsStore.merge(config, JSONObject().put("site", site), "s1") { true })
        // A malformed section is ignored and the stored one kept.
        assertEquals(emptySet<String>(), PanelAssistantHaFactsStore.merge(config, JSONObject().put("area", JSONObject().put("id", "hall")), "s1") { true })

        val facts = PanelAssistantHaFactsStore.read(config)!!
        assertEquals("dev1", facts.deviceId)
        assertEquals("kitchen", facts.area!!.id)
        assertEquals("Europe/London", facts.site!!.timeZone)
    }

    private fun panels(address: String) = JSONObject().put("panels", JSONArray().put(JSONObject().put("id", "other")
        .put("name", "Attic").put("addresses", JSONArray().put(address)).put("port", 8888).put("self", false)))

    private fun address(config: Config) = PanelAssistantHaFactsStore.read(config)!!.panels!!.single().addresses.single()

    /** Another panel's address can flap all day, and each save wears this panel's flash. */
    @Test fun `a push of the panel list alone is used at once and not saved`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, panels("192.168.1.31").put("device_id", "dev1"), "s1")
        val saved = config.panelAssistantHaFactsRecord()

        assertEquals(setOf("panels"), PanelAssistantHaFactsStore.merge(config, panels("192.168.1.32"), "s1") { true })

        assertEquals("192.168.1.32", address(config))
        assertEquals("dev1", PanelAssistantHaFactsStore.read(config)!!.deviceId)
        assertEquals(saved, config.panelAssistantHaFactsRecord())
        assertTrue("the rest is still as stated since the start", PanelAssistantHaFactsStore.statedSinceStart(config))
    }

    @Test fun `a change to another section saves the pushed panel list with it`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, panels("192.168.1.31"), "s1")
        PanelAssistantHaFactsStore.merge(config, panels("192.168.1.32"), "s1") { true }

        PanelAssistantHaFactsStore.merge(config, JSONObject().put("site", site), "s1") { true }

        assertEquals("192.168.1.32", address(config))
        assertTrue(config.panelAssistantHaFactsRecord().contains("192.168.1.32"))
    }

    @Test fun `a change that states the panel list replaces one pushed before it`() {
        val (config, route) = bound()
        fun stated(address: String, zone: String) = panels(address).put("site", JSONObject(site.toString()).put("time_zone", zone))
        PanelAssistantHaFactsStore.replace(config, route, stated("192.168.1.31", "Europe/London"), "s1")
        val first = config.panelAssistantHaFactsRecord()
        PanelAssistantHaFactsStore.merge(config, panels("192.168.1.32"), "s1") { true }
        PanelAssistantHaFactsStore.merge(config, JSONObject().put("site", JSONObject(site.toString()).put("time_zone", "Europe/Paris")), "s1") { true }

        // Back to what the hello stated, so the record is once more the one the list was pushed onto.
        PanelAssistantHaFactsStore.merge(config, stated("192.168.1.31", "Europe/London"), "s1") { true }

        assertEquals(first, config.panelAssistantHaFactsRecord())
        assertEquals("192.168.1.31", address(config))
    }

    @Test fun `a hello's panel list replaces one pushed before it`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, panels("192.168.1.31"), "s1")
        PanelAssistantHaFactsStore.merge(config, panels("192.168.1.32"), "s1") { true }

        // Word for word what the last hello stated, so the stored record does not change.
        PanelAssistantHaFactsStore.replace(config, route, panels("192.168.1.31"), "s2")

        assertEquals("192.168.1.31", address(config))
    }

    @Test fun `relay labels survive across reads, update on push, and clear on empty object`() {
        val (config, route) = bound()
        assertTrue(
            PanelAssistantHaFactsStore.replace(
                config,
                route,
                JSONObject().put(
                    "relay_labels",
                    JSONObject()
                        .put("1", "  Ceiling  ")
                        .put("2", "Hallway")
                        .put("0", "Invalid zero")
                        .put("17", "Too high")
                        .put("3", "   "),
                ),
                "s1",
            ),
        )
        assertEquals(mapOf(1 to "Ceiling", 2 to "Hallway"), PanelAssistantHaFactsStore.read(config)!!.relayLabels)

        assertEquals(
            setOf("relay_labels"),
            PanelAssistantHaFactsStore.merge(
                config,
                JSONObject().put("relay_labels", JSONObject().put("1", "Spotlights")),
                "s1",
            ) { true },
        )
        assertEquals(mapOf(1 to "Spotlights"), PanelAssistantHaFactsStore.read(config)!!.relayLabels)

        // Clearing all labels sends an empty object and wipes the cached labels cleanly.
        assertEquals(
            setOf("relay_labels"),
            PanelAssistantHaFactsStore.merge(
                config,
                JSONObject().put("relay_labels", JSONObject()),
                "s1",
            ) { true },
        )
        assertEquals(emptyMap<Int, String>(), PanelAssistantHaFactsStore.read(config)!!.relayLabels)
    }

    @Test fun `relay labels enforce 64 Unicode code points rather than UTF-16 code units`() {
        val (config, route) = bound()
        val sixtyFourCodePoints = "a".repeat(63) + "\uD83D\uDCA1" // 65 UTF-16 chars, 64 code points
        val sixtyFiveCodePoints = "a".repeat(64) + "\uD83D\uDCA1" // 66 UTF-16 chars, 65 code points
        assertTrue(
            PanelAssistantHaFactsStore.replace(
                config,
                route,
                JSONObject().put(
                    "relay_labels",
                    JSONObject()
                        .put("1", sixtyFourCodePoints)
                        .put("2", sixtyFiveCodePoints),
                ),
                "s1",
            ),
        )
        assertEquals(mapOf(1 to sixtyFourCodePoints), PanelAssistantHaFactsStore.read(config)!!.relayLabels)
    }

    @Test fun `a hello that omits previously stored relay labels notifies listeners of the removal`() {
        val (config, route) = bound()
        assertTrue(
            PanelAssistantHaFactsStore.replace(
                config,
                route,
                JSONObject().put("device_id", "dev1").put("relay_labels", JSONObject().put("1", "Heater")),
                "s1",
            ),
        )
        val heard = mutableListOf<Set<String>>()
        val listener: (Set<String>) -> Unit = { heard += it }
        PanelAssistantHaFactsStore.addListener(listener)
        try {
            assertTrue(
                PanelAssistantHaFactsStore.replace(
                    config,
                    route,
                    JSONObject().put("device_id", "dev1"),
                    "s2",
                ),
            )
        } finally {
            PanelAssistantHaFactsStore.removeListener(listener)
        }
        assertEquals(emptyMap<Int, String>(), PanelAssistantHaFactsStore.read(config)!!.relayLabels)
        assertTrue("removed relay_labels must notify mounted listeners", heard.single().contains("relay_labels"))
    }

    @Test fun `a later hello that leaves a section out forgets it`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("device_id", "dev1").put("pipelines", pipelines), "s1")

        PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("device_id", "dev1"), "s1")

        assertNull(PanelAssistantHaFactsStore.read(config)!!.pipelines)
    }

    @Test fun `another account never reads the facts stated for the last one`() {
        val (config, route) = bound()
        PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("device_id", "dev1").put("area", area("kitchen")), "s1")

        config.setHaRefreshToken("another-account")

        assertEquals("a credential change forgets them", "", config.panelAssistantHaFactsRecord())
        assertNull(PanelAssistantHaFactsStore.read(config))
        assertEquals(emptySet<String>(), PanelAssistantHaFactsStore.merge(config, JSONObject().put("device_id", "dev2"), "s1") { true })
        assertFalse("a hello learned for the earlier account stores nothing", PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("device_id", "dev3"), "s1"))
    }

    @Test fun `a hello whose set could not be stored never owns the facts`() {
        val prefs = fakePreferences()
        val config = Config(prefs.instance)
        config.setHaConnection("https://ha.example", "token")
        val route = HaConnectionRoutes.current(config)
        assertTrue(HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry"))
        assertTrue(PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("area", area("kitchen")), "s1"))

        prefs.commitsSucceed.set(false)
        assertFalse(PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("area", area("hall")), "s2"))
        prefs.commitsSucceed.set(true)

        assertEquals("the unstored hello's session owns nothing", emptySet<String>(),
            PanelAssistantHaFactsStore.merge(config, JSONObject().put("device_id", "dev9"), "s2") { true })
        assertEquals(setOf("device_id"), PanelAssistantHaFactsStore.merge(config, JSONObject().put("device_id", "dev9"), "s1") { true })
    }

    @Test fun `facts stored for another account are never read`() {
        val prefs = fakePreferences()
        val config = Config(prefs.instance)
        config.setHaConnection("https://ha.example", "token")
        prefs.values[PanelAssistantHaFactsStore.PREF] = JSONObject().put("owner", "f".repeat(64))
            .put("ha", JSONObject().put("device_id", "dev1")).toString()

        assertNull(PanelAssistantHaFactsStore.read(config))
    }
}
