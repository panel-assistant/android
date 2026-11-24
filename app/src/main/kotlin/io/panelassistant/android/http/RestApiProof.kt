package io.panelassistant.android.http

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.panelassistant.android.RestApiAuthorization
import java.net.InetAddress
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.security.Signature

internal const val SAVED_ACCOUNT_TARGET = "/api/v1/config?saved_account=1"
internal const val HA_CERTIFICATE_RECOVERY_TARGET = "/api/v1/config/ha-certificate-recovery"

/** One-request HTTP recovery reads for a paired Panel Assistant at another address. */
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
        if (source == null || request.method != HttpMethod.Get) return false
        if (target != SAVED_ACCOUNT_TARGET && path !in FALLBACK_READ_PATHS) return false
        val binding = verify(call, source, state, target) ?: return false
        return currentAuthorization()?.binding() == binding
    }

    /** ADB reaches this one write on loopback. Recheck its paired binding inside the settings commit. */
    fun certificateRecoveryAdmission(
        call: ApplicationCall,
        source: InetAddress,
        body: ByteArray,
        authorization: () -> RestApiAuthorization,
    ): (() -> Boolean)? {
        val request = call.request.local
        if (!source.isLoopbackAddress || request.method != HttpMethod.Post ||
            request.uri != HA_CERTIFICATE_RECOVERY_TARGET
        ) return null
        val binding = verify(call, source, authorization(), "${request.uri}\n${sha256Hex(body)}") ?: return null
        return { authorization().binding() == binding }
    }

    private fun verify(
        call: ApplicationCall,
        source: InetAddress,
        state: RestApiAuthorization,
        target: String,
    ): Binding? {
        val nonce = call.request.headers.getAll("X-Panel-REST-Challenge")?.singleOrNull() ?: return null
        val proof = call.request.headers.getAll("X-Panel-REST-Proof")?.singleOrNull() ?: return null
        if (!NONCE.matches(nonce) || !PROOF.matches(proof) || proof.length % 2 != 0) return null
        val key = state.fallbackKey ?: return null
        val binding = state.binding() ?: return null
        if (!consume(nonce, source, binding)) return null
        val bytes = ByteArray(proof.length / 2) { i -> proof.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val message = "rest-api-v1\n$nonce\n${call.request.local.method.value}\n$target"
        val verified = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(message.toByteArray(Charsets.UTF_8))
                verify(bytes)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
        return binding.takeIf { verified }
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
        const val MAX_CHALLENGES = 256
        const val MAX_PER_SOURCE = 32
        val NONCE = Regex("[0-9a-f]{64}")
        // DER-encoded ECDSA contains a sequence and two integers. P-256 caps it at 72 bytes.
        val PROOF = Regex("[0-9a-f]{16,144}")
        val FALLBACK_READ_PATHS = setOf("/api/v1/status", "/api/v1/info", "/api/v1/install/status")
    }
}
