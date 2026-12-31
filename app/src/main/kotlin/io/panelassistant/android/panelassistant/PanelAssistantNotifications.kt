package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Arrival metadata only. The mounted HA subscription owns pending content and dismissal. */
internal data class PanelNotification(
    val id: String,
    val message: String? = null,
    val title: String? = null,
    val prominence: String = "passive",
    /** A root-relative path on the HA the dashboard is signed in to; never a URL. */
    val image: String? = null,
    /** The camera entity the card plays live. */
    val camera: String? = null,
    /** Companion-style buttons; their card stays until one is tapped, it is dismissed or [timeout] passes. */
    val actions: List<Action> = emptyList(),
    /** Seconds the card is held, when the sender bounded it. */
    val timeout: Int? = null,
    /** Somebody is calling this panel: what the card names to Panel Assistant when Answer is pressed. */
    val call: String? = null,
) {
    data class Action(val action: String, val title: String, val uri: String? = null)

    fun json(): JSONObject = JSONObject().put("id", id).put("prominence", prominence).apply {
        message?.let { put("message", it) }
        title?.let { put("title", it) }
        image?.let { put("image", it) }
        camera?.let { put("camera", it) }
        if (actions.isNotEmpty()) put("actions", JSONArray(actions.map { action ->
            JSONObject().put("action", action.action).put("title", action.title).apply { action.uri?.let { put("uri", it) } }
        }))
        timeout?.let { put("timeout", it) }
        call?.let { put("call", it) }
    }

    companion object {
        val CAMERA = Regex("camera\\.[a-z0-9_]{1,248}")
        private val CALL = Regex("[A-Za-z0-9_-]{1,64}")

        /** Same rule as Panel Assistant: one leading slash, no authority, backslash, space or control. */
        fun sameHaPath(path: String): Boolean =
            path.length > 1 && path.toByteArray(Charsets.UTF_8).size <= 2048 && path.startsWith("/") &&
                !path.startsWith("//") && path.none { it <= ' ' || it == '\\' || it == '\u007f' }

        /** Same rule as Panel Assistant for an action id, label or tag: non-empty, bounded, no control text. */
        fun plain(value: Any?, maxBytes: Int): String? = (value as? String)?.takeIf {
            it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= maxBytes && it.none { char -> char < ' ' || char == '\u007f' }
        }

        private fun actions(value: Any?): List<Action>? {
            val list = value as? JSONArray ?: return null
            if (list.length() !in 1..3) return null
            val actions = (0 until list.length()).map { index ->
                val item = list.opt(index) as? JSONObject ?: return null
                if (item.keys().asSequence().any { it !in setOf("action", "title", "uri") }) return null
                val action = plain(item.opt("action"), 128) ?: return null
                val title = plain(item.opt("title"), 96) ?: return null
                val uri = if (item.has("uri") || action == "URI") {
                    (item.opt("uri") as? String)?.takeIf { action == "URI" && sameHaPath(it) } ?: return null
                } else null
                Action(action, title, uri)
            }
            // Several URI buttons are allowed, as in the Companion app; any other id names one button.
            val named = actions.filter { it.action != "URI" }
            return actions.takeIf { named.distinctBy(Action::action).size == named.size }
        }

        fun parse(value: JSONObject?, commandId: String): PanelNotification? {
            value ?: return null
            if (value.toString().toByteArray(Charsets.UTF_8).size > 16 * 1024 ||
                value.keys().asSequence().any { it !in setOf("id", "message", "title", "prominence", "image", "camera", "actions", "timeout", "call") }) return null
            if (commandId.isEmpty() || commandId.length > 128 || value.opt("id") != commandId) return null
            fun boundedText(key: String, maxBytes: Int): String? = (value.opt(key) as? String)?.takeIf {
                it.toByteArray(Charsets.UTF_8).size <= maxBytes &&
                    it.none { char -> char < ' ' && char != '\n' && char != '\t' || char == '\u007f' }
            }
            val message = if (value.has("message")) boundedText("message", 4096)?.takeIf { it.isNotBlank() } ?: return null else null
            val title = if (value.has("title")) boundedText("title", 256) ?: return null else null
            val prominence = if (value.has("prominence")) value.opt("prominence") as? String ?: return null else "passive"
            if (prominence !in setOf("passive", "active", "time-sensitive", "critical")) return null
            val image = if (value.has("image")) (value.opt("image") as? String)?.takeIf(::sameHaPath) ?: return null else null
            val camera = if (value.has("camera")) (value.opt("camera") as? String)?.takeIf(CAMERA::matches) ?: return null else null
            val actions = if (value.has("actions")) actions(value.opt("actions")) ?: return null else emptyList()
            val timeout = if (value.has("timeout")) (value.opt("timeout") as? Int)?.takeIf { it in 1..86_400 } ?: return null else null
            val call = if (value.has("call")) (value.opt("call") as? String)?.takeIf(CALL::matches) ?: return null else null
            return PanelNotification(commandId, message, title, prominence, image, camera, actions, timeout, call)
        }
    }
}

/** A tap on a held card: [action] null means the card was dismissed. Panel Assistant validates it against its record. */
internal data class PanelNotificationCallback(val notificationId: String, val tap: String, val action: String?)

/** Null means the current mounted renderer admitted arrival metadata; otherwise a closed refusal code. */
internal fun interface PanelNotificationSink {
    suspend fun deliver(notification: PanelNotification, credential: HaAuthOwner, admit: () -> Boolean): String?

    /** The session's route for taps from the document signed in as [credential]; the returned function unbinds it. */
    fun bindCallbacks(credential: HaAuthOwner, send: (PanelNotificationCallback) -> Boolean): () -> Unit = {}
}

/** A null URL plays the bundled chime. Freshness is required through speaker start. */
internal fun interface PanelNotificationAudioSink {
    fun submit(owner: Any, url: String?, critical: Boolean, fresh: () -> Boolean, eligible: () -> Boolean): Long?
}

/** Session-scoped duplicate suppression, deadline admission and bounded result retention. */
internal class PanelAssistantNotifications(
    parent: CoroutineScope,
    private val sink: PanelNotificationSink,
    private val session: PanelAssistantSession,
    private val credential: HaAuthOwner,
    audioBaseUrl: String = "",
    private val audioSink: PanelNotificationAudioSink? = null,
    private val sessionCurrent: () -> Boolean = { true },
    private val retireAudio: (Any) -> Unit = {},
    private val notificationConfig: Config? = null,
    private val log: (String) -> Unit = {},
    private val monotonicMillis: () -> Long,
) {
    val wake = Channel<Unit>(Channel.CONFLATED)
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val audioOrigin = audioBaseUrl.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
    internal class AudioReceipt(val url: String?)
    private data class Answer(val commandId: String, val outcome: String, val code: String?, val completedAt: Long)
    private val lock = Any()
    private val answers = LinkedHashMap<String, Answer?>()
    private val outbox = ArrayDeque<Answer>()
    private val callbacks = ArrayDeque<PanelNotificationCallback>()
    // Renderer reconnects may retry an arrival. Switching off permanently retires that set of arrivals.
    @Volatile private var generation = Any()
    private val setting = notificationConfig?.observeNotificationsOff { generation = Any() }
    private fun enabled() = notificationConfig?.notificationsEnabled != false

    @Volatile private var closed = false
    @Volatile private var latestAudio: AudioReceipt? = null
    private val unbind = sink.bindCallbacks(credential) { callback ->
        synchronized(lock) {
            if (closed) return@synchronized false
            if (callbacks.size >= 16) callbacks.removeFirst()
            callbacks.addLast(callback)
            wake.trySend(Unit)
            true
        }
    }

    fun onNotification(event: PanelAssistantSessionEvent.Notification) {
        val received = monotonicMillis()
        val arrival = generation
        val enabledAtReceipt = enabled()
        val notification = PanelNotification.parse(event.notification, event.commandId)
        // Like a Broadcast, a call reaches a panel whose Panel notifications is off, as it is from the start.
        fun allowed() = notification?.call != null || enabledAtReceipt && arrival === generation
        val audio: AudioReceipt?
        val deadline = event.deadlineMs
        synchronized(lock) {
            if (closed || event.session != session.token) return
            answers.entries.removeAll { it.value?.let { answer -> received - answer.completedAt >= 300_000 } == true }
            outbox.removeAll { received - it.completedAt >= 300_000 }
            if (answers.containsKey(event.commandId)) {
                answers[event.commandId]?.let(::enqueue)
                return
            }
            if (answers.values.count { it == null } >= 8) {
                remember(Answer(event.commandId, "refused", "hardware_unavailable", received))
                return
            }
            answers[event.commandId] = null
            audio = if (notification != null && deadline != null && allowed() && !event.relayed && session.notificationAudio &&
                audioSink != null && monotonicMillis() - received < deadline
            ) {
                parseAudio(event.audio, notification.message != null, audioOrigin)
            } else null
            if (audio != null) latestAudio = audio
        }
        val fresh = { deadline != null && monotonicMillis() - received < deadline }
        val admit = { !closed && allowed() && fresh() }
        val audioEligible = { !closed && allowed() && latestAudio === audio && job.isActive && sessionCurrent() }
        // Enter the shared announcement lane at receipt, before asynchronous renderer work.
        val audioSubmission = if (notification != null && audio != null && audioEligible() && fresh()) {
            try {
                Result.success(audioSink?.submit(this, audio.url, notification.prominence == "critical", fresh, audioEligible))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        } else null
        val speechQueued = audio?.url != null && audioSubmission?.getOrNull() != null
        scope.launch {
            val code = when {
                notification == null || deadline == null || event.relayed -> "invalid_value"
                !allowed() -> "hardware_unavailable"
                !admit() -> if (speechQueued) null else "expired"
                notification.message == null && event.audio != null -> when {
                    audio == null -> "invalid_value"
                    audioSubmission?.isFailure == true -> "failed"
                    // Local audio policy can intentionally suppress a valid speech request.
                    else -> null
                }
                else -> try {
                    withTimeout((deadline - (monotonicMillis() - received)).coerceAtLeast(1)) {
                        sink.deliver(notification, credential, admit)
                    }
                } catch (_: TimeoutCancellationException) {
                    "expired"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    "failed"
                }
            }
            val answer = Answer(event.commandId, if (code == null) "applied" else if (code == "failed") "failed" else "refused", code, monotonicMillis())
            // Never dropped without a line: what came, and why it is not on the wall (no content).
            if (code != null) log("notification not shown: $code${if (!enabled()) " (Panel notifications is off)" else ""}")
            synchronized(lock) {
                if (closed) return@synchronized
                remember(answer)
            }
        }
    }

    /** Caller holds lock; repeated requests cannot grow the response queue. */
    private fun enqueue(answer: Answer) {
        if (outbox.none { it.commandId == answer.commandId }) {
            if (outbox.size >= 64) outbox.removeFirst()
            outbox.addLast(answer)
        }
        wake.trySend(Unit)
    }

    private fun remember(answer: Answer) {
        answers[answer.commandId] = answer
        while (answers.size > 64) {
            val oldest = answers.entries.firstOrNull { it.value != null } ?: break
            answers.remove(oldest.key)
        }
        enqueue(answer)
    }

    fun next(id: Long): String? = synchronized(lock) {
        outbox.removeFirstOrNull()?.let {
            PanelAssistantTransportProtocol.commandResult(id, session.token, it.commandId, it.outcome, it.code)
        } ?: callbacks.removeFirstOrNull()?.let { PanelAssistantTransportProtocol.notificationCallback(id, session.token, it) }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            outbox.clear()
            callbacks.clear()
        }
        try {
            retireAudio(this)
        } finally {
            setting?.close()
            unbind()
            job.cancel()
        }
    }

    internal companion object {
        private val SIGNED_TTS_PATH =
            Regex("""/api/tts_proxy/[A-Za-z0-9_-]{1,128}\.mp3\?authSig=[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")

        fun parseAudio(value: Any?, hasMessage: Boolean, origin: HttpUrl?): AudioReceipt? {
            val obj = value as? JSONObject ?: return null
            return when (obj.opt("type")) {
                "chime" -> AudioReceipt(null).takeIf { obj.length() == 1 && hasMessage }
                "speech" -> {
                    if (obj.length() != 2 || hasMessage) return null
                    val path = (obj.opt("path") as? String)?.takeIf { it.length <= 2048 && SIGNED_TTS_PATH.matches(it) }
                        ?: return null
                    origin?.resolve(path)?.let { AudioReceipt(it.toString()) }
                }
                else -> null
            }
        }
    }
}
