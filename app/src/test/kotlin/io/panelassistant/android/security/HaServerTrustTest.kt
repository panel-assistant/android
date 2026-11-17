package io.panelassistant.android.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.TimeZone
import javax.net.ssl.X509TrustManager

/**
 * The delivered-certificate rule. Fixtures: two unrelated self-signed Home Assistant certificates (A,
 * B) and a private CA with one leaf, all naming 192.0.2.10; valid from 2026-11-17 for 400 days.
 */
class HaServerTrustTest {
    private fun pem(name: String) = javaClass.getResource("/ha-server-trust/$name.pem")!!.readText()
    private fun cert(name: String) = HaServerTrust.parsePem(pem(name)).single()
    private val inValidity = SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.parse("2027-01-01")!!
    private val afterExpiry = SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.parse("2030-01-01")!!
    private val host = "192.0.2.10"
    private fun snapshot(vararg anchors: String) =
        HaServerTrust.Snapshot(HaServerTrust.hostOf("https://$host:8123"), anchors.map(::cert))

    @Test fun `a self-signed server is trusted on exactly the delivered certificate`() {
        assertTrue(HaServerTrust.accepts(arrayOf(cert("selfA")), host, snapshot("selfA"), inValidity))
        assertFalse(HaServerTrust.accepts(arrayOf(cert("selfB")), host, snapshot("selfA"), inValidity))
    }

    @Test fun `the delivered certificate never reaches another host`() {
        assertFalse(HaServerTrust.accepts(arrayOf(cert("selfA")), "github.com", snapshot("selfA"), inValidity))
        assertFalse(HaServerTrust.accepts(arrayOf(cert("selfA")), null, snapshot("selfA"), inValidity))
    }

    @Test fun `nothing delivered or nothing bound trusts nothing`() {
        assertFalse(HaServerTrust.accepts(arrayOf(cert("selfA")), host, HaServerTrust.Snapshot(null, listOf(cert("selfA"))), inValidity))
        assertFalse(HaServerTrust.accepts(arrayOf(cert("selfA")), host, HaServerTrust.Snapshot.EMPTY, inValidity))
    }

    @Test fun `an expired delivered certificate is refused`() {
        assertFalse(HaServerTrust.accepts(arrayOf(cert("selfA")), host, snapshot("selfA"), afterExpiry))
    }

    @Test fun `a private CA trusts every leaf it issues, served with or without the CA`() {
        assertTrue(HaServerTrust.accepts(arrayOf(cert("leaf1")), host, snapshot("ca"), inValidity))
        assertTrue(HaServerTrust.accepts(arrayOf(cert("leaf1"), cert("ca")), host, snapshot("ca"), inValidity))
        assertFalse(HaServerTrust.accepts(arrayOf(cert("leaf1")), host, snapshot("selfA"), inValidity))
    }

    @Test fun `PEM parsing keeps certificates and drops everything else`() {
        assertEquals(2, HaServerTrust.parsePem(pem("leaf1") + "\nnoise\n" + pem("ca")).size)
        assertTrue(HaServerTrust.parsePem("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----").isEmpty())
    }

    /** The platform's yes is never second-guessed, and its no stands unless the rule holds. */
    @Test fun `the wrapper only adds trust after a platform refusal`() {
        val refusing = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
                throw CertificateException("platform refused")
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        HaServerTrust.setSource { snapshot("selfA") }
        val wrapper = HaServerTrust.HaTrustManager(refusing)
        // Note: the fixture is valid from 2026-11-17; the wrapper uses the real clock.
        assertEquals(1, wrapper.checkServerTrusted(arrayOf(cert("selfA")), "ECDHE_ECDSA", host).size)
        val refused = runCatching { wrapper.checkServerTrusted(arrayOf(cert("selfB")), "ECDHE_ECDSA", host) }
        assertTrue(refused.exceptionOrNull() is CertificateException)
        val elsewhere = runCatching { wrapper.checkServerTrusted(arrayOf(cert("selfA")), "ECDHE_ECDSA", "example.com") }
        assertTrue(elsewhere.exceptionOrNull() is CertificateException)
        val hostless = runCatching { wrapper.checkServerTrusted(arrayOf(cert("selfA")), "ECDHE_ECDSA") }
        assertTrue(hostless.exceptionOrNull() is CertificateException)
        HaServerTrust.setSource { HaServerTrust.Snapshot.EMPTY }
    }
}
