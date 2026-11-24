package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.setHaConnection
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HaCertificateRecoveryRouteTest {
    private val original = pem("selfA")
    private val replacement = pem("selfB")

    @Test fun `the HTTP stub accepts loopback certificate recovery once with a paired proof`() = mounted { config, _ ->
        val pairing = pair(config)
        assertTrue(config.recordPanelAssistantGrant(listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_RETIRED)))
        val nonce = challenge()
        val proof = sign(pairing, nonce, replacement)

        assertStatus(HttpStatusCode.Forbidden, recover(replacement, nonce))
        assertEquals(canonical(original), config.certificates())
        val saved = recover(replacement, nonce, proof)
        assertStatus(HttpStatusCode.OK, saved)
        assertEquals("saved", JSONObject(saved.bodyAsText()).getString("status"))
        assertStatus(HttpStatusCode.Forbidden, recover(replacement, nonce, proof))

        assertEquals(canonical(replacement), config.certificates())
        assertEquals(OLD_URL, config.haUrl)
        assertEquals("old-access", config.haToken)
    }

    @Test fun `valid PEM with a different signed body and a forwarded loopback address are refused`() = mounted { config, peer ->
        val pairing = pair(config)
        val localNonce = challenge()
        assertStatus(HttpStatusCode.Forbidden, recover(replacement, localNonce, sign(pairing, localNonce, original)))

        // Keep the ordinary REST gate open so this request reaches the recovery endpoint's own guard.
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
        peer(LAN)
        val remoteNonce = challenge()
        assertStatus(HttpStatusCode.Forbidden, recover(replacement, remoteNonce, sign(pairing, remoteNonce, replacement), forwarded = LOOPBACK))
        assertEquals(canonical(original), config.certificates())
    }

    @Test fun `rebinding retires both the old signer and a challenge issued to the old binding`() = mounted { config, _ ->
        val former = pair(config)
        val stale = challenge()
        val rebind = client.post("/api/v1/config") {
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(JSONObject(mapOf("ha_url" to NEW_URL)).toString())
        }
        assertStatus(HttpStatusCode.OK, rebind)
        assertEquals(NEW_URL, config.haUrl)
        assertFalse(config.restApiOptionalGranted)
        val current = pair(config)
        val before = config.certificates()

        assertStatus(HttpStatusCode.Forbidden, recover(replacement, stale, sign(current, stale, replacement)))
        val wrongSigner = challenge()
        assertStatus(HttpStatusCode.Forbidden, recover(replacement, wrongSigner, sign(former, wrongSigner, replacement)))
        assertEquals(before, config.certificates())

        val latest = challenge()
        assertStatus(HttpStatusCode.OK, recover(replacement, latest, sign(current, latest, replacement)))
        assertEquals(canonical(replacement), config.certificates())
    }

    @Test fun `a rebind between proof verification and apply fences the durable write`() = withFullReadServer { config, fixture ->
        config.bindOriginal()
        val pairing = pair(config)
        val proof = RestApiProof()
        testApplication {
            application {
                routing {
                    get("/health") {
                        call.respondText(proof.healthLineWithChallenge(call, "ok", LOOPBACK, config::restApiAuthorization))
                    }
                    haCertificateRecoveryRoute(proof, { LOOPBACK }, config::restApiAuthorization) { settings, admit ->
                        assertTrue(config.setHaConnection(NEW_URL, "new-access"))
                        pair(config, pairing)
                        fixture.server.applyManagedSettings(settings, admit)
                    }
                }
            }
            val nonce = challenge()
            assertStatus(HttpStatusCode.Forbidden, recover(replacement, nonce, sign(pairing, nonce, replacement)))
            assertEquals(NEW_URL, config.haUrl)
            assertEquals("new-access", config.haToken)
            assertEquals(canonical(original), config.certificates())
        }
    }

    private fun mounted(block: suspend ApplicationTestBuilder.(Config, (String) -> Unit) -> Unit) =
        withFullReadServer { config, fixture ->
            config.bindOriginal()
            var peer = LOOPBACK
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = peer }
                    fixture.server.mount(this) { peer }
                }
                block(config) { peer = it }
            }
        }

    private fun Config.bindOriginal() {
        assertTrue(setHaConnection(OLD_URL, "old-access"))
        assertTrue(commitRaw(requireNotNull(SettingsRegistry.spec(HaServerTrust.SETTING_KEY)), canonical(original)))
    }

    private fun Config.certificates() = stringPref(HaServerTrust.SETTING_KEY)

    private fun pem(name: String) = requireNotNull(javaClass.getResource("/ha-server-trust/$name.pem")).readText()

    private fun canonical(body: String) = HaServerTrust.toPem(HaServerTrust.parsePem(body))

    private fun pair(config: Config, pairing: KeyPair = newPairing()): KeyPair {
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL),
            InetAddress.getByName(LAN),
            fallbackKey = pairing.public.encoded.hex(),
        ))
        return pairing
    }

    private fun newPairing(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun sign(pairing: KeyPair, nonce: String, body: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8)).hex()
        val message = "rest-api-v1\n$nonce\nPOST\n$RECOVERY_PATH\n$digest"
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(pairing.private)
            update(message.toByteArray(Charsets.UTF_8))
            sign().hex()
        }
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private suspend fun ApplicationTestBuilder.challenge(): String {
        val response = client.get("/health?rest_api_challenge=1")
        assertStatus(HttpStatusCode.OK, response)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        return assertNotNull(CHALLENGE.find(response.bodyAsText())).groupValues[1]
    }

    private suspend fun ApplicationTestBuilder.recover(
        body: String,
        nonce: String,
        proof: String? = null,
        forwarded: String? = null,
    ) = client.post(RECOVERY_PATH) {
        header(HttpHeaders.ContentType, ContentType.Text.Plain.toString())
        header("X-Panel-REST-Challenge", nonce)
        proof?.let { header("X-Panel-REST-Proof", it) }
        forwarded?.let { header("X-Forwarded-For", it) }
        setBody(body)
    }

    private suspend fun assertStatus(expected: HttpStatusCode, response: HttpResponse) {
        assertEquals(expected, response.status, response.bodyAsText())
    }

    private companion object {
        const val RECOVERY_PATH = "/api/v1/config/ha-certificate-recovery"
        const val LOOPBACK = "127.0.0.1"
        const val LAN = "192.168.50.9"
        const val OLD_URL = "https://ha.example:8123"
        const val NEW_URL = "https://other-ha.example:8123"
        val CHALLENGE = Regex("""(?:^| )rest_api_challenge=([0-9a-f]{64})(?: |\n|$)""")
    }
}
