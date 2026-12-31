package io.panelassistant.android.http

import io.panelassistant.android.sensors.HaPanelAreaPrerequisite
import io.panelassistant.android.sensors.HaPanelAreaPrerequisitePhase
import io.panelassistant.android.sensors.HaPresenceSourceUpdate
import io.panelassistant.android.sensors.HaPresenceSourceCatalog
import io.panelassistant.android.sensors.HaPresencePickerRow
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSleepRoutesTest {
    @Test fun `auto sleep routes preserve status admission validation and source outcomes`() = testApplication {
        var outcome = HaPresenceSourceUpdate.UPDATED
        var received = ""
        var chosenSet: List<String>? = null
        val api = object : AutoSleepHttpApi {
            override fun statusJson() = """{"phase":"live"}"""
            override suspend fun historyJson(hours: Int) = """{"hours":$hours}"""
            override suspend fun prerequisite(chosenArea: String?) = HaPanelAreaPrerequisite(
                HaPanelAreaPrerequisitePhase.ASSIGNED, "Kitchen", "ok",
            )
            override fun setSourceIncluded(areaKey: String, sourceKey: String, included: Boolean): HaPresenceSourceUpdate {
                received = "$areaKey/$sourceKey/$included"
                return outcome
            }
            override fun noteAreaChanged() = Unit
            override suspend fun presenceSources() = HaPresenceSourceCatalog(
                listOf("binary_sensor.kitchen_zone", "binary_sensor.gone"), listOf("binary_sensor.gone"),
                listOf(HaPresencePickerRow("binary_sensor.kitchen_zone", "Kitchen zone", "Kitchen", "occupancy", "group")),
            )
            override fun setPresenceSources(entityIds: List<String>): HaPresenceSourceUpdate {
                chosenSet = entityIds
                return HaPresenceSourceUpdate.UPDATED
            }
        }
        application {
            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                route("/api/v1") {
                    autoSleepRoutes(api, { call ->
                        if (call.request.headers["Origin"] == "https://elsewhere.invalid") {
                            call.respondText("refused\n", status = HttpStatusCode.Forbidden)
                            false
                        } else true
                    }, { call, _ -> JSONObject(call.http!!.receiveText()) })
                }
            }
        }

        assertEquals("""{"phase":"live"}""", client.get("/api/v1/auto-sleep").bodyAsText())
        val prerequisite = client.get("/api/v1/auto-sleep/prerequisite")
        assertEquals(HttpStatusCode.OK, prerequisite.status)
        assertEquals(true, JSONObject(prerequisite.bodyAsText()).getBoolean("eligible"))
        assertEquals("assigned", JSONObject(prerequisite.bodyAsText()).getString("phase"))
        assertEquals("Kitchen", JSONObject(prerequisite.bodyAsText()).getString("area_name"))
        assertEquals("""{"hours":6}""", client.get("/api/v1/auto-sleep/history").bodyAsText())
        assertEquals("""{"hours":24}""", client.get("/api/v1/auto-sleep/history?hours=24").bodyAsText())
        val invalid = client.get("/api/v1/auto-sleep/history?hours=49")
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        assertEquals("hours must be between 1 and 48\n", invalid.bodyAsText())
        val crossOrigin = client.get("/api/v1/auto-sleep/history") { header(HttpHeaders.Origin, "https://elsewhere.invalid") }
        assertEquals(HttpStatusCode.Forbidden, crossOrigin.status)

        val key = "a".repeat(64)
        suspend fun source(body: String) = client.post("/api/v1/auto-sleep/source") {
            header(HttpHeaders.ContentType, "application/json")
            setBody(body)
        }
        val bad = source("""{"area_key":"bad","source_key":"$key","included":true}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals("area_key, source_key and included are required\n", bad.bodyAsText())
        assertEquals("", received)
        val body = """{"area_key":"$key","source_key":"$key","included":false}"""
        val updated = source(body)
        assertEquals(HttpStatusCode.OK, updated.status)
        assertEquals("""{"ok":true,"included":false}""", updated.bodyAsText())
        assertEquals("$key/$key/false", received)
        val sources = JSONObject(client.get("/api/v1/auto-sleep/presence-sources").bodyAsText())
        assertEquals("chosen", sources.getString("mode"))
        assertEquals("Kitchen", sources.getJSONArray("candidates").getJSONObject(0).getString("area_name"))
        assertEquals("group", sources.getJSONArray("candidates").getJSONObject(0).getString("platform"))
        assertEquals(true, sources.getJSONArray("chosen").getJSONObject(1).getBoolean("missing"))
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/auto-sleep/presence-sources") {
            header(HttpHeaders.Origin, "https://elsewhere.invalid")
        }.status)
        suspend fun choose(body: String) = client.post("/api/v1/auto-sleep/presence-sources/choose") {
            header(HttpHeaders.ContentType, "application/json")
            setBody(body)
        }
        assertEquals(HttpStatusCode.BadRequest, choose("""{"entity_ids":["light.x"]}""").status)
        assertEquals(HttpStatusCode.BadRequest, choose("""{}""").status)
        assertEquals(null, chosenSet)
        val chose = choose("""{"entity_ids":["binary_sensor.kitchen_zone"]}""")
        assertEquals("""{"ok":true,"mode":"chosen"}""", chose.bodyAsText())
        assertEquals(listOf("binary_sensor.kitchen_zone"), chosenSet)
        assertEquals("""{"ok":true,"mode":"automatic"}""", choose("""{"entity_ids":[]}""").bodyAsText())
        assertEquals(emptyList<String>(), chosenSet)

        for ((state, status, text) in listOf(
            Triple(HaPresenceSourceUpdate.STALE, HttpStatusCode.Conflict, "activity sources changed; reload and try again\n"),
            Triple(HaPresenceSourceUpdate.COMMIT_FAILED, HttpStatusCode.InternalServerError, "configuration commit failed\n"),
            Triple(HaPresenceSourceUpdate.UNAVAILABLE, HttpStatusCode.Conflict, "activity sources are unavailable\n"),
        )) {
            outcome = state
            val response = source(body)
            assertEquals(status, response.status)
            assertEquals(text, response.bodyAsText())
        }
    }

    @Test fun `room light routes validate light ids, report outcomes and list what counts`() = testApplication {
        var chosen: List<String>? = null
        var toggled: String? = null
        var outcome = HaPresenceSourceUpdate.UPDATED
        val selection = io.panelassistant.android.sensors.HaRoomLightSelection(
            io.panelassistant.android.sensors.HaRoomLightsPhase.COUNTING,
            io.panelassistant.android.panelassistant.PanelAssistantLightsResult(
                "0".repeat(32), "kitchen", "Kitchen", "area",
                listOf(
                    io.panelassistant.android.panelassistant.PanelAssistantLight("light.ceiling", "Ceiling", "Kitchen", true),
                    io.panelassistant.android.panelassistant.PanelAssistantLight("light.lamp", "Lamp", "Kitchen", false),
                ),
                emptyList(), null,
            ),
        ).let { it.copy(listed = it.result!!.lights, counted = it.result!!.lights.take(1), excluded = setOf("light.lamp")) }
        val api = object : AutoSleepHttpApi {
            override fun statusJson() = "{}"
            override suspend fun historyJson(hours: Int) = "{}"
            override suspend fun prerequisite(chosenArea: String?) = HaPanelAreaPrerequisite(HaPanelAreaPrerequisitePhase.ASSIGNED, "Kitchen", "ok")
            override fun setSourceIncluded(areaKey: String, sourceKey: String, included: Boolean) = HaPresenceSourceUpdate.UPDATED
            override fun noteAreaChanged() = Unit
            override suspend fun lightSourcesJson() = roomLightsJson(selection, emptyList(), mapOf("light.ceiling" to "on"), true,
                listOf(RoomLightPickerRow("light.hall", "Hall", "Hall")))
            override fun setLightSources(entityIds: List<String>): HaPresenceSourceUpdate { chosen = entityIds; return outcome }
            override fun setLightIncluded(entityId: String, included: Boolean): HaPresenceSourceUpdate {
                toggled = "$entityId/$included"
                return outcome
            }
        }
        application {
            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                route("/api/v1") { autoSleepRoutes(api, { true }, { call, _ -> JSONObject(call.http!!.receiveText()) }) }
            }
        }
        suspend fun post(path: String, body: String) = client.post("/api/v1/auto-sleep/light-sources/$path") {
            header(HttpHeaders.ContentType, "application/json")
            setBody(body)
        }

        val listed = JSONObject(client.get("/api/v1/auto-sleep/light-sources").bodyAsText())
        assertEquals("counting", listed.getString("phase"))
        assertEquals("area", listed.getString("mode"))
        assertEquals("Kitchen", listed.getString("area_name"))
        assertEquals(true, listed.getBoolean("stream_live"))
        // A light counted a moment ago is not on the stream yet, and a stream that is not live carries nothing to trust.
        assertEquals(false, JSONObject(roomLightsJson(selection, emptyList(), emptyMap(), true, null)).getBoolean("stream_live"))
        assertEquals(false, JSONObject(roomLightsJson(selection, emptyList(), mapOf("light.ceiling" to "unavailable"), false, null)).getBoolean("stream_live"))
        val rows = listed.getJSONArray("lights")
        assertEquals("on", rows.getJSONObject(0).getString("state"))
        assertEquals(true, rows.getJSONObject(0).getBoolean("included"))
        assertEquals(false, rows.getJSONObject(1).getBoolean("included"))
        assertEquals(true, listed.getBoolean("candidates_available"))
        assertEquals("light.hall", listed.getJSONArray("candidates").getJSONObject(0).getString("entity_id"))

        assertEquals(HttpStatusCode.BadRequest, post("choose", """{"entity_ids":["binary_sensor.motion"]}""").status)
        assertEquals(HttpStatusCode.BadRequest, post("choose", """{"entity_ids":[${(0..16).joinToString(",") { "\"light.l$it\"" }}]}""").status)
        assertEquals(null, chosen)
        assertEquals("""{"ok":true,"mode":"chosen"}""", post("choose", """{"entity_ids":["light.hall"]}""").bodyAsText())
        assertEquals(listOf("light.hall"), chosen)
        assertEquals("""{"ok":true,"mode":"area"}""", post("choose", """{"entity_ids":[]}""").bodyAsText())

        assertEquals(HttpStatusCode.BadRequest, post("include", """{"entity_id":"switch.lamp","included":true}""").status)
        assertEquals(null, toggled)
        assertEquals("""{"ok":true,"included":true}""", post("include", """{"entity_id":"light.lamp","included":true}""").bodyAsText())
        assertEquals("light.lamp/true", toggled)
        outcome = HaPresenceSourceUpdate.STALE
        assertEquals(HttpStatusCode.Conflict, post("include", """{"entity_id":"light.other","included":true}""").status)
    }

}
