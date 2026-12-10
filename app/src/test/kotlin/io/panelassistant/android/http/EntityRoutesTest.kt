package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageReply
import io.panelassistant.android.dashboard.EntityLearningManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class EntityRoutesTest {
    @Test fun `full mount rejects oversized malformed and incomplete entity mutations`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                for (route in listOf("activate", "policy", "override", "overrides", "issues", "reset")) {
                    val path = "/api/v1/dashboard/entities/$route"
                    val invalid = client.post(path) { setBody("not-json") }
                    assertEquals(route, HttpStatusCode.BadRequest, invalid.status)
                    assertEquals("invalid JSON\n", invalid.bodyAsText())
                    val oversized = client.post(path) { setBody("x".repeat(256 * 1024 + 1)) }
                    assertEquals(route, HttpStatusCode.PayloadTooLarge, oversized.status)
                    assertEquals("request too large\n", oversized.bodyAsText())
                    val foreign = client.post(path) { header(HttpHeaders.Origin, "http://elsewhere.example") }
                    assertEquals(route, HttpStatusCode.Forbidden, foreign.status)
                    assertEquals("cross-origin refused\n", foreign.bodyAsText())
                }
                for ((route, message) in listOf(
                    "policy" to "auto_static and auto_runtime are required\n",
                    "issues" to "fingerprint and ignored are required\n",
                )) {
                    val response = client.post("/api/v1/dashboard/entities/$route") { setBody("{}") }
                    assertEquals(HttpStatusCode.BadRequest, response.status)
                    assertEquals(message, response.bodyAsText())
                }
                val empty = client.post("/api/v1/dashboard/entity-filter") {
                    setBody("""{"mode":"manual","entity_ids":[]}""")
                }
                assertEquals(HttpStatusCode.BadRequest, empty.status)
                assertEquals("entity_ids must contain at least one valid entity\n", empty.bodyAsText())
                val enable = client.post("/api/v1/dashboard/entity-filter") { setBody("""{"enabled":true}""") }
                assertEquals(HttpStatusCode.BadRequest, enable.status)
                assertEquals("entity_ids required when enabled\n", enable.bodyAsText())
                assertEquals(false, fixture.config.dashboardEntityFilterEnabled)
            }
        }
    }

    /**
     * A learner that throws on the request thread answered a bare 500, which the Entities page
     * showed as an empty status, empty lists and "Scan failed to start." with nothing to say why. Every
     * entity route a page reads or scans with now names the failure, over HTTP and over the relay.
     */
    @Test fun `a failing learner answers each entity read and the scan with a readable error`() {
        PaneldServerHttpFixture().use { fixture ->
            failLearner(fixture)
            testApplication {
                application { fixture.mount(this) }
                for ((label, response) in listOf(
                    "status" to client.get("/api/v1/dashboard/entities/sync"),
                    "scan" to client.post("/api/v1/dashboard/entities/sync") { setBody("{}") },
                    "list" to client.get("/api/v1/dashboard/entities?filter=candidate"),
                    "issues" to client.get("/api/v1/dashboard/entities/issues"),
                    "filter" to client.get("/api/v1/dashboard/entity-filter"),
                )) {
                    assertEquals(label, HttpStatusCode.InternalServerError, response.status)
                    val text = response.bodyAsText()
                    assertTrue("$label: [$text]", text.startsWith("{"))
                    assertLearnerFailure(label, JSONObject(text))
                }
            }
            val answer = LinkedBlockingQueue<ManageReply>()
            fixture.door.manage(
                UUID.randomUUID().toString(), "dashboard.entities.sync.set", JSONObject(),
                CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
            ) { answer.put(it) }
            val reply = requireNotNull(answer.poll(20, TimeUnit.SECONDS))
            assertEquals(500, reply.status)
            assertLearnerFailure("relayed scan", reply.result as JSONObject)
        }
    }

    @Test fun `a learner Error is answered while cancellation and VM exhaustion still propagate`() {
        // An Error from the learner (a missing class, a failed assertion) is as diagnosable as an exception.
        assertTrue(learnerFailureIsAnswerable(IllegalStateException("closed")))
        assertTrue(learnerFailureIsAnswerable(NoClassDefFoundError("android/os/Missing")))
        assertTrue(learnerFailureIsAnswerable(AssertionError("learner invariant")))
        // A cancelled call and an exhausted VM are not the learner's failure to report.
        assertFalse(learnerFailureIsAnswerable(kotlinx.coroutines.CancellationException("call cancelled")))
        assertFalse(learnerFailureIsAnswerable(OutOfMemoryError("heap")))
        assertFalse(learnerFailureIsAnswerable(StackOverflowError()))
        val body = JSONObject(learnerFailureJson(NoClassDefFoundError("android/os/Missing")))
        assertEquals("entity_learning_failed", body.getString("error"))
        assertEquals("Entity learning failed: NoClassDefFoundError: android/os/Missing", body.getString("message"))
    }

    private fun failLearner(fixture: PaneldServerHttpFixture) {
        val server = fixture.server
        val learner = server.javaClass.getDeclaredField("entityLearning").apply { isAccessible = true }.get(server)
        // A real synchronous failure of the learner: every entry point checks it is still open.
        EntityLearningManager::class.java.getDeclaredField("closed").apply { isAccessible = true }.setBoolean(learner, true)
    }

    private fun assertLearnerFailure(label: String, body: JSONObject) {
        assertEquals(label, "entity_learning_failed", body.optString("error"))
        val message = body.optString("message")
        assertTrue("$label: $message", message.contains("entity-learning manager is closed"))
    }
}
