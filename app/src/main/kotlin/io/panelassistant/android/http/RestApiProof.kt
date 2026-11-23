package io.panelassistant.android.http

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import io.panelassistant.android.RestApiAuthorization
import io.panelassistant.android.panelassistant.PanelAssistantUpdatePolicy
import java.net.InetAddress
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.security.Signature

/** The verified policy and staged upload from one signed HTTP commit. */
internal class SignedRestUpdateAuthority(
    val stageToken: String,
    val policy: PanelAssistantUpdatePolicy,
    val stillCurrent: () -> Boolean,
)

internal val SIGNED_REST_UPDATE_AUTHORITY = AttributeKey<SignedRestUpdateAuthority>("SignedRestUpdateAuthority")
internal const val SAVED_ACCOUNT_TARGET = "/api/v1/config?saved_account=1"

internal fun ApplicationCall.signedRestUpdateAuthority(): SignedRestUpdateAuthority? =
    attributes.getOrNull(SIGNED_REST_UPDATE_AUTHORITY)

/** One-request HTTP fallback admission for a paired Panel Assistant at another address. */
internal class RestApiProof(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Binding(val epoch: Long, val entryId: String?, val verifierHash: String)
    private data class Challenge(
        val source: InetAddress,
        val binding: Binding,
        val issuedAt: Long,
        var used: Boolean = false,
    )

    private val random = SecureRandom()
    private val challenges = mutableMapOf<String, Challenge>()

    fun healthLineWithChallenge(
        call: ApplicationCall,
        line: String,
        directPeer: String,
        authorization: () -> RestApiAuthorization,
    ): String {
        if (call.request.queryParameters["rest_api_challenge"] != "1") return line
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val source = RestApiGate.literal(directPeer) ?: return line
        val binding = authorization().binding() ?: return line
        val nonce = mint(source, binding) ?: return line
        return "${line.trimEnd('\n')} rest_api_challenge=$nonce\n"
    }

    fun accepts(
        call: ApplicationCall,
        source: InetAddress?,
        state: RestApiAuthorization,
        currentAuthorization: () -> RestApiAuthorization?,
    ): Boolean {
        val request = call.request.local
        val target = request.uri
        val path = target.substringBefore('?')
        val savedAccount = request.method == HttpMethod.Get && target == SAVED_ACCOUNT_TARGET
        if (source == null || (!savedAccount && (request.method to path) !in FALLBACK_ROUTES)) return false
        val nonce = call.request.headers.getAll("X-Panel-REST-Challenge")?.singleOrNull() ?: return false
        val proof = call.request.headers.getAll("X-Panel-REST-Proof")?.singleOrNull() ?: return false
        if (!NONCE.matches(nonce) || !PROOF.matches(proof) || proof.length % 2 != 0) return false
        val updateHeaders = call.request.headers.getAll(UPDATE_HEADER)
        val updateHeader = if (path == COMMIT_PATH) updateHeaders?.singleOrNull() ?: return false else null
        if (path != COMMIT_PATH && updateHeaders != null) return false
        val update = updateHeader?.let { parseUpdate(it) ?: return false }
        val key = state.fallbackKey ?: return false
        val binding = state.binding() ?: return false
        if (!consume(nonce, source, binding)) return false
        val bytes = ByteArray(proof.length / 2) { i -> proof.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val message = "rest-api-v1\n$nonce\n${request.method.value}\n$target" + updateHeader?.let { "\n$it" }.orEmpty()
        val verified = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(message.toByteArray(Charsets.UTF_8))
                verify(bytes)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
        if (!verified || currentAuthorization()?.binding() != binding) return false
        if (update != null) {
            val acceptedAt = nowMs()
            call.attributes.put(SIGNED_REST_UPDATE_AUTHORITY, SignedRestUpdateAuthority(update.stageToken, update.policy) {
                nowMs() - acceptedAt < UPDATE_AUTHORITY_TTL_MS && currentAuthorization()?.binding() == binding
            })
        }
        return true
    }

    private class Update(val stageToken: String, val policy: PanelAssistantUpdatePolicy)

    private fun parseUpdate(value: String): Update? {
        if (value.length > MAX_UPDATE_HEADER_LENGTH) return null
        val match = UPDATE_FIELDS.matchEntire(value) ?: return null
        val (min, max, prerelease, token) = match.destructured
        val low = min.toIntOrNull() ?: return null
        val high = max.toIntOrNull()?.takeIf { it >= low } ?: return null
        return Update(token, PanelAssistantUpdatePolicy(low, high, prerelease == "1"))
    }

    private fun RestApiAuthorization.binding(): Binding? =
        fallbackKey?.let { Binding(bindingEpoch, entryId, sha256Hex(it.encoded)) }

    @Synchronized
    private fun mint(source: InetAddress, binding: Binding): String? {
        val now = nowMs()
        challenges.values.removeAll { now - it.issuedAt >= TTL_MS }
        // Keep spent slots until expiry so request bursts also bound verification work.
        if (challenges.size >= MAX_CHALLENGES || challenges.values.count { it.source == source } >= MAX_PER_SOURCE) return null
        val nonce = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        challenges[nonce] = Challenge(source, binding, now)
        return nonce
    }

    @Synchronized
    private fun consume(nonce: String, source: InetAddress, binding: Binding): Boolean {
        val challenge = challenges[nonce] ?: return false
        if (challenge.used || nowMs() - challenge.issuedAt >= TTL_MS || challenge.source != source || challenge.binding != binding) return false
        challenge.used = true
        return true
    }

    private companion object {
        const val TTL_MS = 20_000L
        // Verify at commit ingress, then let the existing installer recheck during staging and submission.
        const val UPDATE_AUTHORITY_TTL_MS = 60_000L
        const val UPDATE_HEADER = "X-Panel-REST-Update"
        const val MAX_UPDATE_HEADER_LENGTH = 152 // Two 10-digit Ints, one flag, 128 token characters and 3 separators.
        const val COMMIT_PATH = "/api/v1/install/apk/commit"
        val UPDATE_FIELDS = Regex("([1-9][0-9]{0,9}):([1-9][0-9]{0,9}):([01]):([A-Za-z0-9_-]{1,128})")
        const val MAX_CHALLENGES = 256
        const val MAX_PER_SOURCE = 32
        val NONCE = Regex("[0-9a-f]{64}")
        // DER-encoded ECDSA contains a sequence and two integers. P-256 caps it at 72 bytes.
        val PROOF = Regex("[0-9a-f]{16,144}")
        val FALLBACK_ROUTES = setOf(
            HttpMethod.Get to "/api/v1/status",
            HttpMethod.Get to "/api/v1/info",
            HttpMethod.Get to "/api/v1/install/status",
            HttpMethod.Post to "/api/v1/backup",
            HttpMethod.Post to "/api/v1/install/apk",
            HttpMethod.Post to COMMIT_PATH,
            HttpMethod.Post to "/api/v1/install/apk/discard",
            HttpMethod.Post to "/api/v1/hand-back-home",
        )
    }
}
