package io.panelassistant.android.http

import io.panelassistant.android.ManageReply
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The owner's REST API switch on the `:8888` listener. With managed REST off, the stub
 * ([StubEndpoints.admits]) and loopback remain available. Recorded Home Assistant addresses
 * allow remote reads, and a paired proof allows specific recovery reads from a changed address.
 */
internal object RestApiGate {
    val OFF_BODY: String = JSONObject()
        .put("error", "rest_api_off")
        .put("message", "The REST API is off. Turn it on in the panel's settings: System, REST API.")
        .toString()

    fun refusedReply() = ManageReply(
        PanelAssistantTransportProtocol.OUTCOME_REFUSED,
        PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE,
        JSONObject(OFF_BODY),
        status = 403,
    )

    /**
     * [host] as address bytes when it is an IP literal, IPv4-mapped IPv6 unmapped to IPv4; null for anything else.
     * A name is never resolved: this runs on every request.
     */
    internal fun literal(host: String): InetAddress? {
        val text = host.substringBefore('%').removePrefix("/").removePrefix("[").removeSuffix("]")
        if (text.isEmpty()) return null
        val isV4 = IPV4.matches(text)
        if (!isV4 && (':' !in text || !IPV6_CHARS.matches(text))) return null
        val parsed = runCatching { InetAddress.getByName(text) }.getOrNull() ?: return null
        if (parsed is Inet6Address) {
            val bytes = parsed.address
            val mapped = (0 until 10).all { bytes[it].toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1
            if (mapped) return InetAddress.getByAddress(bytes.copyOfRange(12, 16))
            // Compare without a scope: the zone was stripped above, and the address bytes are what matter.
            return InetAddress.getByAddress(bytes)
        }
        return parsed as? Inet4Address
    }

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val IPV6_CHARS = Regex("^[0-9A-Fa-f:.]+$")
}
