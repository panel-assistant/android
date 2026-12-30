package io.panelassistant.android.assist

import android.os.SystemClock
import android.view.MotionEvent
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.camera.MuLaw
import io.panelassistant.android.camera.TalkBack
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * A hands-free conversation with one camera entity in Home Assistant: this panel's microphone goes to it and, where
 * the caller of [start] asks to hear, its sound comes out of this panel's speaker. It knows nothing of doorbells,
 * cards or calls.
 *
 * A hidden [Page] of the app's own carries the sound over WebRTC, straight to and from go2rtc; the app exchanges the
 * few messages that set it up over a Home Assistant connection of its own.
 *
 * **Invariant.** The microphone opens only from a person's touch of the dashboard a moment ago, one touch one
 * opening, and nothing it hears leaves the app before the camera has answered. [close] releases everything [start]
 * took, once: hung up, the page or the screen gone, muted, the other end gone, or [LIMIT_MS].
 *
 * Called from the dashboard's main thread, the settings and its own work alike, so every entry is synchronized.
 */
internal class SoundLink(
    private val scope: CoroutineScope,
    private val microphone: PressedMicrophone,
    private val openPage: ((ShortArray) -> Unit) -> Page,
    /** A signed-in Home Assistant connection for this conversation alone, or null when there is none to be had. */
    private val connect: suspend () -> AssistSocket?,
    private val speaker: TalkBack,
    /** This panel's own address, which the page hides because it never asks for a microphone. */
    private val address: () -> String?,
    /** This panel's WebView can carry the sound. */
    private val carries: () -> Boolean,
    /** A tap of the app's own is under way, which no person made. */
    private val appTapping: () -> Boolean,
    private val log: (String) -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** The hidden page: messages both ways, and the microphone's 16 kHz samples in. */
    interface Page {
        /** Ends when the page does. */
        val messages: ReceiveChannel<JSONObject>
        fun tell(message: JSONObject)
        fun sound(samples: ShortArray)
        fun close()
    }

    /** Why a conversation ended or never began, with the word Home Assistant's frontend has for it. */
    enum class End(val code: String) {
        HUNG_UP("interrupted"),
        /** Its page, its button or the lit screen has gone, or another conversation took its place. */
        LEFT("interrupted"),
        LIMIT("interrupted"),
        NO_TOUCH("microphone_denied"),
        MUTED("microphone_denied"),
        BUSY("microphone_denied"),
        NO_SERVER("server_unavailable"),
        REFUSED("signaling_failed"),
        LOST("connection_failed"),
        TIMEOUT("timeout"),
        UNAVAILABLE("unknown"),
    }

    interface Listener {
        fun connected(id: String)
        /** Once for every [start], also one that was refused. */
        fun ended(id: String, end: End)
    }

    private inner class Talk(val entity: String, val hear: Boolean, val listener: Listener) : PcmConsumer {
        val id: String = UUID.randomUUID().toString()
        var held: PressedMicrophone.Held? = null
        var run: Job? = null
        /** The page, once the camera has answered and the sound may go. */
        @Volatile var open: Page? = null

        override fun onFrame(frame: PcmFrame) {
            open?.sound(frame.samples)
        }

        /** 20 ms of the other end. */
        fun heard(samples: ShortArray) {
            if (!hear || open == null) return
            speaker.play(ByteArray(samples.size / 2) { MuLaw.encode(((samples[it * 2] + samples[it * 2 + 1]) / 2).toShort()) })
        }
    }

    private var talk: Talk? = null
    private var touchedMs: Long? = null

    /** Whether this panel can hold a conversation at all; a mute is told when somebody presses. */
    fun offered(): Boolean = microphone.ready() && carries()

    /** Every touch of the dashboard's window, before the page hears it. */
    @Synchronized
    fun touched(action: Int) {
        if (action == MotionEvent.ACTION_DOWN) touchedMs = if (appTapping()) null else SystemClock.uptimeMillis()
        // The page's click follows the finger's lifting, however long it rested.
        else if (touchedMs != null) touchedMs = SystemClock.uptimeMillis()
    }

    /** Talk was pressed on the page. Another conversation makes way. */
    @Synchronized
    fun start(entity: String, hear: Boolean, listener: Listener): String {
        val opening = Talk(entity, hear, listener)
        val touched = touchedMs
        touchedMs = null
        val refusal = when {
            touched == null || SystemClock.uptimeMillis() - touched > TOUCH_MS || appTapping() -> End.NO_TOUCH
            !carries() -> End.UNAVAILABLE
            else -> {
                close(End.LEFT)
                when (val opened = microphone.open(opening)) {
                    is PressedMicrophone.Held -> null.also { opening.held = opened }
                    is PressedMicrophone.Refused -> when (opened.why) {
                        PressedMicrophone.Refusal.MUTED -> End.MUTED
                        PressedMicrophone.Refusal.BUSY -> End.BUSY
                        PressedMicrophone.Refusal.UNAVAILABLE -> End.UNAVAILABLE
                    }
                }
            }
        }
        if (refusal != null) {
            listener.ended(opening.id, refusal)
            return opening.id
        }
        talk = opening
        opening.run = scope.launch(dispatcher) { close(converse(opening), opening.id) }
        return opening.id
    }

    /** The dashboard, or the page on it, is no longer what the person sees: nothing touched there opens anything later. */
    @Synchronized
    fun left() {
        touchedMs = null
        close(End.LEFT)
    }

    /** End the conversation, or only the one called [id]. */
    @Synchronized
    fun close(end: End, id: String? = null) {
        val ended = talk ?: return
        if (id != null && id != ended.id) return
        talk = null
        ended.open = null
        ended.held?.close()
        ended.run?.cancel()
        if (ended.hear) speaker.stop()
        log("conversation ended: $end")
        ended.listener.ended(ended.id, end)
    }

    @Synchronized
    private fun connected(opened: Talk, page: Page) {
        if (talk !== opened || opened.open != null) return
        opened.open = page
        opened.listener.connected(opened.id)
    }

    private suspend fun converse(talk: Talk): End {
        var page: Page? = null
        var socket: AssistSocket? = null
        return try {
            // The page loads while the connection is made.
            val opened = openPage(talk::heard).also { page = it }
            withTimeoutOrNull(CONNECT_MS) {
                socket = connect()
                true
            } ?: return End.TIMEOUT
            exchange(talk, opened, socket ?: return End.NO_SERVER)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("conversation failed: ${error.javaClass.simpleName}: ${error.message}")
            if (socket == null) End.NO_SERVER else if (talk.open == null) End.UNAVAILABLE else End.LOST
        } finally {
            page?.close()
            withContext(NonCancellable) { runCatching { socket?.close() } }
        }
    }

    /** Set it up and see it through; returns why it is over. */
    private suspend fun exchange(talk: Talk, page: Page, socket: AssistSocket): End = coroutineScope {
        val over = CompletableDeferred<End>()
        val connected = CompletableDeferred<Unit>()
        val session = CompletableDeferred<String>()
        val sending = Mutex()
        var nextId = OFFER_ID
        // Home Assistant takes only rising numbers.
        suspend fun send(type: String, fill: JSONObject.() -> Unit = {}) = sending.withLock {
            socket.sendText(JSONObject().put("id", nextId++).put("type", type).apply(fill).toString())
        }
        launch {
            connected.await()
            while (true) {
                delay(PING_MS)
                send("ping")
            }
        }
        launch {
            while (true) {
                val message = JSONObject(socket.receiveText() ?: break)
                if (message.optInt("id") != OFFER_ID) continue
                if (message.optString("type") == "result" && !message.optBoolean("success")) over.complete(End.REFUSED)
                val event = message.optJSONObject("event") ?: continue
                when (event.optString("type")) {
                    "session" -> session.complete(event.getString("session_id"))
                    "answer" -> page.tell(JSONObject().put("type", "answer").put("sdp", event.getString("answer")))
                    "candidate" -> page.tell(JSONObject().put("type", "candidate").put("candidate", event.getJSONObject("candidate")))
                    "error" -> {
                        log("Home Assistant refused the conversation: ${event.optString("code")}: ${event.optString("message")}")
                        over.complete(End.REFUSED)
                    }
                }
            }
            over.complete(End.LOST)
        }
        launch {
            var dropped: Job? = null
            for (message in page.messages) when (message.optString("type")) {
                "ready" -> page.tell(JSONObject().put("type", "open").put("hear", talk.hear))
                "offer" -> send("camera/webrtc/offer") { put("entity_id", talk.entity).put("offer", message.getString("sdp")) }
                "candidate" -> {
                    val candidate = message.getJSONObject("candidate")
                    address()?.let { candidate.put("candidate", candidate.getString("candidate").replace(HIDDEN, it)) }
                    val id = session.await()
                    send("camera/webrtc/candidate") { put("entity_id", talk.entity).put("session_id", id).put("candidate", candidate) }
                }
                "state" -> {
                    dropped?.cancel()
                    when (message.optString("state")) {
                        "connected" -> { connected(talk, page); connected.complete(Unit) }
                        "disconnected" -> dropped = launch { delay(DROPPED_MS); over.complete(End.LOST) }
                        "failed", "closed" -> over.complete(End.LOST)
                    }
                }
                "failed" -> {
                    log("the sound page failed: ${message.optString("reason")}")
                    over.complete(End.UNAVAILABLE)
                }
            }
            over.complete(End.LOST)
        }
        val end = withTimeoutOrNull(CONNECT_MS) {
            select<End?> { over.onAwait { it }; connected.onAwait { null } } ?: Unit
        }
        val why = when (end) {
            null -> End.TIMEOUT
            is End -> end
            else -> withTimeoutOrNull(LIMIT_MS) { over.await() } ?: End.LIMIT
        }
        coroutineContext.cancelChildren()
        why
    }

    companion object {
        // What a camera card is told. Every value is a word of this app's own, so none needs escaping.
        fun state(offered: Boolean) = """{"type":"talkState","offered":$offered}"""
        const val CONNECTED = """{"type":"talkConnected"}"""
        fun ended(end: End) = """{"type":"talkEnded","reason":"${end.name.lowercase()}"}"""

        /** The running service's, for the dashboard; null while there is none. */
        @Volatile
        var current: SoundLink? = null

        /** A slow panel's page can take this long to hear the click that follows a touch. */
        const val TOUCH_MS = 3_000L

        /** The frontend's own patience is 25 s; the Home Assistant connection and the camera's answer share it. */
        const val CONNECT_MS = 12_000L

        /** A drop on the network that mends itself is not the end. */
        const val DROPPED_MS = 5_000L

        /** The longest one press can keep the microphone open. */
        const val LIMIT_MS = 10 * 60_000L

        private const val OFFER_ID = 1

        /**
         * How often the otherwise quiet connection says something, as the app's other ones to Home Assistant do. One of
         * the first conversations on a panel lost its connection 30 s after the last word on it (2026-12-30); the cause
         * was not found, and one without this lasted three minutes, so this is a precaution and not a proven cure.
         */
        private const val PING_MS = 10_000L
        private val HIDDEN = Regex("[0-9a-f-]{36}\\.local")
    }
}
