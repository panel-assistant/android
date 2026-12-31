package io.panelassistant.android.assist

import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStream
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamPeer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

/**
 * Whole conversations with the real Panel Assistant, replayed to the real voice coordinator. `voice_message_orders.json`
 * is recorded by the integration's `test_voice_message_orders.py`, which holds the same bytes: everything Home Assistant
 * told a played panel, in the order it arrived, and everything that panel sent. Here the app must send the same in the same
 * order, so the played panel of that repository's tests behaves as this app does. How long it takes is not compared.
 * When it changes there: copy it here and update [SHA256].
 */
class VoiceMessageOrdersTest {
    @Test fun `the app answers each recorded conversation as the played panel did`() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/panel-assistant-contract/voice_message_orders.json")).use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("voice_message_orders.json changed: copy it to the other repository and update both pins", SHA256, digest)
        val orders = JSONObject(String(bytes, Charsets.UTF_8))
        val differing = orders.keys().asSequence().mapNotNull { name ->
            runCatching { Panel().replay(orders.getJSONArray(name)) }.exceptionOrNull()?.let { "$name: $it" }
        }.toList()
        assertEquals("", differing.joinToString("\n"))
    }

    /** One panel, in one recorded conversation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private class Panel : VoicePanelRig() {
        private var nowNs = 0L
        override fun nowNs() = nowNs
        private var connected = false
        private var nextId = 2L
        private var runId = 0L
        /** What it sent and the recording has yet to name. */
        private val sent = mutableListOf<JSONObject>()
        /** The clips it fetched itself, each playing until the recording says that it was over. */
        private val fetched = mutableListOf<CompletableDeferred<Unit>>()

        override val player = object : PanelAssistantVoiceStreamPeer {
            override fun clientId() = "C".repeat(43)
            override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) = Unit
            override fun receive(frame: ByteArray, text: Boolean) = Unit
            override fun mute() = Unit
            override fun unmute() = Unit
            override fun close() = Unit
        }

        override fun sound(url: String?) = object : AudioPlaybackRun {
            private val over = CompletableDeferred<Unit>().also { fetched += it }
            override suspend fun execute() = over.await()
            override fun cancel() { over.cancel() }
        }

        init {
            build()
            connect()
            coordinator.start()
            settle()
            hear(110)
        }

        private fun connect() {
            connected = true
            openSession()
            stream.open("session", PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32), speakerReady = true, playbackReceipt = true))
            settle()
        }

        private fun hear(frames: Int, says: String? = null) {
            saying = says
            repeat(frames) {
                mic.pushFrame(AUDIBLE, timestampNs = nowNs)
                nowNs += 10_000_000L
            }
            saying = null
            settle()
        }

        /** Runs everything that is due, and takes what the panel sends as its session does. */
        private fun settle() {
            while (true) {
                clock.runCurrent()
                if (!connected) return
                val id = nextId
                val request = JSONObject(voice.next(id) ?: stream.next(id) ?: return)
                nextId++
                when (request.getString("type")) {
                    PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION -> Unit
                    // Its result is an entry of its own.
                    PanelAssistantVoice.COMMAND_VOICE_RUN -> { runId = id; sent += request; continue }
                    else -> sent += request
                }
                receive(JSONObject().put("id", id).put("type", "result").put("success", true))
            }
        }

        fun replay(messages: JSONArray) {
            val entries = List(messages.length()) { messages.getJSONObject(it) }
            var next = 0
            while (next < entries.size) {
                val answers = entries.drop(next).takeWhile { it.getString("from") == "panel" }
                if (answers.isEmpty()) {
                    val entry = entries[next++]
                    val early = sent.filterNot(::ready)
                    check(early.isEmpty()) { "sent $early before $entry" }
                    happens(entry)
                    // What takes a sound's place comes in the same breath as its end.
                    if (entry.optString("outcome") != "preempted" || entries.getOrNull(next)?.getString("from") != "home") settle()
                    continue
                }
                next += answers.size
                while (sent.size < answers.size) fetched.removeFirstOrNull()?.complete(Unit)?.also { settle() } ?: break
                val named = answers.map(::recorded)
                val said = sent.filterNot { ready(it) && said(it) !in named }
                assertEquals("before entry $next", named, said.map(::said))
                sent.removeAll(said)
            }
            check(sent.isEmpty()) { "sent $sent after the end" }
            failure?.let { throw it }
            check(!coordinator.running && coordinator.listening) { "still ${state.current()}" }
        }

        private fun happens(entry: JSONObject) {
            val fields = JSONObject(entry.toString()).apply { remove("from"); remove("on"); remove("does") }
            when {
                entry.has("does") -> owner(entry.getString("does"))
                entry.has("started") -> receive(
                    JSONObject().put("id", runId).put("type", "result").put("success", entry.getBoolean("started"))
                        .put("result", JSONObject().put("handler_id", 5)),
                )
                entry.getString("kind") == "broadcast" -> {
                    val id = entry.getString("stream_id")
                    check(stream.accept(id, broadcast = true) && coordinator.announceStreamedMedia("https://ha.example/unused", id))
                }
                entry.getString("on") == "session" -> receive(JSONObject().put("id", HELLO).put("type", "event").put("event", fields))
                else -> {
                    val taken = voice.onFrame(JSONObject().put("id", runId).put("type", "event").put("event", fields), HELLO)
                    // Home Assistant also ends a turn that the panel has just left.
                    check(taken || entry.getString("kind") == "end") { "nobody took $entry" }
                }
            }
        }

        private fun owner(does: String) = when (does) {
            "wake word" -> hear(5, word)
            "stop word" -> { hear(1); nowNs += 2_000_000_000L; hear(6, "stop") }
            "tap" -> coordinator.endTurn()()
            "connection lost" -> { connected = false; closeSession() }
            "connected again" -> connect()
            else -> error("nobody here can do: $does")
        }

        /** A speaker is ready at once here, and on a panel in a moment. */
        private fun ready(request: JSONObject) = request.getString("type") == PanelAssistantVoiceStream.COMMAND_READY

        private fun recorded(entry: JSONObject) = fields(entry) - "from"

        /** Without what only its session knows. */
        private fun said(request: JSONObject) =
            fields(request) - setOf("id", "session", "subscription") + ("type" to request.getString("type").removePrefix("panel_assistant/"))

        private fun fields(message: JSONObject) = message.keys().asSequence().associateWith { message.get(it) }
    }

    private companion object {
        const val SHA256 = "c3ae78b80c635618acde57cc5c46feef1074e1dd7564ce48acadb4f2c2c2fac4"
    }
}
