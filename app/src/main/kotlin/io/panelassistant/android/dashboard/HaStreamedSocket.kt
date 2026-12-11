package io.panelassistant.android.dashboard

import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSink
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.security.SecureRandom
import java.util.Base64

/**
 * A Home Assistant WebSocket whose messages are read as streams, never assembled.
 *
 * The Ktor session every other Home Assistant command uses hands over a message only once OkHttp has read it whole
 * into a buffer and decoded it into a String, and Ktor has encoded that again into a byte array: about three copies
 * of the message, allocated before any size check can refuse it. That is fine for a dashboard configuration, and not
 * for `get_states`, whose one reply carries every attribute of every entity. This socket upgrades the connection
 * itself (OkHttp 5 hands over the upgraded stream as [okhttp3.Response.socket]) and frames it by hand, so a reply
 * flows through the caller's streaming parser in constant memory, bounded by the caller's own byte limit.
 *
 * RFC 6455 client side: masked frames out; unmasked frames in, with fragmentation, ping (answered), pong (ignored)
 * and close. It offers no extension, so a frame with a reserved bit set is a protocol error.
 */
internal class HaStreamedSocket private constructor(
    private val response: okhttp3.Response,
    private val source: BufferedSource,
    private val sink: BufferedSink,
) : AutoCloseable {
    private val random = SecureRandom()
    private var closed = false

    /** Send one text message, masked as a client must. */
    fun sendText(text: String) {
        val payload = text.encodeUtf8()
        val mask = ByteArray(4).also(random::nextBytes)
        sink.writeByte(0x80 or OP_TEXT)
        when {
            payload.size < 126 -> sink.writeByte(0x80 or payload.size)
            payload.size <= 0xFFFF -> { sink.writeByte(0x80 or 126); sink.writeShort(payload.size) }
            else -> { sink.writeByte(0x80 or 127); sink.writeLong(payload.size.toLong()) }
        }
        sink.write(mask)
        val masked = payload.toByteArray()
        for (i in masked.indices) masked[i] = (masked[i].toInt() xor mask[i and 3].toInt()).toByte()
        sink.write(masked)
        sink.flush()
    }

    /**
     * Read the next text message through [read], which gets the message's payload as a stream that ends with the
     * message. Whatever [read] leaves unread is skipped, so the next call starts at the next message.
     */
    fun <T> readText(read: (InputStream) -> T): T {
        val message = MessageStream()
        try {
            return read(message)
        } finally {
            message.skipRest()
        }
    }

    /** Read a small text message whole, refusing one longer than [maxBytes]. */
    fun readSmallText(maxBytes: Int): String = readText { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
            if (out.size() > maxBytes) throw ProtocolException("Home Assistant message exceeds $maxBytes bytes")
        }
        out.toString(Charsets.UTF_8.name())
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            sink.writeByte(0x80 or OP_CLOSE)
            sink.writeByte(0x80 or 2)
            val mask = ByteArray(4).also(random::nextBytes)
            sink.write(mask)
            sink.writeByte(0x03 xor mask[0].toInt())
            sink.writeByte(0xE8 xor mask[1].toInt())
            sink.flush()
        }
        runCatching { response.socket?.cancel() }
        runCatching { response.close() }
    }

    /** Aborts a blocked read from another thread (cancellation). */
    fun cancel() {
        runCatching { response.socket?.cancel() }
    }

    /** One message's payload across its fragments; control frames between fragments are handled in place. */
    private inner class MessageStream : InputStream() {
        private var remaining = 0L
        private var finalFrame = false
        private var started = false
        private var ended = false

        override fun read(): Int {
            if (!advance()) return -1
            remaining--
            return source.readByte().toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!advance()) return -1
            val count = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count < 0) throw IOException("Home Assistant closed the socket mid-message")
            remaining -= count
            return count
        }

        fun skipRest() {
            while (advance()) {
                source.skip(remaining)
                remaining = 0
            }
        }

        /** True while payload bytes remain; reads frame headers as needed. */
        private fun advance(): Boolean {
            while (remaining == 0L) {
                if (ended || (started && finalFrame)) { ended = true; return false }
                val header = nextDataFrame()
                if (!started) {
                    if (header.opcode != OP_TEXT) throw ProtocolException("expected a text message, got opcode ${header.opcode}")
                    started = true
                } else if (header.opcode != OP_CONTINUATION) {
                    throw ProtocolException("expected a continuation frame, got opcode ${header.opcode}")
                }
                finalFrame = header.fin
                remaining = header.length
            }
            return true
        }
    }

    private class FrameHeader(val fin: Boolean, val opcode: Int, val length: Long)

    /** The next text or continuation frame header; pings are answered and pongs skipped on the way. */
    private fun nextDataFrame(): FrameHeader {
        while (true) {
            val b0 = source.readByte().toInt() and 0xFF
            val b1 = source.readByte().toInt() and 0xFF
            if (b0 and 0x70 != 0) throw ProtocolException("reserved WebSocket bits set; no extension was offered")
            val opcode = b0 and 0x0F
            val masked = b1 and 0x80 != 0
            if (masked) throw ProtocolException("server frames must not be masked")
            val length = when (val short = b1 and 0x7F) {
                126 -> source.readShort().toLong() and 0xFFFF
                127 -> source.readLong().also { if (it < 0) throw ProtocolException("WebSocket frame length overflows") }
                else -> short.toLong()
            }
            val fin = b0 and 0x80 != 0
            when (opcode) {
                OP_TEXT, OP_CONTINUATION -> return FrameHeader(fin, opcode, length)
                OP_PING -> {
                    if (length > 125 || !fin) throw ProtocolException("malformed WebSocket ping")
                    val payload = source.readByteArray(length)
                    val mask = ByteArray(4).also(random::nextBytes)
                    sink.writeByte(0x80 or OP_PONG)
                    sink.writeByte(0x80 or payload.size)
                    sink.write(mask)
                    for (i in payload.indices) sink.writeByte(payload[i].toInt() xor mask[i and 3].toInt())
                    sink.flush()
                }
                OP_PONG -> source.skip(length)
                OP_CLOSE -> throw IOException("Home Assistant closed the WebSocket")
                else -> throw ProtocolException("unexpected WebSocket opcode $opcode")
            }
        }
    }

    companion object {
        private const val OP_CONTINUATION = 0x0
        private const val OP_TEXT = 0x1
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA
        private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** Upgrade `GET [url]` (ws:// or wss://) to a WebSocket and return it, or throw. */
        fun open(client: OkHttpClient, url: String): HaStreamedSocket {
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
            val request = Request.Builder()
                .url(url)
                .header("Connection", "Upgrade")
                .header("Upgrade", "websocket")
                .header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", key)
                .build()
            val response = client.newCall(request).execute()
            try {
                if (response.code != 101) throw ProtocolException("WebSocket upgrade answered HTTP ${response.code}")
                val expected = (key + ACCEPT_GUID).encodeUtf8().sha1().base64()
                if (response.header("Sec-WebSocket-Accept") != expected) throw ProtocolException("WebSocket accept key mismatch")
                if (!response.header("Sec-WebSocket-Extensions").isNullOrBlank()) {
                    throw ProtocolException("Home Assistant negotiated a WebSocket extension that was not offered")
                }
                val socket = response.socket ?: throw ProtocolException("OkHttp did not hand over the upgraded stream")
                return HaStreamedSocket(response, socket.source.buffer(), socket.sink.buffer())
            } catch (failure: Throwable) {
                runCatching { response.close() }
                throw failure
            }
        }
    }
}
