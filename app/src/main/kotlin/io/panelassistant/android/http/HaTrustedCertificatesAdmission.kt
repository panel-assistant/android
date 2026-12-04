package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.canonicalHaTrustOrigin
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haTrustAddressChanges
import io.panelassistant.android.haUrlHandover
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.stableOwner

/**
 * Who may change the certificate the panel trusts for its Home Assistant (`ha_trusted_certificates`).
 *
 * An ordinary peer write cannot change the delivered certificate for the current Home Assistant. Loopback
 * also requires this restriction because an ADB connection can outlive its Home Assistant pairing.
 *
 * A change is admitted when it comes:
 *  - over the Home Assistant session (Panel Assistant's `settings` command, or a request it or a Home
 *    Assistant administrator relays), which has no peer address;
 *  - from a peer only in a write that also carries the Home Assistant address and leaves no credentials
 *    behind: the panel has no address and no sign-in yet (the install handover, `ha_url_handover`), or the
 *    same write moves `ha_url` to another canonical origin, which clears the stored sign-in.
 * Every other peer write that would change the value is refused with [REFUSAL_MESSAGE]. A write that carries the
 * value already stored changes nothing and is always admitted, so an export imported back round-trips.
 *
 * The Configure POST, configuration import and backup restore use [refusal] and [clearsOnOriginChange].
 * Settings revisions exclude Home Assistant connection data.
 */
internal object HaTrustedCertificatesAdmission {
    const val KEY: String = HaServerTrust.SETTING_KEY

    /** The stable error code of a refused write. */
    const val REFUSAL_CODE: String = "ha-trusted-certificates-refused"

    const val REFUSAL_MESSAGE: String =
        "The Home Assistant certificate can be changed through Panel Assistant, " +
            "during the install handover, or when changing the Home Assistant address."

    /** What the panel holds now. */
    data class Current(
        val haUrl: String,
        val handoverUrl: String,
        val certificates: String,
        val hasCredentials: Boolean,
        val owner: HaAuthOwner,
    ) {
        companion object {
            fun of(config: Config) = config.synchronizedTransaction {
                val auth = config.haAuthSnapshot()
                Current(
                    haUrl = auth.url,
                    handoverUrl = config.haUrlHandover,
                    certificates = config.stringPref(KEY),
                    hasCredentials = auth.accessToken.isNotBlank() || auth.refreshToken.isNotBlank(),
                    owner = auth.stableOwner(),
                )
            }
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
        if (origin.peerAddress == null) return null
        val carriesAddress = !incoming["ha_url"].isNullOrBlank() || !incoming["ha_url_handover"].isNullOrBlank()
        if (carriesAddress && current.haUrl.isBlank() && !current.hasCredentials) return null
        val currentOrigin = canonicalHaTrustOrigin(current.haUrl)
        val proposedOrigin = incoming["ha_url"]?.let(::canonicalHaTrustOrigin)
        if (currentOrigin != null && proposedOrigin != null && currentOrigin != proposedOrigin) return null
        return REFUSAL_MESSAGE
    }

    /**
     * The certificates belong to one Home Assistant: a write that moves `ha_url` to another origin and carries no
     * certificate of its own clears them, so a certificate delivered for one Home Assistant never applies to another
     * host. While setup has no address, a pending handover owns its certificate until that HTTPS host is adopted.
     */
    fun clearsOnOriginChange(incoming: Map<String, String>, current: Current): Boolean {
        if (KEY in incoming || current.certificates.isBlank()) return false
        return haTrustAddressChanges(
            current.haUrl, current.handoverUrl, incoming["ha_url"], incoming["ha_url_handover"],
        )
    }

    /** [incoming] as it should be written: the certificate cleared by [clearsOnOriginChange] when that applies. */
    fun withOriginChange(incoming: Map<String, String>, current: Current): Map<String, String> =
        if (clearsOnOriginChange(incoming, current)) incoming + (KEY to "") else incoming
}
