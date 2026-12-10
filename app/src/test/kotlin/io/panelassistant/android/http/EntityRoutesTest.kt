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
                    "export" to client.get("/api/v1/dashboard/entities/export"),
                )) {
                    assertEquals(label, HttpStatusCode.InternalServerError, response.status)
                    // A plain link must not save the failure under the export's file name.
                    assertEquals(label, null, response.headers[HttpHeaders.ContentDisposition])
                    val text = response.bodyAsText()
                    assertTrue("$label: [$text]", text.startsWith("{"))
                    assertLearnerFailure(label, JSONObject(text))
                }
            }
            for (op in listOf("dashboard.entities.sync.set", "dashboard.entities.export")) {
                val answer = LinkedBlockingQueue<ManageReply>()
                fixture.door.manage(
                    UUID.randomUUID().toString(), op, JSONObject(),
                    CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
                ) { answer.put(it) }
                val reply = requireNotNull(answer.poll(20, TimeUnit.SECONDS))
                assertEquals(op, 500, reply.status)
                assertLearnerFailure("relayed $op", reply.result as JSONObject)
            }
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

    @Test fun `a learner failure quoting a stored address keeps the reason and drops its secrets`() {
        // The learner's setup parses stored Home Assistant addresses; the parser's own message quotes its input.
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"
        val cases = listOf(
            "http://admin:hunter2@ha box.local:8123/" to "hunter2",
            "http://ha box.local:8123/?token=s3cr3tvalue" to "s3cr3tvalue",
            "http://ha box.local:8123/$jwt" to jwt,
        )
        for ((address, secret) in cases) {
            val parse = runCatching { java.net.URI(address) }.exceptionOrNull()
            assertTrue(address, parse is java.net.URISyntaxException)
            val message = JSONObject(learnerFailureJson(parse!!)).getString("message")
            assertTrue(message, message.startsWith("Entity learning failed: URISyntaxException: Illegal character in authority"))
            assertTrue(message, message.contains("ha box.local"))
            assertFalse(message, message.contains(secret))
            assertFalse(address, redactedMessage(parse).contains(secret))
            // The log receives the whole cause chain, each message redacted.
            val trace = redactedTrace(IllegalStateException("target setup failed", parse))
            assertTrue(trace, trace.contains("Caused by: java.net.URISyntaxException"))
            assertFalse(trace, trace.contains(secret))
        }
    }

    @Test fun `the served download script names a failed export's message`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableEntityPage()
            testApplication {
                application { fixture.server.mount(this) }
                val html = client.get("/entities?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }.bodyAsText()
                assertTrue(html.contains("data-op=\"dashboard.entities.export\""))
                val script = Regex("""<script>(/\* Over the stub's socket a download link[\s\S]*?)</script>""").find(html)
                    ?.groupValues?.get(1) ?: error("download script not served")
                val file = java.io.File.createTempFile("page-shell-download", ".js").apply { deleteOnExit(); writeText(script) }
                // Source-text reason: loads the node behaviour fixture that executes the script this page served.
                val fixtureScript = io.panelassistant.android.testsupport.TestSources.appFile("src/test/js/page-shell-download-failure-test.mjs")
                val (code, output) = io.panelassistant.android.testsupport.Node.run(fixtureScript.absolutePath, file.absolutePath)
                assertEquals(output, 0, code)
                assertTrue(output, output.contains("page shell download failure cases passed"))
            }
        }
    }

    @Test fun `a relayed export whose store fails part-way names the failure`() {
        PaneldServerHttpFixture().use { fixture ->
            val learner = fixture.server.javaClass.getDeclaredField("entityLearning").apply { isAccessible = true }.get(fixture.server)
            fun field(name: String) = EntityLearningManager::class.java.getDeclaredField(name).apply { isAccessible = true }
            // A learner whose setup has run and whose catalogue store then fails as the export is written.
            field("config").set(learner, fixture.config)
            field("initialized").setBoolean(learner, true)
            field("store").set(learner, null)
            // Mounting registers the routes as the relay's operations.
            testApplication { application { fixture.mount(this) }; client.get("/api/v1/dashboard/entities/sync") }
            val answer = LinkedBlockingQueue<ManageReply>()
            fixture.door.manage(
                UUID.randomUUID().toString(), "dashboard.entities.export", JSONObject(),
                CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
            ) { answer.put(it) }
            val reply = requireNotNull(answer.poll(20, TimeUnit.SECONDS))
            assertEquals("${reply.outcome} ${reply.code} ${reply.result}", 500, reply.status)
            val body = reply.result as? JSONObject
            assertTrue("the relay answered the failure without its diagnostic", body != null)
            body!!
            assertEquals("entity_learning_failed", body.optString("error"))
            assertTrue(body.optString("message"), body.optString("message").startsWith("Entity learning failed: NullPointerException"))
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
