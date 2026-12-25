package io.panelassistant.android.http

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageTable
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A viewer that goes away without closing its socket, as a sleeping laptop does, over the real server. */
class VanishedViewerTest {
    private val operations = ManageOperations(ManageTable())

    @Test fun aVanishedViewerIsLetGoWhileOneThatAnswersStays() {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                stubRoutes(
                    { tableDoor(ManageTable(), operations = operations) }, StubBlobs(), health = { "health\n" }, diag = { "diag\n" },
                    viewerPingMs = 2_000,
                )
            }
        }
        server.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().single().port }
        val closed = AtomicBoolean(false)
        val answering = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(
            URI("ws://127.0.0.1:$port/ui"),
            object : WebSocket.Listener {
                override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String) = null.also { closed.set(true) }
                override fun onError(webSocket: WebSocket, error: Throwable) = closed.set(true)
            },
        ).get(5, TimeUnit.SECONDS)
        try {
            Socket("127.0.0.1", port).use { vanished ->
                vanished.soTimeout = 20_000
                vanished.getOutputStream().write(
                    ("GET /ui HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").toByteArray(),
                )
                // It reads, so TCP stays healthy, but it never answers a ping: the server must end it.
                val input = vanished.getInputStream()
                while (input.read() != -1) Unit
            }
            assertFalse("a viewer that answers is kept", closed.get())
            assertEquals("and can still be sent to", true, answering.sendText("{}", true).get(5, TimeUnit.SECONDS) === answering)
        } finally {
            answering.abort()
            operations.stop()
            server.stop(0, 0)
        }
    }
}
