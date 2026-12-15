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
 * What the radio did during the search, read from the gateway's console output (stdout), which carries the
 * Silicon Labs stack's own lines; its log file says nothing about the radio at any log level.
 */
enum class ZigbeeJoinRadio(val wireValue: String) {
    /** The running gateway's output is not kept: started by an older build or another starter, or the file could not be made. */
    NOT_CAPTURED("not_captured"),
    /** The radio chip never answered the gateway: its EZSP version read came back 0xFF, and nothing since shows it working. */
    NOT_ANSWERING("not_answering"),
    /** The stack did not start the search (a non-zero steering start status); the lines carry the status. */
    REFUSED("refused"),
    /** The radio still holds a network, so the stack opened joining on it (`pJoin for 180 sec`) instead of searching. */
    ON_A_NETWORK("on_a_network"),
    /** The stack scanned channels for a network to join. */
    SCANNED("scanned"),
    /** The output holds no radio line for this search. */
    QUIET("quiet"),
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

/**
 * The gateway's console output for one search, as [ZigbeeController.outputSince] prints it: `#none` when the
 * running gateway's output is not kept, else `#start` and the start-up lines that show a radio that never answered, then
 * `#window` and the stack's radio lines printed since the search was sent, then `#end` when that read worked.
 *
 * The line shapes are the Silicon Labs network-steering plugin's: with no network it scans channel by channel
 * and examines beacons; on a network it only opens permit join for its commissioning time (`pJoin for 180 sec`).
 */
internal object ZigbeeGatewayOutput {
    /** A radio that never answered the host at start-up: no EZSP version came back at all. */
    const val DEAD = "NCP EZSP protocol version of 0xFF"
    /** The stack's radio and steering lines, and nothing else (no payloads, no keys). */
    const val RADIO_LINES = "NWK Steering|pJoin for|Examining beacon|Beacons heard|Join Success|Join [Aa]ttempts|" +
        "Network Steering Completed|Error: Scan complete|Starting scan|Changing to channel|No beacons left|" +
        "NCP EZSP protocol version of"

    private val STATUS = Regex("""(NWK Steering: Start|pJoin for \d+ sec): 0x(\p{XDigit}+)""")
    private val SCAN = Regex("Examining beacon|Beacons heard|Starting scan|Changing to channel|No beacons left|" +
        "Join [Aa]ttempts|Join Success|Network Steering Completed|Error: Scan complete")

    data class Reading(val radio: ZigbeeJoinRadio, val lines: List<String>)

    fun read(text: String): Reading {
        val all = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val windowAt = all.indexOf("#window")
        // `#none`, or a read that failed or was cut short before its markers: not this gateway's whole answer.
        if (all.firstOrNull() != "#start" || windowAt < 0 || all.last() != "#end") {
            return Reading(ZigbeeJoinRadio.NOT_CAPTURED, emptyList())
        }
        val startUp = all.subList(1, windowAt)
        val window = all.subList(windowAt + 1, all.size - 1)
        fun status(prefix: String) = window.firstNotNullOfOrNull { line ->
            STATUS.find(line)?.takeIf { it.groupValues[1].startsWith(prefix) }?.groupValues?.get(2)?.toIntOrNull(16)
        }
        val steering = status("NWK Steering")
        val permitJoin = status("pJoin")
        // What the radio did in this search outranks the start-up line: a radio that answered now is not silent.
        val radio = when {
            window.any { SCAN.containsMatchIn(it) } -> ZigbeeJoinRadio.SCANNED
            permitJoin == 0 -> ZigbeeJoinRadio.ON_A_NETWORK
            (startUp + window).any { DEAD in it } -> ZigbeeJoinRadio.NOT_ANSWERING
            (steering ?: 0) != 0 || (permitJoin ?: 0) != 0 -> ZigbeeJoinRadio.REFUSED
            else -> ZigbeeJoinRadio.QUIET
        }
        return Reading(radio, startUp + window)
    }
}
