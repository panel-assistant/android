package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.testing.testApplication
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.DiscoveryResult
import io.panelassistant.android.entityFilterQuestionPending
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CentralEntityUiTest {
    private val localEditor = !BuildConfig.ENTITY_FILTER_CENTRAL_ONLY

    @Test fun `local administration follows the selected build while migration reads remain available`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableColdDashboard()
            fixture.enableEntityPage()
            testApplication {
                application { fixture.mount(this) }
                val dashboard = client.get("/?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertEquals(HttpStatusCode.OK, dashboard.status)
                val page = dashboard.bodyAsText()
                assertTrue(page.contains("href=\"configure"))
                assertEquals(localEditor, page.contains("href=\"entities"))
                val entities = client.get("/entities?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertEquals(if (localEditor) HttpStatusCode.OK else HttpStatusCode.Gone, entities.status)
                assertEquals(localEditor, entities.bodyAsText().contains("assets/entities.js"))
                if (!localEditor) {
                    val retiredWrites = mapOf(
                        "/setup/entity-filter" to HttpStatusCode.NotFound,
                        "/dashboard/entities/sync" to HttpStatusCode.MethodNotAllowed,
                        "/dashboard/entities/activate" to HttpStatusCode.NotFound,
                    )
                    for ((path, status) in retiredWrites) {
                        assertEquals(path, status, client.post("/api/v1" + path).status)
                    }
                }
                val ops = fixture.manageTable.names()
                for (op in listOf("page.entities", "setup.entity_filter", "dashboard.entity_filter.set",
                    "dashboard.entities.override", "dashboard.entities.overrides", "dashboard.entities.policy",
                    "dashboard.entities.reset", "dashboard.entities.issues.set", "dashboard.entities.sync.set",
                    "dashboard.entities.activate")) {
                    assertEquals(op, localEditor, op in ops)
                }
                for (op in listOf("dashboard.entities.evidence", "dashboard.entities", "dashboard.entity_filter")) {
                    assertTrue(op, op in ops)
                }
            }
        }
    }

    @Test fun `fresh credentialed setup never waits for a retired local filter choice`() {
        val journey = SetupJourney.evaluate(SetupJourney.Inputs(
            identityConfirmed = true, panelId = "test-panel", renderer = SetupJourney.RendererChoice.Builtin,
            haUrl = "http://ha.local", haCredentialed = true, haOAuthInFlight = false,
            discovery = DiscoveryResult(), webViewTooOld = false, homeDashboardChosen = true,
            entityFilterAnswered = false, proof = SetupJourney.RenderProof(), currentFingerprint = "",
        ))
        assertEquals(
            if (localEditor) SetupJourney.Status.BLOCKED else SetupJourney.Status.SKIPPED,
            journey.step(SetupJourney.Stage.ENTITY_FILTER).status,
        )
        assertEquals(localEditor, entityFilterQuestionPending(true, "http://ha.local", "token", "", false))
        val request = Parameters.build { append("dashboard_entity_learning", "false") }
        assertEquals(localEditor, normalizeConfigPostParameters(request) !is ConfigPostParameters.Bad)
    }
}
