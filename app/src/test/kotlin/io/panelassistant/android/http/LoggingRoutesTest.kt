package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.logship.LogCapture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoggingRoutesTest {
    @Test fun `system log availability requires LOGCAT capability`() {
        for (reply in listOf(null, "ERR", "OK", "LOGCATCAPS 0", "LOGCATCAPS 1")) {
            assertEquals("capability reply: $reply", reply == "LOGCATCAPS 1", systemLogReadable { command ->
                assertEquals("LOGCATCAPS", command)
                reply
            })
        }
    }

    @Test fun `the retired live log stream answers gone for every source`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            PaneldServerHttpFixture(
                logApp = LogCapture(scope, streamCmd = emptyList(), dumpCmd = { emptyList() }, lineStream = { awaitCancellation() }),
                systemLogAvailable = { true },
            ).use { fixture ->
                testApplication {
                    application { fixture.mount(this) }
                    for (query in listOf("", "?source=app", "?source=system-raw", "?source=webview")) {
                        val response = client.get("/api/v1/logs/stream$query")
                        assertEquals(query, HttpStatusCode.Gone, response.status)
                        assertEquals(query, StubEndpoints.GONE_BODY, response.bodyAsText())
                    }
                }
            }
        } finally {
            scope.cancel()
        }
    }

    /** The `logs` family over the socket follows the selected source (protocol 20.4). */
    @Test fun `each log source over the socket shows its own lines and a source it cannot follow is unavailable`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun capture(line: String) = LogCapture(
            scope, streamCmd = emptyList(), dumpCmd = { emptyList() },
            lineStream = { emit -> emit(line); awaitCancellation() },
        )
        val systemReadable = AtomicBoolean(true)
        try {
            PaneldServerHttpFixture(
                logApp = capture("app-source-line"),
                logSystem = capture("system-source-line"),
                systemLogAvailable = { systemReadable.get() },
            ).use { fixture ->
                testApplication {
                    application { fixture.mount(this) }
                    createClient { install(WebSockets) }.webSocket("/ui") {
                        var next = 0
                        suspend fun subscribe(source: String): String {
                            val id = "logs${next++}"
                            send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id).put("op", "subscribe")
                                .put("args", JSONObject().put("family", "logs").put("source", source)).toString()))
                            return id
                        }
                        suspend fun unsubscribe(id: String) = send(Frame.Text(JSONObject().put("kind", "manage")
                            .put("command_id", "u$id").put("op", "unsubscribe").put("args", JSONObject().put("subscription", id)).toString()))
                        /** The observations [id] sends until one satisfies [done], as "state value". */
                        suspend fun observe(id: String, done: (String) -> Boolean): List<String> = withTimeout(10_000) {
                            val seen = mutableListOf<String>()
                            while (seen.none(done)) {
                                val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                                if (frame.optString("subscription") != id) continue
                                val observation = frame.getJSONArray("observations").getJSONObject(0)
                                seen += observation.getString("state") + " " + observation.get("value")
                            }
                            seen
                        }

                        for (source in listOf("app", "system", "app-raw", "system-raw")) {
                            val id = subscribe(source)
                            val seen = observe(id) { it.contains("-source-line") }
                            assertTrue(seen.toString(), seen.all { it.startsWith("known ") })
                            val lines = seen.joinToString()
                            val selected = source.removeSuffix("-raw")
                            assertTrue(lines, lines.contains("$selected-source-line"))
                            for (other in listOf("app", "system") - selected) {
                                assertFalse("$source shows $other: $lines", lines.contains("$other-source-line"))
                            }
                            unsubscribe(id)
                        }

                        systemReadable.set(false)
                        for (source in listOf("system", "system-raw", "webview", "webview-raw", "invalid")) {
                            val id = subscribe(source)
                            assertEquals(listOf("unavailable null"), observe(id) { it.startsWith("unavailable") })
                            unsubscribe(id)
                        }
                    }
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
