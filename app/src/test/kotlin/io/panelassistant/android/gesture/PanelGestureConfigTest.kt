package io.panelassistant.android.gesture

import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardChoice
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The `config/gestures` read the Configure Gestures card is drawn from. */
class PanelGestureConfigTest {
    private fun state(id: String, name: String? = null) = JSONObject().put("entity_id", id).put(
        "attributes", JSONObject().apply { if (name != null) put("friendly_name", name) },
    )

    @Test fun targetsComeFromTheDashboardListAndTheStatesSortedByName() {
        val targets = GestureTargets.from(
            listOf(HomeDashboardChoice("/lovelace", "Overview"), HomeDashboardChoice("/energy", "Energy"), HomeDashboardChoice("/config/areas", "Areas")),
            JSONArray(listOf(
                state("script.goodnight", "Goodnight"), state("script.bedtime", "bedtime"), state("light.porch", "Porch"),
                state("automation.morning"), state("camera.front", "Front door"), JSONObject().put("entity_id", "nonsense"),
            )),
        )
        assertEquals(listOf(GestureTarget("lovelace", "Overview"), GestureTarget("energy", "Energy")), targets.dashboards)
        assertEquals(listOf(GestureTarget("script.bedtime", "bedtime"), GestureTarget("script.goodnight", "Goodnight")), targets.scripts)
        assertEquals(listOf(GestureTarget("automation.morning", "automation.morning")), targets.automations)
        assertEquals(listOf(GestureTarget("camera.front", "Front door")), targets.cameras)
    }

    @Test fun theReadCarriesTheContractTheFleetMapWithDefaultsAndTheTargets() {
        val json = JSONObject(
            gestureConfigJson(
                mapOf(PanelGestures.TWO_DOWN to "script:script.goodnight"),
                proximity = false,
                targets = GestureTargets(queried = true, scripts = listOf(GestureTarget("script.goodnight", "Goodnight"))),
            ),
        )
        assertEquals(PanelGestures.TRIGGERS, json.getJSONArray("triggers").let { a -> List(a.length()) { a.getString(it) } })
        assertEquals(PanelGestures.RELOAD, json.getJSONObject("defaults").getString(PanelGestures.EDGE_TOP))
        assertEquals(PanelGestures.NONE, json.getJSONObject("defaults").getString(PanelGestures.TWO_DOWN))
        val fleet = json.getJSONObject("fleet")
        assertEquals("script:script.goodnight", fleet.getString(PanelGestures.TWO_DOWN))
        assertEquals(PanelGestures.WAKE, fleet.getString(PanelGestures.WAVE))
        assertEquals(PanelGestures.TRIGGERS.size, fleet.length())
        assertFalse(json.getBoolean("proximity"))
        assertEquals(true, json.getBoolean("wave_switch"))
        val targets = json.getJSONObject("targets")
        assertEquals("Goodnight", targets.getJSONArray("scripts").getJSONObject(0).getString("name"))
        assertEquals(0, targets.getJSONArray("dashboards").length())
    }
}
