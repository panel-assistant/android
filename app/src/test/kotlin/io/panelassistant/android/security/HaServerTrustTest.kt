package io.panelassistant.android.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.X509Certificate
import javax.net.ssl.ManagerFactoryParameters
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.TrustManagerFactorySpi
import javax.net.ssl.X509TrustManager

/**
 * The delivered-certificate rule. Fixtures: two unrelated self-signed Home Assistant certificates (A,
 * B) and a private CA with one leaf, all naming 192.0.2.10 and ha.example; valid from 2026-11-18 to 2056-11-10.
 * Certificates only: their keys were thrown away when they were made.
 */
class HaServerTrustTest {
    private fun pem(name: String) = javaClass.getResource("/ha-server-trust/$name.pem")!!.readText()
    private fun cert(name: String) = HaServerTrust.parsePem(pem(name)).single()
    private val host = "192.0.2.10"
    private fun snapshot(vararg anchors: String) =
        HaServerTrust.Snapshot(HaServerTrust.hostOf("https://$host:8123"), anchors.map(::cert))

    private val refusing = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
            throw CertificateException("platform refused")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun accepts(chain: Array<X509Certificate>, peer: String?, snapshot: HaServerTrust.Snapshot): Boolean =
        HaServerTrust.withSnapshot(snapshot) {
            runCatching { HaServerTrust.HaTrustManager(refusing).checkServerTrusted(chain, "ECDHE_ECDSA", peer) }
                .isSuccess
        }

    @Test fun `a self-signed server is trusted on exactly the delivered certificate`() {
        assertTrue(accepts(arrayOf(cert("selfA")), host, snapshot("selfA")))
        assertFalse(accepts(arrayOf(cert("selfB")), host, snapshot("selfA")))
    }

    @Test fun `a delivered leaf grants trust only to its exact certificate even with subject and key anchor matching`() {
        val delivered = cert("constrained-leaf")
        val reissued = cert("constrained-leaf-reissued")
        assertEquals(delivered.subjectX500Principal, reissued.subjectX500Principal)
        assertEquals(delivered.publicKey, reissued.publicKey)
        assertFalse(delivered == reissued)
        assertEquals(-1, delivered.basicConstraints)

        withSubjectKeyMatchingProvider {
            val trust = snapshot("constrained-leaf")
            assertTrue(accepts(arrayOf(delivered), host, trust))
            assertFalse(accepts(arrayOf(reissued), host, trust))
        }
    }

    @Test fun `an expired delivered leaf cannot grant trust to a current successor using its key`() {
        val expired = cert("constrained-leaf-expired")
        val reissued = cert("constrained-leaf-reissued")
        assertThrows(CertificateExpiredException::class.java) { expired.checkValidity() }
        reissued.checkValidity()
        assertEquals(expired.publicKey, reissued.publicKey)
        assertEquals(expired.subjectX500Principal, reissued.subjectX500Principal)

        withSubjectKeyMatchingProvider {
            val trust = snapshot("constrained-leaf-expired")
            assertFalse(accepts(arrayOf(expired), host, trust))
            assertFalse(accepts(arrayOf(reissued), host, trust))
        }
    }

    private fun withSubjectKeyMatchingProvider(verify: () -> Unit) {
        val algorithm = TrustManagerFactory.getDefaultAlgorithm()
        val provider = object : Provider("HaServerTrustSubjectKeyTest", 1.0, "Subject and public key anchor lookup") {
            init {
                put("TrustManagerFactory.$algorithm", SubjectKeyMatchingFactory::class.java.name)
            }
        }
        val hadProvider = Security.getProvider(HaServerTrust.PROVIDER_NAME) != null
        Security.removeProvider(HaServerTrust.PROVIDER_NAME)
        try {
            Security.insertProviderAt(provider, 1)
            HaServerTrust.install()
            verify()
        } finally {
            Security.removeProvider(HaServerTrust.PROVIDER_NAME)
            Security.removeProvider(provider.name)
            // Rebind the project provider's delegate to the ordinary provider before leaving this worker.
            HaServerTrust.install()
            if (!hadProvider) Security.removeProvider(HaServerTrust.PROVIDER_NAME)
        }
    }

    // Models Conscrypt's subject and SPKI lookup when a peer leaf appears in the anchor store.
    class SubjectKeyMatchingFactory : TrustManagerFactorySpi() {
        private var anchors = emptyList<X509Certificate>()

        override fun engineInit(store: KeyStore) {
            anchors = store.aliases().toList().map { store.getCertificate(it) as X509Certificate }
        }

        override fun engineInit(params: ManagerFactoryParameters?) = error("Expected a certificate store")

        override fun engineGetTrustManagers(): Array<TrustManager> = arrayOf(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                error("Expected server verification")

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                val leaf = chain.first()
                if (anchors.none { it.subjectX500Principal == leaf.subjectX500Principal && it.publicKey == leaf.publicKey }) {
                    throw CertificateException("No installed anchor shares the peer subject and public key")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = anchors.toTypedArray()
        })
    }

    @Test fun `the delivered certificate never reaches another host`() {
        assertFalse(accepts(arrayOf(cert("selfA")), "github.com", snapshot("selfA")))
        assertFalse(accepts(arrayOf(cert("selfA")), null, snapshot("selfA")))
    }

    @Test fun `the bound host has distinct trust configuration while it has delivered anchors`() {
        val wrapper = HaServerTrust.HaTrustManager(refusing)
        HaServerTrust.withSnapshot(snapshot("ca")) {
            assertFalse(wrapper.isSameTrustConfiguration(host, "elsewhere.example"))
            assertTrue(wrapper.isSameTrustConfiguration(host, "$host."))
            assertTrue(wrapper.isSameTrustConfiguration("first.example", "second.example"))
        }
        HaServerTrust.withSnapshot(snapshot()) {
            assertTrue(wrapper.isSameTrustConfiguration(host, "elsewhere.example"))
        }
    }

    @Test fun `nothing delivered or nothing bound trusts nothing`() {
        assertFalse(accepts(arrayOf(cert("selfA")), host, HaServerTrust.Snapshot(null, listOf(cert("selfA")))))
        assertFalse(accepts(arrayOf(cert("selfA")), host, HaServerTrust.Snapshot.EMPTY))
    }

    @Test fun `a private CA trusts every leaf it issues, served with or without the CA`() {
        assertTrue(accepts(arrayOf(cert("leaf1")), host, snapshot("ca")))
        assertTrue(accepts(arrayOf(cert("leaf1"), cert("ca")), host, snapshot("ca")))
        assertFalse(accepts(arrayOf(cert("leaf1")), host, snapshot("selfA")))
    }

    @Test fun `PEM parsing keeps certificates and drops everything else`() {
        assertEquals(2, HaServerTrust.parsePem(pem("leaf1") + "\nnoise\n" + pem("ca")).size)
        assertTrue(HaServerTrust.parsePem("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----").isEmpty())
    }

    @Test fun `the stored form keeps only certificates, so any other block posted beside them is never kept`() {
        val posted = pem("selfA") + "\n-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\nnoise\n" + pem("ca")
        val stored = HaServerTrust.toPem(HaServerTrust.parsePem(posted))
        assertEquals(2, Regex("-----BEGIN ").findAll(stored).count())
        assertEquals(2, Regex("-----BEGIN CERTIFICATE-----").findAll(stored).count())
        assertFalse(stored.contains("noise"))
        assertEquals(listOf(cert("selfA"), cert("ca")), HaServerTrust.parsePem(stored))
    }

    @Test fun `the setting keeps its bound after re-encoding, so a stored value always validates again`() {
        val spec = requireNotNull(io.panelassistant.android.config.SettingsRegistry.spec(HaServerTrust.SETTING_KEY))
        fun validate(raw: String) = io.panelassistant.android.config.SettingValue.validate(spec, raw)
        // One unwrapped base64 line per certificate, nothing between blocks: shorter as posted than stored.
        fun compact(name: String) = HaServerTrust.toPem(listOf(cert(name))).lines().let { lines ->
            lines.first() + "\n" + lines.drop(1).dropLast(1).joinToString("") + "\n" + lines.last()
        }
        val compactA = compact("selfA")
        val accepted = validate(compactA) as io.panelassistant.android.config.Validation.Ok
        assertEquals(HaServerTrust.toPem(listOf(cert("selfA"))), accepted.normalized)
        // Two certificate sizes make the totals dense enough to land between the posted and stored lengths.
        val compactCa = compact("ca")
        val compactLeaf = compact("leaf1")
        val (a, b) = (0..40).flatMap { a -> (0..40).map { b -> a to b } }.first { (a, b) ->
            (compactCa.repeat(a) + compactLeaf.repeat(b)).length <= spec.maxChars &&
                HaServerTrust.toPem(List(a) { cert("ca") } + List(b) { cert("leaf1") }).length > spec.maxChars
        }
        assertTrue(validate(compactCa.repeat(a) + compactLeaf.repeat(b)) is io.panelassistant.android.config.Validation.Bad)
    }

    @Test fun `the bound host is read as a TLS peer reports it`() {
        assertEquals("ha.example", HaServerTrust.hostOf("https://HA.Example.:8123/"))
        assertEquals("2001:db8::10", HaServerTrust.hostOf("https://[2001:db8::10]:8123"))
        assertEquals(null, HaServerTrust.hostOf("not a url"))
    }

    @Test fun `the WebView verifier scopes delivered trust across equivalent peer IPv6 spellings`() {
        HaServerTrust.setSource { HaServerTrust.Binding("https://[2001:db8::10]:8123", pem("selfA")) }
        val wrapper = HaServerTrust.HaTrustManager(refusing)
        val chain = arrayOf(cert("selfA"))
        try {
            assertEquals(chain.toList(), wrapper.checkServerTrusted(chain, "ECDHE_ECDSA", "2001:0DB8:0:0:0:0:0:0010"))
            assertThrows(CertificateException::class.java) {
                wrapper.checkServerTrusted(chain, "ECDHE_ECDSA", "2001:0DB8:0:0:0:0:0:0011")
            }
        } finally {
            HaServerTrust.setSource(null)
        }
    }

    /** The platform's yes is never second-guessed, and its no stands unless the rule holds. */
    @Test fun `the wrapper only adds trust after a platform refusal`() {
        HaServerTrust.setSource { HaServerTrust.Binding("https://$host:8123", pem("selfA")) }
        val wrapper = HaServerTrust.HaTrustManager(refusing)
        // The wrapper uses the real clock; the fixtures are valid until 2056.
        assertEquals(1, wrapper.checkServerTrusted(arrayOf(cert("selfA")), "ECDHE_ECDSA", host).size)
        val refused = runCatching { wrapper.checkServerTrusted(arrayOf(cert("selfB")), "ECDHE_ECDSA", host) }
        assertTrue(refused.exceptionOrNull() is CertificateException)
        val elsewhere = runCatching { wrapper.checkServerTrusted(arrayOf(cert("selfA")), "ECDHE_ECDSA", "example.com") }
        assertTrue(elsewhere.exceptionOrNull() is CertificateException)
        val hostless = runCatching { wrapper.checkServerTrusted(arrayOf(cert("selfA")), "ECDHE_ECDSA") }
        assertTrue(hostless.exceptionOrNull() is CertificateException)
        HaServerTrust.setSource(null)
    }
}
