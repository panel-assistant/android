package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** Arrival metadata only. The mounted HA subscription owns pending content and dismissal. */
internal data class PanelNotification(
    val id: String,
    val message: String? = null,
    val title: String? = null,
    val prominence: String = "passive",
    /** A root-relative path on the HA the dashboard is signed in to; never a URL. */
    val image: String? = null,
) {
    fun json(): JSONObject = JSONObject().put("id", id).put("prominence", prominence).apply {
        message?.let { put("message", it) }
        title?.let { put("title", it) }
        image?.let { put("image", it) }
    }

    companion object {
        /** Same rule as Panel Assistant: one leading slash, no authority, backslash, space or control. */
        fun sameHaPath(path: String): Boolean =
            path.length > 1 && path.toByteArray(Charsets.UTF_8).size <= 2048 && path.startsWith("/") &&
                !path.startsWith("//") && path.none { it <= ' ' || it == '\\' || it == '\u007f' }

        fun parse(value: JSONObject?, commandId: String): PanelNotification? {
            value ?: return null
            if (value.toString().toByteArray(Charsets.UTF_8).size > 16 * 1024 ||
                value.keys().asSequence().any { it !in setOf("id", "message", "title", "prominence", "image") }) return null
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
            return PanelNotification(commandId, message, title, prominence, image)
        }
    }
}

/** Null means the current mounted renderer admitted arrival metadata; otherwise a closed refusal code. */
internal fun interface PanelNotificationSink {
    suspend fun deliver(notification: PanelNotification, credential: HaAuthOwner, admit: () -> Boolean): String?
}

/** Session-scoped duplicate suppression, deadline admission and bounded result retention. */
internal class PanelAssistantNotifications(
    parent: CoroutineScope,
    private val sink: PanelNotificationSink,
    private val session: PanelAssistantSession,
    private val credential: HaAuthOwner,
    private val monotonicMillis: () -> Long,
) {
    val wake = Channel<Unit>(Channel.CONFLATED)
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private data class Answer(val commandId: String, val outcome: String, val code: String?, val completedAt: Long)
    private val lock = Any()
    private val answers = LinkedHashMap<String, Answer?>()
    private val outbox = ArrayDeque<Answer>()
    @Volatile private var closed = false

    fun onNotification(event: PanelAssistantSessionEvent.Notification) {
        val received = monotonicMillis()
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
        }
        scope.launch {
            val notification = PanelNotification.parse(event.notification, event.commandId)
            val deadline = event.deadlineMs
            val code = when {
                notification == null || deadline == null || event.relayed -> "invalid_value"
                else -> try {
                    withTimeout((deadline - (monotonicMillis() - received)).coerceAtLeast(1)) {
                        val admit = { !closed && monotonicMillis() - received < deadline }
                        if (!admit()) "expired" else sink.deliver(notification, credential, admit)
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

    fun next(id: Long): String? = synchronized(lock) { outbox.removeFirstOrNull() }?.let {
        PanelAssistantTransportProtocol.commandResult(id, session.token, it.commandId, it.outcome, it.code)
    }

    fun close() {
        synchronized(lock) { closed = true; outbox.clear() }
        job.cancel()
    }
}
