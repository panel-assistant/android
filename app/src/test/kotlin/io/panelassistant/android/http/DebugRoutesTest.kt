package io.panelassistant.android.http

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.panelassistant.android.config.SettingsRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugRoutesTest {
    @Test fun `REST authorization reaches the relay lifecycle for an upgraded panel`() {
        // Exercise the registered start route while the lifecycle is closing, without running root.
        PaneldServerHttpFixture(stopping = true).use { fixture ->
            fixture.config.edit { putBoolean("device_local_hardened_security", true) }
            activateManagedRestPolicy(fixture.config)
            val peer = "192.168.50.20"
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = peer }
                    fixture.server.mount(this) { peer }
                }
                for (path in listOf("/api/v1/inspect/start", "/api/v1/inspect/stop")) {
                    val denied = client.post(path)
                    assertEquals(HttpStatusCode.Forbidden, denied.status)
                    assertEquals("rest_api_off", JSONObject(denied.bodyAsText()).getString("error"))
                }

                assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
                val start = client.post("/api/v1/inspect/start")
                assertEquals(HttpStatusCode.OK, start.status)
                assertEquals("off", JSONObject(start.bodyAsText()).getString("status"))

                for (path in listOf("/api/v1/inspect/start", "/api/v1/inspect/stop")) {
                    val foreign = client.post(path) { header(HttpHeaders.Origin, "http://elsewhere.example") }
                    assertEquals(HttpStatusCode.Forbidden, foreign.status)
                }
            }
        }
    }
}
