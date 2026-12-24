package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.releaseServedEntityFilter
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.servedEntityFilterState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedEntityUiTest {
    @Test fun `committed handover retires local editing in a running server and release restores the correct UI`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableEntityPage()
            val origin = "http://ha.local:8123"
            fixture.config.setHaConnection(origin, "credential")
            val instance = requireNotNull(fixture.config.prepareDashboardEntityInstance(origin, "/", "instance-a"))
            val ids = listOf("sensor.served")
            testApplication {
                application { fixture.mount(this) }
                suspend fun verifyEditor(available: Boolean) {
                    val response = client.get("/setup?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertEquals(available, response.bodyAsText().contains("href=\"entities"))
                    val bookmark = client.get("/entities?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                    assertEquals(if (available) HttpStatusCode.OK else HttpStatusCode.Gone, bookmark.status)
                    assertEquals(!available, bookmark.bodyAsText().contains("<p>Panel Assistant now manages which entities"))
                }
                verifyEditor(true)
                val target = fixture.config.dashboardEntityTargetKey
                val refused = fixture.config.commitServedEntityFilter(
                    instance, ids, EntityFilterProtocol.hash(ids), expectedOrigin = origin,
                    expectedFirstTarget = target, admit = { false },
                )
                assertFalse(refused.status == ServedEntityFilterStatus.APPLIED)
                verifyEditor(true)
                val accepted = fixture.config.commitServedEntityFilter(
                    instance, ids, EntityFilterProtocol.hash(ids), expectedOrigin = origin, expectedFirstTarget = target,
                )
                assertEquals(ServedEntityFilterStatus.APPLIED, accepted.status)
                verifyEditor(false)
                for (op in listOf("policy", "override", "overrides", "activate", "issues", "sync", "reset")) {
                    assertEquals(op, HttpStatusCode.Conflict, client.post("/api/v1/dashboard/entities/$op").status)
                }
                assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/dashboard/entity-filter").status)
                assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/setup/entity-filter").status)
                for ((name, status) in mapOf("page.entities" to 410, "dashboard.entities.overrides" to 409)) {
                    val entry = requireNotNull(fixture.manageTable[name])
                    val reply = entry.handler.handle(ManageRequest(name, JSONObject(), CommandOrigin.user("admin"), null))
                    assertEquals(name, status, reply.status)
                }
                assertTrue("dashboard.entities.evidence" in fixture.manageTable.names())
                assertEquals(ids, fixture.config.servedEntityFilterState()?.wantedIds)
                assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.releaseServedEntityFilter(instance).status)
                verifyEditor(true)
            }
        }
    }
}
