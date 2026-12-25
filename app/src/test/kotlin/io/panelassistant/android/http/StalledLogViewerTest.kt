package io.panelassistant.android.http

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.panelassistant.android.ManageFamily
import io.panelassistant.android.ManageLogSource
import io.panelassistant.android.ManageLogSources
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageTable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/** A page that is still connected but has stopped reading, as a frozen tab does, over the real server. */
class StalledLogViewerTest {
    @Test fun aPageThatStopsReadingMissesOldLinesInsteadOfFillingThePanel() {
        val follower = AtomicReference<(String) -> Unit>()
        val followed = CountDownLatch(1)
        val table = ManageTable().apply {
            logSources = ManageLogSources { _ ->
                object : ManageLogSource {
                    override fun backlog() = emptyList<String>()
                    override fun follow(onLine: (String) -> Unit): AutoCloseable {
                        follower.set(onLine); followed.countDown()
                        return AutoCloseable { }
                    }
                }
            }
        }
        val operations = ManageOperations(table, mapOf("logs" to ManageFamily("logs", 10L, emptyList(), append = true)))
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                stubRoutes(
                    { tableDoor(table, operations = operations) }, StubBlobs(), health = { "health\n" }, diag = { "diag\n" },
                    viewerPingMs = 60_000,
                )
            }
        }
        server.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().single().port }
        val received = StringBuilder()
        val newest = CompletableFuture<Unit>()
        val page = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(
            URI("ws://127.0.0.1:$port/ui"),
            object : WebSocket.Listener {
                // Asking for nothing is what stops the client from reading its socket.
                override fun onOpen(webSocket: WebSocket) = Unit
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean) = null.also {
                    received.append(data)
                    if (last && received.indexOf("line ${LINES - 1} ") >= 0) newest.complete(Unit)
                    webSocket.request(1)
                }
            },
        ).get(5, TimeUnit.SECONDS)
        try {
            page.sendText("""{"kind":"manage","command_id":"s1","op":"subscribe","args":{"family":"logs"}}""", true).get(5, TimeUnit.SECONDS)
            assertTrue(followed.await(5, TimeUnit.SECONDS))
            // Far more than the two sockets' buffers can hold: about 40 MB.
            val filler = "x".repeat(4_000)
            repeat(LINES) { index ->
                follower.get()("line $index $filler")
                if (index % 200 == 199) Thread.sleep(40)
            }

            page.request(1)
            newest.get(60, TimeUnit.SECONDS)

            val lines = Regex("line [0-9]+ ").findAll(received).count()
            assertTrue("the page was sent $lines of $LINES lines", lines < LINES / 2)
        } finally {
            page.abort()
            operations.stop()
            server.stop(0, 0)
        }
    }

    private companion object {
        const val LINES = 10_000
    }
}
