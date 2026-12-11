package io.panelassistant.android.dashboard

import android.content.SharedPreferences
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * The `/api/states` fallback on the wire, against a hand-framed Home Assistant stand-in: a reply split into
 * fragments with a ping between them, an unrelated message before it, and a reply far larger than a panel can hold
 * twice, which must flow through in a small, fixed amount of memory.
 */
class HaStreamedStatesSocketTest {
    /** One WebSocket connection after the upgrade: reads client frames, writes server frames. */
    private class Peer(val input: DataInputStream, val output: OutputStream) {
        fun readClientFrame(): Pair<Int, ByteArray> {
            val b0 = input.readUnsignedByte()
            val b1 = input.readUnsignedByte()
            check(b1 and 0x80 != 0) { "client frames must be masked" }
            val length = when (val short = b1 and 0x7F) { 126 -> input.readUnsignedShort().toLong(); 127 -> input.readLong(); else -> short.toLong() }
            val mask = ByteArray(4).also(input::readFully)
            val payload = ByteArray(length.toInt()).also(input::readFully)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            return (b0 and 0x0F) to payload
        }

        fun frameHeader(fin: Boolean, opcode: Int, length: Long) {
            output.write((if (fin) 0x80 else 0) or opcode)
            when {
                length < 126 -> output.write(length.toInt())
                length <= 0xFFFF -> { output.write(126); output.write((length shr 8).toInt()); output.write(length.toInt() and 0xFF) }
                else -> { output.write(127); for (shift in 56 downTo 0 step 8) output.write((length shr shift).toInt() and 0xFF) }
            }
        }

        fun frame(fin: Boolean, opcode: Int, payload: ByteArray) {
            frameHeader(fin, opcode, payload.size.toLong()); output.write(payload); output.flush()
        }

        fun text(message: String) = frame(true, 0x1, message.toByteArray())
    }

    /** Answers `/api/states` with 500 and upgrades `/api/websocket`, then hands the socket to [afterGetStates]. */
    private fun withStandIn(afterGetStates: Peer.(Int) -> Unit, block: suspend (Config, ConcurrentLinkedQueue<String>) -> Unit) = runBlocking {
        val events = ConcurrentLinkedQueue<String>()
        val server = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        val acceptor = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { serve(socket, afterGetStates, events) }.onFailure { events.add("server: $it") } }
            }
        }
        try {
            block(Config(prefs("http://127.0.0.1:${server.localPort}")), events)
        } finally {
            server.close(); acceptor.join(1_000)
        }
    }

    private fun serve(socket: Socket, afterGetStates: Peer.(Int) -> Unit, events: ConcurrentLinkedQueue<String>) = socket.use {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val requestLine = readLine(input)
        val headers = generateSequence { readLine(input).takeIf(String::isNotEmpty) }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val output = socket.getOutputStream()
        if (!requestLine.startsWith("GET /api/websocket")) {
            output.write("HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            output.flush()
            return@use
        }
        events.add("extensions offered: ${headers["sec-websocket-extensions"] ?: "none"}")
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
            .digest((headers.getValue("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        output.flush()
        val peer = Peer(input, output)
        peer.text("""{"type":"auth_required"}""")
        check(JSONObject(String(peer.readClientFrame().second)).getString("type") == "auth")
        peer.text("""{"type":"auth_ok"}""")
        val command = JSONObject(String(peer.readClientFrame().second))
        check(command.getString("type") == "get_states")
        peer.afterGetStates(command.getInt("id"))
        while (true) {
            val (opcode, payload) = runCatching { peer.readClientFrame() }.getOrNull() ?: break
            events.add("client opcode $opcode ${String(payload)}")
            if (opcode == 0x8) break
        }
    }

    private fun readLine(input: DataInputStream): String = buildString {
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) append(c.toChar())
        }
    }

    private suspend fun fetch(config: Config, onReadStart: () -> Unit = {}, onProgress: (Int) -> Unit = {}): HaCatalogStates {
        val route = HaConnectionRoutes.current(config)
        return fetchHaCatalogStates(config, route.url, "test-token", route, onReadStart = onReadStart, onProgress = onProgress)
    }

    @Test fun `a fragmented reply with a ping between fragments reads whole and the ping is answered`() {
        val reply = { id: Int ->
            """{"id":$id,"type":"result","success":true,"result":[{"entity_id":"light.kitchen","state":"on","attributes":{"friendly_name":"Kitchen"}},{"entity_id":"sensor.power","state":"412","attributes":{}}]}""".toByteArray()
        }
        withStandIn({ id ->
            text("""{"id":99,"type":"event","event":{"a":{}}}""")
            val bytes = reply(id)
            frame(false, 0x1, bytes.copyOfRange(0, 20))
            frame(true, 0x9, "keepalive".toByteArray())
            frame(false, 0x0, bytes.copyOfRange(20, 60))
            frame(true, 0x0, bytes.copyOfRange(60, bytes.size))
        }) { config, events ->
            val states = fetch(config)
            assertEquals(listOf("light.kitchen", "sensor.power"), states.rows.map { it.entityId })
            assertEquals("Kitchen", states.rows.first().friendlyName)
            assertEquals(500, states.restFailure?.status)
            Thread.sleep(200)
            assertTrue(events.toString(), events.contains("client opcode 10 keepalive"))
            assertTrue(events.toString(), events.contains("extensions offered: none"))
        }
    }

    @Test fun `an empty reply keeps Home Assistant's error`() {
        withStandIn({ id -> text("""{"id":$id,"type":"result","success":true,"result":[]}""") }) { config, _ ->
            val message = runCatching { fetch(config) }.exceptionOrNull()?.message.orEmpty()
            assertTrue(message, message.contains("states request failed: HTTP 500"))
            assertTrue(message, message.contains("get_states returned no states"))
        }
    }

    @Test fun `a reply far larger than the heap fraction streams in bounded memory`() {
        val rows = 48
        val attribute = ByteArray(1024 * 1024) { 'x'.code.toByte() }
        // Every thread's allocations, so a copy made anywhere on the read path counts.
        val threads = ManagementFactory.getThreadMXBean()
        val totalAllocated = com.sun.management.ThreadMXBean::class.java.getMethod("getTotalThreadAllocatedBytes")
        fun allocated() = totalAllocated.invoke(threads) as Long
        withStandIn({ id ->
            frame(false, 0x1, """{"id":$id,"type":"result","success":true,"result":[""".toByteArray())
            for (i in 0 until rows) {
                val head = """${if (i == 0) "" else ","}{"entity_id":"sensor.big_$i","state":"on","attributes":{"blob":"""".toByteArray()
                frame(false, 0x0, head)
                frame(false, 0x0, attribute)
                frame(false, 0x0, "\"}}".toByteArray())
            }
            frame(true, 0x0, "]}".toByteArray())
        }) { config, _ ->
            val before = allocated()
            val states = fetch(config)
            val spent = allocated() - before
            assertEquals(rows, states.rows.size)
            assertTrue("read ${states.bytes} bytes", states.bytes > rows * 1024L * 1024L)
            // 48 MiB of reply; one copy of it anywhere would allocate at least that much.
            assertTrue("allocated $spent bytes during the read", spent < 16L * 1024 * 1024)
        }
    }

    private fun prefs(url: String): SharedPreferences {
        val stored = ConcurrentHashMap<String, Any>()
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "contains" -> stored.containsKey(args!![0])
                "getLong", "getInt", "getBoolean" -> stored[args!![0]] ?: args[1]
                "getString" -> stored[args!![0]] ?: when (args[0]) {
                    "ha_url" -> url
                    "ha_token" -> "test-token"
                    Config.DEVICE_UID_PREF -> "a".repeat(32)
                    else -> args[1] ?: ""
                }
                "getAll" -> mapOf("ha_url" to url, "ha_token" to "test-token")
                else -> error("unexpected preference read: ${method.name}")
            }
        } as SharedPreferences
    }
}
