package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageTable
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.route
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Send to the developer from the panel's own diagnostics: the report the panel builds, the upload to the
 * intake, and `POST /api/v1/support-report` on both doors, against a local stand-in for the intake that
 * answers as the Worker does (support-reports.js: 201 with the reference, an error status otherwise).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SupportReportTest {
    private val received = CopyOnWriteArrayList<Pair<String, String>>()
    private val redirectHits = CopyOnWriteArrayList<String>()
    private var status = 201
    private var reply = """{"id":"PA-482913","received":"2026-12-03T10:00:00Z"}"""
    private var location: String? = null
    /** What the panel's session to Panel Assistant does with a report: null means no session takes it. */
    private var viaPanelAssistant: (String) -> CompletableDeferred<String?>? = { null }
    private val handedOver = CopyOnWriteArrayList<String>()

    private val intake: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/support-report") { exchange ->
            received += exchange.requestHeaders.getFirst("Content-Type").orEmpty() to
                exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            location?.let { exchange.responseHeaders.add("Location", it) }
            val bytes = reply.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        createContext("/elsewhere") { exchange ->
            redirectHits += exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val bytes = """{"id":"PA-999999"}""".toByteArray()
            exchange.sendResponseHeaders(201, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val intakeUrl = "http://127.0.0.1:${intake.address.port}/api/support-report"

    @After fun stop() = intake.stop(0)

    private fun report(diag: () -> String = { "[device] model=NSPanel\n" }) = PanelSupportReport.render(
        PanelSupportReport.details(
            appVersion = "1.0.7",
            appBuild = 2930,
            panel = linkedMapOf("name" to "Kitchen", "model" to "NSPanel Pro"),
            diagnostics = diag,
            logs = { listOf("W/Panel: first", "E/Panel: second") },
        ),
    )

    private suspend fun sendReport(body: String) =
        PanelSupportReport.send(body, viaPanelAssistant) { PanelSupportReport.upload(it, intakeUrl) }

    private fun ApplicationTestBuilder.mount(
        table: ManageTable? = null,
        send: suspend (String) -> String? = ::sendReport,
        build: () -> String = { report() },
    ) {
        application {
            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                table?.let { serveOperations(it) }
                route("/api/v1") {
                    supportReportRoutes(report = build, send = send)
                }
            }
        }
    }

    @Test fun `the report opens with the intake's marker and carries the panel, its dump and its log lines`() {
        val body = report { "line with ``` fence\nsecond line\n" }
        val lines = body.lines()
        assertEquals("# Panel Assistant support report", lines[0])
        assertEquals("", lines[1])
        assertEquals("````text", lines[2])
        assertEquals("````", lines.last())
        assertTrue(body.contains("report.kind: panel_app\n"))
        assertTrue(body.contains("panel_app.version: 1.0.7\npanel_app.build: 2930\n"))
        assertTrue(body.contains("panel.name: Kitchen\npanel.model: NSPanel Pro\n"))
        assertTrue(body.contains("panel_diagnostics.status: captured\npanel_diagnostics.text:\n  line with ``` fence\n  second line\n"))
        assertTrue(body.contains("panel_logs.text:\n  W/Panel: first\n  E/Panel: second\n"))
    }

    @Test fun `a part the panel cannot read becomes a line and the report still goes`() {
        val body = report { error("probe wedged") }
        assertTrue(body.contains("panel_diagnostics.status: unavailable\n"))
        assertTrue(body.contains("panel_diagnostics.reason: The diagnostics could not be read: IllegalStateException\n"))
        assertTrue(body.contains("panel_logs.status: captured\n"))
    }

    @Test fun `a long dump and log keep their newest part and the report stays under the intake's limit`() {
        val body = PanelSupportReport.render(
            PanelSupportReport.details("1.0.7", 1, emptyMap(), { "old\n" + "d".repeat(2 * 1024 * 1024) + "\nnewest" },
                { List(50_000) { "log line $it" } }),
        )
        assertTrue(body.toByteArray().size < 1024 * 1024)
        assertTrue(body.contains("  newest\n"))
        assertTrue(body.contains("  log line 49999\n"))
        assertFalse(body.contains("  log line 0\n"))
    }

    @Test fun `a send through the page's operation stores the whole report and answers its reference`() = testApplication {
        val built = report()
        mount { built }
        val response = client.post("/api/v1/support-report")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("PA-482913", JSONObject(response.bodyAsText()).getString("id"))
        assertEquals(listOf("text/markdown; charset=utf-8" to built), received.toList())
    }

    @Test fun `the sidebar relay's page sends through the same operation`() = testApplication {
        val table = ManageTable()
        mount(table)
        startApplication()
        val relay = CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1")
        fun manage(): ManageReply {
            val answers = LinkedBlockingQueue<ManageReply>()
            ManageOperations(table).manage("s-1", "support_report", JSONObject(), relay) { answers.put(it) }
            return requireNotNull(answers.poll(30, TimeUnit.SECONDS)) { "support_report answered" }
        }

        val sent = manage()
        assertEquals("applied", sent.outcome)
        assertEquals("PA-482913", (sent.result as JSONObject).getString("id"))

        status = 503
        reply = """{"error":"unavailable"}"""
        assertEquals("failed", manage().outcome)
        assertEquals(2, received.size)
    }

    @Test fun `a refused upload answers send_failed and no reference`() = testApplication {
        status = 429
        reply = """{"error":"rate_limited"}"""
        mount()
        val response = client.post("/api/v1/support-report")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("send_failed", JSONObject(response.bodyAsText()).getString("error"))
        assertEquals(1, received.size)
    }

    @Test fun `an unreachable intake answers send_failed`() = testApplication {
        val closed = ServerSocket(0).use { it.localPort }
        application {
            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                route("/api/v1") {
                    supportReportRoutes(report = { report() }) { body ->
                        PanelSupportReport.send(body, { null }, { PanelSupportReport.upload(it, "http://127.0.0.1:$closed/api/support-report") })
                    }
                }
            }
        }
        val response = client.post("/api/v1/support-report")
        assertEquals(HttpStatusCode.BadGateway, response.status)
    }

    @Test fun `only a 201 with a valid reference counts as sent`() {
        val body = report()
        assertEquals("PA-482913", PanelSupportReport.upload(body, intakeUrl))

        for ((code, answer) in listOf(
            200 to """{"id":"PA-482913"}""",
            201 to """{"id":"PA-012345"}""",
            201 to """{"id":"PA-4829130"}""",
            201 to """{"reference":"PA-482913"}""",
            201 to "not json",
            413 to """{"error":"too_large"}""",
        )) {
            status = code
            reply = answer
            assertNull("$code $answer", PanelSupportReport.upload(body, intakeUrl))
        }
    }

    @Test fun `a redirect is never followed, so the report reaches no other host`() {
        status = 307
        reply = ""
        location = "http://127.0.0.1:${intake.address.port}/elsewhere"
        assertNull(PanelSupportReport.upload(report(), intakeUrl))
        assertEquals(emptyList<String>(), redirectHits.toList())
    }

    @Test fun `a panel whose session takes reports sends through Panel Assistant and never to the internet`() = testApplication {
        viaPanelAssistant = { body -> handedOver += body; CompletableDeferred("PA-777777") }
        val built = report()
        mount { built }
        val response = client.post("/api/v1/support-report")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("PA-777777", JSONObject(response.bodyAsText()).getString("id"))
        assertEquals(listOf(built), handedOver.toList())
        assertEquals(emptyList<Pair<String, String>>(), received.toList())
    }

    @Test fun `a report Panel Assistant could not send is an error and is not uploaded again from the panel`() = testApplication {
        // Passing null to the constructor chooses the parent Job overload and leaves the reply pending.
        val refused = CompletableDeferred<String?>().apply { complete(null) }
        assertTrue(refused.isCompleted)
        viaPanelAssistant = { body -> handedOver += body; refused }
        mount()
        val response = client.post("/api/v1/support-report")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals(1, handedOver.size)
        assertEquals(emptyList<Pair<String, String>>(), received.toList())
    }

    @Test fun `a handoff that times out answers 502 without a second upload`() = testApplication {
        val unanswered = CompletableDeferred<String?>()
        viaPanelAssistant = { body -> handedOver += body; unanswered }
        mount(send = { body ->
            coroutineScope {
                val clock = UnconfinedTestDispatcher()
                val result = async(clock) { sendReport(body) }
                clock.scheduler.advanceTimeBy(PanelSupportReport.VIA_PANEL_ASSISTANT_TIMEOUT_MS - 1)
                assertFalse(result.isCompleted)
                assertFalse(unanswered.isCompleted)
                clock.scheduler.advanceTimeBy(2)
                assertTrue(result.isCompleted)
                result.await()
            }
        })
        val response = client.post("/api/v1/support-report")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertTrue(unanswered.isCompleted)
        assertEquals(1, handedOver.size)
        assertEquals(emptyList<Pair<String, String>>(), received.toList())
    }

    @Test fun `the panel stops waiting for Panel Assistant after its timeout and withdraws the report`() = kotlinx.coroutines.test.runTest {
        val handed = CompletableDeferred<String?>()
        val sent = async { PanelSupportReport.send("body", { handed }, { error("no direct upload") }) }
        advanceTimeBy(PanelSupportReport.VIA_PANEL_ASSISTANT_TIMEOUT_MS + 1)
        assertNull(sent.await())
        assertTrue(handed.isCompleted)
    }
}
