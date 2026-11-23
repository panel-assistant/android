package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haSetupHandover
import io.panelassistant.android.stableOwner
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONException
import org.json.JSONObject

/** Only first-party management on the original OAuth session can deliver a replacement. */
internal class PanelLocalAccountManagement(
    private val config: Config,
    private val cutover: PanelLocalAccountCutover,
) {
    suspend fun request(
        op: String,
        args: JSONObject?,
        session: PanelAssistantSession,
        route: HaConnectionRoute,
        admit: () -> Boolean,
    ): Boolean {
        val connection = session.connection ?: return false
        if (!admit() || !config.haSetupHandover || HaConnectionRoutes.httpsOrigin(route.url) == null ||
            route.owner.refreshToken.isBlank() ||
            config.haAuthSnapshot().stableOwner() != route.owner
        ) return false
        if (op == PROBE) return args == null || args.length() == 0
        val offer = args?.let { open(it, session.token, route.owner.refreshToken) } ?: return false
        if (offer.clientId != route.owner.clientId) return false
        return cutover.accept(route, connection.instanceId, offer.userId, offer.refreshToken, offer.clientId, admit)
    }

    internal class Offer(val userId: String, val clientId: String, val refreshToken: String)

    companion object {
        const val PROBE = "local_account.probe"
        const val OFFER = "local_account.offer"
        private val offerId = Regex("[a-f0-9]{32}")
        private val nonceHex = Regex("[a-f0-9]{24}")
        private val ciphertextHex = Regex("[a-f0-9]{32,4096}")

        // HKDF-SHA256 (one expand block) and AES-GCM. This context binds the envelope to the
        // accepted socket and a single offer, and is also authenticated as associated data.
        internal fun open(args: JSONObject, session: String, previousRefresh: String): Offer? {
            val id = (args.opt("offer_id") as? String)?.takeIf(offerId::matches) ?: return null
            val nonce = (args.opt("nonce") as? String)?.takeIf(nonceHex::matches) ?: return null
            val encrypted = (args.opt("ciphertext") as? String)?.takeIf {
                it.length in 32..4096 && it.length % 2 == 0 && ciphertextHex.matches(it)
            } ?: return null
            val context = "panel-assistant/local-account/v1:$session:$id".toByteArray(Charsets.US_ASCII)
            val plaintext = try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
                val extracted = mac.doFinal(previousRefresh.toByteArray(Charsets.UTF_8))
                mac.init(SecretKeySpec(extracted, "HmacSHA256"))
                val key = mac.doFinal(context + byteArrayOf(1))
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce.hexToByteArray()))
                    updateAAD(context)
                    doFinal(encrypted.hexToByteArray())
                }
            } catch (_: GeneralSecurityException) {
                return null
            }
            return try {
                val json = JSONObject(plaintext.toString(Charsets.UTF_8))
                val user = (json.opt("user_id") as? String)?.takeIf(offerId::matches) ?: return null
                val client = (json.opt("client_id") as? String)?.takeIf { it.length in 1..1024 } ?: return null
                val refresh = (json.opt("refresh_token") as? String)?.takeIf { it.length in 1..512 } ?: return null
                Offer(user, client, refresh)
            } catch (_: JSONException) {
                null
            } finally {
                plaintext.fill(0)
            }
        }
    }
}
