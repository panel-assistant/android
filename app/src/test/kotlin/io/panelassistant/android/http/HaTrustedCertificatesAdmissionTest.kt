package io.panelassistant.android.http

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.haUrlHandover
import io.panelassistant.android.panelassistant.PanelAssistantManagedSettings
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaUrlHandover
import io.panelassistant.android.setHaRefreshToken
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.Security
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Who may change `ha_trusted_certificates`, through the production Configure POST and the session's `settings`
 * command. An ordinary peer cannot replace the certificate for the current Home Assistant.
 */
class HaTrustedCertificatesAdmissionTest {
    private val key = HaServerTrust.SETTING_KEY
    private fun pem(name: String) = javaClass.getResource("/ha-server-trust/$name.pem")!!.readText()
    private fun stored(name: String) = HaServerTrust.toPem(HaServerTrust.parsePem(pem(name)))

    // A LAN source: the HTTP server refuses any peer outside the local network before a route runs.
    private val lanPeer = "192.168.50.20"
    private val boundUrl = "https://ha.example:8123"

    /** A panel bound to [url] with a sign-in, trusting selfA. */
    private fun Config.bound(url: String = boundUrl) {
        assertTrue(setHaConnection(url, "access-token"))
        setHaRefreshToken("refresh-token")
        assertTrue(applyBatch { setRaw(requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec(key)), stored("selfA")) })
    }

    private fun Config.certificates() = stringPref(key)

    private fun post(peer: String, form: Map<String, String>, check: suspend (Config, HttpResponse) -> Unit, setUp: Config.() -> Unit = {}) =
        withRouteConfig { config, _, server, _ ->
            config.setUp()
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = peer
                    }
                    paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                        route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } }
                    }
                }
                val response = client.submitForm("/api/v1/config", Parameters.build {
                    form.forEach { (name, value) -> append(name, value) }
                }) { accept(ContentType.Application.Json) }
                check(config, response)
            }
        }

    @Test fun `a LAN peer cannot change the certificate of a signed-in panel`() =
        post(lanPeer, mapOf(key to pem("selfB")), { config, response ->
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(HaTrustedCertificatesAdmission.REFUSAL_CODE, JSONObject(response.bodyAsText()).getString("error"))
            assertEquals(stored("selfA"), config.certificates())
            assertEquals("access-token", config.haToken)
        }) { bound() }

    @Test fun `restating the same address does not admit a LAN certificate, because the sign-in survives it`() =
        post(lanPeer, mapOf("ha_url" to boundUrl, key to pem("selfB")), { config, response ->
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(stored("selfA"), config.certificates())
            assertEquals("access-token", config.haToken)
        }) { bound() }

    @Test fun `equivalent Home Assistant origins cannot admit a peer certificate replacement`() {
        val origins = listOf(
            "https://ha.example" to "https://HA.EXAMPLE.:443/alternate-path",
            "https://[2001:db8::1]" to "https://[2001:0db8:0:0:0:0:0:1]:443",
        )
        for (peer in listOf(lanPeer, "127.0.0.1")) for ((currentUrl, alias) in origins) {
            post(peer, mapOf("ha_url" to alias, key to pem("selfB")), { config, response ->
                assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
                assertEquals(HaTrustedCertificatesAdmission.REFUSAL_CODE, JSONObject(response.bodyAsText()).getString("error"))
                assertEquals(currentUrl, config.haUrl)
                assertEquals(stored("selfA"), config.certificates())
                assertEquals("access-token", config.haToken)
                assertEquals("refresh-token", config.haRefreshToken)
            }) { bound(currentUrl) }
        }
    }

    @Test fun `a LAN peer cannot plant a certificate on a fresh panel without its address`() =
        post(lanPeer, mapOf(key to pem("selfB")), { config, response ->
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("", config.certificates())
        })

    @Test fun `a LAN save that moves the panel to another Home Assistant may carry its certificate`() =
        post(lanPeer, mapOf("ha_url" to "https://other.example:8123", key to pem("selfB")), { config, response ->
            // This fixture has no renderer to restart, so the save reports that effect as failed after committing.
            assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
            assertEquals(stored("selfB"), config.certificates())
            assertEquals("https://other.example:8123", config.haUrl)
            assertEquals("", config.haToken, "the origin change clears the sign-in the certificate could expose")
            assertEquals("", config.haRefreshToken)
        }) { bound() }

    @Test fun `unsigned loopback Configure cannot change the certificate for the bound Home Assistant`() {
        for ((peer, token) in listOf("127.0.0.1" to "access-token", "::1" to "")) {
            post(peer, mapOf("ha_url" to boundUrl, key to pem("selfB")), { config, response ->
                assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
                assertEquals(HaTrustedCertificatesAdmission.REFUSAL_CODE, JSONObject(response.bodyAsText()).getString("error"))
                assertEquals(boundUrl, config.haUrl)
                assertEquals(stored("selfA"), config.certificates())
                assertEquals(token, config.haToken)
            }) {
                assertTrue(setHaConnection(boundUrl, token))
                setRaw(requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec(key)), stored("selfA"))
            }
        }
    }

    @Test fun `a LAN save restating the stored certificate changes nothing and is admitted`() =
        post(lanPeer, mapOf(key to pem("selfA"), "friendly_name" to "Renamed"), { config, response ->
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(stored("selfA"), config.certificates())
            assertEquals("Renamed", config.friendlyName)
        }) { bound() }

    @Test fun `the install handover of a fresh panel stores the certificate it carries`() =
        // A closed local port: the probe fails at once without leaving this machine, and the handover still records it.
        post(lanPeer, mapOf("ha_setup_handover" to "true", "ha_url_handover" to "https://127.0.0.1:9", key to pem("selfB")), { config, response ->
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(stored("selfB"), config.certificates())
            assertNull(response.headers["X-ha-paneld-Ignored"])
        })

    @Test fun `a failed handover keeps its certificate only for a final address on the same HTTPS host`() {
        val primary = "https://127.0.0.1:9"
        val sameHost = "https://127.0.0.1:8123"
        for (explicitUrl in listOf("https://ha.example:8123", sameHost)) {
            post(lanPeer, mapOf("ha_url_handover" to primary, "ha_url" to explicitUrl, key to pem("selfB")), { config, response ->
                val body = JSONObject(response.bodyAsText())
                assertTrue(body.getString("status").startsWith("saved"), body.toString())
                assertEquals(explicitUrl, config.haUrl)
                assertEquals(if (explicitUrl == sameHost) stored("selfB") else "", config.certificates())
                assertEquals(
                    if (explicitUrl == sameHost) null else "$key=${HaTrustedCertificatesAdmission.REFUSAL_CODE}",
                    response.headers["X-ha-paneld-Ignored"],
                )
            })
        }
    }

    @Test fun `an in-flight handover cannot overwrite a newer pending Home Assistant address`() {
        val panel = AtomicReference<Config>()
        val newerAddress = "https://current.example:8123"
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            serveHaProviders {
                panel.get().setHaUrlHandover(newerAddress)
                true
            }
        }
        try {
            val offeredAddress = "http://127.0.0.1:${http.address.port}"
            post(lanPeer, mapOf("ha_url_handover" to offeredAddress), { config, response ->
                assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
                assertEquals("", config.haUrl)
                assertEquals(newerAddress, config.haUrlHandover)
            }) {
                setHaUrlHandover("https://earlier.example:8123")
                panel.set(this)
            }
        } finally {
            http.stop(0)
        }
    }

    @Test fun `install probes the delivered certificate on HTTPS and keeps it only for the selected host`() {
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        val store = kotlin.io.path.createTempDirectory("ha-handover-tls").toFile()
        val originalFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        val alreadyInstalled = Security.getProvider(HaServerTrust.PROVIDER_NAME) != null
        try {
            val material = File(store, "tls.p12")
            val pass = "throwaway-test-store"
            val process = ProcessBuilder(
                keytool.absolutePath, "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=ha.example", "-ext", "SAN=IP:127.0.0.1", "-validity", "2",
                "-keystore", material.absolutePath, "-storetype", "PKCS12", "-storepass", pass,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.waitFor(), output)
            val keys = KeyStore.getInstance("PKCS12").apply {
                material.inputStream().use { load(it, pass.toCharArray()) }
            }
            val delivered = HaServerTrust.toPem(listOf(keys.getCertificate("test") as X509Certificate))
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keys, pass.toCharArray())
            }
            val serverTls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            HaServerTrust.install()
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(null as KeyStore?)
            }
            val clientTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
            HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.socketFactory)

            val primaryAnswers = java.util.concurrent.atomic.AtomicBoolean(true)
            val tls = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                httpsConfigurator = HttpsConfigurator(serverTls)
                serveHaProviders { primaryAnswers.get() }
            }
            val fallback = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { serveHaProviders { true } }
            try {
                val primaryUrl = "https://127.0.0.1:${tls.address.port}"
                val fallbackUrl = "http://127.0.0.1:${fallback.address.port}"
                val handover = mapOf("ha_url_handover" to primaryUrl, HANDOVER_ALTERNATES_KEY to fallbackUrl)
                post(lanPeer, handover, { config, response ->
                    assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
                    assertEquals(fallbackUrl, config.haUrl)
                })
                post(lanPeer, handover + (key to delivered), { config, response ->
                    assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
                    assertEquals(primaryUrl, config.haUrl)
                    assertEquals(delivered, config.certificates())
                })
                val explicitUrl = "https://ha.example:8123"
                post(lanPeer, handover + mapOf("ha_url" to explicitUrl, key to delivered), { config, response ->
                    assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
                    assertEquals(explicitUrl, config.haUrl)
                    assertEquals("", config.certificates())
                })
                primaryAnswers.set(false)
                post(lanPeer, handover + (key to delivered), { config, response ->
                    assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
                    assertEquals(fallbackUrl, config.haUrl)
                    assertEquals("", config.certificates())
                })
            } finally {
                tls.stop(0)
                fallback.stop(0)
            }
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory)
            if (!alreadyInstalled) Security.removeProvider(HaServerTrust.PROVIDER_NAME)
            store.deleteRecursively()
        }
    }

    private fun HttpServer.serveHaProviders(answers: () -> Boolean) {
        createContext("/auth/providers") { exchange ->
            val valid = answers()
            val body = """{"providers":[{"name":"Home Assistant Local","id":null,"type":"homeassistant"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (valid) 200 else 404, if (valid) body.size.toLong() else -1)
            if (valid) exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        start()
    }

    @Test fun `a corrected setup address cannot inherit a different host's pending certificate`() {
        for (url in listOf("https://127.0.0.1:8123", "http://127.0.0.1:8123", "https://ha.example:8123")) {
            post(lanPeer, mapOf("ha_url" to url), { config, response ->
                assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
                assertEquals(url, config.haUrl)
                assertEquals(if (url == "https://127.0.0.1:8123") stored("selfB") else "", config.certificates())
            }) {
                setHaUrlHandover("https://127.0.0.1:9")
                assertTrue(applyBatch { setRaw(requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec(key)), stored("selfB")) })
            }
        }
    }

    @Test fun `a handover to a configured panel succeeds but names the certificate it ignored`() =
        post(lanPeer, mapOf("ha_setup_handover" to "true", "ha_url_handover" to "https://other.example:8123", key to pem("selfB")), { config, response ->
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(stored("selfA"), config.certificates())
            assertEquals("access-token", config.haToken)
            assertEquals("$key=${HaTrustedCertificatesAdmission.REFUSAL_CODE}", response.headers["X-ha-paneld-Ignored"])
            val body = JSONObject(response.bodyAsText())
            assertEquals(key, body.getJSONArray("ignored").getString(0))
            assertEquals(HaTrustedCertificatesAdmission.REFUSAL_CODE, body.getJSONObject("ignored_reasons").getString(key))
        }) { bound() }

    @Test fun `a save that moves the panel to another Home Assistant without a certificate clears the old one`() {
        for (peer in listOf(lanPeer, "127.0.0.1")) post(peer, mapOf("ha_url" to "https://other.example:8123"), { config, response ->
            assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
            assertEquals("https://other.example:8123", config.haUrl)
            assertEquals("", config.certificates(), "a certificate delivered for one Home Assistant never applies to another")
        }) { bound() }
    }

    @Test fun `a save that keeps the address keeps the certificate`() =
        post(lanPeer, mapOf("ha_url" to "$boundUrl/", "friendly_name" to "Renamed"), { config, response ->
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(stored("selfA"), config.certificates())
        }) { bound() }

    @Test fun `a new HTTPS port clears the certificate unless the save explicitly carries it`() {
        val newUrl = "https://ha.example:8124"
        val changePort = mapOf("ha_url" to newUrl)
        for (form in listOf(changePort, changePort + (key to pem("selfA")))) {
            post(lanPeer, form, { config, response ->
                assertTrue(JSONObject(response.bodyAsText()).getString("status").startsWith("saved"), response.bodyAsText())
                assertEquals(newUrl, config.haUrl)
                assertEquals(if (key in form) stored("selfA") else "", config.certificates())
            }) { bound() }
        }
    }

    @Test fun `a pending handover cannot adopt an old certificate with no address`() {
        val offered = "https://127.0.0.1:9"
        post(lanPeer, mapOf("ha_url" to "", "ha_url_handover" to offered), { config, response ->
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals("", config.haUrl)
            assertEquals(offered, config.haUrlHandover)
            assertEquals("", config.certificates())
        }) {
            assertTrue(commitRaw(requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec(key)), stored("selfA")))
        }
    }

    /**
     * A Configure save a Home Assistant administrator's sidebar relays over the session reaches the same route with no
     * peer address. (Panel Assistant itself writes through the session `settings` command, tested below.)
     */
    @Test fun `a relayed Configure save over the session may change the certificate`() {
        val origin = io.panelassistant.android.CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1")
        withFullReadServer { config, fixture ->
            config.bound()
            testApplication {
                // Mounting registers the routes the session relays to, `settings` being the Configure POST.
                application { fixture.mount(this) }
                startApplication()
                val answer = java.util.concurrent.LinkedBlockingQueue<io.panelassistant.android.ManageReply>()
                fixture.door.manage(
                    java.util.UUID.randomUUID().toString(), "settings", JSONObject().put(key, pem("selfB")), origin,
                ) { answer.put(it) }
                val reply = answer.poll(20, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals("applied", reply?.outcome, "${reply?.code} ${reply?.result}")
            }
            assertEquals(stored("selfB"), config.certificates())
            assertEquals("access-token", config.haToken)
        }
    }

    @Test fun `Panel Assistant may change the certificate over the session settings command`() =
        withFullReadServer { config, fixture ->
            config.bound()
            assertTrue(key in PanelAssistantManagedSettings.KEYS)
            val code = runBlocking { fixture.server.applyManagedSettings(mapOf(key to pem("selfB")), { true }) }
            assertNull(code)
            assertEquals(stored("selfB"), config.certificates())
            assertEquals("access-token", config.haToken)
        }
}
