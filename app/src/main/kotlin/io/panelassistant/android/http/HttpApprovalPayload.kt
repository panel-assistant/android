package io.panelassistant.android.http

import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.security.SensitiveOperation
import io.panelassistant.android.util.Json
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import java.security.MessageDigest

/**
 * Canonical approval payload for a materialized HTTP request. Distinct query-name order is not
 * semantically significant, but duplicate value order is because Ktor's first-value lookup can
 * affect behavior. Group by name while retaining each value list's order, then length-frame every
 * field and collection count so no name/value grouping can share an approval accidentally.
 */
internal fun exactHttpApprovalPayload(
    method: String,
    path: String,
    parameters: List<Pair<String, String>>,
    bodyDigest: String,
): String = buildString {
    fun frame(value: String) {
        append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
    }

    val grouped = parameters.groupBy({ it.first }, { it.second }).toSortedMap()
    frame(method.uppercase())
    frame(path)
    frame(grouped.size.toString())
    grouped.forEach { (name, values) ->
        frame(name)
        frame(values.size.toString())
        values.forEach(::frame)
    }
    frame(bodyDigest)
}

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { "%02x".format(it) }

/**
 * Ask for the owner's one-shot Guard DB approval on the panel, bound to this call's direct peer and [payload]. Until
 * it is given, answer the 202 approval challenge and return false; the caller stops there.
 */
internal suspend fun ApplicationCall.approvedOnPanel(broker: ApprovalBroker, payload: String, summary: String): Boolean {
    val (decision, id) = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, request.origin.remoteAddress, payload, summary)
    if (decision == ApprovalBroker.Decision.APPROVED) return true
    respondText(approvalRequiredBody(id), ContentType.Application.Json, HttpStatusCode.Accepted)
    return false
}

internal fun exactHttpApprovalPayload(call: ApplicationCall, bodyDigest: String): String =
    exactHttpApprovalPayload(
        method = call.request.httpMethod.value,
        path = call.request.uri.substringBefore('?'),
        parameters = call.request.queryParameters.entries()
            .flatMap { (name, values) -> values.map { name to it } },
        bodyDigest = bodyDigest,
    )

private fun approvalRequiredBody(id: String): String =
    "{\"ok\":false,\"error\":\"approval-required\",\"approval_id\":${Json.str(id)}," +
        "\"message\":\"Approve this request physically on the panel, then retry it; it cannot be approved remotely.\"}"
