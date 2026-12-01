package io.panelassistant.android.gesture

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
            override fun navbar() { calls += "navbar" }
            override fun launcher() { calls += "launcher" }
            override fun lock() { calls += "lock" }
            override fun assist() { calls += "assist" }
            override fun report(trigger: String, action: String) { calls += "report($trigger,$action)" }
        },
        log = { logged += it },
    )

    private fun run(action: String): List<String> {
        calls.clear()
        dispatcher.dispatch("hold_top_left", action)
        return calls.toList()
    }

    @Test fun panelSideActionsRunTheirPrimitive() {
        val expected = mapOf(
            "back" to "back", "default_dashboard" to "defaultDashboard", "reload" to "reload", "wake" to "wake",
            "screen_off" to "screenOff", "brightness_up" to "brightness(true)", "brightness_down" to "brightness(false)",
            "navbar" to "navbar", "settings" to "settings", "launcher" to "launcher", "lock" to "lock", "assist" to "assist",
            "dashboard:lovelace" to "dashboard(lovelace)", "dashboard:dashboard-energy" to "dashboard(dashboard-energy)",
        )
        expected.forEach { (action, primitive) -> assertEquals(action, listOf(primitive), run(action)) }
    }

    @Test fun homeAssistantActionsReportTheTriggerOnTheGestureChannel() {
        listOf("script:script.goodnight", "automation:automation.hall", "area:lights_off", "area:lights_on", "event").forEach {
            assertEquals(it, listOf("report(hold_top_left,$it)"), run(it))
        }
    }

    @Test fun actionsOfALaterBuildAndNothingRunNothing() {
        val later = listOf("search", "screensaver", "guide", "assist_stop", "play_pause", "camera:camera.door")
        later.forEach { assertEquals(it, emptyList<String>(), run(it)) }
        assertEquals(emptyList<String>(), run(PanelGestures.NONE))
        assertEquals("each later action is logged as not performed", later.size, logged.count { "not performed" in it })
    }
}
