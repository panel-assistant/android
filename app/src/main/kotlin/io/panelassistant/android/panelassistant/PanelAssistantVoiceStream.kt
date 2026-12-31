package io.panelassistant.android.panelassistant

import io.panelassistant.android.media.VoiceStreamEnd
import io.panelassistant.android.media.VoiceStreamPlayback
import io.panelassistant.android.media.streamIdOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Base64

/**
 * Panel Assistant's synchronised voice stream inside the session (`voice_stream_session`).
 *
 * The panel's Sendspin player ([PanelAssistantVoiceStreamPeer]) talks to Panel Assistant through this:
 * each message the player sends becomes a `panel_assistant/voice_stream_frame` command, taken by the
 * session loop with its next message id ([next]), and each `sendspin` event on the hello subscription goes
 * to the player in session order ([onFrame]). Panel Assistant names the `stream_id` of a streamed
 * announcement or reply. [play] admits that stream to the speaker and holds through wire end and local drain.
 * If the peer negotiated speaker readiness, PCM is sent only after this admission. An idle
 * stream fails even if both ends are missing. Native END allows a shorter grace for the wire end.
 * Cancelling [play] silences that stream and sends `panel_assistant/voice_stream_stop` if the server
 * has yet to end it. Frames still reach the player in order. A stream that plays to its own end is answered
 * with `panel_assistant/voice_stream_result` once the speaker is done, if Panel Assistant takes it.
 */
internal class PanelAssistantVoiceStream(
    private val player: PanelAssistantVoiceStreamPeer,
    private val requireAcceptance: Boolean = false,
    /** Whether a Broadcast is playing, and its optional speaker name. */
    private val onBroadcast: (Boolean, String?) -> Unit = { _, _ -> },
    private val log: (String) -> Unit = {},
) : VoiceStreamPlayback {
    /** Signalled whenever a command is waiting for the session loop. */
    val wake = Channel<Unit>(Channel.CONFLATED)

    private val lock = Any()
    private var token: String? = null
    private var grant: PanelAssistantVoiceStreamGrant? = null
    private var sender: Any? = null
    private var resetRequest: Long? = null
    private val outbound = ArrayDeque<JSONObject>()
    private val requests = HashSet<Long>()

    private data class Completion(val end: VoiceStreamEnd, val drain: suspend () -> Unit, val sender: Any?) {
        /** Its result was sent, or it was stopped here and has none. */
        var settled = false
    }

    private data class Playback(
        val end: CompletableDeferred<Completion>,
        val drain: suspend () -> Unit,
        val revokeOutput: () -> Unit,
        val sender: Any?,
        val accepted: Boolean,
        var speaker: Speaker?,
        val activity: Channel<Unit> = Channel(Channel.CONFLATED),
    )

    private enum class PlaybackSignal { WIRE_END, NATIVE_END, PROGRESS, POLL }

    /** Each stream an announcement waits on or Panel Assistant has ended, oldest first. */
    private val ends = LinkedHashMap<String, CompletableDeferred<Completion>>()
    private val playing = mutableMapOf<String, Playback>()
    // Retain recent senders across reconnect so queued requests cannot attach themselves to a new sender.
    private val accepted = LinkedHashMap<String, Accepted>()

    /** Only a Broadcast has a speaker. Its name may be absent. */
    private class Speaker(val name: String?)
    private class Accepted(val sender: Any, from: String?, val broadcast: Boolean) {
        var speaker = if (broadcast) Speaker(from) else null
    }

    /** The player's client id for the hello, or null when it cannot run on this panel. */
    fun clientId(): String? = player.clientId()

    // --- The session loop's side. Called only from that one coroutine. ---

    /** The session granted the stream: connect the player over it. */
    fun open(sessionToken: String, grant: PanelAssistantVoiceStreamGrant) {
        synchronized(lock) {
            token = sessionToken
            this.grant = grant
            outbound.clear()
            requests.clear()
            resetRequest = null
            connectPlayer()
        }
    }

    /** Called under lock: a sender belongs only to this player lifetime, including its close callback. */
    private fun connectPlayer() {
        val granted = grant ?: return
        val mine = Any().also { sender = it }
        player.open(granted, closed = { synchronized(lock) { if (sender === mine) reset() } }) { frame, text ->
            if (frame.size > MAX_FRAME_BYTES) return@open log("voice stream dropped an oversized frame (${frame.size} bytes)")
            synchronized(lock) {
                if (sender !== mine) return@open
                enqueue(JSONObject().put("type", COMMAND_FRAME).put("frame", Base64.getEncoder().encodeToString(frame)).put("text", text))
            }
        }
    }

    /** The ordered reset result separates old server frames from the replacement handshake. */
    private fun reset() {
        if (token == null || sender == null) return
        sender = null
        outbound.clear()
        resetRequest = null
        closePlayer()
        enqueue(JSONObject().put("type", COMMAND_RESET))
    }

    /** Called under lock. Waiters keep the speaker they own even when the connection ends. */
    private fun closePlayer() {
        val failed = VoiceStreamEnd(OUTCOME_FAILED, listenAfter = false)
        val pending = ends.mapNotNull { (streamId, end) ->
            if (end.isCompleted) null else end to Completion(failed, player.captureDrain(streamId), sender)
        }
        player.close()
        pending.forEach { (end, completion) -> end.complete(completion) }
    }

    /** The next command to send as message [id], or null when none is waiting. */
    fun next(id: Long): String? = synchronized(lock) {
        val session = token ?: return null
        val item = outbound.removeFirstOrNull() ?: return null
        requests += id
        if (item.optString("type") == COMMAND_RESET) resetRequest = id
        item.put("id", id).put("session", session).toString()
    }

    /** Consume [frame] when it belongs to the stream: a `sendspin` or `voice_stream_end` event, or a command's result. */
    fun onFrame(frame: JSONObject, helloId: Long): Boolean {
        val id = PanelAssistantTransportProtocol.messageId(frame) ?: return false
        when (frame.optString("type")) {
            "event" -> {
                if (id != helloId) return false
                val event = frame.optJSONObject("event") ?: return false
                when (event.optString("kind")) {
                    EVENT_SENDSPIN -> {
                        val bytes = (event.opt("frame") as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
                        val text = event.opt("text") as? Boolean
                        val rawStreamId = event.opt("stream_id").takeUnless { it == JSONObject.NULL }
                        val streamId = streamIdOf(rawStreamId)
                        if (bytes == null || text == null || !event.has("stream_id") || (rawStreamId != null && streamId == null)) {
                            log("voice stream ignored a malformed frame")
                            return true
                        }
                        synchronized(lock) {
                            if (sender == null) return true
                            // Retired streams still reach the player in order for Sendspin framing.
                            player.receive(bytes, text, streamId)
                            // Older peers do not distinguish committed audio from other Noise traffic.
                            if (streamId != null && !text && grant?.speakerReady != true) progress(streamId)
                        }
                    }
                    EVENT_CLOSED -> synchronized(lock) { reset() }
                    EVENT_STREAM_PROGRESS -> synchronized(lock) {
                        if (grant?.speakerReady == true) streamIdOf(event.opt("stream_id"))?.let(::progress)
                    }
                    EVENT_STREAM_END -> {
                        val streamId = streamIdOf(event.opt("stream_id"))
                        val outcome = (event.opt("outcome") as? String)?.takeIf { it in OUTCOMES }
                        if (streamId == null || outcome == null) {
                            log("voice stream ignored a malformed end")
                            return true
                        }
                        ended(streamId, VoiceStreamEnd(outcome, event.opt("listen_after") == true))
                    }
                    else -> return false
                }
                return true
            }
            "result" -> synchronized(lock) {
                if (!requests.remove(id)) return false
                if (id == resetRequest) {
                    resetRequest = null
                    if (frame.opt("success") == true) connectPlayer()
                }
                if (frame.opt("success") != true) {
                    log("voice stream command refused: ${frame.optJSONObject("error")?.optString("code").orEmpty().ifEmpty { "failed" }}")
                }
                return true
            }
            else -> return false
        }
    }

    /** The session ended: the player disconnects and every stream still held is over. */
    fun close() {
        synchronized(lock) {
            token = null
            grant = null
            sender = null
            resetRequest = null
            outbound.clear()
            requests.clear()
            closePlayer()
            ends.clear()
        }
    }

    /** Remember the sender that supplied an announcement before its playback can be queued. */
    fun accept(streamId: String, from: String? = null, broadcast: Boolean = false): Boolean = synchronized(lock) {
        val mine = sender ?: return false
        if (streamIdOf(streamId) == null) return false
        val previous = accepted.putIfAbsent(streamId, Accepted(mine, from, broadcast))
        if (accepted.size > MAX_RECENT) accepted.remove(accepted.keys.first())
        previous == null || previous.sender === mine
    }

    /** Called under lock. A retirement for an old sender must not affect the replacement session. */
    private fun canPlay(streamId: String): Boolean {
        val owner = accepted[streamId]?.sender
        return if (owner != null) owner === sender else !requireAcceptance && grant?.speakerReady != true
    }

    // --- The playback side. ---

    override fun isBroadcast(streamId: String): Boolean = synchronized(lock) { accepted[streamId]?.broadcast == true }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun play(streamId: String): VoiceStreamEnd {
        val context = currentCoroutineContext()
        val playback = synchronized(lock) {
            context.ensureActive()
            val end = ends[streamId]
            val completed = end?.takeIf { it.isCompleted }?.getCompleted()
            val mine = sender
            val accepted = canPlay(streamId)
            if (token == null || streamIdOf(streamId) == null || (completed == null && (mine == null || !accepted))) {
                return VoiceStreamEnd(OUTCOME_FAILED, listenAfter = false)
            }
            val waiting = end ?: CompletableDeferred<Completion>().also {
                ends[streamId] = it
                trim()
            }
            val drain = completed?.drain ?: player.captureDrain(streamId)
            val playable = accepted && (completed == null ||
                (completed.sender === mine && completed.end.outcome == OUTCOME_PLAYED))
            val revokeOutput = if (mine != null && playable) {
                player.permitOutput(streamId, isBroadcast(streamId))
            } else {
                {}
            }
            val owner = if (completed != null) completed.sender else mine
            // Taken once: a repeated command for a stream already played names nobody over silence.
            val speaker = this.accepted[streamId]?.let { taken -> taken.speaker.also { taken.speaker = null } }.takeIf { playable }
            Playback(waiting, drain, revokeOutput, owner, accepted, speaker).also {
                playing[streamId] = it
                if (speaker != null) showSpeaker()
                if (mine != null && completed == null && grant?.speakerReady == true) {
                    enqueue(JSONObject().put("type", COMMAND_READY).put("stream_id", streamId))
                }
            }
        }
        try {
            val completion = awaitWireEnd(streamId, playback)
            completion.drain()
            if (!playback.accepted) return VoiceStreamEnd(OUTCOME_FAILED, listenAfter = false)
            return synchronized(lock) { playbackOutcome(streamId, completion).also { report(streamId, completion, it) } }
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                if (sender === playback.sender && ends[streamId] === playback.end) retire(streamId)
                hideSpeaker(playback)
            }
            withContext(NonCancellable) { playback.drain() }
            throw cancelled
        } finally {
            synchronized(lock) {
                if (playing[streamId] === playback) playing.remove(streamId)
                hideSpeaker(playback)
            }
            playback.revokeOutput()
        }
    }

    /** Called under lock, so the newest playback's name is the last one told. */
    private fun showSpeaker() {
        val speaker = playing.values.lastOrNull { it.speaker != null }?.speaker
        onBroadcast(speaker != null, speaker?.name)
    }

    /** Called under lock when [playback] is over, or silenced and only waiting for the speaker. */
    private fun hideSpeaker(playback: Playback) {
        if (playback.speaker == null) return
        playback.speaker = null
        showSpeaker()
    }

    /** Called under lock. Say once what became of a stream this session carried to its end: [local] is this panel's verdict. */
    private fun report(streamId: String, completion: Completion, local: VoiceStreamEnd) {
        if (grant?.playbackReceipt != true || completion.settled || completion.end.outcome != OUTCOME_PLAYED ||
            sender == null || sender !== completion.sender
        ) return
        completion.settled = true
        val outcome = if (local.outcome == OUTCOME_PLAYED && player.outputSilent(streamId)) OUTCOME_SILENT else local.outcome
        enqueue(JSONObject().put("type", COMMAND_RESULT).put("stream_id", streamId).put("outcome", outcome))
    }

    private suspend fun awaitWireEnd(streamId: String, playback: Playback): Completion {
        var signal: PlaybackSignal?
        do {
            signal = withTimeoutOrNull(STREAM_IDLE_MS) { nextPlaybackSignal(streamId, playback) }
        } while (signal == PlaybackSignal.PROGRESS)

        if (signal == PlaybackSignal.WIRE_END) return playback.end.await()
        if (signal == PlaybackSignal.NATIVE_END) {
            withTimeoutOrNull(WIRE_END_GRACE_MS) { playback.end.await() }?.let { return it }
        }

        synchronized(lock) {
            if (!playback.end.isCompleted) {
                if (sender === playback.sender && ends[streamId] === playback.end) {
                    removeQueuedReady(streamId)
                    player.retire(streamId)
                    enqueue(JSONObject().put("type", COMMAND_STOP).put("stream_id", streamId))
                }
                val failed = VoiceStreamEnd(OUTCOME_FAILED, listenAfter = false)
                playback.end.complete(Completion(failed, playback.drain, playback.sender))
                trim()
            }
        }
        return playback.end.await()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun nextPlaybackSignal(streamId: String, playback: Playback): PlaybackSignal {
        while (true) {
            val signal = select {
                playback.end.onAwait { PlaybackSignal.WIRE_END }
                playback.activity.onReceive { PlaybackSignal.PROGRESS }
                onTimeout(NATIVE_END_POLL_MS) { PlaybackSignal.POLL }
            }
            if (signal == PlaybackSignal.WIRE_END) return signal
            if (synchronized(lock) { sender !== playback.sender || player.nativeEnded(streamId) }) {
                return PlaybackSignal.NATIVE_END
            }
            if (signal == PlaybackSignal.PROGRESS) return signal
        }
    }

    /** Only the current native sender can advance a stream's idle deadline. Called under lock. */
    private fun progress(streamId: String) {
        playing[streamId]?.takeIf { it.sender === sender }?.activity?.trySend(Unit)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun ended(streamId: String): VoiceStreamEnd? = synchronized(lock) {
        ends[streamId]?.takeIf { it.isCompleted }?.getCompleted()?.let { playbackOutcome(streamId, it) }
    }

    private fun playbackOutcome(streamId: String, completion: Completion): VoiceStreamEnd {
        if (completion.end.outcome == OUTCOME_PLAYED &&
            (sender == null || sender !== completion.sender || player.outputDeclined(streamId))
        ) return VoiceStreamEnd(OUTCOME_FAILED, listenAfter = false)
        return completion.end
    }

    private fun ended(streamId: String, end: VoiceStreamEnd) {
        synchronized(lock) {
            val waiting = ends.getOrPut(streamId) { CompletableDeferred() }
            if (waiting.isCompleted) return
            removeQueuedReady(streamId)
            if (end.outcome != OUTCOME_PLAYED) player.retire(streamId)
            waiting.complete(Completion(end, player.captureDrain(streamId), sender))
            trim()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun retire(streamId: String) {
        synchronized(lock) {
            if (streamIdOf(streamId) == null || sender == null) return
            if (!canPlay(streamId) && playing[streamId]?.sender !== sender) return
            removeQueuedReady(streamId)
            // The server result can arrive before the local native queue and speaker have drained.
            player.retire(streamId)
            if (token == null) return
            val end = ends.getOrPut(streamId) { CompletableDeferred() }
            if (end.isCompleted) {
                end.getCompleted().settled = true
                return
            }
            enqueue(JSONObject().put("type", COMMAND_STOP).put("stream_id", streamId))
            end.complete(Completion(RETIRED, player.captureDrain(streamId), sender))
            trim()
        }
    }

    override suspend fun awaitRetiredOutput() = player.awaitRetiredOutput()

    /** A retired stream may still have a readiness command that the session loop has yet to take. */
    private fun removeQueuedReady(streamId: String) {
        outbound.removeAll { it.optString("type") == COMMAND_READY && it.optString("stream_id") == streamId }
    }

    private fun enqueue(command: JSONObject) {
        synchronized(lock) {
            if (token == null) return
            outbound.addLast(command)
        }
        wake.trySend(Unit)
    }

    /** Forget the oldest ended streams beyond [MAX_RECENT]; a stream still awaited is kept. */
    private fun trim() {
        val iterator = ends.entries.iterator()
        while (ends.size > MAX_RECENT && iterator.hasNext()) {
            if (iterator.next().value.isCompleted) iterator.remove()
        }
    }

    companion object {
        const val COMMAND_FRAME = "panel_assistant/voice_stream_frame"
        const val COMMAND_RESET = "panel_assistant/voice_stream_reset"
        const val EVENT_CLOSED = "sendspin_closed"
        const val COMMAND_STOP = "panel_assistant/voice_stream_stop"
        const val COMMAND_READY = "panel_assistant/voice_stream_ready"
        const val COMMAND_RESULT = "panel_assistant/voice_stream_result"
        const val EVENT_SENDSPIN = "sendspin"
        const val EVENT_STREAM_END = "voice_stream_end"
        const val EVENT_STREAM_PROGRESS = "voice_stream_progress"
        const val OUTCOME_FAILED = "failed"
        private val RETIRED = VoiceStreamEnd("preempted", listenAfter = false)
        private const val OUTCOME_PLAYED = "played"
        private const val OUTCOME_SILENT = "silent"
        private val OUTCOMES = setOf(OUTCOME_PLAYED, "preempted", OUTCOME_FAILED)
        private const val MAX_RECENT = 16
        private const val NATIVE_END_POLL_MS = 100L
        private const val STREAM_IDLE_MS = 10_000L
        // Panel Assistant can spend up to two seconds awaiting its player-role drain before it sends the receipt.
        private const val WIRE_END_GRACE_MS = 3_000L

        /** The largest Noise transport message (65 535 bytes), so the largest Sendspin message. */
        const val MAX_FRAME_BYTES = 65_535
    }
}
