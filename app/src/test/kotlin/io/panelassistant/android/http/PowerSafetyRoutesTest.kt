package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.PowerRepairCapability
import io.panelassistant.android.control.PowerRepairStepStatus
import io.panelassistant.android.control.PowerRiskLevel
import io.panelassistant.android.control.PowerSafetyAdvisoryPolicy
import io.panelassistant.android.control.PowerSafetyAssessment
import io.panelassistant.android.control.PowerSafetyObservation
import io.panelassistant.android.control.PowerSafetyRepairResult
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerSafetyRoutesTest {
    @Test fun `REST opt out during a direct socket acknowledgement prevents persistence`() {
        val assessment = PowerSafetyAssessment(
            PowerRiskLevel.CAUTION,
            PowerSafetyObservation(true, true, false, false, true, Int.MAX_VALUE, true, 1, 0, false, false, "brightness_zero"),
            listOf("stay_on_disabled"), "Power caution", "Review power settings",
        )
        val fingerprint = requireNotNull(PowerSafetyAdvisoryPolicy.evaluate(assessment, PowerRepairCapability.APP_ONLY, null)
            .acknowledgementFingerprint)
        var duringAssessment: () -> Unit = {}
        PaneldServerHttpFixture(powerSafety = { duringAssessment(); assessment }).use { fixture ->
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            activateManagedRestPolicy(fixture.config)
            assertTrue(fixture.config.commitRaw(restApi, "true"))
            testApplication {
                application { fixture.server.mount(this) { "192.168.50.20" } }
                createClient { install(WebSockets) }.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                    suspend fun acknowledge(id: String): JSONObject {
                        send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id)
                            .put("op", "power_safety.acknowledge")
                            .put("args", JSONObject().put("fingerprint", fingerprint)).toString()))
                        return withTimeout(20_000) {
                            var reply: JSONObject
                            do reply = JSONObject((incoming.receive() as Frame.Text).readText())
                            while (reply.optString("command_id") != id || reply.optBoolean("interim"))
                            reply
                        }
                    }

                    duringAssessment = { assertTrue(fixture.config.commitRaw(restApi, "false")) }
                    val denied = acknowledge("revoked")
                    assertEquals(denied.toString(), 403, denied.optInt("status"))
                    assertEquals("rest_api_off", denied.getJSONObject("result").getString("error"))
                    assertEquals("", fixture.config.powerSafetyAcknowledgementFingerprint)

                    duringAssessment = {}
                    assertTrue(fixture.config.commitRaw(restApi, "true"))
                    val approved = acknowledge("opted-in")
                    assertEquals(approved.toString(), "applied", approved.getString("outcome"))
                    assertEquals(fingerprint, fixture.config.powerSafetyAcknowledgementFingerprint)
                }
            }
        }
    }

    @Test fun `full mount preserves assessment acknowledgement repair and root admission`() {
        val assessment = PowerSafetyAssessment(
            PowerRiskLevel.CAUTION,
            PowerSafetyObservation(true, true, false, false, true, Int.MAX_VALUE, true, 1, 0, false, false, "brightness_zero"),
            listOf("stay_on_disabled"), "Power caution", "Review power settings",
        )
        var repairCalls = 0
        var repairStatus = "repaired"
        PaneldServerHttpFixture(
            powerSafety = { assessment },
            repairPowerSafety = {
                repairCalls++
                PowerSafetyRepairResult(
                    repairStatus, PowerRepairStepStatus.APPLIED, PowerRepairStepStatus.ALREADY,
                    PowerRepairStepStatus.UNAVAILABLE, PowerRepairStepStatus.UNAVAILABLE,
                    "app_only", assessment,
                )
            },
        ).use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val passive = client.get("/api/v1/power-safety") { header("Sec-Fetch-Site", "cross-site") }
                assertEquals(HttpStatusCode.OK, passive.status)
                assertEquals("caution", JSONObject(passive.bodyAsText()).getString("state"))

                val invalid = client.post("/api/v1/power-safety/acknowledge") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    setBody("fingerprint=invalid")
                }
                assertEquals(HttpStatusCode.BadRequest, invalid.status)
                assertEquals("invalid-fingerprint", JSONObject(invalid.bodyAsText()).getString("error"))
                val stale = client.post("/api/v1/power-safety/acknowledge") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    header(HttpHeaders.Accept, "application/json")
                    setBody("fingerprint=" + "0".repeat(64))
                }
                assertEquals(HttpStatusCode.Conflict, stale.status)
                assertEquals("stale-assessment", JSONObject(stale.bodyAsText()).getString("error"))
                val fingerprint = PowerSafetyAdvisoryPolicy.evaluate(assessment, PowerRepairCapability.APP_ONLY, null)
                    .acknowledgementFingerprint!!
                val accepted = client.post("/api/v1/power-safety/acknowledge") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    header(HttpHeaders.Accept, "application/json")
                    setBody("fingerprint=$fingerprint")
                }
                assertEquals(HttpStatusCode.OK, accepted.status)
                assertTrue(JSONObject(accepted.bodyAsText()).getBoolean("acknowledged"))
                assertEquals(fingerprint, fixture.config.powerSafetyAcknowledgementFingerprint)

                val rejected = client.post("/api/v1/power-safety/repair") { header(HttpHeaders.Origin, "http://elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, rejected.status)
                assertEquals(0, repairCalls)
                val repaired = client.post("/api/v1/power-safety/repair") { header(HttpHeaders.Accept, "application/json") }
                assertEquals(HttpStatusCode.OK, repaired.status)
                assertEquals("repaired", JSONObject(repaired.bodyAsText()).getString("status"))
                assertEquals(1, repairCalls)
                repairStatus = "failed"
                val failed = client.post("/api/v1/power-safety/repair")
                assertEquals(HttpStatusCode.ServiceUnavailable, failed.status)
                assertTrue(failed.bodyAsText().contains("url=configure#cfg-keep_awake"))
                assertEquals(2, repairCalls)
            }
        }
    }
}
