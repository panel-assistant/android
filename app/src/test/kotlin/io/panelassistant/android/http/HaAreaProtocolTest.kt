package io.panelassistant.android.http

import io.panelassistant.android.http.HaAreaProtocol.ReconcileAction
import io.panelassistant.android.dashboard.HaAreaCatalog
import io.panelassistant.android.panelassistant.PanelAssistantHaFacts
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaAreaProtocolTest {
    private val officeAreas = """[
        {"area_id":"office","name":"Office","icon":"mdi:desk"},
        {"area_id":"kitchen","name":"Kitchen","icon":null},
        {"area_id":"","name":"Broken"},
        {"area_id":"noname","name":""}
    ]"""

    /** The Area as Panel Assistant states it, read back the way the panel stores it. */
    private fun stated(areaId: Any? = "office", areas: String = officeAreas, deviceId: String? = "dev1"): PanelAssistantHaFacts {
        val ha = JSONObject().put("area", JSONObject().put("id", areaId ?: JSONObject.NULL).put("name", JSONObject.NULL)
            .put("admin", true).put("areas", JSONArray(areas)))
        deviceId?.let { ha.put("device_id", it) }
        return PanelAssistantHaFactsProtocol.facts(JSONObject(PanelAssistantHaFactsProtocol.sections(ha)), 0L)
    }

    private fun deviceArea(facts: PanelAssistantHaFacts) = facts.area!!.deviceArea(facts.deviceId)

    @Test fun aPersonsChoiceIsAnOverrideAdoptionMustNotUndo() {
        // The first precedence rule reverted every deliberate divergence seconds after it was saved: on an
        // observed panel the area was set to a neighbouring room (its own HA area has no motion
        // entities, so auto-sleep needed sources from next door), the change was saved, and the value snapped
        // back. A user-chosen value beats adoption; only ADOPTED values follow Home Assistant.
        assertEquals(
            ReconcileAction.KEEP,
            HaAreaProtocol.reconcile("Office", "Hall", admin = false, userOverride = true),
        )
        assertEquals(
            "an override is kept for admins too — overriding is not the same as moving the device",
            ReconcileAction.KEEP,
            HaAreaProtocol.reconcile("Office", "Hall", admin = true, userOverride = true),
        )
        // Blank local means "follow Home Assistant" even when the override bit is somehow still set.
        assertEquals(ReconcileAction.ADOPT_HA, HaAreaProtocol.reconcile("", "Hall", admin = false, userOverride = true))
        // An override HA agrees with in a different casing is not overriding anything: adopt HA's spelling
        // (the caller clears the bit on adoption).
        assertEquals(
            ReconcileAction.ADOPT_HA,
            HaAreaProtocol.reconcile("office", "Office", admin = false, userOverride = true),
        )
        // Seeding an area-less device from a pending request is unchanged by the override bit.
        assertEquals(ReconcileAction.WRITE_BACK, HaAreaProtocol.reconcile("Office", "", admin = true, userOverride = true))
    }

    @Test fun thePrecedenceRuleIsHaWinsLocalOnlySeedsAndAdminsApply() {
        // HA reports a different area: adopt it — HA is canonical, whoever the session is.
        assertEquals(ReconcileAction.ADOPT_HA, HaAreaProtocol.reconcile("Kitchen", "Office", admin = false))
        assertEquals(ReconcileAction.ADOPT_HA, HaAreaProtocol.reconcile("", "Office", admin = false))
        // Same area, HA's casing differs: adopt HA's spelling, it is what users see everywhere else.
        assertEquals(ReconcileAction.ADOPT_HA, HaAreaProtocol.reconcile("office", "Office", admin = true))
        // HA blank + local request + admin: the pending request applies. This is also how an admin
        // signing in later completes a non-admin's earlier choice.
        assertEquals(ReconcileAction.WRITE_BACK, HaAreaProtocol.reconcile("Office", "", admin = true))
        // HA blank + local request + no admin: the request stands, recorded but unpromised.
        assertEquals(ReconcileAction.KEEP, HaAreaProtocol.reconcile("Office", "", admin = false))
        // Agreement and double-blank are quiet.
        assertEquals(ReconcileAction.KEEP, HaAreaProtocol.reconcile("Office", "Office", admin = true))
        assertEquals(ReconcileAction.KEEP, HaAreaProtocol.reconcile("", "", admin = true))
    }

    @Test fun statedAreasKeepThePickersFieldsAndDropBrokenRows() {
        val areas = stated().area!!.areas
        assertEquals(listOf("Office", "Kitchen"), areas.map { it.name })
        assertEquals("mdi:desk", areas[0].icon)
        assertEquals("", areas[1].icon)
    }

    @Test fun thePanelDeviceIsTheStatedOneJoinedToItsArea() {
        val found = deviceArea(stated())
        assertTrue(found.found)
        assertEquals("dev1", found.deviceId)
        assertEquals("Office", found.areaName)
        // No area on the device reads as blank, never as a guess.
        val bare = deviceArea(stated(areaId = null))
        assertTrue(bare.found)
        assertEquals("", bare.areaName)
        // Before Panel Assistant registers the device there is no row to move.
        assertFalse(deviceArea(stated(deviceId = null)).found)
    }

    @Test fun nullDeviceAreaIsUnassigned() {
        val area = deviceArea(stated(areaId = null))

        assertTrue(area.found)
        assertEquals("", area.areaId)
        assertEquals("", area.areaName)
        assertEquals(
            "a stored literal must be cleared rather than written back as a new HA area",
            ReconcileAction.ADOPT_HA,
            HaAreaProtocol.reconcile("null", area.areaName, admin = true),
        )
    }

    @Test fun existingAreaNamedLiteralNullIsNotAdoptedAsThePanelsArea() {
        val nullAreas = """[{"area_id":"bad-area","name":"null"}]"""
        val bad = stated(areaId = "bad-area", areas = nullAreas)
        val area = deviceArea(bad)
        assertTrue(area.found)
        assertEquals("", area.areaName)
        assertTrue(HaAreaProtocol.hasLiteralNullAssignment(area, bad.area!!.areas))
        assertEquals(ReconcileAction.KEEP, HaAreaProtocol.reconcile("", area.areaName, admin = true))
        val office = stated()
        assertFalse(HaAreaProtocol.hasLiteralNullAssignment(deviceArea(office), office.area!!.areas))
        assertFalse(HaAreaProtocol.hasLiteralNullAssignment(
            deviceArea(stated(areaId = "missing", areas = nullAreas)),
            bad.area!!.areas,
        ))
    }

    @Test fun configAreaCatalogueDoesNotOfferOrReportAnAreaNamedLiteralNull() {
        val areas = """[
            {"area_id":"bad-area","name":" NuLl ","icon":"mdi:alert"},
            {"area_id":"study","name":"Study","icon":"mdi:desk"}
        ]"""
        val badFacts = stated(areaId = "bad-area", areas = areas)
        val badDevice = deviceArea(badFacts)
        assertTrue(HaAreaProtocol.hasLiteralNullAssignment(badDevice, badFacts.area!!.areas))

        fun response(device: HaAreaProtocol.PanelDeviceArea) = JSONObject(haAreaCatalogPresentationJson(
            HaAreaCatalog(queried = true, admin = true, areas = badFacts.area!!.areas, device = device),
        ))
        val bad = response(badDevice)
        val choices = bad.getJSONArray("areas")
        assertEquals(1, choices.length())
        assertEquals("study", choices.getJSONObject(0).getString("area_id"))
        assertEquals("Study", choices.getJSONObject(0).getString("name"))
        assertEquals("", bad.getJSONObject("device").getString("area_id"))
        assertEquals("", bad.getJSONObject("device").getString("area_name"))
        assertTrue(bad.getJSONObject("device").getBoolean("found"))

        val named = response(deviceArea(stated(areaId = "study", areas = areas))).getJSONObject("device")
        assertEquals("study", named.getString("area_id"))
        assertEquals("Study", named.getString("area_name"))
    }

    @Test fun areaNamesResolveCaseInsensitively() {
        val areas = stated().area!!.areas
        assertEquals("office", HaAreaProtocol.resolveAreaId(areas, "  oFFiCe "))
        assertEquals(null, HaAreaProtocol.resolveAreaId(areas, "Garage"))
    }
}
