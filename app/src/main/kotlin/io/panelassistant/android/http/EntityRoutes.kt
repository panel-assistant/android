package io.panelassistant.android.http

import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.Config
import io.panelassistant.android.commitDashboardManualEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.setDashboardEntityFilter
import java.io.IOException
import java.io.OutputStream
import java.io.Writer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class EntityRoutes(
    private val config: Config,
    private val entityLearning: EntityLearningManager,
    private val writeExport: (Writer) -> Unit = entityLearning::writeExportJson,
    private val onFilterChanged: () -> Unit,
) {
    fun mount(route: Route) {
        route.ops {
            // Experimental built-in-renderer entity filter. The exact ids are accepted at runtime
            // but never echoed, logged, or included in config exports; status is count+hash.
            get("/dashboard/entity-filter") {
                call.respondRestRead(entityFilterStatusJson(), ContentType.Application.Json)
            }
            get("/dashboard/entities") {
                call.respondRestRead(
                    entityLearning.entitiesJson(
                        call.request.queryParameters["q"].orEmpty(),
                        call.request.queryParameters["filter"] ?: "active",
                        call.request.queryParameters["limit"]?.toIntOrNull() ?: 100,
                        call.request.queryParameters["offset"]?.toIntOrNull() ?: 0,
                        call.request.queryParameters["sort"] ?: "entity_id",
                        call.request.queryParameters["dir"] ?: "asc",
                    ),
                    ContentType.Application.Json,
                )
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
                call.respondRestRead(response, ContentType.Application.Json)
            }
            get("/dashboard/entities/sync") { call.respondRestRead(entityLearning.statusJson(), ContentType.Application.Json) }
            get("/dashboard/entities/issues") {
                call.respondRestRead(entityLearning.issuesJson(), ContentType.Application.Json)
            }
            get("/dashboard/entities/export") { call.exportEntities() }
            localPost("/dashboard/entity-filter", name = "dashboard.entity_filter.set") { handleEntityFilterPost(call) }
            localPost("/dashboard/entities/issues", name = "dashboard.entities.issues.set") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                if (!obj.has("fingerprint") || !obj.has("ignored")) {
                    return@localPost call.respondText(
                        "fingerprint and ignored are required\n", status = HttpStatusCode.BadRequest,
                    )
                }
                val response = call.entityMutation { checkAdmission ->
                    entityLearning.setIssueIgnored(obj.optString("fingerprint"), obj.optBoolean("ignored"), checkAdmission)
                }?.getOrElse {
                    return@localPost call.respondText("invalid issue override: ${it.message}\n", status = HttpStatusCode.BadRequest)
                } ?: return@localPost
                call.respondText(response, ContentType.Application.Json)
            }
            localPost("/dashboard/entities/sync", name = "dashboard.entities.sync.set") {
                val started = call.entityMutation { entityLearning.syncNow("manual", it) }?.getOrThrow()
                    ?: return@localPost
                if (started) {
                    call.respondText(entityLearning.statusJson(), ContentType.Application.Json, HttpStatusCode.Accepted)
                } else call.respondText("synchronization already running\n", status = HttpStatusCode.Conflict)
            }
            localPost("/dashboard/entities/activate") {
                val obj = receiveEntityAdminJson(call, allowBlank = true) ?: return@localPost
                val response = call.entityMutation { entityLearning.activate(obj.optBoolean("confirm", false), it) }?.getOrElse {
                    return@localPost call.respondText("activation failed: ${it.message}\n", status = HttpStatusCode.BadRequest)
                } ?: return@localPost
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }
            localPost("/dashboard/entities/policy") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                if (!obj.has("auto_static") || !obj.has("auto_runtime")) {
                    return@localPost call.respondText("auto_static and auto_runtime are required\n", status = HttpStatusCode.BadRequest)
                }
                val response = call.entityMutation { checkAdmission ->
                    entityLearning.setPromotionPolicy(obj.optBoolean("auto_static"), obj.optBoolean("auto_runtime"), checkAdmission)
                }?.getOrElse {
                    return@localPost call.respondText("invalid policy: ${it.message}\n", status = HttpStatusCode.BadRequest)
                } ?: return@localPost
                call.respondText(response, ContentType.Application.Json)
            }
            localPost("/dashboard/entities/override") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                val response = call.entityMutation { checkAdmission ->
                    entityLearning.setOverride(
                        obj.optString("entity_id"), obj.optString("override"), obj.optBoolean("force", false),
                        checkAdmission,
                    )
                }?.getOrElse {
                    return@localPost call.respondText("invalid override: ${it.message}\n", status = HttpStatusCode.BadRequest)
                } ?: return@localPost
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }
            localPost("/dashboard/entities/overrides") {
                val obj = receiveEntityAdminJson(call) ?: return@localPost
                val ids = obj.optJSONArray("entity_ids")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }
                }.orEmpty()
                val response = call.entityMutation { checkAdmission ->
                    entityLearning.setOverrides(
                        ids, obj.optBoolean("all_candidates", false), obj.optString("override"), obj.optBoolean("force", false),
                        checkAdmission,
                    )
                }?.getOrElse {
                    return@localPost call.respondText("invalid bulk override: ${it.message}\n", status = HttpStatusCode.BadRequest)
                } ?: return@localPost
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }
            localPost("/dashboard/entities/reset") {
                val obj = receiveEntityAdminJson(call, allowBlank = true) ?: return@localPost
                val response = call.entityMutation { checkAdmission ->
                    entityLearning.resetEvidence(
                        confirm = obj.optBoolean("confirm", false),
                        clearFilter = obj.optBoolean("clear_filter", false),
                        checkAdmission = checkAdmission,
                    )
                }?.getOrElse {
                    return@localPost call.respondText("reset failed: ${it.message}\n", status = HttpStatusCode.Conflict)
                } ?: return@localPost
                val status = if (JSONObject(response).optBoolean("confirmation_required")) HttpStatusCode.Conflict else HttpStatusCode.OK
                call.respondText(response, ContentType.Application.Json, status)
            }

        }
    }

    private suspend fun OpCall.exportEntities() {
        val admit = origin.admitsExecution
        if (!admit()) return refuseRestOptOut()
        response.headers.append("Content-Disposition", "attachment; filename=ha-paneld-entities.json")
        if (http == null) {
            respondTextWriter(ContentType.Application.Json) { writeExport(this) }
            return
        }
        respondOutputStream(ContentType.Application.Json) {
            entityExportAdmission(admit)
            val stream = this
            // Check the encoded chunks, including the encoder's final buffered write on close.
            val admittedStream = object : OutputStream() {
                override fun write(value: Int) {
                    entityExportAdmission(admit)
                    stream.write(value)
                }

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    entityExportAdmission(admit)
                    stream.write(bytes, offset, length)
                }

                override fun flush() {
                    entityExportAdmission(admit)
                    stream.flush()
                }
            }
            admittedStream.writer(Charsets.UTF_8).use(writeExport)
        }
    }

    private fun OpRoutes.localPost(path: String, name: String? = null, body: suspend OpContext.() -> Unit) {
        post(path, name) {
            if (config.dashboardEntityServerManaged) {
                call.respondText("entity filter is managed by Panel Assistant\n", status = HttpStatusCode.Conflict)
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

    /** Replace/toggle the complete experimental allow-list. Existing state supplies omitted fields,
     *  making `{\"enabled\":false}` a cheap A/B switch while the list remains stored on the panel. */
    private suspend fun handleEntityFilterPost(call: OpCall) {
        val body = when (val receipt = receiveBoundedBody(call, EntityFilterProtocol.MAX_API_BODY_BYTES.toLong())) {
            is BoundedBodyReceipt.Received -> String(receipt.bytes, Charsets.UTF_8)
            BoundedBodyReceipt.TooLarge -> {
                call.respondText("request too large\n", status = HttpStatusCode.PayloadTooLarge)
                return
            }
            BoundedBodyReceipt.TimedOut -> {
                call.respondText("request timeout\n", status = HttpStatusCode.RequestTimeout)
                return
            }
        }
        val update = runCatching { EntityFilterProtocol.parseUpdate(body) }
            .getOrElse {
                call.respondText("invalid entity filter: ${it.message}\n", status = HttpStatusCode.BadRequest)
                return
            }
        if (update.mode == "automatic") {
            val requested = update.enabled ?: true
            val committed = entityLearning.setEnabled(requested, call.origin.admitsExecution)
                ?: return call.refuseRestOptOut()
            if (!committed) {
                call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
                return
            }
            call.respondText(entityFilterStatusJson(), ContentType.Application.Json)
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
            config.synchronizedTransaction {
                if (!call.origin.admitsExecution()) return@synchronizedTransaction null
                if (update.mode == "manual" || update.entityIds != null) {
                    config.commitDashboardManualEntityFilter(enabled, ids)
                } else {
                    config.setDashboardEntityFilter(enabled, ids)
                }
            }
        } ?: return call.refuseRestOptOut()
        if (!committed) {
            call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
            return
        }
        call.respondText(entityFilterStatusJson(), ContentType.Application.Json)
        onFilterChanged()
    }
}

private fun entityExportAdmission(admit: () -> Boolean) {
    if (!admit()) throw IOException("Entity export delivery authority was revoked")
}

private class EntityRestAuthorityRevoked : RuntimeException()

private suspend fun <T> OpCall.entityMutation(mutate: (() -> Unit) -> T): Result<T>? {
    val result = runCatching {
        mutate { if (!origin.admitsExecution()) throw EntityRestAuthorityRevoked() }
    }
    if (result.exceptionOrNull() is EntityRestAuthorityRevoked) {
        refuseRestOptOut()
        return null
    }
    return result
}
