package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.panelassistant.android.RestApiAuthorization
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.ByteLimitExceeded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A paired Core can replace its certificate over an ADB loopback stream when TLS prevents a session. */
internal fun Route.haCertificateRecoveryRoute(
    proof: RestApiProof,
    directPeer: (ApplicationCall) -> String,
    authorization: () -> RestApiAuthorization,
    applySettings: suspend (Map<String, String>, () -> Boolean) -> String?,
) {
    post(HA_CERTIFICATE_RECOVERY_TARGET) {
        val source = RestApiGate.literal(directPeer(call))
        if (source == null || !source.isLoopbackAddress) {
            call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
            return@post
        }
        val body = try {
            withContext(Dispatchers.IO) {
                call.receiveStream().use { BoundedStreams.readBytes(it, 16 * 1024L) }
            }
        } catch (_: ByteLimitExceeded) {
            call.respondText("certificate bundle is too large", status = HttpStatusCode.PayloadTooLarge)
            return@post
        }
        val admit = proof.certificateRecoveryAdmission(call, source, body, authorization)
        if (admit == null) {
            call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
            return@post
        }
        val bundle = body.toString(Charsets.UTF_8)
        if (bundle.isBlank() || applySettings(mapOf(HaTrustedCertificatesAdmission.KEY to bundle), admit) != null) {
            val status = if (admit()) HttpStatusCode.UnprocessableEntity else HttpStatusCode.Forbidden
            call.respondText("certificate recovery refused", status = status)
            return@post
        }
        call.respondText("""{"status":"saved"}""", ContentType.Application.Json)
    }
}
