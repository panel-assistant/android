package io.panelassistant.android.util

import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.close
import io.panelassistant.android.Config
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.haTrustBinding
import io.panelassistant.android.security.HaServerTrust
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Test

/**
 * TLS identity contract of the shared HA WebSocket factory, through the trust the app really installs. The
 * factory never dials literal addresses in production (the URL keeps the configured hostname), so certificate
 * hostname verification must be live platform behavior, and [HaServerTrust], installed as the process's trust
 * manager provider, may add trust only for the bound Home Assistant's delivered certificate, never bypass
 * verification. The mismatch test is the pin that keeps a future "accept anything" override from landing
 * silently: the delivered certificate is trusted there, and the connection still fails on its name.
 *
 * The server key is a throwaway self-signed certificate for `localhost` generated per test run by
 * the JDK's own keytool; nothing here is a secret.
 */
class HaWebSocketClientsTlsTest {

    companion object {
        private lateinit var keyStoreFile: File
        private const val STORE_PASS = "throwaway-test-store"
        private var keytoolAvailable = false

        @JvmStatic
        @BeforeClass
        fun generateThrowawayCertificate() {
            val keytool = File(System.getProperty("java.home"), "bin/keytool")
            if (!keytool.canExecute()) return
            keyStoreFile = generateKeyStore()
            keytoolAvailable = true
            HaServerTrust.install()
        }

        private fun generateKeyStore(vararg options: String, subjectAltNames: String = "dns:localhost"): File {
            val file = File.createTempFile("ha-ws-tls-test", ".p12").apply { deleteOnExit() }
            file.delete()
            val keytool = File(System.getProperty("java.home"), "bin/keytool")
            val process = ProcessBuilder(
                keytool.absolutePath, "-genkeypair", "-alias", "test",
                "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=localhost",
                "-ext", "SAN=$subjectAltNames",
                "-validity", "2",
                "-keystore", file.absolutePath,
                "-storetype", "PKCS12", "-storepass", STORE_PASS,
                *options,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0 && file.length() > 0) { output }
            return file
        }

        @JvmStatic
        @AfterClass
        fun removeTrustProvider() {
            HaServerTrust.setSource(null)
            Security.removeProvider(HaServerTrust.PROVIDER_NAME)
        }
    }

    private class TlsMaterial(file: File = keyStoreFile) {
        val keyStore: KeyStore = KeyStore.getInstance("PKCS12").apply {
            file.inputStream().use { load(it, STORE_PASS.toCharArray()) }
        }
        val serverContext: SSLContext = SSLContext.getInstance("TLS").apply {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, STORE_PASS.toCharArray())
            init(kmf.keyManagers, null, null)
        }
        val certificate = keyStore.getCertificate("test") as X509Certificate

        /** What Panel Assistant would have delivered for a Home Assistant bound at [haUrl]. */
        fun deliveredFor(haUrl: String) = HaServerTrust.setSource {
            HaServerTrust.Binding(haUrl, HaServerTrust.toPem(listOf(certificate)))
        }
    }

    /** One-shot TLS WebSocket responder: completes the handshake, answers the 101 upgrade. */
    private fun startTlsResponder(material: TlsMaterial, address: InetAddress): SSLServerSocket {
        val server = material.serverContext.serverSocketFactory.createServerSocket(0, 4, address) as SSLServerSocket
        Thread {
            runCatching {
                while (!server.isClosed) {
                    val socket = server.accept()
                    Thread {
                        runCatching {
                            val input = socket.getInputStream()
                            val header = StringBuilder()
                            while (!header.endsWith("\r\n\r\n")) {
                                val byte = input.read()
                                if (byte < 0) return@runCatching
                                header.append(byte.toChar())
                            }
                            val key = Regex("Sec-WebSocket-Key: (\\S+)", RegexOption.IGNORE_CASE)
                                .find(header)?.groupValues?.get(1) ?: return@runCatching
                            val accept = Base64.getEncoder().encodeToString(
                                MessageDigest.getInstance("SHA-1")
                                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                            )
                            socket.getOutputStream().apply {
                                write(
                                    ("HTTP/1.1 101 Switching Protocols\r\n" +
                                        "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
                                )
                                flush()
                            }
                            while (input.read() >= 0) Unit
                        }
                        runCatching { socket.close() }
                    }.apply { isDaemon = true }.start()
                }
            }
        }.apply { isDaemon = true; start() }
        return server
    }

    private fun assertIdentityFailure(expected: Throwable) {
        val chain = generateSequence(expected) { it.cause }.toList()
        assertTrue(
            "failure is TLS identity, was: $chain",
            chain.any { it is SSLPeerUnverifiedException } ||
                chain.any { it.message.orEmpty().contains("verif", ignoreCase = true) } ||
                chain.any { it.message.orEmpty().contains("Hostname", ignoreCase = true) },
        )
    }

    private fun connect(
        material: TlsMaterial,
        address: InetAddress = InetAddress.getByName("127.0.0.1"),
        url: (Int) -> String,
    ): Result<Unit> {
        val server = startTlsResponder(material, address)
        val client = HaWebSocketClients.client(resolver = { listOf(address) })
        return try {
            runCatching {
                runBlocking {
                    withTimeout(15_000) { client.webSocketSession(url(server.localPort)) }.close()
                }
            }
        } finally {
            client.close()
            server.close()
        }
    }

    @Test fun aHostnameMismatchIsRejectedBeforeTheUpgrade() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val material = TlsMaterial()
        // The certificate names only `localhost`. Delivered for a Home Assistant bound at `127.0.0.1`, the chain is
        // trusted for that host, and dialing it must still fail hostname verification.
        material.deliveredFor("https://127.0.0.1:8123")
        val result = connect(material) { port -> "wss://127.0.0.1:$port/api/websocket" }
        assertTrue("hostname verification accepted a certificate for a different name", result.isFailure)
        assertIdentityFailure(result.exceptionOrNull()!!)
    }

    @Test fun theDeliveredCertificateCompletesTheTlsUpgradeForTheBoundHost() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val material = TlsMaterial()
        material.deliveredFor("https://localhost:8123")
        connect(material) { port -> "wss://localhost:$port/api/websocket" }.getOrThrow()
    }

    @Test fun equivalentIpv6AddressesUseTheDeliveredCertificateForTheTlsUpgrade() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val address = InetAddress.getByName("::1")
        assumeTrue("IPv6 loopback unavailable in this environment", NetworkInterface.getByInetAddress(address) != null)
        val material = TlsMaterial(generateKeyStore(subjectAltNames = "ip:::1"))
        material.deliveredFor("https://[0:0:0:0:0:0:0:1]:8123")

        connect(material, address) { port -> "wss://[::1]:$port/api/websocket" }.getOrThrow()
    }

    @Test fun aCertificateForAnHttpBindingCannotCompleteTheTlsUpgrade() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val material = TlsMaterial()
        material.deliveredFor("http://localhost:8123")

        val result = connect(material) { port -> "wss://localhost:$port/api/websocket" }

        assertTrue(
            "An HTTP binding must leave the platform's TLS refusal in place: $result",
            generateSequence(result.exceptionOrNull()) { it.cause }.any { it is SSLHandshakeException },
        )
    }

    @Test fun aDeliveredClientOnlyCertificateCannotCompleteTheTlsUpgrade() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val material = TlsMaterial(generateKeyStore("-ext", "EKU=clientAuth"))
        material.deliveredFor("https://localhost:8123")

        val result = connect(material) { port -> "wss://localhost:$port/api/websocket" }

        assertTrue(
            "Expected a TLS handshake refusal for the client authentication certificate: $result",
            generateSequence(result.exceptionOrNull()) { it.cause }.any { it is SSLHandshakeException },
        )
    }

    @Test fun theWebViewTrustEntryPointRequiresCurrentTlsServerCredentials() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }.trustManagers.filterIsInstance<HaServerTrust.HaTrustManager>().single()
        fun verify(material: TlsMaterial) {
            material.deliveredFor("https://localhost:8123")
            trust.checkServerTrusted(arrayOf(material.certificate), "RSA", "localhost")
        }

        verify(TlsMaterial(generateKeyStore("-ext", "EKU=serverAuth")))
        val clientOnly = TlsMaterial(generateKeyStore("-ext", "EKU=clientAuth"))
        assertThrows(CertificateException::class.java) { verify(clientOnly) }
        val expired = TlsMaterial(generateKeyStore("-startdate", "2020/01/01 00:00:00"))
        assertThrows(CertificateException::class.java) { verify(expired) }
    }

    @Test fun eachNewHandshakeUsesTheCurrentCertificateAndHomeAssistantBinding() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val material = TlsMaterial()
        val config = Config(fakePreferences().instance)
        val original = HaServerTrust.toPem(listOf(material.certificate))
        val rotated = requireNotNull(javaClass.getResource("/ha-server-trust/selfB.pem")).readText()
        fun commitBinding(url: String, pem: String) = assertTrue(config.durableCommit {
            putString("ha_url", url)
            putString(HaServerTrust.SETTING_KEY, pem)
        })
        fun connectToServer() = connect(material) { port -> "wss://localhost:$port/api/websocket" }

        HaServerTrust.setSource(config::haTrustBinding)
        try {
            commitBinding("https://localhost:8123", original)
            connectToServer().getOrThrow()

            commitBinding("https://localhost:8123", rotated)
            assertTrue("rotating trust must refuse the old certificate", connectToServer().isFailure)

            commitBinding("https://localhost:8123", original)
            connectToServer().getOrThrow()

            commitBinding("https://ha.example:8123", original)
            assertTrue("rebinding must refuse the same certificate on the previous host", connectToServer().isFailure)
        } finally {
            HaServerTrust.setSource(null)
        }
    }

    @Test fun withoutTheDeliveredCertificateTheUpgradeIsRefused() {
        assumeTrue("keytool unavailable in this environment", keytoolAvailable)
        val material = TlsMaterial()
        HaServerTrust.setSource(null)
        assertTrue(connect(material) { port -> "wss://localhost:$port/api/websocket" }.isFailure)
        // Delivered, but for another Home Assistant: never trusted here.
        material.deliveredFor("https://ha.example:8123")
        assertTrue(connect(material) { port -> "wss://localhost:$port/api/websocket" }.isFailure)
    }
}
