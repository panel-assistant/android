package io.panelassistant.android.control

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject

/** How the last explicit Request join on a stock 4.x gateway ended, as far as its broker and log show. */
enum class ZigbeeJoinOutcome(val wireValue: String) {
    /** The router was turned off, or the app stopped, before the search was sent. */
    CANCELLED("cancelled"),
    /** The publish to the gateway's broker did not complete. */
    SEND_FAILED("send_failed"),
    /** Sent; the bounded wait for the gateway's answer is still running. */
    WAITING("waiting"),
    /** Sent, but the gateway logged no receipt of it within the wait. */
    NOT_RECEIVED("not_received"),
    /** The gateway logged the search and published neither `pairing` nor `paired` within the wait. */
    NO_REPLY("no_reply"),
    /** The gateway answered `pairing` true and its countdown is still running. */
    SEARCHING("searching"),
    /** The search ended without a network: answered false, its countdown ran out, or the router went off. */
    SEARCH_ENDED("search_ended"),
    /** After the search the gateway published the network it joined (`paired`, or `pair-information`). */
    JOINED("joined"),
    /** Sent; the gateway's log could not be read, so its answer is unknown. */
    UNOBSERVED("unobserved"),
}

/**
 * The last explicit Request join: when it was sent, whether the gateway had finished starting, and what
 * the gateway logged about it. [gatewayReady] and [received] are null when they could not be read.
 */
data class ZigbeeJoinAttempt(
    val requestedAtMs: Long,
    val outcome: ZigbeeJoinOutcome,
    val gatewayReady: Boolean? = null,
    val received: Boolean? = null,
    val countdown: Int? = null,
    val network: String? = null,
) {
    /** Space-separated `key=value` fields for the `[zigbee-health]` diagnostics line. */
    fun diagnosticFields(): String =
        "join=${outcome.wireValue} join_at=${utc(requestedAtMs)} join_gateway_started=${gatewayReady ?: "unknown"} " +
            "join_received=${received ?: "unknown"} " +
            "join_countdown=${countdown ?: "-"} join_network=${network ?: "-"}"

    fun json(): JSONObject = JSONObject()
        .put("requested_at_ms", requestedAtMs)
        .put("outcome", outcome.wireValue)
        .put("gateway_ready", gatewayReady ?: JSONObject.NULL)
        .put("received", received ?: JSONObject.NULL)
        .put("countdown", countdown ?: JSONObject.NULL)
        .put("network", network ?: JSONObject.NULL)

    companion object {
        private fun utc(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))
    }
}

/**
 * What zgateway's own log says about one search, read from the byte offset taken just before it was sent.
 * The 4.x gateway logs every message it receives (`mqtt_sub : topic: …`) and publishes (`mqtt_pub : …`),
 * and answers a request with the request's own `reqClientId` and `reqSequence`; a joined network carries the gateway's own.
 */
internal object ZigbeeJoinLog {
    private val LINE = Regex("""mqtt_(sub|pub) : topic: (\S+?), payload: (\{.*?\}), property:(.*)""")

    data class Reading(
        val received: Boolean,
        val pairing: Boolean?,
        val countdown: Int?,
        val network: String?,
    )

    fun read(text: String, sequence: Long): Reading {
        // Another client's request can carry the same number (the vendor app's are epoch milliseconds too).
        val ours = setOf("reqClientId:${ZigbeeController.CLIENT_PUBLISH}", "reqSequence:$sequence")
        var received = false
        var pairing: Boolean? = null
        var countdown: Int? = null
        var network: String? = null
        for (match in LINE.findAll(text)) {
            val (direction, topic, payload, property) = match.destructured
            val body = runCatching { JSONObject(payload) }.getOrNull() ?: continue
            val answersUs = property.trim().split(Regex("[,\\s]+")).containsAll(ours)
            when {
                direction == "sub" && topic == "zigbee/system/pair" && answersUs && body.optBoolean("pair", false) ->
                    received = true
                direction == "pub" && topic == "zigbee/system/pairing" && answersUs -> {
                    pairing = body.optBoolean("pairing", false)
                    if (body.has("countdown")) countdown = body.optInt("countdown")
                }
                // A network report counts only after the gateway took or answered this request: the gateway
                // also reports its network on its own, and that report says nothing about this search.
                direction == "pub" && (topic == "zigbee/system/paired" || topic == "zigbee/system/pair-information") &&
                    (received || pairing != null) && body.optString("panID", "").isNotBlank() -> {
                    val pan = body.optString("panID", "").ifBlank { null }
                    val channel = if (body.has("channel")) body.optInt("channel") else null
                    // PAN id and channel, as zgateway names its network: "573f/15".
                    network = "${pan ?: "?"}/${channel ?: "?"}"
                }
            }
        }
        return Reading(received, pairing, countdown, network)
    }
}
