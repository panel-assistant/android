package io.panelassistant.android.gesture

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.control.NavbarController
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.ManagementSnapshot
import io.panelassistant.android.http.PaneldServerHttpFixture
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every action string the contract names, mapped to the primitive it runs. */
class PanelGestureDispatcherTest {
    private val calls = mutableListOf<String>()
    private val logged = mutableListOf<String>()
    private val dispatcher = PanelGestureDispatcher(
        object : PanelGestureDispatcher.Host {
            override fun back() { calls += "back" }
            override fun defaultDashboard() { calls += "defaultDashboard" }
            override fun reload() { calls += "reload" }
            override fun dashboard(urlPath: String) { calls += "dashboard($urlPath)" }
            override fun settings() { calls += "settings" }
            override fun view(step: Int) { calls += "view($step)" }
            override fun wake() { calls += "wake" }
            override fun screenOff() { calls += "screenOff" }
            override fun brightness(up: Boolean) { calls += "brightness($up)" }
            override fun navbar(wakeFirst: Boolean) { if (wakeFirst) wake(); calls += "navbar" }
            override fun launcher(wakeFirst: Boolean) { if (wakeFirst) wake(); calls += "launcher" }
            override fun lock() { calls += "lock" }
            override fun assist() { calls += "assist" }
            override fun assistStop() { calls += "assistStop" }
            override fun playPause() { calls += "playPause" }
            override fun detectsWave() = true
            override fun search() { calls += "search" }
            override fun guide(detectsWave: Boolean) { calls += "guide($detectsWave)" }
            override fun camera(entityId: String) { calls += "camera($entityId)" }
            override fun report(trigger: String, action: String) { calls += "report($trigger,$action)" }
        },
        log = { logged += it },
    )

    private fun run(action: String): List<String> {
        calls.clear()
        dispatcher.dispatch("hold_top_left", action)
        return calls.toList()
    }

    @Test fun advertisedGesturesRunTheirPrimitiveOrReportToHomeAssistant() {
        val expected = mutableMapOf(
            "next_view" to "view(1)", "previous_view" to "view(-1)",
            "back" to "back", "default_dashboard" to "defaultDashboard", "reload" to "reload", "wake" to "wake",
            "screen_off" to "screenOff", "brightness_up" to "brightness(true)", "brightness_down" to "brightness(false)",
            "navbar" to "navbar", "settings" to "settings", "launcher" to "launcher", "lock" to "lock", "assist" to "assist",
            "search" to "search", "guide" to "guide(true)", "assist_stop" to "assistStop", "play_pause" to "playPause",
            "camera:camera.front_door" to "camera(camera.front_door)",
            "dashboard:lovelace" to "dashboard(lovelace)", "dashboard:dashboard-energy" to "dashboard(dashboard-energy)",
        )
        listOf("script:script.goodnight", "automation:automation.hall", "area:lights_off", "area:lights_on", "event").forEach {
            expected[it] = "report(hold_top_left,$it)"
        }
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableConfigurePage()
            fixture.config.attachProfile(BundledProfileFixtures.profile("wf1589t"))
            fixture.values["gesture_overrides"] = """{"edge_left":"navbar"}"""
            testApplication {
                application { fixture.mount(this) }
                suspend fun offered(): Set<String> = JSONObject(client.get("/api/v1/config/values").bodyAsText())
                    .getJSONArray("gesture_actions").let { list -> (0 until list.length()).map(list::getString).toSet() }
                val performed = expected.keys.map { action ->
                    if (':' in action && !action.startsWith("area:")) action.substringBefore(':') + ":" else action
                }.toSet()
                // Native by default, then explicitly Off. Keep the saved gesture through both modes.
                assertEquals(false, "navbar" in offered())
                fixture.values["navbar_mode"] = NavbarController.MODE_OFF
                assertEquals(false, "navbar" in offered())
                val settings = JSONObject(client.get("/api/v1/config/values").bodyAsText()).getJSONObject("settings")
                assertEquals("navbar", JSONObject(settings.getString("gesture_overrides")).getString("edge_left"))
                fixture.values["navbar_mode"] = NavbarController.MODE_SWIPE
                // This panel has neither a speaker nor a microphone.
                assertEquals(setOf("play_pause", "assist_stop"), performed - offered())
                val bare = requireNotNull(fixture.snapCache.peek())
                fixture.snapCache.set(ManagementSnapshot(
                    bare.facts, bare.live, bare.caps.copy(hasSpeaker = true), bare.capabilityRows, bare.privilege,
                    bare.densityCur, bare.densityBase, bare.fontScale, bare.wifiChronic,
                ))
                assertEquals(performed, offered())
                // The same panel showing another app's dashboard has nothing to draw these on.
                fixture.values["dashboard_package"] = "io.homeassistant.companion.android"
                assertEquals(setOf("search", "guide", "camera:"), performed - offered())
            }
        }
        expected.forEach { (action, primitive) -> assertEquals(action, listOf(primitive), run(action)) }
    }

    @Test fun screensaverAndNothingRunNothing() {
        assertEquals(emptyList<String>(), run("screensaver"))
        assertEquals(1, logged.count { "not performed" in it })
        assertEquals(emptyList<String>(), run(PanelGestures.NONE))
        assertEquals(emptyList<String>(), run(PanelGestures.IGNORE))
    }

    @Test fun aWaveLightsTheScreenForWhatIsMeantToBeLookedAt() {
        fun wave(action: String): List<String> { calls.clear(); dispatcher.dispatch(PanelGestures.WAVE, action); return calls.toList() }
        assertEquals(listOf("wake", "camera(camera.front_door)"), wave("camera:camera.front_door"))
        assertEquals(listOf("wake", "search"), wave("search"))
        assertEquals(listOf("wake", "guide(true)"), wave("guide"))
        for ((action, shown) in mapOf(
            "back" to "back", "next_view" to "view(1)", "previous_view" to "view(-1)",
            "default_dashboard" to "defaultDashboard", "dashboard:home" to "dashboard(home)",
            "reload" to "reload", "settings" to "settings", "navbar" to "navbar", "launcher" to "launcher",
        )) {
            assertEquals(action, listOf("wake", shown), wave(action))
        }
        assertEquals(listOf("wake"), wave("wake"))
        assertEquals(listOf("report(wave,event)"), wave("event"))
        assertEquals(listOf("screenOff"), wave("screen_off"))
        assertEquals(listOf("playPause"), wave("play_pause"))
        assertEquals(listOf("assistStop"), wave("assist_stop"))
    }

    @Test fun aPanelOffersOnlyWhatItCanRunAndKeepsASavedChoiceItCannot() {
        val later = setOf("search", "guide", "camera:", "play_pause", "assist_stop")
        fun offered(ownDashboard: Boolean = true, speaker: Boolean = true, microphone: Boolean = true) =
            PanelGestures.performedActions(ownDashboard, speaker, microphone).toSet()
        assertEquals(later, offered() intersect later)
        assertEquals(setOf("play_pause", "assist_stop"), offered(ownDashboard = false) intersect later)
        assertEquals(setOf("search", "guide", "camera:", "assist_stop"), offered(speaker = false) intersect later)
        assertEquals(setOf("search", "guide", "camera:"), offered(speaker = false, microphone = false) intersect later)
        assertEquals("nothing else depends on the hardware", offered() - later, offered(false, false, false))
        assertEquals("never offered, always understood", false, "screensaver" in offered())
        val saved = (later - "camera:" + "camera:camera.front_door" + "screensaver").toList()
        val bindings = PanelGestures.TRIGGERS.zip(saved).toMap()
        assertEquals(bindings, PanelGestures.fromJson(PanelGestures.toJson(bindings)))
    }

    @Test fun theGuideListsWhatEachGestureDoesInTheMenusOwnWords() {
        val strings = io.panelassistant.android.i18n.CatalogueLoader { java.io.File("src/main/assets/$it").readText().let(::texts) }.strings("en")
        val map = mapOf("edge_top" to "reload", "two_up" to "camera:camera.front_door", "two_down" to "ignore", "wave" to "wake", "hold_top_left" to "area:lights_off")
        fun shown(wave: Boolean, locked: Boolean, navbar: Boolean) = GestureGuide.rows(wave, locked, navbar) { map[it] ?: "none" }
            .map { (name, action) -> "${strings.get(name)}: ${GestureGuide.words(strings, action)}" }
        assertEquals(
            listOf("Top edge, pull down: Reload the page", "Two fingers, swipe up: Show front door", "Hold top-left corner: Lights off in this area"),
            shown(wave = false, locked = false, navbar = false),
        )
        assertEquals(
            listOf("Wave while dark: Wake the screen", "Bottom edge, swipe up: Show navigation bar", "Seven quick taps, top-left corner: Lock or unlock the dashboard"),
            shown(wave = true, locked = true, navbar = true).takeLast(3),
        )
        // Every action a panel can run has words, or the guide would fail on the panel that uses it.
        PanelGestures.performedActions(ownDashboard = true, speaker = true, microphone = true).forEach {
            GestureGuide.words(strings, if (it.endsWith(":")) "${it}x.y" else it)
        }
    }

    /** The packaged catalogue's shape: key to text. */
    private fun texts(source: String): String {
        val records = JSONObject(source).getJSONObject("strings")
        return JSONObject().apply { records.keys().forEach { put(it, records.getJSONObject(it).getString("text")) } }.toString()
    }
}
