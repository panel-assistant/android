package io.panelassistant.android.panelassistant

import io.panelassistant.android.assist.VoiceSettings
import io.panelassistant.android.assist.VoiceTimers
import io.panelassistant.android.assist.wakeword.MicroWakeWordModelConfig
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.media.streamedId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** One wake word the panel can listen for, as Home Assistant's selector shows it. */
internal data class PanelAssistantWakeWord(
    val id: String,
    val phrase: String,
    val languages: List<String>,
    /** The model's SHA-256 for an imported wake word, so Panel Assistant sees which copy is held; null for a bundled one. */
    val sha256: String? = null,
)

/** What the panel hears and which pipeline each wake word runs; its own settings are the one store. */
internal data class PanelAssistantVoiceConfiguration(
    val enabled: Boolean,
    val wakeWords: List<PanelAssistantWakeWord>,
    val active: List<String>,
    /** Wake word id to pipeline id; absent or blank is Home Assistant's preferred pipeline. */
    val pipelines: Map<String, String>,
    /** What the panel has and what its own capture check found, so Home Assistant can say why voice is quiet. */
    val microphone: MicrophoneStatus = MicrophoneStatus(MicrophonePresence.PROVEN),
    /** Whether [active] and [pipelines] are Panel Assistant's central voice settings rather than the panel's own. */
    val central: Boolean = false,
    /** Central wake words this panel holds no model for yet, in the record's order. */
    val missing: List<String> = emptyList(),
) {
    companion object {
        /**
         * What the panel reports from its settings and model catalogue: Panel Assistant's central wake words and
         * pipelines while it sets them ([io.panelassistant.android.assist.EffectiveVoice]), else the panel's own.
         */
        fun of(
            config: io.panelassistant.android.Config,
            microphone: MicrophoneStatus,
            catalog: io.panelassistant.android.assist.wakeword.WakeWordCatalog,
        ): PanelAssistantVoiceConfiguration? {
            val effective = io.panelassistant.android.assist.EffectiveVoice.of(config)
            return of(
                microphone,
                VoiceSettings.parse(config.voiceEnabled, effective.wakeWords, effective.pipelines),
                catalog.available(),
                catalog::importedSha256,
                central = effective.central != null,
            )
        }

        /** The configuration a panel offers, or null when it has no microphone to be a satellite with. */
        fun of(
            microphone: MicrophoneStatus,
            settings: VoiceSettings,
            models: List<MicroWakeWordModelConfig>,
            importedSha256: (String) -> String? = { null },
            /** [settings] carries Panel Assistant's central voice settings. */
            central: Boolean = false,
        ): PanelAssistantVoiceConfiguration? {
            if (!microphone.presence.offered) return null
            val ids = models.map { it.id }.toSet()
            return PanelAssistantVoiceConfiguration(
                enabled = settings.enabled,
                wakeWords = models.map { PanelAssistantWakeWord(it.id, it.wakeWord, it.trainedLanguages, importedSha256(it.id)) },
                active = settings.wakeWords.filter { it in ids },
                pipelines = settings.pipelines.filterKeys { it in ids },
                microphone = microphone,
                central = central,
                missing = if (central) settings.wakeWords.filter { it !in ids } else emptyList(),
            )
        }
    }
}

/** How well the panel heard a wake word: dB over its own noise floor, and the detector's score. */
internal data class WakeClaim(val level: Float, val score: Float)

/** Home Assistant asked the panel to play something, and perhaps to listen afterwards. */
internal data class PanelAssistantAnnouncement(
    val announceId: String,
    val url: String,
    val preannounceUrl: String?,
    val listenAfter: Boolean,
    /**
     * The stream Panel Assistant plays it on (`stream: true` with `stream_id`); null for the URL path. A
     * streamed announcement plays the voice stream, not [url].
     */
    val stream: String? = null,
    /** What it says, as written: the stop word must not take the panel's own voice saying "stop" for the owner. */
    val message: String? = null,
)

/** What Home Assistant says during one conversation turn. */
internal sealed interface VoiceTurnEvent {
    /** Stop streaming: speech-to-text has heard the end of the command. */
    data object ListenEnd : VoiceTurnEvent

    /** [stream] as on [PanelAssistantAnnouncement]: non-null when the reply arrives on the voice stream. */
    data class Play(val url: String, val continueConversation: Boolean, val stream: String? = null) : VoiceTurnEvent

    data class Failed(val code: String) : VoiceTurnEvent

    /** What speech-to-text heard, whole: Home Assistant has no partial transcript. */
    data class Transcript(val text: String) : VoiceTurnEvent

    /**
     * The reply as written so far. An AI agent's grows piece by piece; [final] is the conversation agent's
     * finished answer, and authoritative.
     */
    data class Reply(val text: String, val final: Boolean) : VoiceTurnEvent

    /**
     * The turn is over; nothing follows. Newer Panel Assistant releases say how it ended: [outcome] is the
     * intent's response type (`action_done`, `query_answer`, `error`) and [code] its error code, such as
     * `no_intent_match`. Older releases send neither, and the panel derives the result from what it heard.
     * [continueConversation] is set when a reply started before the agent decided whether it asks a
     * follow-up question; it then replaces what the play said.
     */
    data class End(
        val outcome: String? = null,
        val code: String? = null,
        val continueConversation: Boolean? = null,
    ) : VoiceTurnEvent
}

/**
 * The panel's side of the Assist satellite, carried on the Panel Assistant session.
 *
 * The session loop is the only sender of text requests, so everything the voice side wants to say is
 * queued here and taken by [next] with the loop's next message id; a turn's audio is the one thing sent
 * from elsewhere, as binary frames, which carry no id. Home Assistant runs the pipeline; the panel streams
 * what it hears after a wake word, stops when told, and plays what it is handed.
 */
internal class PanelAssistantVoice(
    private val scope: CoroutineScope,
    /** The current configuration, or null when this panel offers no voice at all. */
    private val configuration: () -> PanelAssistantVoiceConfiguration?,
    private val onAnnouncement: (PanelAssistantAnnouncement) -> Unit,
    private val log: (String) -> Unit = {},
    /** Home Assistant's colour for each wake word's pipeline, as opaque ARGB; the same on every panel. */
    private val onColors: (Map<String, Int>) -> Unit = {},
    /** Every Assist timer now running for this panel; empty once the session that sent them ends. */
    private val onTimers: (List<VoiceTimers.Timer>) -> Unit = {},
    private val acceptVoiceStream: (String) -> Unit = {},
) {
    /** Signalled whenever a request is waiting for the session loop. */
    val wake = Channel<Unit>(Channel.CONFLATED)

    private val lock = Any()
    private var live: Live? = null
    private val outbound = ArrayDeque<Outbound>()
    private val requests = HashMap<Long, Outbound>()
    private val turns = HashMap<Long, VoiceTurn>()

    /** A new request, including after reconnect, never inherits the preceding request's microphone audio. */
    class Verification(val phrases: Map<String, String>)

    @Volatile var verification: Verification? = null
        private set

    /**
     * The wake words another panel in this one's area listens for too. Panel Assistant picks which panel answers
     * them, so this one waits for its answer; empty with no session, when nobody else could be asked.
     */
    @Volatile var sharedWakeWords: Set<String> = emptySet()
        private set

    private class Live(
        val connection: PanelAssistantTransportConnection,
        val token: String,
        val baseUrl: String,
        val voiceRunPipeline: Boolean,
        /** This panel's entry id when Panel Assistant takes a broadcast spoken here, else null. */
        val broadcastRoom: String?,
    )

    private sealed interface Outbound {
        data object Configure : Outbound
        class Run(
            val turn: VoiceTurn,
            val pipelineId: String?,
            val broadcast: Boolean = false,
            val claim: WakeClaim? = null,
        ) : Outbound
        class Played(val announceId: String?, val stopped: Boolean) : Outbound
        class Cancel(val runId: Long) : Outbound
    }

    /** Whether the panel offers voice on its next session. */
    fun offered(): Boolean = configuration() != null

    /** Whether a named dashboard press can be admitted without showing a refusal. */
    fun supportsPipelineSelection(): Boolean = synchronized(lock) { live?.voiceRunPipeline == true }

    /** The panel's wake words or pipelines changed; tell a live session. */
    fun configurationChanged() = enqueue(Outbound.Configure)

    /** Start one conversation turn; null when the live session cannot carry the requested turn. */
    fun begin(
        wakeWordId: String?,
        continued: Boolean,
        pipelineId: String? = null,
        preRoll: ShortArray? = null,
        requestedBy: Verification? = null,
        claim: WakeClaim? = null,
    ): VoiceTurn? {
        val turn = synchronized(lock) {
            val session = live ?: return null
            // A dashboard press can race a reconnect. Check the grant on the session that queues this turn.
            if (pipelineId != null && !session.voiceRunPipeline) return null
            if (preRoll != null && (requestedBy == null || verification !== requestedBy)) return null
            VoiceTurn(scope, session.connection, wakeWordId, continued, preRoll, ::cancel, held = claim != null).also {
                outbound.addLast(Outbound.Run(it, pipelineId, claim = claim))
            }
        }
        wake.trySend(Unit)
        return turn
    }

    /** This panel's entry id while the live session takes a broadcast spoken here, else null. */
    fun broadcastRoom(): String? = synchronized(lock) { live?.broadcastRoom }

    /** A broadcast's audio on the live session, buffering from now; Panel Assistant is told only by [sendBroadcast]. */
    fun beginBroadcast(): VoiceTurn? = synchronized(lock) {
        live?.takeIf { it.broadcastRoom != null }?.let { VoiceTurn(scope, it.connection, null, continued = false, null, ::cancel) }
    }

    /** Ask Panel Assistant to take [turn]'s audio; false when the session it was begun on has gone. */
    fun sendBroadcast(turn: VoiceTurn): Boolean {
        synchronized(lock) {
            if (live?.connection !== turn.connection) return false
            outbound.addLast(Outbound.Run(turn, pipelineId = null, broadcast = true))
        }
        wake.trySend(Unit)
        return true
    }

    /**
     * The broadcast is over. Whether Panel Assistant had taken it is decided here, once, under the lock its
     * answer arrives under: one it took sends what was said and then its end (true). Any other is withdrawn, as
     * a voice turn is cancelled, and none of its sound leaves the panel (false).
     */
    fun endBroadcast(turn: VoiceTurn): Boolean = synchronized(lock) {
        if (!turn.taken) {
            turn.close()
            return@synchronized false
        }
        turn.runId?.let(turns::remove)
        turn.endAudio()
        true
    }

    /** The panel finished playing a reply (null) or the named announcement, or the owner [stopped] it. */
    fun played(announceId: String?, stopped: Boolean = false) = enqueue(Outbound.Played(announceId, stopped))

    private fun cancel(turn: VoiceTurn) {
        val runId = synchronized(lock) {
            outbound.removeAll { it is Outbound.Run && it.turn === turn }
            turn.runId?.takeIf { turns.remove(it) != null }
        } ?: return
        enqueue(Outbound.Cancel(runId))
    }

    private fun enqueue(item: Outbound) {
        synchronized(lock) {
            if (live == null) return
            if (item is Outbound.Configure && Outbound.Configure in outbound) return
            outbound.addLast(item)
        }
        wake.trySend(Unit)
    }

    // --- The session loop's side. Called only from that one coroutine. ---

    fun open(
        connection: PanelAssistantTransportConnection,
        token: String,
        baseUrl: String,
        voiceRunPipeline: Boolean = false,
        broadcastRoom: String? = null,
    ) {
        synchronized(lock) {
            verification = null
            sharedWakeWords = emptySet()
            live = Live(connection, token, baseUrl, voiceRunPipeline, broadcastRoom)
            outbound.clear()
            outbound.addLast(Outbound.Configure)
        }
        wake.trySend(Unit)
    }

    /** The next request to send as message [id], or null when none is waiting. */
    fun next(id: Long): String? {
        // A Configure leaves the queue before its configuration is read, and the read happens outside
        // [lock]: it takes the voice coordinator's monitor, and the coordinator enqueues a status change
        // here while holding it. Taken first, a change published during the read queues the next Configure.
        val configuring = synchronized(lock) {
            live?.takeIf { outbound.firstOrNull() == Outbound.Configure }?.also { outbound.removeFirst() }
        }
        val read = configuring?.let { configuration() }
        return synchronized(lock) {
            if (configuring == null) return@synchronized takeLocked(id, null)
            // A newer session queued its own Configure; this read belongs to the old one.
            if (live !== configuring) return@synchronized null
            takeLocked(id, Outbound.Configure to (read ?: return@synchronized null))
        }
    }

    /** Called holding [lock]: the queued item, or the Configure [next] already took with its configuration. */
    private fun takeLocked(id: Long, configured: kotlin.Pair<Outbound, PanelAssistantVoiceConfiguration>?): String? {
        val session = live ?: return null
        val item = configured?.first ?: outbound.removeFirstOrNull() ?: return null
        val message = JSONObject().put("id", id).put("session", session.token)
        when (item) {
            Outbound.Configure -> {
                val current = configured?.second ?: run {
                    // A cancelled turn ahead of it left the Configure first; [next] takes it on its next call.
                    outbound.addFirst(item)
                    wake.trySend(Unit)
                    return null
                }
                message.put("type", COMMAND_VOICE_CONFIGURATION)
                    .put("enabled", current.enabled)
                    .put(
                        "wake_words",
                        JSONArray(
                            current.wakeWords.map { word ->
                                JSONObject().put("id", word.id).put("wake_word", word.phrase)
                                    .put("trained_languages", JSONArray(word.languages))
                                    .apply { word.sha256?.let { put("sha256", it) } }
                            },
                        ),
                    )
                    .put("active", JSONArray(current.active))
                    .put("pipelines", JSONObject(current.pipelines.filterValues { it.isNotBlank() }))
                    // Whether these are Panel Assistant's central settings, and which central words are still installing.
                    .put("central", current.central)
                    .put("missing", JSONArray(current.missing))
                    .put(
                        "microphone",
                        JSONObject().put("presence", current.microphone.presence.wireValue)
                            .put("check", current.microphone.check.wireValue)
                            .apply { current.microphone.detail?.let { put("detail", it) } },
                    )
            }
            is Outbound.Run -> {
                item.turn.runId = id
                turns[id] = item.turn
                if (item.broadcast) {
                    message.put("type", COMMAND_BROADCAST_AUDIO)
                } else {
                    message.put("type", COMMAND_VOICE_RUN)
                        .put("wake_word_id", item.turn.wakeWordId ?: JSONObject.NULL)
                        .put("continued", item.turn.continued)
                }
                item.pipelineId?.let { message.put("pipeline_id", it) }
                item.turn.wakeWordAudioMs?.let { message.put("wake_word_audio_ms", it) }
                item.claim?.let {
                    message.put(
                        "wake_claim",
                        JSONObject().put("level", (it.level * 10).roundToInt() / 10.0).put("score", (it.score * 100).roundToInt() / 100.0),
                    )
                }
            }
            is Outbound.Played -> {
                message.put("type", COMMAND_VOICE_PLAYED)
                item.announceId?.let { message.put("announce_id", it) }
                if (item.stopped) message.put("outcome", OUTCOME_STOPPED)
            }
            // Core's own command, which carries no session: ending the subscription cancels the pipeline.
            is Outbound.Cancel -> {
                message.remove("session")
                message.put("type", "unsubscribe_events").put("subscription", item.runId)
            }
        }
        requests[id] = item
        return message.toString()
    }

    /**
     * Consume [frame] when it belongs to voice: an announcement on the hello subscription, an event of a
     * turn, or the result of a voice request. Returns false for every other frame.
     */
    fun onFrame(frame: JSONObject, helloId: Long): Boolean {
        val id = PanelAssistantTransportProtocol.messageId(frame) ?: return false
        val type = frame.optString("type")
        val event = frame.optJSONObject("event")
        if (type == "event" && id == helloId) {
            if (event?.optString("kind") == "voice_verification") {
                val words = event.optJSONObject("wake_words")
                val phrases = words?.keys()?.asSequence()?.mapNotNull { id ->
                    (words.opt(id) as? String)?.takeIf { it.isNotBlank() }?.let { id to it }
                }?.toMap().orEmpty()
                synchronized(lock) {
                    verification = if (live != null && phrases.isNotEmpty()) Verification(phrases) else null
                }
                return true
            }
            if (event?.optString("kind") == EVENT_VOICE_SHARED_WAKE_WORDS) {
                val words = event.optJSONArray("wake_words")
                val shared = (0 until (words?.length() ?: 0)).mapNotNullTo(HashSet()) { words?.opt(it) as? String }
                synchronized(lock) { if (live != null) sharedWakeWords = shared }
                return true
            }
            if (event?.optString("kind") == EVENT_VOICE_COLORS) {
                onColors(colors(event.optJSONObject("colors")))
                return true
            }
            if (event?.optString("kind") == EVENT_VOICE_TIMERS) {
                onTimers(timers(event.optJSONArray("timers")))
                return true
            }
            if (event?.optString("kind") != EVENT_VOICE_ANNOUNCE) return false
            val announcement = announcement(event)
            if (announcement == null) log("voice ignored a malformed announcement") else onAnnouncement(announcement)
            return true
        }
        synchronized(lock) {
            if (type == "event") {
                val turn = turns[id] ?: return false
                val parsed = turnEvent(event)
                if (parsed is VoiceTurnEvent.End) turns.remove(id)
                parsed?.let(turn::deliver)
                return true
            }
            if (type != "result") return false
            val item = requests.remove(id) ?: return false
            val success = frame.opt("success") == true
            val code = frame.optJSONObject("error")?.optString("code").orEmpty().ifEmpty { "failed" }
            when (item) {
                is Outbound.Run -> {
                    val handler = frame.optJSONObject("result")?.opt("handler_id") as? Int
                    if (success && handler != null && handler in 1..255) {
                        item.turn.attached(handler)
                    } else {
                        turns.remove(id)
                        item.turn.fail(code)
                    }
                }
                is Outbound.Cancel -> Unit
                else -> if (!success) log("voice request ${item.javaClass.simpleName} refused: $code")
            }
            return true
        }
    }

    /** The session ended: every turn it carried is over. */
    fun close() {
        val ended = synchronized(lock) {
            verification = null
            sharedWakeWords = emptySet()
            live = null
            // A broadcast that ended before it was answered is only in [requests].
            val all = turns.values + (outbound + requests.values).filterIsInstance<Outbound.Run>().map { it.turn }
            outbound.clear()
            requests.clear()
            turns.clear()
            all
        }
        ended.toSet().forEach { it.fail(CODE_SESSION_CLOSED) }
        onTimers(emptyList())
    }

    private fun announcement(event: JSONObject): PanelAssistantAnnouncement? {
        val announceId = (event.opt("announce_id") as? String)?.takeIf(ANNOUNCE_ID::matches) ?: return null
        val url = (event.opt("url") as? String)?.takeIf { it.isNotBlank() } ?: return null
        return PanelAssistantAnnouncement(
            announceId = announceId,
            url = resolve(url),
            preannounceUrl = (event.opt("preannounce_url") as? String)?.takeIf { it.isNotBlank() }?.let(::resolve),
            listenAfter = event.opt("listen_after") == true,
            stream = streamedId(event)?.also(acceptVoiceStream),
            message = (event.opt("message") as? String)?.takeIf { it.isNotBlank() },
        )
    }

    /** A short machine token as Panel Assistant sends one, or null for anything else. */
    private fun token(value: Any?): String? = (value as? String)?.takeIf(TOKEN::matches)

    private fun colors(map: JSONObject?): Map<String, Int> {
        map ?: return emptyMap()
        return map.keys().asSequence().mapNotNull { id ->
            val hex = (map.opt(id) as? String)?.takeIf(COLOR::matches) ?: return@mapNotNull null
            id to (0xFF000000.toInt() or hex.substring(1).toInt(16))
        }.toMap()
    }

    private fun timers(sent: JSONArray?): List<VoiceTimers.Timer> =
        (0 until (sent?.length() ?: 0)).mapNotNull { index ->
            val timer = sent?.optJSONObject(index) ?: return@mapNotNull null
            val left = timer.optLong("seconds_left").takeIf { it in 1..MAX_TIMER_SECONDS } ?: return@mapNotNull null
            VoiceTimers.Timer((timer.opt("name") as? String)?.trim()?.take(MAX_TIMER_NAME)?.ifEmpty { null }, left)
        }

    private fun resolve(url: String): String = synchronized(lock) { live?.baseUrl }
        ?.let { base -> resolveUrl(base, url) } ?: url

    private fun turnEvent(event: JSONObject?): VoiceTurnEvent? = when (event?.optString("kind")) {
        "listen_end" -> VoiceTurnEvent.ListenEnd
        "play" -> (event.opt("url") as? String)?.takeIf { it.isNotBlank() }?.let { url ->
            VoiceTurnEvent.Play(
                resolve(url), event.opt("continue_conversation") == true, streamedId(event)?.also(acceptVoiceStream),
            )
        }
        "error" -> VoiceTurnEvent.Failed((event.opt("code") as? String).orEmpty().ifEmpty { "error" })
        // Only Panel Assistant releases that show the conversation send these; earlier ones never do.
        "transcript" -> (event.opt("text") as? String)?.let { VoiceTurnEvent.Transcript(it) }
        "reply" -> (event.opt("text") as? String)?.let { VoiceTurnEvent.Reply(it, event.opt("final") == true) }
        "end" -> VoiceTurnEvent.End(
            token(event.opt("outcome")), token(event.opt("code")), event.opt("continue_conversation") as? Boolean,
        )
        else -> null
    }

    companion object {
        const val COMMAND_VOICE_CONFIGURATION = "panel_assistant/voice_configuration"
        const val COMMAND_VOICE_RUN = "panel_assistant/voice_run"
        const val COMMAND_VOICE_PLAYED = "panel_assistant/voice_played"
        const val COMMAND_BROADCAST_AUDIO = "panel_assistant/broadcast_audio"
        const val OUTCOME_STOPPED = "stopped"
        const val EVENT_VOICE_ANNOUNCE = "voice_announce"
        const val EVENT_VOICE_SHARED_WAKE_WORDS = "voice_shared_wake_words"
        const val EVENT_VOICE_COLORS = "voice_colors"
        const val EVENT_VOICE_TIMERS = "voice_timers"
        private const val MAX_TIMER_SECONDS = 100L * 24 * 3_600
        private const val MAX_TIMER_NAME = 40
        private val COLOR = Regex("^#[0-9A-Fa-f]{6}$")
        private val TOKEN = Regex("^[A-Za-z0-9_.-]{1,64}$")
        const val CODE_SESSION_CLOSED = "session_closed"
        private val ANNOUNCE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /** A Home Assistant path, resolved against the address this panel's own session reached. */
        fun resolveUrl(baseUrl: String, url: String): String {
            if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) return url
            val base = baseUrl.trim().trimEnd('/')
            return if (url.startsWith("/")) base + url else "$base/$url"
        }
    }
}

/**
 * One conversation turn's audio and events. As a [PcmConsumer] it buffers what the microphone hears from
 * the moment it is attached, before Home Assistant has named the turn's binary handler, so nothing said
 * straight after the wake word is lost; once the handler is known the buffered and the live audio go out
 * in order. The capture thread only encodes and enqueues: a stalled socket costs the oldest audio, never
 * the shared capture.
 */
internal class VoiceTurn(
    scope: CoroutineScope,
    val connection: PanelAssistantTransportConnection,
    val wakeWordId: String?,
    val continued: Boolean,
    preRoll: ShortArray?,
    private val onCancel: (VoiceTurn) -> Unit,
    /** Keep the sound on the panel until [release], even once Home Assistant has named the handler. */
    held: Boolean = false,
) : PcmConsumer {
    /** Set by the session loop when it sends the turn's `voice_run`. */
    @Volatile
    var runId: Long? = null

    val events = Channel<VoiceTurnEvent>(Channel.UNLIMITED)

    private val handler = CompletableDeferred<Int>()
    private val released = CompletableDeferred<Unit>().apply { if (!held) complete(Unit) }
    private val audio = Channel<ByteArray>(MAX_BUFFERED_FRAMES, BufferOverflow.DROP_OLDEST)

    @Volatile
    private var listening = true

    @Volatile
    private var finished = false

    /** Written by [sender] alone, until it ends. */
    private var sent: java.io.ByteArrayOutputStream? = java.io.ByteArrayOutputStream()

    /**
     * Hands over the command as Home Assistant was sent it, once, and keeps none of it: a verified turn lives as
     * long as its whole conversation. 16 kHz mono, 16-bit little-endian, after the gain and with the panel's own
     * chime silenced; the wake word sent ahead of a verified turn is not part of it. Call after [close]: it waits
     * for a frame already on its way.
     */
    suspend fun takeSentAudio(): ByteArray {
        sender.join()
        return (sent?.toByteArray() ?: ByteArray(0)).also { sent = null }
    }

    val wakeWordAudioMs = preRoll?.size?.div(MicrophoneSource.SAMPLE_RATE_HZ / 1000)

    private val sender = scope.launch {
        try {
            val id = handler.await().toByte()
            released.await()
            // Keep the prefix out of the live queue so it can neither displace command frames nor be evicted.
            if (preRoll != null) connection.sendBinary(encode(preRoll).also { it[0] = id })
            for (frame in audio) {
                frame[0] = id
                connection.sendBinary(frame)
                sent?.let { if (it.size() < MAX_SENT_BYTES) it.write(frame, 1, frame.size - 1) }
                // An empty payload is Core's end of the audio.
                if (frame.size == 1) break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A socket that failed mid-turn ends the session, and the session's close fails the turn.
        }
    }

    override fun onFrame(frame: PcmFrame) {
        if (!listening) return
        audio.trySend(encode(frame.samples))
    }

    private fun encode(samples: ShortArray): ByteArray {
        val bytes = ByteArray(1 + samples.size * 2)
        for (index in samples.indices) {
            val sample = samples[index].toInt()
            bytes[1 + index * 2] = sample.toByte()
            bytes[2 + index * 2] = (sample shr 8).toByte()
        }
        return bytes
    }

    override fun onDropped(count: Int) = Unit

    /** Stop streaming and tell Home Assistant the command is over. */
    fun endAudio() {
        if (!listening) return
        listening = false
        audio.trySend(ByteArray(1))
        audio.close()
    }

    /** Leave the turn: stop the audio and, if Home Assistant has not ended it, cancel it there. */
    fun close() {
        listening = false
        audio.close()
        sender.cancel()
        if (!finished) onCancel(this)
        finished = true
    }

    /** This panel answers, so its sound may go up. */
    fun release() {
        released.complete(Unit)
    }

    internal fun attached(handlerId: Int) {
        handler.complete(handlerId)
    }

    /** Why Home Assistant refused the turn or it was lost, once it has been. */
    @Volatile
    var failure: String? = null
        private set

    /** Home Assistant has named the turn's handler, so its sound is going up. */
    val taken: Boolean get() = handler.isCompleted && !handler.isCancelled

    /** Returns once Home Assistant has named the turn's handler (true), or the turn has failed. */
    suspend fun awaitStart(): Boolean {
        handler.join()
        return !handler.isCancelled
    }

    internal fun deliver(event: VoiceTurnEvent) {
        if (event is VoiceTurnEvent.End) finished = true
        events.trySend(event)
    }

    internal fun fail(code: String) {
        failure = code
        finished = true
        listening = false
        audio.close()
        sender.cancel()
        handler.cancel()
        events.trySend(VoiceTurnEvent.Failed(code))
        events.trySend(VoiceTurnEvent.End())
    }

    private companion object {
        /**
         * Four seconds of 10 ms frames, held while Home Assistant names the handler: as long as the turn
         * waits for it, so a slow start loses none of the command.
         */
        const val MAX_BUFFERED_FRAMES = 400

        /** Twenty seconds: longer than any turn listens. */
        const val MAX_SENT_BYTES = 20 * 2 * MicrophoneSource.SAMPLE_RATE_HZ
    }
}
