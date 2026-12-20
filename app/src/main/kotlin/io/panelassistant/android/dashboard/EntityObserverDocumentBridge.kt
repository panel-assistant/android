package io.panelassistant.android.dashboard

import io.panelassistant.android.DashboardEntityGate
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverFactory
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * An uninstalled document channel around one captured native observer port. The trusted host must
 * supply [document] prospectively to that document; there is deliberately no unkeyed attach RPC.
 */
internal class EntityObserverDocumentBridge private constructor(
    private val port: PanelAssistantFilterObserverPort,
    private val appliedCapture: EntityFilterAppliedEvidence.Capture? = null,
    val grantLife: String? = null,
) {
    val document: String = UUID.randomUUID().toString()
    private val lock = Any()
    private var closed = false
    private var lastId = 0L
    private val pending = LinkedHashMap<Long, Deferred<String>>()

    /** Wrong-document messages have no effects, including on this document's pending work. */
    suspend fun receive(raw: String): String? {
        val message = parse(raw) ?: return null
        if (message.opt("document") != document) return null
        val id = integer(message.opt("id"))?.takeIf { it > 0 } ?: return null
        val command = command(message) ?: return synchronized(lock) {
            val category = if (closed) "closed" else "invalid_request"
            if (!closed && id > lastId) lastId = id
            error(id, category)
        }
        if (command.method == "close") {
            val refusal = synchronized(lock) {
                when {
                    closed -> "closed"
                    id <= lastId -> "invalid_request"
                    else -> { lastId = id; null }
                }
            }
            if (refusal != null) return error(id, refusal)
            close()
            return result(id, null)
        }

        return coroutineScope {
            var refusal: String? = null
            val task = synchronized(lock) {
                when {
                    closed -> { refusal = "closed"; null }
                    id <= lastId -> { refusal = "invalid_request"; null }
                    else -> {
                        lastId = id
                        if (pending.size >= MAX_PENDING) {
                            refusal = "busy"
                            null
                        } else {
                            // Register a lazy child before it can suspend or reentrantly close us.
                            async(start = CoroutineStart.LAZY) { execute(id, command) }.also { pending[id] = it }
                        }
                    }
                }
            } ?: return@coroutineScope error(id, refusal!!)
            try {
                task.start()
                task.await()
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                if (synchronized(lock) { closed }) error(id, "closed") else throw cancelled
            } finally {
                synchronized(lock) { if (pending[id] === task) pending.remove(id) }
            }
        }
    }

    /** Cancels this channel's children and port, never the caller's job or a successor document. */
    fun close() {
        val children = synchronized(lock) {
            if (closed) return
            closed = true
            pending.values.toList().also { pending.clear() }
        }
        try {
            // Revoke this document's status before cancellation can run native continuations.
            appliedCapture?.close()
        } finally {
            try {
                children.forEach { it.cancel() }
            } finally {
                port.close()
            }
        }
    }

    private data class Command(
        val method: String,
        val params: JSONObject,
        val cohort: PanelAssistantFilterLoadOwner.MountedCohort? = null,
    )
    private data class NativeResult(val value: JSONObject?)

    private suspend fun execute(id: Long, command: Command): String {
        currentCoroutineContext().ensureActive()
        if (synchronized(lock) { closed }) return error(id, "closed")
        return try {
            val params = command.params
            val value = when (command.method) {
                "begin" -> {
                    val ready = withTimeoutOrNull(BEGIN_TIMEOUT_MS) {
                        NativeResult(port.begin(params.getString("request"), params.getString("dashboard"), params.getString("view")))
                    } ?: return error(id, "timeout")
                    ready.value
                }
                "capture" -> {
                    val source = params.getJSONObject("source")
                    port.capture(params.getString("handle"), PanelAssistantFilterLoadOwner.SourceIdentity(
                        source.getString("version"), source.getString("hash"),
                    ))
                }
                "callback" -> port.callback(params.getString("handle"), params.getString("raw"))
                "cohort" -> port.cohort(params.getString("handle"), requireNotNull(command.cohort))
                "sourceError" -> port.sourceError(params.getString("handle"))
                else -> return error(id, "invalid_request")
            }
            currentCoroutineContext().ensureActive()
            if (synchronized(lock) { closed }) error(id, "closed") else result(id, value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error(id, "failed")
        }
    }

    private fun result(id: Long, value: JSONObject?): String = reply(id, "result", value ?: JSONObject.NULL)
    private fun error(id: Long, category: String): String = reply(id, "error", category)
    private fun reply(id: Long, key: String, value: Any): String {
        val encoded = JSONObject().put("v", 1).put("document", document).put("id", id).put(key, value).toString()
        if (encoded.length <= MAX_REPLY_CHARS) return encoded
        close()
        return JSONObject().put("v", 1).put("document", document).put("id", id).put("error", "failed").toString()
    }

    private fun command(message: JSONObject): Command? {
        if (message.keys().asSequence().toSet() != setOf("v", "document", "id", "method", "params") || integer(message.opt("v")) != 1L) return null
        val method = message.opt("method") as? String ?: return null
        val params = message.opt("params") as? JSONObject ?: return null
        val keys = params.keys().asSequence().toSet()
        fun string(key: String, max: Int, empty: Boolean = false): Boolean =
            (params.opt(key) as? String)?.let { it.length in (if (empty) 0 else 1)..max } == true
        if (method == "cohort") {
            if (keys != setOf("handle", "slot", "generation", "library", "ids") || !string("handle", 256)) return null
            val cohort = mountedCohort(params) ?: return null
            return Command(method, params, cohort)
        }
        val valid = when (method) {
            "begin" -> keys == setOf("request", "dashboard", "view") && string("request", 128) &&
                string("dashboard", 64) && string("view", 255, empty = true)
            "capture" -> {
                val source = params.opt("source") as? JSONObject
                keys == setOf("handle", "source") && string("handle", 256) && source != null &&
                    source.keys().asSequence().toSet() == setOf("version", "hash") &&
                    source.opt("version") == "pa-lovelace-source-v1" &&
                    (source.opt("hash") as? String)?.matches(SOURCE_HASH) == true
            }
            "callback" -> keys == setOf("handle", "raw") && string("handle", 256) && params.opt("raw") is String
            "sourceError" -> keys in setOf(setOf("handle"), setOf("handle", "error")) && string("handle", 256) &&
                (!params.has("error") || string("error", 256, empty = true))
            "close" -> keys.isEmpty()
            else -> false
        }
        return if (valid) Command(method, params) else null
    }

    private fun mountedCohort(params: JSONObject): PanelAssistantFilterLoadOwner.MountedCohort? {
        val slot = params.opt("slot") as? String ?: return null
        val generation = integer(params.opt("generation")) ?: return null
        val library = params.opt("library") as? String ?: return null
        val array = params.opt("ids") as? JSONArray ?: return null
        if (array.length() !in 1..PanelAssistantFilterLoadOwner.MAX_COHORT_IDS) return null
        val ids = List(array.length()) { array.opt(it) as? String ?: return null }
        return try {
            PanelAssistantFilterLoadOwner.MountedCohort(slot, generation, library, ids)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun parse(raw: String): JSONObject? {
        if (raw.length > MAX_RPC_CHARS || !shallowJson(raw)) return null
        return try { JSONObject(raw) } catch (_: Exception) { null }
    }

    private fun shallowJson(raw: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (char in raw) {
            if (escaped) escaped = false
            else if (quoted && char == '\\') escaped = true
            else if (char == '"') quoted = !quoted
            else if (!quoted && (char == '{' || char == '[')) {
                if (++depth > 8) return false
            } else if (!quoted && (char == '}' || char == ']')) {
                if (--depth < 0) return false
            }
        }
        return !quoted && depth == 0
    }

    companion object {
        const val MAX_RPC_CHARS = 400_000
        const val MAX_REPLY_CHARS = 8_192
        const val MAX_PENDING = 8
        const val BEGIN_TIMEOUT_MS = 1_800L
        private const val MAX_SAFE = 9_007_199_254_740_991L
        private val SOURCE_HASH = Regex("^[a-f0-9]{64}$")

        fun create(
            owner: PanelAssistantTransportOwner,
            applied: () -> PanelAssistantFilterReporter.Applied?,
        ): EntityObserverDocumentBridge? = owner.createFilterObserver(applied)?.let { create(it) }

        /** Captures one prospective installation and one native publication for this document. */
        fun create(
            gate: DashboardEntityGate,
            expectedLease: EntityFilterTelemetry.Lease?,
            nativeFactory: PanelAssistantFilterObserverFactory? = PanelAssistantFilterObserverRuntime.captureFactory(),
        ): EntityObserverDocumentBridge? {
            nativeFactory ?: return null
            val capture = gate.captureObserverApplied(expectedLease) ?: return null
            return create(nativeFactory, capture)
        }

        /** Both dependencies retain the same service publication for this exact document lease. */
        fun create(
            gate: DashboardEntityGate,
            expectedLease: EntityFilterTelemetry.Lease?,
            dependencies: PanelAssistantFilterObserverRuntime.CapturedDependencies,
        ): EntityObserverDocumentBridge? {
            val capture = gate.captureObserverApplied(expectedLease, dependencies.appliedAuthority) ?: return null
            return create(dependencies.factory, capture, dependencies.grantLife)
        }

        private fun create(
            nativeFactory: PanelAssistantFilterObserverFactory,
            capture: EntityFilterAppliedEvidence.Capture,
            grantLife: String? = null,
        ): EntityObserverDocumentBridge? {
            return try {
                val port = nativeFactory(capture)
                if (port == null) {
                    capture.close()
                    null
                } else EntityObserverDocumentBridge(port, capture, grantLife)
            } catch (_: Exception) {
                runCatching { capture.close() }
                null
            }
        }

        /** Takes custody of one prospectively captured port; teardown never resolves another factory. */
        fun create(port: PanelAssistantFilterObserverPort): EntityObserverDocumentBridge = EntityObserverDocumentBridge(port)

        private fun integer(value: Any?): Long? = when (value) {
            is Int -> value.toLong().takeIf { it >= 0 }
            is Long -> value.takeIf { it in 0..MAX_SAFE }
            else -> null
        }
    }
}
