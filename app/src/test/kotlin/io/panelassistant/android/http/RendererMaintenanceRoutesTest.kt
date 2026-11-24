package io.panelassistant.android.http

import io.panelassistant.android.control.CompanionDb
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RendererMaintenanceRoutesTest {
    @Test fun `renderer maintenance reaches its owner on the first request with an old mode preference`() {
        var repairs = 0
        var repairAdmitted = true
        PaneldServerHttpFixture(repairCompanionUrl = { repairs++; repairAdmitted }).use { fixture ->
            assertNotNull(fixture.clearStorageGate.claim())
            fixture.values["device_local_hardened_security"] = true
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = "192.168.1.25"
                    }
                    fixture.mount(this)
                }
                val clearPath = "/api/v1/dashboard/clear-storage"
                val repairPath = "/api/v1/companion/repair-url"
                for (path in listOf(clearPath, repairPath)) {
                    val foreign = client.post(path) { header(HttpHeaders.Origin, "http://elsewhere.example") }
                    assertEquals(HttpStatusCode.Forbidden, foreign.status)
                }
                assertEquals(0, repairs)
                assertTrue(fixture.companionCache.ageMs() < Long.MAX_VALUE)

                val clear = client.post(clearPath)
                assertEquals(HttpStatusCode.Conflict, clear.status)
                assertEquals("""{"status":"busy"}""", clear.bodyAsText())

                val repaired = client.post(repairPath)
                assertEquals(HttpStatusCode.OK, repaired.status)
                assertEquals("""{"status":"started"}""", repaired.bodyAsText())
                assertEquals(1, repairs)
                assertEquals(Long.MAX_VALUE, fixture.companionCache.ageMs())

                fixture.companionCache.set(CompanionDb.ServerObservation.EMPTY)
                repairAdmitted = false
                val busy = client.post(repairPath)
                assertEquals(HttpStatusCode.OK, busy.status)
                assertEquals("""{"status":"busy"}""", busy.bodyAsText())
                assertEquals(2, repairs)
                assertTrue(fixture.companionCache.ageMs() < Long.MAX_VALUE)
            }
        }
    }

    @Test fun `clear storage is unavailable when the service is stopping`() {
        PaneldServerHttpFixture(stopping = true).use { fixture ->
            fixture.clearStorageGate.close()
            testApplication {
                application { fixture.mount(this) }
                val stopped = client.post("/api/v1/dashboard/clear-storage")
                assertEquals(HttpStatusCode.ServiceUnavailable, stopped.status)
                assertEquals("""{"status":"busy"}""", stopped.bodyAsText())
            }
        }
    }
}
