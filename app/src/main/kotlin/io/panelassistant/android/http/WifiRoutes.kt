package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.panelassistant.android.control.WifiForgetOutcome
import io.panelassistant.android.control.WifiJoinOutcome
import io.panelassistant.android.control.WifiJoinRequest
import io.panelassistant.android.control.WifiSecurity
import io.panelassistant.android.control.WifiSetupController
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.ByteLimitExceeded
import io.panelassistant.android.util.isLoopbackPeer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_WIFI_REQUEST_BYTES = 4096
private val ALLOWED_JOIN_KEYS = setOf("ssid", "security", "password", "hidden")
private val ALLOWED_FORGET_KEYS = setOf("net_id")

/**
 * Loopback-only HTTP routes for Wi-Fi scan and join (`/api/v1/wifi/status`, `/scan`, `/join`, `/forget`).
 *
 * Intentionally NOT wrapped in `ops {}` so Home Assistant's remote management transport cannot
 * invoke them, and strictly gated on [isLoopbackPeer] so Wi-Fi credentials never travel over the
 * LAN even when REST API is enabled. Every response sets `Cache-Control: no-store`.
 */
internal fun Route.wifiRoutes(
    wifi: WifiSetupController,
    directPeer: (ApplicationCall) -> String,
) {
    get("/wifi/status") {
        if (!requireLoopbackWifi(call, directPeer)) return@get
        val rawNetId = call.request.queryParameters["net_id"]
        val requestedNetId = if (rawNetId == null) {
            null
        } else {
            val parsed = rawNetId.toIntOrNull()
            if (parsed == null || parsed < 0) {
                return@get call.respondText(
                    """{"error":"invalid_net_id"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }
            parsed
        }
        val snap = withContext(Dispatchers.IO) { wifi.status(requestedNetId) }
        val body = JSONObject()
            .put("supported", snap.capabilities.supported)
            .put("sdk", snap.capabilities.sdkInt)
            .put("securities", JSONArray(snap.capabilities.securities.map { it.wireValue }))
            .put("hidden_supported", snap.capabilities.hiddenSupported)
            .put("wifi_enabled", snap.wifiEnabled)
            .put("connected", snap.connected)
            .put("connected_ssid", snap.connectedSsid ?: JSONObject.NULL)
            .put("connected_net_id", snap.connectedNetId ?: JSONObject.NULL)
            .put("supplicant_state", snap.supplicantState)
            .put("wrong_password", snap.wrongPassword)
            .toString()
        call.respondText(body, ContentType.Application.Json)
    }

    post("/wifi/scan") {
        if (!requireLoopbackWifi(call, directPeer)) return@post
        if (!wifi.capabilities().supported) {
            return@post call.respondText(
                """{"error":"unsupported"}""",
                ContentType.Application.Json,
                HttpStatusCode.NotImplemented,
            )
        }
        val result = withContext(Dispatchers.IO) { wifi.scan() }
        if (!result.ok) {
            return@post call.respondText(
                """{"error":"scan_failed"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadGateway,
            )
        }
        val networks = JSONArray()
        for (net in result.networks) {
            networks.put(
                JSONObject()
                    .put("ssid", net.ssid)
                    .put("rssi", net.rssiDbm)
                    .put("security", net.security.wireValue),
            )
        }
        val body = JSONObject()
            .put("ok", true)
            .put("scan_restricted", result.scanRestricted)
            .put("networks", networks)
            .toString()
        call.respondText(body, ContentType.Application.Json)
    }

    post("/wifi/join") {
        if (!requireLoopbackWifi(call, directPeer)) return@post
        if (!wifi.capabilities().supported) {
            return@post call.respondText(
                """{"error":"unsupported"}""",
                ContentType.Application.Json,
                HttpStatusCode.NotImplemented,
            )
        }
        val json = readBoundedJsonObject(call) ?: return@post
        val request = parseJoinPayload(json) ?: return@post call.respondText(
            """{"error":"invalid_wifi_payload"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        val outcome = withContext(Dispatchers.IO) { wifi.join(request) }
        when (outcome) {
            is WifiJoinOutcome.Initiated -> {
                val body = JSONObject()
                    .put("ok", true)
                    .put("status", "initiated")
                    .put("mode", outcome.mode.wireValue)
                    .put("net_id", outcome.netId ?: JSONObject.NULL)
                    .put("added", outcome.added)
                    .toString()
                call.respondText(body, ContentType.Application.Json)
            }
            is WifiJoinOutcome.Invalid -> call.respondText(
                JSONObject().put("error", outcome.code).toString(),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            WifiJoinOutcome.UnsupportedSecurity -> call.respondText(
                """{"error":"unsupported_security"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            WifiJoinOutcome.Unsupported -> call.respondText(
                """{"error":"unsupported"}""",
                ContentType.Application.Json,
                HttpStatusCode.NotImplemented,
            )
            WifiJoinOutcome.Busy -> call.respondText(
                """{"error":"busy"}""",
                ContentType.Application.Json,
                HttpStatusCode.Conflict,
            )
            is WifiJoinOutcome.Failed -> call.respondText(
                JSONObject().put("error", outcome.code).toString(),
                ContentType.Application.Json,
                HttpStatusCode.BadGateway,
            )
        }
    }

    post("/wifi/forget") {
        if (!requireLoopbackWifi(call, directPeer)) return@post
        val caps = wifi.capabilities()
        if (!caps.supported) {
            return@post call.respondText(
                """{"error":"unsupported"}""",
                ContentType.Application.Json,
                HttpStatusCode.NotImplemented,
            )
        }
        val json = readBoundedJsonObject(call) ?: return@post
        val keys = json.keys().asSequence().toSet()
        if (!keys.all { it in ALLOWED_FORGET_KEYS }) {
            return@post call.respondText(
                """{"error":"invalid_net_id"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
        }
        val netId: Int? = if (!json.has("net_id") || json.isNull("net_id")) {
            if (caps.sdkInt != WifiSetupController.ANDROID_10_SDK) {
                return@post call.respondText(
                    """{"error":"invalid_net_id"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }
            null
        } else {
            val rawNetId = json.opt("net_id")
            if (rawNetId !is Int || rawNetId < 0) {
                return@post call.respondText(
                    """{"error":"invalid_net_id"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }
            rawNetId
        }
        when (withContext(Dispatchers.IO) { wifi.forget(netId) }) {
            WifiForgetOutcome.REMOVED -> call.respondText(
                """{"ok":true,"removed":true}""",
                ContentType.Application.Json,
            )
            WifiForgetOutcome.NOT_OWNED -> call.respondText(
                """{"error":"not_owned"}""",
                ContentType.Application.Json,
                HttpStatusCode.Forbidden,
            )
            WifiForgetOutcome.UNSUPPORTED -> call.respondText(
                """{"error":"unsupported"}""",
                ContentType.Application.Json,
                HttpStatusCode.NotImplemented,
            )
            WifiForgetOutcome.FAILED -> call.respondText(
                """{"error":"forget_failed"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadGateway,
            )
        }
    }
}

private suspend fun requireLoopbackWifi(
    call: ApplicationCall,
    directPeer: (ApplicationCall) -> String,
): Boolean {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    if (!isLoopbackPeer(directPeer(call))) {
        call.respondText(
            """{"error":"loopback_only"}""",
            ContentType.Application.Json,
            HttpStatusCode.Forbidden,
        )
        return false
    }
    return true
}

private suspend fun readBoundedJsonObject(call: ApplicationCall): JSONObject? {
    val bytes = try {
        withContext(Dispatchers.IO) {
            String(
                BoundedStreams.readBytes(call.receiveStream(), MAX_WIFI_REQUEST_BYTES.toLong()),
                Charsets.UTF_8,
            )
        }
    } catch (_: ByteLimitExceeded) {
        call.respondText(
            """{"error":"payload_too_large"}""",
            ContentType.Application.Json,
            HttpStatusCode.PayloadTooLarge,
        )
        return null
    } catch (_: Exception) {
        call.respondText(
            """{"error":"invalid_wifi_payload"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        return null
    }
    return runCatching { JSONObject(bytes) }.getOrElse {
        call.respondText(
            """{"error":"invalid_wifi_payload"}""",
            ContentType.Application.Json,
            HttpStatusCode.BadRequest,
        )
        null
    }
}

private fun parseJoinPayload(json: JSONObject): WifiJoinRequest? {
    val keys = json.keys().asSequence().toSet()
    if (!keys.all { it in ALLOWED_JOIN_KEYS }) return null
    val ssid = json.opt("ssid") as? String ?: return null
    val securityRaw = json.opt("security") as? String ?: return null
    val security = WifiSecurity.parse(securityRaw) ?: return null
    val passwordObj = if (json.has("password")) json.opt("password") else ""
    val password = passwordObj as? String ?: return null
    val hiddenObj = if (json.has("hidden")) json.opt("hidden") else false
    val hidden = hiddenObj as? Boolean ?: return null
    return WifiJoinRequest(ssid = ssid, security = security, password = password, hidden = hidden)
}
