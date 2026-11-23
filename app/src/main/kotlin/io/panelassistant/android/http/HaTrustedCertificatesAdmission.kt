package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.haOriginChanges
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.haUrlHandover
import io.panelassistant.android.security.HaServerTrust

/**
 * Who may change the certificate the panel trusts for its Home Assistant (`ha_trusted_certificates`).
 *
 * Invariant: a peer on the network never changes the delivered certificate while the panel keeps sign-in
 * credentials for the same Home Assistant. Otherwise anyone on the LAN could make the panel trust their
 * certificate for the Home Assistant host and, with an address-spoofing position, read the session token.
 *
 * A change is admitted when it comes:
 *  - over the Home Assistant session (Panel Assistant's `settings` command, or a request it or a Home
 *    Assistant administrator relays), which has no peer address;
 *  - from the panel itself (a loopback peer, which is how ADB recovery reaches the panel);
 *  - from a LAN peer only in a write that also carries the Home Assistant address and leaves no credentials
 *    behind: the panel has no address and no sign-in yet (the install handover, `ha_url_handover`), or the
 *    same write moves `ha_url` to another origin, which clears the stored sign-in ([haOriginChanges]).
 * Every other LAN write that would change the value is refused with [REFUSAL_MESSAGE]. A write that carries the
 * value already stored changes nothing and is always admitted, so an export imported back round-trips.
 *
 * This is the one place the rule lives: the Configure POST, configuration import, revision restore and backup
 * restore all ask [refusal], then [clearsOnOriginChange]. To reverse the LAN restriction, return null from
 * [refusal] for a peer.
 */
internal object HaTrustedCertificatesAdmission {
    const val KEY: String = HaServerTrust.SETTING_KEY

    /** The stable error code of a refused write. */
    const val REFUSAL_CODE: String = "ha-trusted-certificates-refused"

    const val REFUSAL_MESSAGE: String =
        "The Home Assistant certificate can be changed only by Panel Assistant over its Home Assistant session, " +
            "in the install handover, with a change of Home Assistant address, or from the panel itself."

    /** What the panel holds now. */
    data class Current(val haUrl: String, val handoverUrl: String, val certificates: String, val hasCredentials: Boolean) {
        companion object {
            fun of(config: Config) = Current(
                haUrl = config.haUrl,
                handoverUrl = config.haUrlHandover,
                certificates = config.stringPref(KEY),
                hasCredentials = config.haToken.isNotBlank() || config.haRefreshToken.isNotBlank(),
            )
        }
    }

    /**
     * Null when [origin] may write the normalized [incoming] values, or the refusal message when [incoming] would
     * change `ha_trusted_certificates` and the rule above does not admit it.
     */
    fun refusal(origin: CommandOrigin, incoming: Map<String, String>, current: Current): String? {
        val requested = incoming[KEY] ?: return null
        if (requested.trim() == current.certificates.trim()) return null
        // Panel Assistant and a relayed Home Assistant user reach the panel over its session and have no peer address.
        if (origin.peerAddress == null || origin.isLoopback) return null
        val carriesAddress = incoming["ha_url"] != null || incoming["ha_url_handover"] != null
        if (carriesAddress && current.haUrl.isBlank() && !current.hasCredentials) return null
        if (haOriginChanges(current.haUrl, incoming["ha_url"])) return null
        return REFUSAL_MESSAGE
    }

    /**
     * The certificates belong to one Home Assistant: a write that moves `ha_url` to another origin and carries no
     * certificate of its own clears them, so a certificate delivered for one Home Assistant never applies to another
     * host. While setup has no address, a pending handover owns its certificate until that HTTPS host is adopted.
     */
    fun clearsOnOriginChange(incoming: Map<String, String>, current: Current): Boolean {
        if (KEY in incoming || current.certificates.isBlank()) return false
        val newUrl = incoming["ha_url"]
        if (haOriginChanges(current.haUrl, newUrl)) return true
        val candidate = newUrl ?: incoming["ha_url_handover"] ?: return false
        return current.haUrl.isBlank() && current.handoverUrl.isNotBlank() &&
            HaServerTrust.httpsHostOf(candidate) != HaServerTrust.httpsHostOf(current.handoverUrl)
    }

    /** [incoming] as it should be written: the certificate cleared by [clearsOnOriginChange] when that applies. */
    fun withOriginChange(incoming: Map<String, String>, current: Current): Map<String, String> =
        if (clearsOnOriginChange(incoming, current)) incoming + (KEY to "") else incoming
}
