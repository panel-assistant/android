package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.autoSleep
import io.panelassistant.android.commitPanelAssistantPresence
import io.panelassistant.android.panelAssistantPresenceRecord
import io.panelassistant.android.presenceHaSources
import io.panelassistant.android.presenceMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/** One presence source as Panel Assistant worked it out (protocol section 28.2). */
internal data class PanelAssistantPresenceSource(
    val entityId: String,
    val name: String,
    val areaName: String,
    val deviceClass: String,
    val platform: String,
    /** The state at evaluation was `on` or `off`. */
    val available: Boolean,
    /** `pulse`, `sustained`, `mixed` or `insufficient`. */
    val behaviour: String,
    val suggestedLeaseMs: Long,
)

/** Panel Assistant's result for this panel's presence request (protocol section 28.2). */
internal data class PanelAssistantPresenceResult(
    /** Panel Assistant's digest, kept verbatim: the panel never recomputes it. */
    val digest: String,
    val areaId: String?,
    val areaName: String?,
    /** `area` or `chosen`. */
    val mode: String,
    val sources: List<PanelAssistantPresenceSource>,
    val missing: List<String>,
    /** Null, `history_transport` or `history_limit`. */
    val failure: String?,
) {
    val chosen: Boolean get() = mode == MODE_CHOSEN

    companion object {
        const val MODE_AREA = "area"
        const val MODE_CHOSEN = "chosen"
        private val DIGEST = Regex("^[0-9a-f]{32}$")
        private val ENTITY = Regex("^binary_sensor\\.[a-z0-9_]+$")
        private const val MAX_SOURCES = 1_024
        private const val MAX_TEXT = 256

        /** A well-formed result, or null; a malformed source row is left out rather than costing the result. */
        fun parse(json: JSONObject?): PanelAssistantPresenceResult? {
            if (json == null) return null
            val digest = (json.opt("digest") as? String)?.takeIf(DIGEST::matches) ?: return null
            val mode = (json.opt("mode") as? String)?.takeIf { it == MODE_AREA || it == MODE_CHOSEN } ?: return null
            val area = when (val raw = json.opt("area")) {
                null, JSONObject.NULL -> null
                is JSONObject -> raw
                else -> return null
            }
            val areaId = area?.let { (it.opt("id") as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null }
            val areaName = area?.let { text(it.opt("name")) ?: areaId }
            val rows = json.optJSONArray("sources") ?: return null
            val sources = ArrayList<PanelAssistantPresenceSource>()
            for (index in 0 until minOf(rows.length(), MAX_SOURCES)) {
                val row = rows.optJSONObject(index) ?: continue
                val entityId = (row.opt("entity_id") as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(ENTITY::matches) ?: continue
                val lease = when (val raw = row.opt("suggested_lease_ms")) {
                    is Int -> raw.toLong()
                    is Long -> raw
                    is Double -> raw.toLong()
                    else -> null
                }
                sources += PanelAssistantPresenceSource(
                    entityId = entityId,
                    name = text(row.opt("name")) ?: entityId,
                    areaName = text(row.opt("area_name")).orEmpty(),
                    deviceClass = text(row.opt("device_class")).orEmpty().lowercase(Locale.ROOT),
                    platform = text(row.opt("platform")).orEmpty().lowercase(Locale.ROOT),
                    available = row.opt("available") == true,
                    // A source without evidence has none to offer: it cannot be selected.
                    behaviour = text(row.opt("behaviour"))?.lowercase(Locale.ROOT) ?: BEHAVIOUR_INSUFFICIENT,
                    suggestedLeaseMs = lease ?: 0L,
                )
            }
            val missing = json.optJSONArray("missing")?.let { list ->
                (0 until minOf(list.length(), MAX_SOURCES)).mapNotNull { (list.opt(it) as? String)?.takeIf(ENTITY::matches) }
            }.orEmpty()
            val failure = when (val raw = json.opt("failure")) {
                null, JSONObject.NULL -> null
                is String -> raw
                else -> return null
            }
            return PanelAssistantPresenceResult(
                digest, areaId, areaName, mode, sources.distinctBy { it.entityId }, missing.distinct(), failure,
            )
        }

        const val BEHAVIOUR_INSUFFICIENT = "insufficient"

        private fun text(value: Any?): String? =
            (value as? String)?.trim()?.take(MAX_TEXT)?.filterNot(Char::isISOControl)?.takeIf(String::isNotEmpty)
    }
}

/** What Panel Assistant has stated for the panel's current presence request. */
internal sealed interface PanelAssistantPresenceStated {
    /** Nothing yet for this request: the hello or the push is still to come. */
    data object Pending : PanelAssistantPresenceStated

    /** The connected Panel Assistant serves no presence (1.0.x): no result will come. */
    data object Unsupported : PanelAssistantPresenceStated

    data class Held(val result: PanelAssistantPresenceResult) : PanelAssistantPresenceStated
}

/**
 * The panel's presence request (protocol section 28.1) and the last result Panel Assistant stated for it, kept for
 * the account its connection record belongs to, so Auto sleep works from it after a restart and while Panel
 * Assistant is unreachable. Device-local: never exported or restored. A hello replaces it; a push merges only from
 * the session whose hello was stored, for the request that session last stated.
 */
internal object PanelAssistantPresenceStore {
    /** `device_local_` and unregistered in Config: never exported, never restored. */
    internal const val PREF = "device_local_pa_presence"
    private const val VERSION = 1

    /** The inputs the panel states; exclusions stay on the panel and are never sent. */
    data class Request(val area: String?, val sources: List<String>) {
        fun json(): JSONObject = JSONObject().put("area", area ?: JSONObject.NULL).put("sources", JSONArray(sources))

        companion object {
            fun of(json: JSONObject?): Request? {
                json ?: return null
                val area = (json.opt("area") as? String)?.takeIf(String::isNotEmpty)
                val list = json.optJSONArray("sources") ?: JSONArray()
                return Request(area, (0 until list.length()).mapNotNull { list.opt(it) as? String })
            }
        }
    }

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val lock = Any()

    /** The session whose hello was stored; only its pushes change the result. Never persisted. */
    @Volatile private var statedSession: String? = null

    /** The request that session last stated and Panel Assistant acknowledged. */
    @Volatile private var sessionRequest: Request? = null

    /** Moves with every change of [sessionRequest]; a push carries the value current when it arrived. */
    @Volatile private var requestEpoch = 0L

    /** The `args` key a push's arrival stamp travels under; panel-local, never on the wire. */
    const val STAMP = "_panel_request_epoch"

    /**
     * Taken when a push arrives on the session, in frame order with the acknowledgements: a push Panel Assistant
     * sent for a request the panel has since restated carries an older stamp and is not stored for the new one.
     */
    fun requestStamp(): Long = requestEpoch

    fun addListener(listener: () -> Unit) { listeners += listener }

    fun removeListener(listener: () -> Unit) { listeners -= listener }

    /** The request this panel makes now; null when Auto sleep does not use Home Assistant presence. */
    fun request(config: Config): Request? {
        if (!config.autoSleep || config.presenceMode != PresenceMode.HOME_ASSISTANT) return null
        return Request(config.haArea.trim().takeIf(String::isNotEmpty), config.presenceHaSources())
    }

    /** The hello's `presence` offer; `held` names the stored result only when it answers this same request. */
    fun offer(config: Config): JSONObject? {
        val request = request(config) ?: return null
        val held = (stated(config, request) as? PanelAssistantPresenceStated.Held)?.result?.digest
        return request.json().put("version", VERSION).put("held", held ?: JSONObject.NULL)
    }

    /** What is held for [request] (default: the current one) by this account. */
    fun stated(config: Config, request: Request? = request(config)): PanelAssistantPresenceStated {
        request ?: return PanelAssistantPresenceStated.Pending
        val record = record(config) ?: return PanelAssistantPresenceStated.Pending
        if (Request.of(record.optJSONObject("request")) != request) return PanelAssistantPresenceStated.Pending
        if (record.optBoolean("unsupported")) return PanelAssistantPresenceStated.Unsupported
        return PanelAssistantPresenceResult.parse(record.optJSONObject("result"))
            ?.let(PanelAssistantPresenceStated::Held) ?: PanelAssistantPresenceStated.Pending
    }

    /**
     * An accepted hello on session [token]: it binds the session whether or not it made an offer. With an offer, a
     * reply without `presence` is a Panel Assistant that serves none; a full result replaces the stored one; a reply
     * that names the held digest, or only that the result is being worked out, keeps what is held for that request.
     */
    fun hello(config: Config, token: String, offered: JSONObject?, reply: JSONObject?, replied: Boolean) {
        val request = Request.of(offered)
        synchronized(lock) {
            statedSession = token
            sessionRequest = request
            requestEpoch++
        }
        request ?: return
        val result = PanelAssistantPresenceResult.parse(reply)
        val changed = synchronized(lock) {
            when {
                !replied || reply == null -> commit(config, request, null, unsupported = true)
                result != null -> commit(config, request, reply, unsupported = false)
                stated(config, request) is PanelAssistantPresenceStated.Held -> {
                    val record = record(config)
                    commit(config, request, record?.optJSONObject("result"), unsupported = false)
                }
                else -> commit(config, request, null, unsupported = false)
            }
        }
        if (changed) notifyListeners()
    }

    /**
     * Panel Assistant answered a restated request on session [token]: acknowledged (`code` null), or refused. A
     * Panel Assistant that does not know the command serves no presence.
     */
    fun restated(config: Config, token: String, offered: JSONObject?, code: String?) {
        val request = Request.of(offered)
        val changed = synchronized(lock) {
            if (token != statedSession) return
            if (code == null) {
                sessionRequest = request
                requestEpoch++
                false
            } else if (code == PanelAssistantTransportProtocol.CODE_UNKNOWN_COMMAND && request != null) {
                commit(config, request, null, unsupported = true)
            } else false
        }
        if (changed) notifyListeners()
    }

    /**
     * A `presence.update` push on session [token]: stored only for the session whose hello was stored, for the
     * request it last stated when the push arrived ([requestStamp]), while [admit] holds, and only when the
     * result's mode answers that request.
     */
    fun push(config: Config, args: JSONObject, token: String, admit: () -> Boolean): Boolean {
        val json = args.optJSONObject("presence") ?: return false
        val result = PanelAssistantPresenceResult.parse(json) ?: return false
        val stored = synchronized(lock) {
            val request = sessionRequest
            if (token != statedSession || request == null || args.optLong(STAMP, -1L) != requestEpoch || !admit()) {
                return@synchronized false
            }
            if (result.chosen != request.sources.isNotEmpty()) return@synchronized false
            commit(config, request, json, unsupported = false)
            true
        }
        if (stored) notifyListeners()
        return stored
    }

    private fun record(config: Config): JSONObject? = runCatching {
        JSONObject(config.panelAssistantPresenceRecord())
    }.getOrNull()?.takeIf { it.optString("owner") == HaConnectionRoutes.ownerKey(config) }

    /** Caller holds [lock]; true when the stored record changed. */
    private fun commit(config: Config, request: Request, result: JSONObject?, unsupported: Boolean): Boolean {
        val record = JSONObject()
            .put("owner", HaConnectionRoutes.ownerKey(config))
            .put("request", request.json())
            .put("result", result ?: JSONObject.NULL)
            .put("unsupported", unsupported)
            .toString()
        if (record == config.panelAssistantPresenceRecord()) return false
        return config.commitPanelAssistantPresence(record)
    }

    private fun notifyListeners() {
        listeners.forEach { listener -> runCatching { listener() } }
    }
}

/** A read Panel Assistant refused or could not answer; [code] is a closed code, never display text. */
internal class PanelAssistantReadException(val code: String) : RuntimeException(code)

/** On-demand reads of Home Assistant over the panel's own Panel Assistant session (protocol section 28.5). */
internal interface PanelAssistantHaReads {
    /**
     * The answer to `panel_assistant/ha_read` of [kind] with [args]; throws [PanelAssistantReadException]. With no
     * session open it fails at once, unless [waitForSession] lets it wait for the next one within [timeoutMs].
     */
    suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean = false): JSONObject

    companion object {
        const val PRESENCE_SOURCES = "presence_sources"
        const val PRESENCE_HISTORY = "presence_history"
        const val LUX_SOURCES = "lux_sources"
        const val LUX_HISTORY = "lux_history"
        const val CODE_NO_SESSION = "session_unavailable"
        const val CODE_TIMEOUT = "timeout"
        const val CODE_SESSION_CLOSED = "session_closed"
        const val CODE_HISTORY_TRANSPORT = "history_transport"
        const val CODE_HISTORY_LIMIT = "history_limit"

        val UNAVAILABLE: PanelAssistantHaReads = object : PanelAssistantHaReads {
            override suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean): JSONObject =
                throw PanelAssistantReadException(CODE_NO_SESSION)
        }
    }
}

/**
 * The panel's own requests on its Panel Assistant session: `panel_assistant/presence` restating its presence
 * request, and `panel_assistant/ha_read`. A read made while no session is open fails at once, or, when it asks to,
 * waits for the next one within its timeout; one sent on a session that ends fails. The transport owner is the only sender: it takes each frame
 * with [next] and hands every result frame to [result].
 */
internal class PanelAssistantSessionRequests(
    private val offer: () -> JSONObject?,
    private val onRestated: (token: String, offered: JSONObject?, code: String?) -> Unit = { _, _, _ -> },
) : PanelAssistantHaReads {
    val wake = Channel<Unit>(Channel.CONFLATED)

    private sealed interface Pending {
        class Read(val kind: String, val args: JSONObject, val answer: CompletableDeferred<JSONObject>) : Pending
        class Restate(val token: String, val offer: JSONObject?) : Pending
    }

    private val lock = Any()
    private var token: String? = null
    /** The request (without `held`) Panel Assistant holds for this session, as text: the hello's, or the last acknowledged. */
    private var stated: String? = null
    /** A restatement sent or queued and not yet answered. */
    private var restating: String? = null
    private val queue = ArrayDeque<Pending>()
    private val inflight = HashMap<Long, Pending>()

    /** The offer for a hello; never fails the hello. */
    fun helloOffer(): JSONObject? = runCatching(offer).getOrNull()

    /** A hello carrying [offered] was accepted as session [session]. */
    fun open(session: String, offered: JSONObject?) {
        synchronized(lock) {
            token = session
            stated = requestKey(offered)
            restating = null
        }
        restate()
        wake.trySend(Unit)
    }

    /** The session ended: every request sent on it fails, an unsent restatement is dropped (the next hello states it). */
    fun close() {
        val failed = synchronized(lock) {
            token = null
            stated = null
            restating = null
            queue.removeAll { it is Pending.Restate }
            inflight.values.toList().also { inflight.clear() }
        }
        failed.forEach { if (it is Pending.Read) it.answer.completeExceptionally(PanelAssistantReadException(PanelAssistantHaReads.CODE_SESSION_CLOSED)) }
    }

    /** The owner's presence inputs may have changed: state them on the open session when they differ. */
    fun restate() {
        val next = runCatching(offer).getOrNull()
        val key = requestKey(next)
        synchronized(lock) {
            val current = token ?: return
            if (key == (restating ?: stated)) return
            restating = key
            queue.removeAll { it is Pending.Restate }
            queue.addLast(Pending.Restate(current, next))
        }
        wake.trySend(Unit)
    }

    /** The next request frame to send as message [id] on session [session], or null. */
    fun next(id: Long, session: String): String? = synchronized(lock) {
        if (token != session) return null
        val pending = queue.removeFirstOrNull() ?: return null
        inflight[id] = pending
        when (pending) {
            is Pending.Read -> JSONObject(pending.args.toString())
                .put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_HA_READ)
                .put("session", session).put("kind", pending.kind)
            is Pending.Restate -> JSONObject()
                .put("id", id).put("type", PanelAssistantTransportProtocol.COMMAND_PRESENCE)
                .put("session", session).put("presence", pending.offer ?: JSONObject.NULL)
        }.toString()
    }

    /** True when [frame], the result for message [id], answered one of these requests. */
    fun result(id: Long, frame: JSONObject): Boolean {
        val pending = synchronized(lock) { inflight.remove(id) } ?: return false
        val success = frame.optString("type") == "result" && frame.opt("success") == true
        val code = if (success) null else
            (frame.optJSONObject("error")?.opt("code") as? String)?.takeIf { it.matches(CODE) }
                ?: PanelAssistantTransportProtocol.CODE_INVALID_FORMAT
        when (pending) {
            is Pending.Read -> if (code == null) {
                pending.answer.complete(frame.optJSONObject("result") ?: JSONObject())
            } else {
                pending.answer.completeExceptionally(PanelAssistantReadException(code))
            }
            is Pending.Restate -> {
                // Held only once acknowledged; a refusal leaves it unstated, so the next change states it again.
                synchronized(lock) {
                    val key = requestKey(pending.offer)
                    if (token == pending.token) {
                        if (code == null) stated = key
                        if (restating == key) restating = null
                    }
                }
                runCatching { onRestated(pending.token, pending.offer, code) }
            }
        }
        return true
    }

    override suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean): JSONObject {
        val pending = Pending.Read(kind, args, CompletableDeferred())
        synchronized(lock) {
            if (token == null && !waitForSession) throw PanelAssistantReadException(PanelAssistantHaReads.CODE_NO_SESSION)
            queue.addLast(pending)
        }
        wake.trySend(Unit)
        try {
            return withTimeout(timeoutMs) { pending.answer.await() }
        } catch (_: TimeoutCancellationException) {
            throw PanelAssistantReadException(PanelAssistantHaReads.CODE_TIMEOUT)
        } finally {
            synchronized(lock) {
                queue.remove(pending)
                inflight.entries.removeAll { it.value === pending }
            }
        }
    }

    private fun requestKey(offer: JSONObject?): String? = PanelAssistantPresenceStore.Request.of(offer)?.json()?.toString()

    private companion object {
        val CODE = Regex("^[a-z][a-z0-9_]{0,63}$")
    }
}
