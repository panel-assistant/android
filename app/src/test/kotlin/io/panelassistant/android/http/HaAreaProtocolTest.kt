package io.panelassistant.android.http

import io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HaAreaProtocolTest {
    /** The Area as Panel Assistant states it, read back the way the panel stores it. */
    private fun stated(areaId: Any? = "office", deviceId: String? = "dev1") = JSONObject()
        .put("area", JSONObject().put("id", areaId ?: JSONObject.NULL).put("name", JSONObject.NULL).put("areas", JSONArray("""[
            {"area_id":"office","name":"Office","icon":"mdi:desk"},
            {"area_id":"kitchen","name":"Kitchen","icon":null},
            {"area_id":"","name":"Broken"},
            {"area_id":"noname","name":""}
        ]"""))).apply { deviceId?.let { put("device_id", it) } }
        .let { PanelAssistantHaFactsProtocol.facts(JSONObject(PanelAssistantHaFactsProtocol.sections(it)), 0L) }

    @Test fun statedAreasKeepThePickersFieldsAndDropBrokenRows() {
        val areas = stated().area!!.areas
        assertEquals(listOf("Office", "Kitchen"), areas.map { it.name })
        assertEquals(listOf("mdi:desk", ""), areas.map { it.icon })
    }

    @Test fun thePanelDeviceIsTheStatedOneJoinedToItsArea() {
        fun device(areaId: Any?, deviceId: String?) = stated(areaId, deviceId).let { it.area!!.deviceArea(it.deviceId) }
        assertEquals(HaAreaProtocol.PanelDeviceArea(true, "office", "Office"), device("office", "dev1"))
        // No area on the device reads as blank, never as a guess.
        assertEquals(HaAreaProtocol.PanelDeviceArea(true, "", ""), device(null, "dev1"))
        // Before Panel Assistant registers the device there is no row to move.
        assertFalse(device("office", null).found)
    }

    @Test fun areaNamesResolveCaseInsensitively() {
        val areas = stated().area!!.areas
        assertEquals("office", HaAreaProtocol.resolveAreaId(areas, "  oFFiCe "))
        assertEquals(null, HaAreaProtocol.resolveAreaId(areas, "Garage"))
    }
}
