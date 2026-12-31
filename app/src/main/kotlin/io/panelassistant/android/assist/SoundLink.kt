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
 * the caller of [start] asks to hear, its sound comes out of this panel's speaker. It knows nothing of doorbells
 * or cards.
 *
 * A call between panels is the same conversation, with the camera entity the other panel serves its sound as. The
 * panel that calls keeps its press ([dial]) until somebody answers ([reach]). The one that answers ([answer]) opens no
 * link at all: its microphone goes to [ownSound], which the caller listens to, and the caller's voice arrives there.
 *
 * A hidden [Page] of the app's own carries the sound over WebRTC, straight to and from go2rtc; the app exchanges the
 * few messages that set it up over a Home Assistant connection of its own.
 *
 * **Invariant.** The microphone opens only from a person's touch of the dashboard a moment ago, one touch one
 * opening, and nothing it hears leaves the app before the camera has answered. [close] releases everything [start]
 * took, once: hung up, the page or the screen gone, muted, the other end gone, or its limit.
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
    /** What this panel's own camera entity without a picture sends: where the microphone goes for a call answered here. */
    private val ownSound: PcmConsumer,
    /** This panel's own address, which the page hides because it never asks for a microphone. */
    private val address: () -> String?,
    /** This panel's WebView can carry the sound. */
    private val carries: () -> Boolean,
    /** A tap of the app's own is under way, which no person made. */
    private val appTapping: () -> Boolean,
    /** Cuts off a ringing timer or a speaking assistant, which lets go of the microphone a moment later. */
    private val silence: () -> Unit = {},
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

    private inner class Talk(val hear: Boolean, val limitMs: Long, val listener: Listener) : PcmConsumer {
        val id: String = UUID.randomUUID().toString()
        /** It has the press of a call that nobody has answered yet. */
        var dialled = false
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
        val opening = Talk(hear, LIMIT_MS, listener)
        begin(opening, if (carries()) null else End.UNAVAILABLE) { open(opening, opening) } ?: return opening.id
        opening.run = scope.launch(dispatcher) { close(converse(opening, entity), opening.id) }
        return opening.id
    }

    /**
     * Call was pressed on the page. The press is kept for the one time the microphone opens, when somebody answers;
     * until then it stays closed. False when this panel could not call now.
     */
    @Synchronized
    fun dial(listener: Listener): Boolean {
        val opening = Talk(hear = true, CALL_LIMIT_MS, listener)
        begin(opening, if (carries()) microphone.refusal()?.let(::end) else End.UNAVAILABLE) { null } ?: return false
        opening.dialled = true
        opening.run = scope.launch(dispatcher) {
            delay(RING_MS)
            close(End.TIMEOUT, opening.id)
        }
        return true
    }

    /** The call that was dialled here is answered, at [entity]. */
    @Synchronized
    fun reach(entity: String) {
        val call = talk?.takeIf { it.dialled } ?: return
        call.dialled = false
        call.run?.cancel()
        val refused = open(call, call)
        if (refused != null && refused != End.BUSY) return close(refused, call.id)
        call.run = scope.launch(dispatcher) {
            close((if (refused == null) null else openSilenced(call, call)) ?: converse(call, entity), call.id)
        }
    }

    /** Answer was pressed on the page: the caller hears this room until either hangs up. */
    @Synchronized
    fun answer(listener: Listener) {
        val opening = Talk(hear = false, CALL_LIMIT_MS, listener)
        var refused: End? = null
        begin(opening, null) {
            refused = open(opening, ownSound)
            refused.takeIf { it != End.BUSY }
        } ?: return
        val busy = refused != null
        opening.run = scope.launch(dispatcher) {
            if (busy) {
                openSilenced(opening, ownSound)?.let { return@launch close(it, opening.id) }
                listener.connected(opening.id)
            }
            delay(CALL_LIMIT_MS)
            close(End.LIMIT, opening.id)
        }
        if (!busy) listener.connected(opening.id)
    }

    /** Open it for [call], for which whatever the panel is saying makes way; returns why it could not. */
    private suspend fun openSilenced(call: Talk, consumer: PcmConsumer): End? {
        silence()
        repeat(SILENCE_TRIES) {
            delay(SILENCE_MS)
            val refused = synchronized(this) {
                if (talk !== call) throw CancellationException()
                open(call, consumer)
            }
            if (refused != End.BUSY) return refused
        }
        return End.BUSY
    }

    /** Spend the touch and make [opening] the conversation, or tell its listener why not and return null. */
    private fun begin(opening: Talk, refusal: End?, take: () -> End?): Talk? {
        val touched = touchedMs
        touchedMs = null
        val refused = if (touched == null || SystemClock.uptimeMillis() - touched > TOUCH_MS || appTapping()) End.NO_TOUCH
        else refusal ?: run {
            close(End.LEFT)
            take()
        }
        if (refused != null) {
            opening.listener.ended(opening.id, refused)
            return null
        }
        return opening.also { talk = it }
    }

    private fun open(talk: Talk, consumer: PcmConsumer): End? = when (val opened = microphone.open(consumer)) {
        is PressedMicrophone.Held -> null.also { talk.held = opened }
        is PressedMicrophone.Refused -> end(opened.why)
    }

    private fun end(why: PressedMicrophone.Refusal) = when (why) {
        PressedMicrophone.Refusal.MUTED -> End.MUTED
        PressedMicrophone.Refusal.BUSY -> End.BUSY
        PressedMicrophone.Refusal.UNAVAILABLE -> End.UNAVAILABLE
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

    private suspend fun converse(talk: Talk, entity: String): End {
        var page: Page? = null
        var socket: AssistSocket? = null
        return try {
            // The page loads while the connection is made.
            val opened = openPage(talk::heard).also { page = it }
            withTimeoutOrNull(CONNECT_MS) {
                socket = connect()
                true
            } ?: return End.TIMEOUT
            exchange(talk, entity, opened, socket ?: return End.NO_SERVER)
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
    private suspend fun exchange(talk: Talk, entity: String, page: Page, socket: AssistSocket): End = coroutineScope {
        val over = CompletableDeferred<End>()
        val connected = CompletableDeferred<Unit>()
        // Home Assistant names the session before it keeps it, and drops a candidate that comes in between: the
        // answer says that it is kept.
        var named = ""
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
                    "session" -> named = event.getString("session_id")
                    "answer" -> {
                        session.complete(named)
                        page.tell(JSONObject().put("type", "answer").put("sdp", event.getString("answer")))
                    }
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
                "offer" -> send("camera/webrtc/offer") { put("entity_id", entity).put("offer", message.getString("sdp")) }
                "candidate" -> {
                    val candidate = message.getJSONObject("candidate")
                    address()?.let { candidate.put("candidate", candidate.getString("candidate").replace(HIDDEN, it)) }
                    val id = session.await()
                    send("camera/webrtc/candidate") { put("entity_id", entity).put("session_id", id).put("candidate", candidate) }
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
            else -> withTimeoutOrNull(talk.limitMs) { over.await() } ?: End.LIMIT
        }
        coroutineContext.cancelChildren()
        why
    }

    companion object {
        // What a camera card is told. Every value is a word of this app's own, so none needs escaping.
        fun state(offered: Boolean) = """{"type":"talkState","offered":$offered}"""
        const val CONNECTED = """{"type":"talkConnected"}"""
        fun ended(end: End) = """{"type":"talkEnded","reason":"${end.name.lowercase()}"}"""

        // The same for the Broadcast card's Call button.
        const val CALL_READY = """{"type":"callStart","ok":true}"""
        const val CALL_CONNECTED = """{"type":"callConnected"}"""
        fun callEnded(end: End) = """{"type":"callEnded","reason":"${end.name.lowercase()}"}"""

        /** The running service's, for the dashboard; null while there is none. */
        @Volatile
        var current: SoundLink? = null

        /** A slow panel's page can take this long to hear the click that follows a touch. */
        const val TOUCH_MS = 3_000L

        /** The frontend's own patience is 25 s; the Home Assistant connection and the camera's answer share it. */
        const val CONNECT_MS = 12_000L

        /** A drop on the network that mends itself is not the end. */
        const val DROPPED_MS = 5_000L

        /** The longest one press can keep the microphone open, in a conversation with a camera. */
        const val LIMIT_MS = 10 * 60_000L

        /** In a call, which lasts until somebody hangs up. Panel Assistant ends one that everybody forgot after an hour. */
        const val CALL_LIMIT_MS = 61 * 60_000L

        /** Panel Assistant rings for 30 s; a press on Call is not kept much longer. */
        const val RING_MS = 40_000L

        private const val OFFER_ID = 1
        // A sound that was cut off lets go within a few of these; a microphone check does not.
        private const val SILENCE_TRIES = 20
        private const val SILENCE_MS = 50L

        /**
         * How often the otherwise quiet connection says something, as the app's other ones to Home Assistant do. One of
         * the first conversations on a panel lost its connection 30 s after the last word on it (2026-12-30); the cause
         * was not found, and one without this lasted three minutes, so this is a precaution and not a proven cure.
         */
        private const val PING_MS = 10_000L
        private val HIDDEN = Regex("[0-9a-f-]{36}\\.local")
    }
}
