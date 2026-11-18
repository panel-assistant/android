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
 * B) and a private CA with one leaf, all naming 192.0.2.10 and ha.example; valid from 2026-11-18 to 2056-11-10.
 * Certificates only: their keys were thrown away when they were made.
 */
class HaServerTrustTest {
    private fun pem(name: String) = javaClass.getResource("/ha-server-trust/$name.pem")!!.readText()
    private fun cert(name: String) = HaServerTrust.parsePem(pem(name)).single()
    private val inValidity = SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.parse("2027-01-01")!!
    private val afterExpiry = SimpleDateFormat("yyyy-MM-dd").apply { timeZone = TimeZone.getTimeZone("UTC") }.parse("2060-01-01")!!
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

    @Test fun `the WebView fallback proceeds only for an untrusted-only error on the bound host`() {
        HaServerTrust.setSource { snapshot("selfA") }
        try {
            assertTrue(HaServerTrust.allowsWebViewError(cert("selfA"), "https://$host:8123/lovelace", onlyUntrusted = true))
            assertFalse(HaServerTrust.allowsWebViewError(cert("selfA"), "https://$host:8123/lovelace", onlyUntrusted = false))
            assertFalse(HaServerTrust.allowsWebViewError(cert("selfB"), "https://$host:8123/lovelace", onlyUntrusted = true))
            assertFalse(HaServerTrust.allowsWebViewError(cert("selfA"), "https://ha.example:8123/", onlyUntrusted = true))
            assertFalse(HaServerTrust.allowsWebViewError(null, "https://$host:8123/", onlyUntrusted = true))
        } finally {
            HaServerTrust.setSource { HaServerTrust.Snapshot.EMPTY }
        }
    }

    @Test fun `the bound host is read as a TLS peer reports it`() {
        assertEquals("ha.example", HaServerTrust.hostOf("https://HA.Example.:8123/"))
        assertEquals("2001:db8::10", HaServerTrust.hostOf("https://[2001:db8::10]:8123"))
        assertEquals(null, HaServerTrust.hostOf("not a url"))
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
        // The wrapper uses the real clock; the fixtures are valid until 2056.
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
