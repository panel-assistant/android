package io.panelassistant.android.sensors

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The production transport must hand every open connection to its caller, which alone can close it. */
class HaExactEntityTransportWithdrawalTest {
    @Test fun `a request withdrawn after its last frame still returns the open connection`() = runBlocking {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    incoming.receive()
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    for (frame in incoming) Unit
                }
            }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            val transport = KtorHaExactEntityStreamTransport(
                rest = object : HaAmbientTransport {
                    override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? = null
                    override suspend fun config(baseUrl: String, accessToken: String) = JSONObject()
                },
                monotonicMillis = { 0L },
            )
            lateinit var request: Job
            var withdrawn = false
            // The connection is built from the entity set after the last frame is sent, so withdraw exactly then.
            val entities = object : AbstractSet<String>() {
                private val ids = listOf("sensor.room", "sensor.hall")
                override val size get() = ids.size
                override fun iterator(): Iterator<String> {
                    if (Throwable().stackTrace.any { it.className == HaCompressedEntityProjection::class.java.name }) {
                        withdrawn = true
                        request.cancel()
                    }
                    return ids.iterator()
                }
            }
            var connection: HaExactEntityConnection? = null
            request = launch(Dispatchers.IO, CoroutineStart.LAZY) {
                connection = transport.subscribe("http://127.0.0.1:$port", "token", entities)
            }
            request.start()
            withTimeout(20_000) { request.join() }

            assertTrue("the request was withdrawn as its connection opened", withdrawn)
            assertNotNull("the caller received the connection to close", connection)
            connection!!.close()
        } finally {
            server.stop(0, 1_000)
        }
    }
}
