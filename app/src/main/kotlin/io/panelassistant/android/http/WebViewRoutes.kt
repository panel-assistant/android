package io.panelassistant.android.http

import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.util.WebViewUpdate
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun PublicVendorMetadata.filterWebViewObservation(observation: JSONObject) {
    if (!observation.isNull("profile_id")) {
        observation.put("profile_id", vendorText(observation.getString("profile_id")) ?: "?")
    }
    for (key in listOf("provider", "process_provider")) {
        val provider = observation.optJSONObject(key) ?: continue
        val version = provider.opt("version_name") as? String ?: continue
        provider.put("version_name", vendorText(version) ?: JSONObject.NULL)
    }
}

/** Owner-started provider operation; the native session calls the same owner with its own admission, and only it may offer Home Assistant's copy of the pin (`args.blob`). */
internal fun Route.webViewRoutes(
    owner: WebViewUpdate,
    publicMetadata: () -> PublicVendorMetadata = { PublicVendorMetadata.from(null, emptyList()) },
) = ops {
    fun publicBody(observation: JSONObject): String {
        publicMetadata().filterWebViewObservation(observation)
        return observation.toString()
    }

    get("/webview", name = "webview.observe") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondText(withContext(Dispatchers.IO) {
            publicBody(owner.observe())
        }, ContentType.Application.Json)
    }
    post("/webview", name = "webview.install") {
        val parameters = receiveBoundedConfigParameters(call, 1024L) ?: return@post
        val answer = withContext(Dispatchers.IO) {
            if (!call.origin.admitsExecution()) return@withContext null
            val reply = owner.install(
                parameters["request_id"], parameters["artifact_sha256"],
                admit = call.origin.admitsRestExecution,
            )
            if (reply.status == HttpStatusCode.Forbidden.value) return@withContext null
            HttpStatusCode.fromValue(reply.status) to publicBody(reply.body)
        } ?: return@post call.refuseRestOptOut()
        val (status, body) = answer
        call.respondText(body, ContentType.Application.Json, status)
    }
}
