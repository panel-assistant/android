package io.panelassistant.android.http

import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.BuildConfig
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.commitDashboardManualEntityFilter
import io.panelassistant.android.dashboard.EntityEditAwaitingIdentification
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.logship.LogCapture
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.setDashboardEntityFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class EntityRoutes(
    private val config: Config,
    private val entityLearning: EntityLearningManager,
    private val onFilterChanged: () -> Unit,
) {
    fun mount(route: Route) {
        route.ops {
            // Built-in-renderer entity filter. The exact ids are accepted at runtime
            // but never echoed, logged, or included in config exports; status is count+hash.
            get("/dashboard/entity-filter") {
                val body = call.learner { entityFilterStatusJson() } ?: return@get
                call.respondText(body, ContentType.Application.Json)
            }
            get("/dashboard/entities") {
                val query = call.request.queryParameters
                val body = call.learner {
                    entityLearning.entitiesJson(
                        query["q"].orEmpty(),
                        query["filter"] ?: "active",
                        query["limit"]?.toIntOrNull() ?: 100,
                        query["offset"]?.toIntOrNull() ?: 0,
                        query["sort"] ?: "entity_id",
                        query["dir"] ?: "asc",
                    )
                } ?: return@get
                call.respondText(body, ContentType.Application.Json)
            }
            get("/dashboard/entities/sync") {
                val body = call.learner { entityLearning.statusJson() } ?: return@get
                call.respondText(body, ContentType.Application.Json)
            }
            get("/dashboard/entities/evidence") {
                val query = call.request.queryParameters
                val custody = query.getAll("custody")
                val firstSet = query.getAll("first_set")
                val firstSetArgs = call.args?.takeIf { it.has("first_set") }
                if (query.names().any { it != "custody" && it != "first_set" } ||
                    (custody != null && custody != listOf("true") && custody != listOf("false")) ||
                    (firstSetArgs != null && (firstSetArgs.length() != 1 || firstSetArgs.opt("first_set") != true)) ||
                    (firstSet != null && (firstSet != listOf("true") || custody != null))) {
                    return@get call.respondText("query arguments are not accepted\n", status = HttpStatusCode.BadRequest)
                }
                val response = withContext(Dispatchers.IO) {
                    if (firstSet != null) entityLearning.firstSetEvidenceJson()
                    else entityLearning.evidenceJson(custody?.single() == "true")
                }
                call.respondText(response, ContentType.Application.Json)
            }
            get("/dashboard/entities/issues") {
                val body = call.learner { entityLearning.issuesJson() } ?: return@get
                call.respondText(body, ContentType.Application.Json)
            }
            get("/dashboard/entities/export") {
                // Setup failures are answered before the response starts, and before the attachment name, so a
                // plain link never saves the error under the export's file name. Another door (the sidebar relay,
                // the stub socket) sends its answer whole, so there the export is written first and a store
                // failure part-way is answered too. Over HTTP the export streams; a store failure after the first
                // byte cannot change the status any more, and the stream ends short.
                val write = call.learner { entityLearning.prepareExport() } ?: return@get
                val buffered = if (call.http == null) call.learner { java.io.StringWriter().also(write).toString() } ?: return@get else null
                call.response.headers.append("Content-Disposition", "attachment; filename=ha-paneld-entities.json")
                if (buffered != null) call.respondText(buffered, ContentType.Application.Json)
                else call.respondTextWriter(ContentType.Application.Json) { write(this) }
            }
            if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) return@ops
            localPost("/dashboard/entity-filter", name = "dashboard.entity_filter.set") { handleEntityFilterPost(call) }
            localPost("/dashboard/entities/issues", name = "dashboard.entities.issues.set") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                if (!obj.has("fingerprint") || !obj.has("ignored")) {
                    return@localPost call.respondText(
                        "fingerprint and ignored are required\n", status = HttpStatusCode.BadRequest,
                    )
                }
                val response = runCatching {
                    entityLearning.setIssueIgnored(obj.optString("fingerprint"), obj.optBoolean("ignored"))
                }.getOrElse {
                    return@localPost call.respondText("${redactedMessage(it)}\n", status = HttpStatusCode.BadRequest)
                }
                call.respondText(response, ContentType.Application.Json)
            }
            localPost("/dashboard/entities/sync", name = "dashboard.entities.sync.set") {
                val started = call.learner { entityLearning.syncNow("manual") } ?: return@localPost
                if (!started) return@localPost call.respondText("synchronization already running\n", status = HttpStatusCode.Conflict)
                // The scan is running: a status that cannot be read says so without calling the scan failed.
                val body = try {
                    entityLearning.statusJson()
                } catch (error: Throwable) {
                    if (!learnerFailureIsAnswerable(error)) throw error
                    Log.w(TAG, "entity status after a started scan failed: ${redactedTrace(error)}")
                    learnerFailureJson(error)
                }
                call.respondText(body, ContentType.Application.Json, HttpStatusCode.Accepted)
            }
            localPost("/dashboard/entities/activate") {
                val obj = receiveEntityAdminJson(call, allowBlank = true) ?: return@localPost
                val response = runCatching { entityLearning.activate(obj.optBoolean("confirm", false)) }.getOrElse {
                    return@localPost call.respondText("${redactedMessage(it)}\n", status = HttpStatusCode.BadRequest)
                }
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }
            localPost("/dashboard/entities/policy") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                if (!obj.has("auto_static") || !obj.has("auto_runtime")) {
                    return@localPost call.respondText("auto_static and auto_runtime are required\n", status = HttpStatusCode.BadRequest)
                }
                val response = runCatching {
                    entityLearning.setPromotionPolicy(obj.optBoolean("auto_static"), obj.optBoolean("auto_runtime"))
                }.getOrElse {
                    return@localPost call.respondText("${redactedMessage(it)}\n", status = HttpStatusCode.BadRequest)
                }
                call.respondText(response, ContentType.Application.Json)
            }
            localPost("/dashboard/entities/override") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                val response = runCatching {
                    entityLearning.setOverride(
                        obj.optString("entity_id"), obj.optString("override"), obj.optBoolean("force", false),
                    )
                }.getOrElse {
                    if (it is EntityEditAwaitingIdentification) return@localPost call.respondText("${it.message}\n", status = HttpStatusCode.Conflict)
                    return@localPost call.respondText("invalid override: ${redactedMessage(it)}\n", status = HttpStatusCode.BadRequest)
                }
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }
            localPost("/dashboard/entities/overrides") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                val ids = obj.optJSONArray("entity_ids")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }
                }.orEmpty()
                val response = runCatching {
                    entityLearning.setOverrides(
                        ids, obj.optBoolean("all_candidates", false), obj.optString("override"), obj.optBoolean("force", false),
                    )
                }.getOrElse {
                    if (it is EntityEditAwaitingIdentification) return@localPost call.respondText("${it.message}\n", status = HttpStatusCode.Conflict)
                    return@localPost call.respondText("invalid bulk override: ${redactedMessage(it)}\n", status = HttpStatusCode.BadRequest)
                }
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }
            localPost("/dashboard/entities/reset") {
                val obj = receiveEntityAdminJson(call, allowBlank = true) ?: return@localPost
                val response = runCatching {
                    entityLearning.resetEvidence(
                        confirm = obj.optBoolean("confirm", false),
                        clearFilter = obj.optBoolean("clear_filter", false),
                    )
                }.getOrElse {
                    return@localPost call.respondText("${redactedMessage(it)}\n", status = HttpStatusCode.Conflict)
                }
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }

        }
    }

    private fun OpRoutes.localPost(path: String, name: String? = null, body: suspend OpContext.() -> Unit) {
        post(path, name) {
            if (config.dashboardEntityServerManaged) {
                call.respondText(
                    """{"error":"managed_by_panel_assistant","message":"entity filter is managed by Panel Assistant"}""",
                    ContentType.Application.Json, HttpStatusCode.Conflict,
                )
            } else body()
        }
    }

    private fun entityFilterStatusJson(): String {
        val ids = runCatching { EntityFilterProtocol.normalize(config.dashboardEntityFilterIds) }
            .getOrDefault(emptyList())
        val hash = EntityFilterProtocol.hash(ids)
        return "{" +
            "\"enabled\":${config.dashboardEntityFilterEnabled}," +
            "\"entity_count\":${ids.size},\"filter_hash\":\"$hash\"," +
            "\"runtime\":${EntityFilterTelemetry.json()},\"learning\":${entityLearning.statusJson()}}"
    }

    /** Replace/toggle the complete allow-list. Existing state supplies omitted fields,
     *  making `{\"enabled\":false}` a cheap A/B switch while the list remains stored on the panel. */
    private suspend fun handleEntityFilterPost(call: OpCall) {
        val body = when (val receipt = receiveBoundedBody(call, EntityFilterProtocol.MAX_API_BODY_BYTES.toLong())) {
            is BoundedBodyReceipt.Received -> String(receipt.bytes, Charsets.UTF_8)
            BoundedBodyReceipt.TooLarge -> {
                call.respondText("request too large\n", status = HttpStatusCode.PayloadTooLarge)
                return
            }
            BoundedBodyReceipt.TimedOut -> {
                call.respondText("The panel did not receive the whole request in time. Check the network connection, then try again.\n", status = HttpStatusCode.RequestTimeout)
                return
            }
        }
        val update = runCatching { EntityFilterProtocol.parseUpdate(body) }
            .getOrElse {
                call.respondText("invalid entity filter: ${redactedMessage(it)}\n", status = HttpStatusCode.BadRequest)
                return
            }
        if (update.mode == "automatic") {
            val requested = update.enabled ?: true
            val enabled = call.learner { entityLearning.setEnabled(requested) } ?: return
            if (!enabled) {
                call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
                return
            }
            val status = call.learner { entityFilterStatusJson() } ?: return
            call.respondText(status, ContentType.Application.Json)
            return
        }
        val ids = update.entityIds ?: config.dashboardEntityFilterIds
        val enabled = update.enabled ?: config.dashboardEntityFilterEnabled
        if (update.entityIds != null && ids.isEmpty()) {
            call.respondText("entity_ids must contain at least one valid entity\n", status = HttpStatusCode.BadRequest)
            return
        }
        if (enabled && ids.isEmpty()) {
            call.respondText("entity_ids required when enabled\n", status = HttpStatusCode.BadRequest)
            return
        }
        val committed = withContext(Dispatchers.IO) {
            if (update.mode == "manual" || update.entityIds != null) {
                config.commitDashboardManualEntityFilter(enabled, ids)
            } else {
                config.setDashboardEntityFilter(enabled, ids)
            }
        }
        if (!committed) {
            call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
            return
        }
        onFilterChanged()
        val status = call.learner { entityFilterStatusJson() } ?: return
        call.respondText(status, ContentType.Application.Json)
    }

    /**
     * [read]'s value, or null once the learner's failure has been answered. The learner opens its
     * catalogue and binds its target lazily, on the request thread, so a throw there reached the page
     * as a bare 500 with no body: an empty status, empty lists and a scan that did not start, with
     * nothing to say why. The answer names the failure, and the log keeps its stack.
     */
    private suspend fun <T> OpCall.learner(read: () -> T): T? = try {
        read()
    } catch (error: Throwable) {
        if (!learnerFailureIsAnswerable(error)) throw error
        Log.w(TAG, "entity learning request failed: ${redactedTrace(error)}")
        respondText(learnerFailureJson(error), ContentType.Application.Json, HttpStatusCode.InternalServerError)
        null
    }

    private companion object {
        const val TAG = "EntityRoutes"
    }
}

/**
 * A learner failure the route answers: anything but cancellation and the virtual machine's own failures. Its
 * lazy setup can also fail with a linkage or initializer error, which must not leave a bare 500 either.
 */
internal fun learnerFailureIsAnswerable(error: Throwable): Boolean =
    error !is CancellationException && error !is VirtualMachineError

internal fun learnerFailureJson(error: Throwable): String = JSONObject()
    .put("error", "entity_learning_failed")
    .put("message", "Entity learning failed: ${error.javaClass.simpleName}: ${error.message?.let(LogCapture::redact) ?: "no detail"}")
    .toString()

/**
 * A failure's message as a route may answer it. The learner's setup parses stored Home Assistant addresses, and a
 * parser's message can quote its input: the log's redaction removes credentials and tokens it could carry.
 */
internal fun redactedMessage(error: Throwable): String = LogCapture.redact(error.message.toString())

/** A failure's stack trace with every message in its cause chain redacted, as the panel's log receives it. */
internal fun redactedTrace(error: Throwable): String = LogCapture.redact(error.stackTraceToString())
