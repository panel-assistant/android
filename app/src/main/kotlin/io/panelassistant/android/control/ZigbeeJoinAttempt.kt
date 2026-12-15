package io.panelassistant.android.control

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject

/** How the last explicit Request join ended. */
enum class ZigbeeJoinOutcome(val wireValue: String) {
    /** The router was turned off, or the app stopped, before the search was sent. */
    CANCELLED("cancelled"),
    /** The join request could not be sent to the radio driver. */
    SEND_FAILED("send_failed"),
    /** Sent; the bounded wait for the radio's answer is still running. */
    WAITING("waiting"),
    /** Sent, but no acknowledgement arrived within the wait. */
    NOT_RECEIVED("not_received"),
    /** Received, but the radio reported neither searching nor joined within the wait. */
    NO_REPLY("no_reply"),
    /** The radio is actively scanning for an open Zigbee 3.0 network. */
    SEARCHING("searching"),
    /** The search ended without joining a network (no open network, unsupported NCP, or router turned off). */
    SEARCH_ENDED("search_ended"),
    /** The radio joined a network as a Zigbee router. */
    JOINED("joined"),
    /** Sent, but the driver's status could not be read, so the outcome is unknown. */
    UNOBSERVED("unobserved"),
}

/** What the Zigbee radio reported during a join search (preserved for `/api/v1/radio` and install UI). */
enum class ZigbeeJoinRadio(val wireValue: String) {
    NOT_CAPTURED("not_captured"),
    NOT_ANSWERING("not_answering"),
    REFUSED("refused"),
    ON_A_NETWORK("on_a_network"),
    SCANNED("scanned"),
    QUIET("quiet"),
}

/**
 * The last explicit Request join: when it was requested, whether the radio was ready, and what the
 * native EZSP driver reported. [gatewayReady] and [received] are null when they could not be read.
 */
data class ZigbeeJoinAttempt(
    val requestedAtMs: Long,
    val outcome: ZigbeeJoinOutcome,
    val gatewayReady: Boolean? = null,
    val received: Boolean? = null,
    val countdown: Int? = null,
    val network: String? = null,
    val radio: ZigbeeJoinRadio? = null,
) {
    /** Space-separated `key=value` fields for the `[zigbee-health]` diagnostics line. */
    fun diagnosticFields(): String =
        "join=${outcome.wireValue} join_at=${utc(requestedAtMs)} join_gateway_started=${gatewayReady ?: "unknown"} " +
            "join_received=${received ?: "unknown"} " +
            "join_countdown=${countdown ?: "-"} join_network=${network ?: "-"} join_radio=${radio?.wireValue ?: "-"}"

    fun json(): JSONObject = JSONObject()
        .put("requested_at_ms", requestedAtMs)
        .put("outcome", outcome.wireValue)
        .put("gateway_ready", gatewayReady ?: JSONObject.NULL)
        .put("received", received ?: JSONObject.NULL)
        .put("countdown", countdown ?: JSONObject.NULL)
        .put("network", network ?: JSONObject.NULL)
        .put("radio", radio?.wireValue ?: JSONObject.NULL)

    companion object {
        private fun utc(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))
    }
}
