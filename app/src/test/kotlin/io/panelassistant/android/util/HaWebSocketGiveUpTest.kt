package io.panelassistant.android.util

import io.panelassistant.android.assist.KtorAssistTransport
import io.panelassistant.android.sensors.HaAmbientTransport
import io.panelassistant.android.sensors.KtorHaCurrentUserTransport
import io.panelassistant.android.sensors.KtorHaExactEntityStreamTransport
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/** A connect given up while Home Assistant says nothing must drop its socket, not wait for an answer. */
class HaWebSocketGiveUpTest {
    @Test fun `a stopped voice run drops its socket`() =
        assertDropped { KtorAssistTransport().connect(it, "token") }

    @Test fun `a withdrawn entity request drops its socket`() = assertDropped {
        val rest = object : HaAmbientTransport {
            override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? = null
            override suspend fun config(baseUrl: String, accessToken: String) = JSONObject()
        }
        KtorHaExactEntityStreamTransport(rest = rest, monotonicMillis = { 0L }).subscribe(it, "token", setOf("sensor.room"))
    }

    @Test fun `an abandoned account check drops its socket`() =
        assertDropped { KtorHaCurrentUserTransport().read(it, "token") }

    private fun assertDropped(connect: suspend (String) -> Unit) {
        val upgraded = CountDownLatch(1)
        val dropped = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) {
                        val byte = input.read()
                        if (byte < 0) return@thread
                        head.append(byte.toChar())
                    }
                    val key = Regex("(?i)sec-websocket-key: *(\\S+)").find(head)!!.groupValues[1]
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    )
                    socket.getOutputStream().write(
                        ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
                    )
                    upgraded.countDown()
                    // Silent from here on, even to a close frame: only the panel can end this socket.
                    runCatching { while (input.read() >= 0) Unit }
                    dropped.countDown()
                }
            }
            runBlocking {
                val connecting = launch(Dispatchers.IO) { connect("http://127.0.0.1:${server.localPort}") }
                assertTrue(upgraded.await(20, TimeUnit.SECONDS))
                connecting.cancelAndJoin()
            }
            // A polite close alone would hold the socket for a minute.
            assertTrue("the socket was dropped", dropped.await(30, TimeUnit.SECONDS))
        }
    }
}
